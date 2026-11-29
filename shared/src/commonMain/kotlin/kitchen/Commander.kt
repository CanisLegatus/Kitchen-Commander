package kitchen

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VoiceState { OFFLINE, INITIALIZING, IDLE, COMMAND_LISTENING, RECOGNIZING, PROCESSING, RESPONDING, PAUSED, ERROR, RECOVERING }
enum class Personality { COMMANDER, CLASSIC }
enum class Theme { SYSTEM, LIGHT, DARK }
enum class SpeechVoice(val label: String) { DMITRI("Дмитрий"), DENIS("Денис") }

data class Preferences(
    val personality: Personality = Personality.COMMANDER,
    val volume: Float = 0.9f,
    val speed: Float = 0.85f,
    val pitch: Float = 1f,
    val wakePhrase: String = "",
    val vad: Float = 0.5f,
    val theme: Theme = Theme.SYSTEM,
    val speechVoice: SpeechVoice = SpeechVoice.DMITRI,
    val intentMode: IntentMode = IntentMode.HYBRID,
) {
    val wakeLabel get() = wakePhrase.ifBlank { Intent.DEFAULT_WAKE }

    companion object {
        val speedRange = 0.40f..1.50f
        val pitchRange = 0.75f..1.25f
    }
}

enum class WakeTestStatus { PREPARING, LISTENING, MATCHED, NOT_MATCHED, TIMEOUT, UNAVAILABLE }

data class WakeTest(val phrase: String, val status: WakeTestStatus, val heard: String = "") {
    val active get() = status == WakeTestStatus.PREPARING || status == WakeTestStatus.LISTENING
}

data class JournalEntry(val at: Long, val text: String, val trace: CommandTrace? = null)
data class KitchenState(
    val now: Long,
    val voice: VoiceState = VoiceState.OFFLINE,
    val session: Boolean = false,
    val level: Float = 0f,
    val phrase: String = "",
    val voiceFeedback: String = "",
    val wakeTest: WakeTest? = null,
    val timers: List<CookingTimer> = emptyList(),
    val recipe: RecipeProgress? = null,
    val journal: List<JournalEntry> = emptyList(),
    val preferences: Preferences = Preferences(),
    val neuralStatus: NeuralStatus = NeuralStatus(),
    val analyzing: Boolean = false,
    val lastCommand: CommandTrace? = null,
    val neuralCalls: Int = 0,
    val lastInferenceMs: Long? = null,
    val phraseTest: Pair<CommandTrace, CommandTrace>? = null,
    val testingPhrase: Boolean = false,
) {
    fun recognitionHints(): List<String> {
        val testPhrase = wakeTest?.takeIf { it.active }?.phrase
        val phrases = if (testPhrase != null) listOf(testPhrase) else {
            val replies = recipe?.takeIf { it.waiting }?.let {
                listOf("готово", "следующий шаг") + it.recipe.steps.getOrNull(it.step - 1)?.replies.orEmpty()
            }.orEmpty()
            listOf(preferences.wakeLabel) + replies + timers.take(6).map { it.name }
        }
        return phrases.map(Intent::normalize)
            .filter { it.length in 2..40 && it.all { char -> char in 'а'..'я' || char == ' ' } }.distinct()
    }
}

interface KitchenOutput {
    fun acknowledgeWake()
    fun say(text: String, urgent: Boolean = false, finished: (() -> Unit)? = null)
    fun timerFinished(timer: CookingTimer)
    fun timerScheduleChanged(next: Long?)
    fun stopSession()
}

