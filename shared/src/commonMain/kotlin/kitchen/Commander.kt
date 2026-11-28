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

data class JournalEntry(val at: Long, val text: String)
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
    private var confirmUntil = 0L
    private var lastReply = ""
    private var styleIndex = 0

    fun preferences(value: Preferences) {
        val current = state.value
        val wakeChanged = value.wakePhrase != current.preferences.wakePhrase
        if (wakeChanged) resetConversation()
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
        listeningUntil = 0
        listeningSince = 0
        confirmUntil = 0
        disambiguation = null
    }

    fun session(active: Boolean) {
        resetConversation()
        mutable.value = mutable.value.copy(session = active, voice = if (active) VoiceState.INITIALIZING else VoiceState.OFFLINE, level = 0f, phrase = "", voiceFeedback = "")
    }

    fun voice(value: VoiceState, level: Float = 0f) {
        val display = if (value == VoiceState.IDLE && listeningUntil > clock.elapsed()) VoiceState.COMMAND_LISTENING else value
        mutable.value = mutable.value.copy(voice = display, level = level)
    }

    fun log(text: String) {
        mutable.value = mutable.value.copy(journal = (listOf(JournalEntry(clock.wall(), text)) + mutable.value.journal).take(100))
    }

    fun heard(text: String, speechStartedAt: Long = clock.elapsed()) {
        if (!state.value.session || state.value.wakeTest?.active == true) return
        val hasFollowup = listeningUntil > listeningSince && speechStartedAt in listeningSince until listeningUntil
        val preferences = state.value.preferences
        val normalized = Intent.normalize(text)
        if (normalized.isEmpty()) {
            log("Речь обнаружена, распознавание вернуло пустую фразу.")
            if (hasFollowup) prompt("Не удалось разобрать команду. Повтори, пожалуйста.")
            else feedback("Не разобрал речь. Повтори фразу со словом «${preferences.wakeLabel}».")
            return
        }

        val activation = Intent.activation(text, preferences.wakePhrase)
        val progress = recipe.progress()
        val command = Intent.parse(activation ?: normalized, recipe.expectedReplies(), progress?.waiting == true,
            activated = activation != null || hasFollowup, activeTimerNames = state.value.timers.map { it.name })
        val recipeCommand = when (command) {
            Command.Simple.NEXT -> progress?.waiting == true
            Command.Simple.REPEAT_STEP, Command.Simple.STOP_RECIPE -> progress != null
            else -> false
        }
        log("Фраза · $text")
        if (activation == null && !hasFollowup && !recipeCommand) {
            if (command != Command.Simple.UNKNOWN) {
                mutable.value = mutable.value.copy(phrase = text)
                feedback("Не услышал слово активации. Повтори со словом «${preferences.wakeLabel}».")
                log("Команда не принята · слово активации не распознано.")
            }
            return
        }

        mutable.value = mutable.value.copy(phrase = text, voiceFeedback = "")
        if (activation == "") {
            disambiguation = null
            openCommandWindow(speechStartedAt)
            output.acknowledgeWake()
            return
        }
        if (activation == null && hasFollowup && followup(text)) return
        disambiguation = null
        listeningUntil = 0
        dispatch(command)
    }

    fun playbackFailed(text: String) {
        log("Ответ без звука · $text")
        feedback("Ответ без звука · $text")
    }

    private fun feedback(text: String) {
        mutable.value = mutable.value.copy(voiceFeedback = text)
    }

    private fun openCommandWindow(startedAt: Long = clock.elapsed()) {
        listeningSince = startedAt
        listeningUntil = clock.elapsed() + 12000
    }

    fun startRecipe(value: Recipe) {
        if (recipe.progress() != null) {
            report("Сначала заверши активный рецепт.")
            return
        }
        log("Рецепт · ${value.name}")
        recipe.start(value)
        refresh()
    }

    fun dispatch(command: Command) {
        tick()
        if (command != Command.Simple.CONFIRM) confirmUntil = 0
        log("Команда · $command")
        when (command) {
            is Command.Start -> {
                val timer = timers.start(command.name, command.seconds)
                report(styled("${timer.name.capitalizeName()} — ${spokenTime(timer.originalMs)}.",
                    "Есть! ${timer.name.capitalizeName()} — ${spokenTime(timer.originalMs)}.",
                    "Принято! ${timer.name.capitalizeName()} — ${spokenTime(timer.originalMs)}."))
            }
            is Command.Timer -> control(command)
            is Command.Recipe -> {
                val key = Intent.nameKey(command.name)
                val selected = recipes.firstOrNull { Intent.nameKey(it.name) == key ||
                    (it.id == "eggs" && key == "яйц") }
                if (selected == null) report("Рецепт «${command.name}» не найден.") else startRecipe(selected)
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
                output.say("Кухонная сессия завершена.") { if (state.value.session) output.stopSession() }
            }
            Command.Simple.NEXT -> if (!recipe.confirm()) report("Сейчас рецепт не ожидает подтверждения.")
            Command.Simple.REPEAT_STEP -> if (!recipe.repeat()) report("Нет активной инструкции.")
            Command.Simple.STOP_RECIPE -> report(if (recipe.stop()) "Рецепт отменён." else "Активного рецепта нет.")
            Command.Simple.UNKNOWN -> prompt("Не удалось разобрать команду. Повтори, пожалуйста.")
        }
        tick()
    }

    fun changeTimer(timer: CookingTimer, action: Command.Action) {
        tick()
        val current = timers.active().firstOrNull { it.id == timer.id } ?: return
        apply(current, action, 0)
        tick()
    }

    private fun control(command: Command.Timer) {
        val active = timers.active()
        val target = Intent.nameKey(command.name)
        val exact = active.filter { Intent.nameKey(it.name) == target }
        val matches = if (exact.isNotEmpty() || command.action in setOf(Command.Action.CANCEL, Command.Action.SET)) exact
        else active.filter { Intent.closeName(Intent.nameKey(it.name), target) }
        val action = command.action
        val timer = when (matches.size) {
            0 -> { report("Таймер «${command.name}» не найден."); return }
            1 -> matches.single()
            else -> {
                prompt("Несколько таймеров с таким названием. Назови номер: " +
                    matches.mapIndexed { index, item -> "${index + 1}, ${item.name}, ${spokenTime(item.remaining(clock.elapsed()))}" }
                        .joinToString(", ") + ".")
                disambiguation = command to matches.map(CookingTimer::id)
                return
            }
        }
        apply(timer, action, command.seconds)
    }

    private var disambiguation: Pair<Command.Timer, List<Long>>? = null

    private fun followup(text: String): Boolean {
        val pending = disambiguation ?: return false
        val normalized = Intent.normalize(text).removePrefix("номер ")
        val number = normalized.toIntOrNull() ?: pending.second.indices
            .firstOrNull { russianNumber(it + 1L) == normalized }?.plus(1) ?: return false
        val selected = pending.second.getOrNull(number - 1) ?: return false
        val timer = timers.active().firstOrNull { it.id == selected } ?: return false
        mutable.value = mutable.value.copy(phrase = text)
        disambiguation = null
        log("Выбран таймер · ${timer.name}")
        listeningUntil = 0
        apply(timer, pending.first.action, pending.first.seconds)
        tick()
        return true
    }

    private fun apply(timer: CookingTimer, action: Command.Action, seconds: Long) {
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
        log(text)
        output.say(text, urgent)
    }

    private fun prompt(text: String) {
        openCommandWindow()
        lastReply = text
        log(text)
        output.say(text) { if (state.value.session) openCommandWindow() }
    }

    private fun styled(classic: String, first: String, second: String): String =
        if (state.value.preferences.personality == Personality.CLASSIC) classic
        else if (styleIndex++ % 2 == 0) first else second

    private fun String.capitalizeName() = replaceFirstChar { it.uppercaseChar() }
}
