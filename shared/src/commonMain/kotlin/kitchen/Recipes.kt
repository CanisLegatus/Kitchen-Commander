package kitchen

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Recipe(val id: String, val name: String, val description: String, val steps: List<RecipeStep>)

@Serializable
data class RecipeStep(
    val type: String,
    val text: String = "",
    val id: String = "",
    val name: String = "",
    @SerialName("timer_id") val timerId: String = "",
    @SerialName("duration_seconds") val seconds: Long = 0,
    @SerialName("after_seconds") val after: Long = 0,
    val events: List<RecipeMessage> = emptyList(),
    val replies: List<String> = emptyList(),
)

@Serializable
data class RecipeMessage(@SerialName("after_seconds") val after: Long, val message: String)

data class RecipeProgress(val recipe: Recipe, val step: Int, val instruction: String, val waiting: Boolean, val nextMessage: String?)

class RecipeEngine(
    private val clock: KitchenClock,
    private val startTimer: (String, Long, String) -> CookingTimer,
    private val speak: (String) -> Unit,
) {
    private data class Message(val at: Long, val text: String, val timerId: Long?)
    private var recipe: Recipe? = null
    private var index = 0
    private var instruction = ""
    private var waiting = false
    private var waitingTimer: Long? = null
    private val timerIds = mutableMapOf<String, Long>()
    private val messages = mutableListOf<Message>()

    fun progress(): RecipeProgress? = recipe?.let {
        RecipeProgress(it, (index + 1).coerceAtMost(it.steps.size), instruction, waiting, messages.minByOrNull(Message::at)?.text)
    }

    fun expectedReplies() = if (waiting) recipe?.steps?.getOrNull(index)?.replies.orEmpty() else emptyList()

    fun start(value: Recipe) {
        stop()
        recipe = value
        advance()
    }

    fun confirm(): Boolean {
        if (!waiting) return false
        waiting = false
        index++
        advance()
        return true
    }

    fun repeat(): Boolean {
        if (recipe == null || instruction.isBlank()) return false
        speak(instruction)
        return true
    }

    fun stop(): Boolean {
        val hadRecipe = recipe != null
        recipe = null
        index = 0
        instruction = ""
        waiting = false
        waitingTimer = null
        timerIds.clear()
        messages.clear()
        return hadRecipe
    }

    fun timerEnded(timer: CookingTimer) {
        messages.removeAll { it.timerId == timer.id }
        if (timer.id != waitingTimer) return
        if (timer.status == TimerStatus.CANCELLED) {
            stop()
            speak("Рецепт остановлен. Связанный таймер отменён.")
            return
        }
        waitingTimer = null
        index++
        advance()
    }

    fun nextDeadline() = messages.minOfOrNull(Message::at)
    fun tick() {
        val due = messages.filter { it.at <= clock.elapsed() }.sortedBy(Message::at)
        messages.removeAll(due.toSet())
        due.forEach { speak(it.text) }
    }

    private fun advance() {
        val current = recipe ?: return
        while (index in current.steps.indices) {
            val step = current.steps[index]
            when (step.type) {
                "instruction" -> announce(step.text)
                "wait_confirmation" -> {
                    waiting = true
                    val preceding = instruction.takeIf { current.steps.getOrNull(index - 1)?.type == "instruction" }
                    announce(step.text)
                    instruction = listOfNotNull(preceding, instruction).joinToString(" ")
                    return
                }
                "start_timer" -> {
                    val timer = startTimer(step.name, step.seconds, current.id)
                    timerIds[step.id] = timer.id
                    step.events.forEach { messages.add(Message(clock.elapsed() + it.after * 1000, it.message, timer.id)) }
                    announce("Таймер ${timer.name} запущен на ${spokenTime(timer.originalMs)}.")
                }
                "wait_timer" -> {
                    waitingTimer = timerIds.getValue(step.timerId)
                    return
                }
                "schedule_message" -> messages.add(Message(clock.elapsed() + step.after * 1000, step.text, null))
                "complete" -> {
                    announce(step.text.ifBlank { "Рецепт завершён. Приятного аппетита!" })
                    stop()
                    return
                }
                else -> error("Неизвестный этап: ${step.type}")
            }
            index++
        }
        stop()
    }

    private fun announce(text: String) {
        if (text.isBlank()) return
        instruction = text
        speak(text)
    }
}
