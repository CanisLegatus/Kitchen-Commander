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

data class PendingChoice(val id: Long, val label: String)
data class PendingQuestion(val text: String, val choices: List<PendingChoice> = emptyList(), val confirmsCancellation: Boolean = false)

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
    val pendingQuestion: PendingQuestion? = null,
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
    fun recipeReminder(text: String) {}
    fun timerScheduleChanged(next: Long?)
    fun stopSession()
}

class Commander(
    private val clock: KitchenClock,
    private val timers: TimerEngine,
    val recipes: List<Recipe>,
    private val output: KitchenOutput,
    preferences: Preferences,
    recipeStore: RecipeStore? = null,
) {
    private val mutable = MutableStateFlow(KitchenState(now = clock.elapsed(), preferences = preferences))
    val state = mutable.asStateFlow()
    private val recipe = RecipeEngine(clock, { name, seconds, id -> timers.start(name, seconds, id) },
        { report(it) }, store = recipeStore, lookup = timers::get,
        startRunTimer = { name, seconds, id, run, step -> timers.start(name, seconds, id, run, step) },
        findRunTimer = timers::forRecipeStep,
        reminder = { text ->
            if (!state.value.session || state.value.wakeTest?.active == true) output.recipeReminder(text)
            report(text)
        })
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
    private var unknownRetries = 0
    private var capturePausedAt: Long? = null
    private var capturePausedRevision: Int? = null
    private var confirmIds = emptySet<Long>()
    private var conversationDeadline = 0L
    private var dispatchOutcome = ""
    private var dispatchText = ""

    fun preferences(value: Preferences) {
        val current = state.value
        val wakeChanged = value.wakePhrase != current.preferences.wakePhrase
        if (wakeChanged || value.intentMode != current.preferences.intentMode) {
            resetConversation()
            sessionVersion++
        }
        mutable.value = mutable.value.copy(preferences = value, voiceFeedback = if (wakeChanged) "" else current.voiceFeedback)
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
        clearConfirmation()
        disambiguation = null
        neuralQuestion = null
    }

    fun session(active: Boolean) {
        resetConversation()
        sessionVersion++
        lastTimerId = null
        lastIntent = null
        unknownRetries = 0
        capturePausedAt = null
        capturePausedRevision = null
        conversationDeadline = 0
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
        if (!hasFollowup && listeningUntil != 0L) resetConversation()
        if (activation != null) {
            unknownRetries = 0
            conversationDeadline = clock.elapsed() + 60_000
        }
        if (hasFollowup && confirmIds.isNotEmpty() && speechStartedAt < confirmUntil &&
            clock.elapsed() < conversationDeadline) {
            // Recognizer returns the segment after trailing silence. Confirm
            // against its original capture onset, never extend for arbitrary speech.
            val parsedConfirmation = IntentRouter.classic(phrase, context(addressed))
            if (parsedConfirmation == Command.Simple.CONFIRM) confirmUntil = minOf(clock.elapsed() + 12_000, conversationDeadline)
        }
        val context = context(addressed)
        val trace = CommandTrace(text, phrase, mode)
        if (addressed && Intent.clean(phrase) in setOf("нет", "не надо", "не нужно", "отмена", "не подтверждаю") &&
            (confirmUntil > 0 || disambiguation != null || neuralQuestion != null || hasFollowup)) {
            resetConversation()
            mutable.value = mutable.value.copy(phrase = text, voiceFeedback = "")
            report("Отменено.")
            record(trace.copy(outcome = "Уточнение отменено", clarification = true))
            return null
        }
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
        val parsed = IntentRouter.classic(phrase, context)
        val classic = if (mode == IntentMode.BERT_ONLY) null else parsed
        val recipeCommand = when (parsed) {
            Command.Simple.NEXT -> context.recipeWaiting
            Command.Simple.REPEAT_STEP, Command.Simple.STOP_RECIPE -> context.activeRecipe
            Command.Simple.WAIT -> context.recipeWaiting
            else -> false
        }
        if (!addressed && !recipeCommand) {
            if (parsed != Command.Simple.UNKNOWN) {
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
        val allowed = speech.context.addressed || (IntentRouter.classic(trace.normalized, speech.context) == command && when (command) {
            Command.Simple.NEXT, Command.Simple.WAIT -> speech.context.recipeWaiting
            Command.Simple.REPEAT_STEP, Command.Simple.STOP_RECIPE -> speech.context.activeRecipe
            else -> false
        })
        val outcome = when {
            command == Command.Simple.CONFIRM && IntentRouter.classic(trace.normalized, speech.context) != Command.Simple.CONFIRM -> "Отклонено · требуется явное подтверждение"
            command != null && !allowed -> "Отклонено · требуется слово активации"
            command != null -> {
                unknownRetries = 0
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
        if (unknownRetries++ > 0) {
            resetConversation()
            feedback("Команда не распознана. Скажи слово активации.")
            return
        }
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
        if (conversationDeadline <= clock.elapsed()) conversationDeadline = clock.elapsed() + 60_000
        listeningUntil = minOf(clock.elapsed() + 12_000, conversationDeadline)
        if (capturePausedAt != null) capturePausedRevision = listeningRevision
    }

    // These are capture-epoch transitions, not per-frame notifications.
    fun captureSuspended() {
        if (capturePausedAt != null) return
        capturePausedAt = clock.elapsed()
        capturePausedRevision = listeningRevision.takeIf { listeningUntil > clock.elapsed() }
    }

    fun captureReady() {
        val pausedAt = capturePausedAt ?: return
        val revision = capturePausedRevision
        capturePausedAt = null
        capturePausedRevision = null
        if (!state.value.session || revision != listeningRevision || listeningUntil == 0L) return
        if (clock.elapsed() - pausedAt > 60_000 || clock.elapsed() >= conversationDeadline) {
            resetConversation()
            return
        }
        listeningUntil = minOf(clock.elapsed() + 12_000, conversationDeadline)
        if (confirmIds.isNotEmpty()) confirmUntil = listeningUntil
    }

    private fun clearConfirmation() {
        confirmUntil = 0L
        confirmIds = emptySet()
    }

    private fun closeCommandWindow() {
        listeningRevision++
        listeningUntil = 0
        mutable.value = mutable.value.copy(pendingQuestion = null)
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
        sessionVersion++
        if (command != Command.Simple.CONFIRM) resetConversation()
        execute(command)
    }

    private fun execute(command: Command): String {
        tick()
        dispatchOutcome = "Выполнено"
        dispatchText = ""
        if (command != Command.Simple.CONFIRM) clearConfirmation()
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
                    confirmIds = timers.active().map(CookingTimer::id).toSet()
                    confirmUntil = clock.elapsed() + 20_000
                    prompt("Отменить все таймеры? Скажи «Подтверждаю».")
                }
            }
            Command.Simple.CONFIRM -> {
                if (clock.elapsed() < confirmUntil) {
                    val targets = timers.active().filter { it.id in confirmIds }
                    clearConfirmation()
                    targets.forEach { timer -> recipe.timerChanged(timer, timers.change(timer, Command.Action.CANCEL, 0), Command.Action.CANCEL) }
                    if (targets.isEmpty()) {
                        dispatchOutcome = "Отклонено"
                        report("Выбранные таймеры уже завершены.")
                    } else report(if (timers.active().isEmpty()) "Все таймеры отменены." else "Выбранные таймеры отменены.")
                } else {
                    clearConfirmation()
                    dispatchOutcome = "Отклонено"
                    report("Нет команды, которую нужно подтвердить.")
                }
            }
            Command.Simple.HELP -> report("Скажи «${state.value.preferences.wakeLabel}, макароны на две минуты». Все примеры есть в разделе «Голосовые команды» в настройках.")
            Command.Simple.REPEAT -> report(lastReply.ifBlank { "Пока нечего повторять." })
            Command.Simple.STOP -> {
                dispatchText = "Кухонная сессия завершена."
                output.say("Кухонная сессия завершена.") { if (state.value.session) output.stopSession() }
            }
            Command.Simple.NEXT -> if (!recipe.confirm()) reject("Сейчас рецепт не ожидает подтверждения.")
            Command.Simple.REPEAT_STEP -> if (!recipe.repeat()) reject("Нет активной инструкции.")
            Command.Simple.STOP_RECIPE -> if (recipe.stop()) report("Рецепт отменён.") else reject("Активного рецепта нет.")
            Command.Simple.WAIT -> dispatchText = "Продолжение отложено."
            Command.Simple.UNKNOWN -> prompt("Не удалось разобрать команду. Повтори, пожалуйста.")
        }
        if (dispatchOutcome == "Выполнено") lastIntent = IntentKind.of(command)
        val outcome = listOf(dispatchOutcome, dispatchText).filter(String::isNotBlank).joinToString(" · ")
        tick()
        return outcome
    }

    fun changeTimer(timer: CookingTimer, action: Command.Action, seconds: Long = 0) {
        tick()
        val current = timers.active().firstOrNull { it.id == timer.id } ?: return
        apply(current, action, seconds)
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
        recipe.timerChanged(timer, updated, action)
        report(when (action) {
            Command.Action.CANCEL -> styled("$name — таймер отменён.", "$name — отставить!", "$name — таймер снят с дежурства.")
            Command.Action.PAUSE -> "$name — пауза."
            Command.Action.RESUME -> if (updated.status == timer.status) "$name — таймер уже идёт." else "$name — таймер продолжен."
            Command.Action.RESET -> if (updated.status == TimerStatus.PAUSED) "$name — время сброшено, таймер на паузе." else "$name — таймер перезапущен."
            else -> "$name — осталось ${spokenTime(updated.remaining(clock.elapsed()))}."
        })
    }

    fun tick() {
        recipe.restore()
        timers.due().forEach { timer ->
            try {
                output.timerFinished(timer)
                recipe.timerEnded(timer)
                timers.acknowledgeDelivery(timer.id)
                log("Таймер завершён · ${timer.name}")
                val name = timer.name.capitalizeName()
                report(styled("$name — таймер завершён.", "Внимание! $name — таймер завершён!", "Время вышло! Проверь: $name."), true)
            } catch (failure: Exception) {
                log("Доставка таймера ${timer.name} отложена: ${failure.message.orEmpty()}")
            }
        }
        try {
            recipe.tick()
        } catch (failure: Exception) {
            log("Доставка напоминания отложена: ${failure.message.orEmpty()}")
        }
        refresh()
    }

    fun updateClock() {
        val current = mutable.value
        mutable.value = current.copy(now = clock.elapsed(), pendingQuestion = current.pendingQuestion.takeIf {
            clock.elapsed() < conversationDeadline &&
                (capturePausedAt != null || listeningUntil > clock.elapsed())
        })
    }

    fun replyToQuestion(text: String) {
        val pending = state.value.pendingQuestion ?: return
        val now = clock.elapsed()
        if (now >= conversationDeadline || (now >= listeningUntil && capturePausedAt == null)) {
            resetConversation()
            return
        }
        sessionVersion++ // UI won the race; discard an in-flight voice decision.
        val normalized = Intent.normalize(text)
        if (Intent.clean(normalized) in setOf("нет", "не надо", "не нужно", "отмена", "не подтверждаю")) {
            cancelQuestion()
            return
        }
        val trace = CommandTrace(text, normalized, IntentMode.CLASSIC)
        val current = context()
        if (pending.confirmsCancellation) {
            if (IntentRouter.classic(normalized, current) != Command.Simple.CONFIRM) {
                feedback("Подтверди или отмени действие.")
                return
            }
            if (capturePausedAt != null && confirmUntil <= now) confirmUntil = minOf(now + 12_000, conversationDeadline)
            closeCommandWindow()
            record(trace.copy(outcome = execute(Command.Simple.CONFIRM), clarification = true))
        } else if (!followup(trace, current)) {
            feedback("Ответ не подходит к текущему уточнению.")
        }
    }

    fun cancelQuestion() {
        if (state.value.pendingQuestion == null) return
        sessionVersion++
        resetConversation()
        feedback("Уточнение отменено")
    }

    fun chooseQuestion(id: Long) {
        if (state.value.pendingQuestion?.choices?.none { it.id == id } != false) return
        val index = disambiguation?.ids?.indexOf(id)?.takeIf { it >= 0 } ?: return
        replyToQuestion("номер ${index + 1}")
    }

    private fun refresh() {
        mutable.value = mutable.value.copy(now = clock.elapsed(), timers = timers.active(), recipe = recipe.progress())
        output.timerScheduleChanged(listOfNotNull(timers.nextDeadline(), recipe.nextDeadline()).minOrNull())
    }

    private fun reject(text: String) {
        dispatchOutcome = "Отклонено"
        report(text)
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
        val choices = disambiguation?.ids.orEmpty().mapNotNull { id ->
            timers.active().firstOrNull { it.id == id }?.let {
                PendingChoice(id, "${it.name} — ${spokenTime(it.remaining(clock.elapsed()))}")
            }
        }
        mutable.value = mutable.value.copy(pendingQuestion = PendingQuestion(text, choices, confirmIds.isNotEmpty()))
        lastReply = text
        dispatchText = text
        log(text)
        output.say(text) {
            if (state.value.session && listeningRevision == revision && clock.elapsed() < conversationDeadline) {
                listeningUntil = minOf(clock.elapsed() + 12_000, conversationDeadline)
                if (confirmIds.isNotEmpty()) confirmUntil = listeningUntil
            }
        }
    }

    private fun styled(classic: String, first: String, second: String): String =
        if (state.value.preferences.personality == Personality.CLASSIC) classic
        else if (styleIndex++ % 2 == 0) first else second

    private fun String.capitalizeName() = replaceFirstChar { it.uppercaseChar() }
}