class Commander(
    private val clock: KitchenClock,
    private val timers: TimerEngine,
    val recipes: List<Recipe>,
    private val output: KitchenOutput,
    preferences: Preferences,
) {
    private val mutable = MutableStateFlow(KitchenState(now = clock.elapsed(), preferences = preferences))
    val state = mutable.asStateFlow()
    private val recipe = RecipeEngine(clock, timers::start) { report(it) }
    private var wakeTestSince = 0L
    private var listeningUntil = 0L
    private var listeningSince = 0L
    private var listeningRevision = 0
    private var confirmUntil = 0L
    private var lastReply = ""
    private var styleIndex = 0
    private var sessionVersion = 0
    private var lastTimerId: Long? = null
    private var lastIntent: IntentKind? = null
    private var lastUnknownAt: Long? = null
    private var dispatchOutcome = ""
    private var dispatchText = ""

    fun preferences(value: Preferences) {
        val current = state.value
        val wakeChanged = value.wakePhrase != current.preferences.wakePhrase
        if (wakeChanged || value.intentMode != current.preferences.intentMode) {
            resetConversation()
            sessionVersion++
        }
        mutable.value = current.copy(preferences = value, voiceFeedback = if (wakeChanged) "" else current.voiceFeedback)
    }

    fun prepareWakeTest(phrase: String) {
        resetConversation()
        wakeTestSince = clock.elapsed()
        mutable.value = mutable.value.copy(wakeTest = WakeTest(phrase, WakeTestStatus.PREPARING))
    }

    fun updateWakeTest(status: WakeTestStatus) {
        val test = state.value.wakeTest ?: return
        if (test.active) mutable.value = mutable.value.copy(wakeTest = test.copy(status = status))
    }

    fun receivedWakeTest(text: String, speechStartedAt: Long = clock.elapsed()): Boolean {
        val test = state.value.wakeTest ?: return false
        if (test.status != WakeTestStatus.LISTENING || speechStartedAt < wakeTestSince) return false
        val status = if (Intent.activation(text, test.phrase) == "") WakeTestStatus.MATCHED else WakeTestStatus.NOT_MATCHED
        mutable.value = mutable.value.copy(wakeTest = test.copy(status = status, heard = text))
        return true
    }

    fun cancelWakeTest() { mutable.value = mutable.value.copy(wakeTest = null) }
    private fun resetConversation() {
        closeCommandWindow()
        confirmUntil = 0
        disambiguation = null
        neuralQuestion = null
    }

    fun session(active: Boolean) {
        resetConversation()
        sessionVersion++
        lastTimerId = null
        lastIntent = null
        lastUnknownAt = null
        mutable.value = mutable.value.copy(session = active, voice = if (active) VoiceState.INITIALIZING else VoiceState.OFFLINE,
            level = 0f, phrase = "", voiceFeedback = "", analyzing = false,
            lastCommand = if (active) null else state.value.lastCommand,
            neuralCalls = if (active) 0 else state.value.neuralCalls,
            lastInferenceMs = if (active) null else state.value.lastInferenceMs)
    }

    fun voice(value: VoiceState, level: Float = 0f) {
        val display = if (value == VoiceState.IDLE && listeningUntil > clock.elapsed()) VoiceState.COMMAND_LISTENING else value
        mutable.value = mutable.value.copy(voice = display, level = level)
    }

    fun log(text: String) {
        mutable.value = mutable.value.copy(journal = (listOf(JournalEntry(clock.wall(), text)) + mutable.value.journal).take(100))
    }

    private data class Speech(val trace: CommandTrace, val context: IntentContext, val version: Int)

    private fun context(addressed: Boolean = true): IntentContext {
        val progress = recipe.progress()
        return IntentContext(timers.active(), recipes, progress?.waiting == true, progress != null,
            recipe.expectedReplies(), confirmUntil > clock.elapsed(), lastTimerId, lastIntent, addressed)
    }

    private fun prepareSpeech(text: String, speechStartedAt: Long, mode: IntentMode): Speech? {
        if (!state.value.session || state.value.wakeTest?.active == true) return null
        val hasFollowup = listeningUntil > listeningSince && speechStartedAt in listeningSince until listeningUntil
        val preferences = state.value.preferences
        val normalized = Intent.normalize(text)
        if (normalized.isEmpty()) {
            log("Речь обнаружена, распознавание вернуло пустую фразу.")
            if (hasFollowup) unknownReply() else feedback("Не разобрал речь. Повтори фразу со словом «${preferences.wakeLabel}».")
            return null
        }

        val activation = Intent.activation(text, preferences.wakePhrase)
        val phrase = activation ?: normalized
        val addressed = activation != null || hasFollowup
        val context = context(addressed)
        val trace = CommandTrace(text, phrase, mode)
        if (hasFollowup && (disambiguation != null || neuralQuestion != null)) {
            val explicitActivation = Intent.activation(text, preferences.wakeLabel)
            val reply = explicitActivation ?: normalized
            if (followup(trace.copy(normalized = reply), context) || (reply != phrase && followup(trace, context))) return null
            val newCommand = Intent.explicitCommand(phrase) || explicitActivation?.isNotEmpty() == true
            if (!newCommand && activation != "") {
                if (phrase in setOf("нет", "не надо", "не нужно")) {
                    disambiguation = null
                    neuralQuestion = null
                    closeCommandWindow()
                    record(trace.copy(outcome = "Уточнение отменено", clarification = true))
                } else {
                    val hint = if (disambiguation != null) "Назови имя или номер одного из предложенных таймеров."
                        else "Повтори уточнение или скажи новую команду со словом активации."
                    feedback(hint)
                    record(trace.copy(outcome = hint, clarification = true))
                }
                return null
            }
        }
        if (activation == "") {
            mutable.value = mutable.value.copy(phrase = text, voiceFeedback = "")
            if (!hasFollowup) {
                disambiguation = null
                neuralQuestion = null
            }
            openCommandWindow(speechStartedAt)
            output.acknowledgeWake()
            return null
        }
        if (addressed) neuralQuestion = null
        val classic = if (mode == IntentMode.BERT_ONLY) null else IntentRouter.classic(phrase, context)
        val recipeCommand = when (classic) {
            Command.Simple.NEXT -> context.recipeWaiting
            Command.Simple.REPEAT_STEP, Command.Simple.STOP_RECIPE -> context.activeRecipe
            else -> false
        }
        if (!addressed && !recipeCommand && (mode == IntentMode.CLASSIC || !context.recipeWaiting)) {
            if (classic != null && classic != Command.Simple.UNKNOWN) {
                mutable.value = mutable.value.copy(phrase = text)
                feedback("Не услышал слово активации. Повтори со словом «${preferences.wakeLabel}».")
                record(trace.copy(classic = classic, outcome = "Слово активации не распознано"))
            }
            return null
        }
        if (addressed || recipeCommand) {
            mutable.value = mutable.value.copy(phrase = text, voiceFeedback = "")
            disambiguation = null
            closeCommandWindow()
        }
        return Speech(trace.copy(classic = classic), context, sessionVersion)
    }

    fun heard(text: String, speechStartedAt: Long = clock.elapsed()) {
        val mode = state.value.preferences.intentMode
        val speech = prepareSpeech(text, speechStartedAt, if (mode == IntentMode.BERT_ONLY) mode else IntentMode.CLASSIC) ?: return
        val trace = speech.trace.copy(mode = mode)
        if (mode == IntentMode.BERT_ONLY) {
            completeSpeech(speech.copy(trace = trace), NeuralDecision(Interpretation(reason = "Модель недоступна"), unavailable = true))
        } else completeSpeech(speech.copy(trace = trace))
    }

    suspend fun heardWithNeural(text: String, speechStartedAt: Long, engine: NeuralEngine) {
        val speech = prepareSpeech(text, speechStartedAt, state.value.preferences.intentMode) ?: return
        val trace = speech.trace
        val reason = when (trace.mode) {
            IntentMode.CLASSIC -> null
            IntentMode.HYBRID -> IntentRouter.fallback(trace.normalized, requireNotNull(trace.classic), speech.context)
            IntentMode.BERT_ONLY -> "Выбран режим BERT Only"
        }
        if (reason == null) {
            completeSpeech(speech)
            return
        }
        val decision = try {
            engine.analyze(trace.normalized, speech.context) {
                mutable.value = mutable.value.copy(analyzing = true, neuralCalls = state.value.neuralCalls + 1)
            }
        } finally {
            mutable.value = mutable.value.copy(analyzing = false)
        }
        if (speech.version != sessionVersion || state.value.wakeTest?.active == true) return
        if (decision.milliseconds != null) mutable.value = mutable.value.copy(lastInferenceMs = decision.milliseconds)
        val refreshed = context(speech.context.addressed)
        val unchanged = refreshed == speech.context
        val checked = if (!unchanged && decision.result.command != null)
            decision.copy(result = Interpretation(reason = "Контекст изменился во время анализа"))
        else decision
        completeSpeech(speech.copy(trace = trace.copy(neuralReason = reason)), checked)
    }

    private fun completeSpeech(speech: Speech, neural: NeuralDecision? = null) {
        val trace = speech.trace
        val resolved = neural?.result
        val command = if (neural == null) trace.classic?.takeUnless { it == Command.Simple.UNKNOWN }
            else resolved?.command
        val outcome = when {
            command != null -> {
                execute(command)
            }
            resolved?.question != null && speech.context.addressed -> {
                val kind = neural.first?.kind
                if (kind != null && resolved.missing != null) {
                    neuralQuestion = NeuralQuestion(kind, trace.normalized, resolved.missing)
                }
                prompt(resolved.question)
                "Уточнение · ${resolved.question}"
            }
            neural?.unavailable == true -> {
                if (speech.context.addressed) feedback("Модель BERT недоступна. Проверь статус или выбери Classic в настройках.")
                "Модель недоступна"
            }
            else -> {
                if (speech.context.addressed && (neural == null || neural.first?.kind != IntentKind.UNKNOWN)) unknownReply()
                resolved?.reason ?: "Команда не распознана"
            }
        }
        record(trace.copy(neural = neural, outcome = outcome))
    }

    private data class NeuralQuestion(
        val kind: IntentKind,
        val phrase: String,
        val slot: ArgumentSlot,
        val arguments: NeuralArguments.Clarified = NeuralArguments.Clarified(),
    )
    private var neuralQuestion: NeuralQuestion? = null

    private fun clarifyNeural(trace: CommandTrace, context: IntentContext): Boolean {
        val pending = neuralQuestion ?: return false
        val reply = NeuralArguments.readClarification(pending.slot, trace.normalized, context) ?: return false
        val arguments = pending.arguments.with(reply)
        val result = NeuralArguments.resolve(pending.kind, pending.phrase, context, arguments)
        if (result.command == null) {
            val question = result.question ?: return false
            if (result.missing != null) neuralQuestion = pending.copy(slot = result.missing, arguments = arguments)
            prompt(question)
            record(trace.copy(outcome = question, clarification = true))
            return true
        }
        neuralQuestion = null
        closeCommandWindow()
        mutable.value = mutable.value.copy(phrase = trace.raw, voiceFeedback = "")
        record(trace.copy(outcome = execute(result.command), clarification = true))
        return true
    }

    private fun unknownReply() {
        val now = clock.elapsed()
        if (lastUnknownAt?.let { now - it < 12000 } == true) return
        lastUnknownAt = now
        prompt("Не удалось разобрать команду. Повтори, пожалуйста.")
    }

    private fun record(trace: CommandTrace) {
        val current = state.value
        val entry = JournalEntry(clock.wall(), "${trace.route} → ${trace.outcome}", trace)
        mutable.value = current.copy(lastCommand = trace, journal = (listOf(entry) + current.journal).take(100))
    }

    fun neuralStatus(value: NeuralStatus) {
        mutable.value = mutable.value.copy(neuralStatus = value)
    }

    fun resetNeuralStats() {
        mutable.value = mutable.value.copy(neuralCalls = 0, lastInferenceMs = null)
    }

    suspend fun testPhrase(text: String, engine: NeuralEngine) {
        val normalized = Intent.activation(text, state.value.preferences.wakePhrase) ?: Intent.normalize(text)
        if (normalized.isBlank() || state.value.testingPhrase) return
        mutable.value = mutable.value.copy(testingPhrase = true, phraseTest = null)
        try {
            val context = context()
            val classic = IntentRouter.classic(normalized, context)
            val neural = engine.analyze(normalized, context) {}
            mutable.value = mutable.value.copy(phraseTest =
                CommandTrace(text, normalized, IntentMode.CLASSIC, classic, outcome =
                    IntentRouter.fallback(normalized, classic, context) ?: "Команда распознана") to
                    CommandTrace(text, normalized, IntentMode.BERT_ONLY, neuralReason = "Проверка фразы",
                        neural = neural, outcome = neural.result.question ?: neural.result.reason))
        } finally {
            mutable.value = mutable.value.copy(testingPhrase = false)
        }
    }

    fun playbackFailed(text: String) {
        log("Ответ без звука · $text")
        feedback("Ответ без звука · $text")
    }

    private fun feedback(text: String) {
        mutable.value = mutable.value.copy(voiceFeedback = text)
    }

    private fun openCommandWindow(startedAt: Long = clock.elapsed()) {
        listeningRevision++
        listeningSince = startedAt
        listeningUntil = clock.elapsed() + 12000
    }

    private fun closeCommandWindow() {
        listeningRevision++
        listeningUntil = 0
    }

    fun startRecipe(value: Recipe) {
        if (recipe.progress() != null) {
            dispatchOutcome = "Отклонено"
            report("Сначала заверши активный рецепт.")
            return
        }
        lastIntent = IntentKind.RECIPE
        log("Рецепт · ${value.name}")
        recipe.start(value)
        refresh()
    }

    fun dispatch(command: Command) {
        execute(command)
    }

    private fun execute(command: Command): String {
        tick()
        dispatchOutcome = "Выполнено"
        dispatchText = ""
        if (command != Command.Simple.CONFIRM) confirmUntil = 0
        log("Команда · $command")
        when (command) {
            is Command.Start -> {
                val timer = timers.start(command.name, command.seconds)
                lastTimerId = timer.id
                report(styled("${timer.name.capitalizeName()} — ${spokenTime(timer.originalMs)}.",
                    "Есть! ${timer.name.capitalizeName()} — ${spokenTime(timer.originalMs)}.",
                    "Принято! ${timer.name.capitalizeName()} — ${spokenTime(timer.originalMs)}."))
            }
            is Command.Timer -> control(command)
            is Command.Recipe -> {
                val key = Intent.nameKey(command.name)
                val selected = recipes.firstOrNull { Intent.nameKey(it.name) == key ||
                    (it.id == "eggs" && key == "яйц") }
                if (selected == null) {
                    dispatchOutcome = "Отклонено"
                    report("Рецепт «${command.name}» не найден.")
                } else startRecipe(selected)
            }
            Command.Simple.LIST -> {
                val active = timers.active()
                report(if (active.isEmpty()) "Активных таймеров нет." else active.joinToString(". ") {
                    "${it.name.capitalizeName()} — ${spokenTime(it.remaining(clock.elapsed()))}" +
                        if (it.status == TimerStatus.PAUSED) ", пауза" else ""
                })
            }
            Command.Simple.CANCEL_ALL -> {
                if (timers.active().isEmpty()) report("Активных таймеров нет.")
                else {
                    dispatchOutcome = "Ожидается подтверждение"
                    confirmUntil = clock.elapsed() + 20000
                    prompt("Отменить все таймеры? Скажи «Подтверждаю».")
                }
            }
            Command.Simple.CONFIRM -> {
                if (clock.elapsed() < confirmUntil) {
                    confirmUntil = 0
                    timers.active().forEach { recipe.timerEnded(timers.change(it, Command.Action.CANCEL, 0)) }
                    report("Все таймеры отменены.")
                } else report("Нет команды, которую нужно подтвердить.")
            }
            Command.Simple.HELP -> report("Скажи «${state.value.preferences.wakeLabel}, макароны на две минуты». Все примеры есть в разделе «Голосовые команды» в настройках.")
            Command.Simple.REPEAT -> report(lastReply.ifBlank { "Пока нечего повторять." })
            Command.Simple.STOP -> {
                dispatchText = "Кухонная сессия завершена."
                output.say("Кухонная сессия завершена.") { if (state.value.session) output.stopSession() }
            }
            Command.Simple.NEXT -> if (!recipe.confirm()) report("Сейчас рецепт не ожидает подтверждения.")
            Command.Simple.REPEAT_STEP -> if (!recipe.repeat()) report("Нет активной инструкции.")
            Command.Simple.STOP_RECIPE -> report(if (recipe.stop()) "Рецепт отменён." else "Активного рецепта нет.")
            Command.Simple.WAIT -> dispatchText = "Продолжение отложено."
            Command.Simple.UNKNOWN -> prompt("Не удалось разобрать команду. Повтори, пожалуйста.")
        }
        if (dispatchOutcome == "Выполнено") lastIntent = IntentKind.of(command)
        val outcome = listOf(dispatchOutcome, dispatchText).filter(String::isNotBlank).joinToString(" · ")
        tick()
        return outcome
    }

    fun changeTimer(timer: CookingTimer, action: Command.Action) {
        tick()
        val current = timers.active().firstOrNull { it.id == timer.id } ?: return
        apply(current, action, 0)
        tick()
    }

    private fun control(command: Command.Timer) {
        val active = timers.active()
        val action = command.action
        val exact = if (action == Command.Action.CANCEL && command.name.isBlank()) active
            else Intent.matchingTimers(command.name, active)
        val matches = if (exact.isNotEmpty() || action in setOf(Command.Action.CANCEL, Command.Action.SET)) exact
            else active.filter { Intent.closeName(Intent.nameKey(it.name), Intent.nameKey(command.name)) }
        if (matches.size == 1) {
            apply(matches.single(), action, command.seconds)
            return
        }
        if (matches.isEmpty() && (active.isEmpty() || action != Command.Action.CANCEL)) {
            dispatchOutcome = "Отклонено"
            report(if (action == Command.Action.CANCEL && active.isEmpty()) "Активных таймеров нет."
                else "Таймер «${command.name}» не найден.")
            return
        }
        val candidates = matches.ifEmpty { active }
        disambiguation = TimerQuestion(command, candidates.map(CookingTimer::id))
        dispatchOutcome = "Уточнение"
        val question = when {
            matches.isEmpty() -> "Таймер «${command.name}» не найден. Назови имя или номер"
            candidates.map { Intent.nameKey(it.name) }.distinct().size == 1 -> "Несколько таймеров с таким названием. Назови номер"
            else -> "Какой таймер? Назови имя или номер"
        }
        prompt("$question: " + candidates.mapIndexed { index, item ->
            "${index + 1}, ${item.name}, ${spokenTime(item.remaining(clock.elapsed()))}"
        }.joinToString(", ") + ".")
    }

    private data class TimerQuestion(val command: Command.Timer, val ids: List<Long>)
    private var disambiguation: TimerQuestion? = null

    private fun followup(trace: CommandTrace, context: IntentContext): Boolean {
        val pending = disambiguation ?: return clarifyNeural(trace, context)
        val phrase = Intent.clean(trace.normalized)
        if (Intent.hasIndirectSpeech(phrase)) return false
        val number = phrase.removePrefix("таймер ").removeSuffix(" таймер")
            .removePrefix("номер ").removePrefix("под номером ").let { value ->
            value.toIntOrNull() ?: pending.ids.indices.firstOrNull { russianNumber(it + 1L) == value }?.plus(1)
                ?: (listOf("первый", "второй", "третий").indexOf(value) + 1).takeIf { it > 0 }
        }
        val candidates = context.timers.filter { it.id in pending.ids }
        val selected = if (number != null) pending.ids.getOrNull(number - 1) else {
            val names = Intent.matchingTimers(phrase, candidates).ifEmpty {
                Intent.matchingTimers(Intent.timerReplyName(phrase), candidates)
            }
            if (names.size > 1) {
                feedback("У нескольких таймеров такое имя. Назови номер.")
                record(trace.copy(outcome = state.value.voiceFeedback, clarification = true))
                return true
            }
            names.singleOrNull()?.id
        } ?: return false

        tick()
        disambiguation = null
        closeCommandWindow()
        mutable.value = mutable.value.copy(phrase = trace.raw, voiceFeedback = "")
        val timer = timers.active().firstOrNull { it.id == selected }
        val outcome = if (timer == null) {
            val message = "Выбранный таймер уже завершён или отменён."
            report(message)
            "Отклонено · $message"
        } else {
            apply(timer, pending.command.action, pending.command.seconds)
            lastIntent = IntentKind.of(pending.command)
            val result = "Выполнено · $dispatchText"
            tick()
            result
        }
        record(trace.copy(outcome = outcome, clarification = true))
        return true
    }

    private fun apply(timer: CookingTimer, action: Command.Action, seconds: Long) {
        lastTimerId = timer.id
        val updated = timers.change(timer, action, seconds)
        val name = timer.name.capitalizeName()
        if (action == Command.Action.CANCEL) recipe.timerEnded(updated)
        report(when (action) {
            Command.Action.CANCEL -> styled("$name — таймер отменён.", "$name — отставить!", "$name — таймер снят с дежурства.")
            Command.Action.PAUSE -> "$name — пауза."
            Command.Action.RESUME -> if (updated.status == timer.status) "$name — таймер уже идёт." else "$name — таймер продолжен."
            Command.Action.RESET -> "$name — таймер перезапущен."
            else -> "$name — осталось ${spokenTime(updated.remaining(clock.elapsed()))}."
        })
    }

    fun tick() {
        timers.due().forEach { timer ->
            log("Таймер завершён · ${timer.name}")
            output.timerFinished(timer)
            val name = timer.name.capitalizeName()
            report(styled("$name — таймер завершён.", "Внимание! $name — таймер завершён!", "Время вышло! Проверь: $name."), true)
            recipe.timerEnded(timer)
        }
        recipe.tick()
        refresh()
    }

    fun updateClock() { mutable.value = mutable.value.copy(now = clock.elapsed()) }

    private fun refresh() {
        mutable.value = mutable.value.copy(now = clock.elapsed(), timers = timers.active(), recipe = recipe.progress())
        output.timerScheduleChanged(listOfNotNull(timers.nextDeadline(), recipe.nextDeadline()).minOrNull())
    }

    private fun report(text: String, urgent: Boolean = false) {
        lastReply = text
        dispatchText = text
        log(text)
        output.say(text, urgent)
    }

    private fun prompt(text: String) {
        val startedAt = clock.elapsed()
        openCommandWindow(startedAt)
        val revision = listeningRevision
        lastReply = text
        dispatchText = text
        log(text)
        output.say(text) {
            if (state.value.session && listeningRevision == revision) openCommandWindow(startedAt)
        }
    }

    private fun styled(classic: String, first: String, second: String): String =
        if (state.value.preferences.personality == Personality.CLASSIC) classic
        else if (styleIndex++ % 2 == 0) first else second

    private fun String.capitalizeName() = replaceFirstChar { it.uppercaseChar() }
}
