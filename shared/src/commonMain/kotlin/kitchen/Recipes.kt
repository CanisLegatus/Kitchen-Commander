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

data class RecipeProgress(val recipe: Recipe, val step: Int, val instruction: String, val waiting: Boolean, val nextMessage: String?, val runId: String = "")

@Serializable
data class RecipeScheduledMessage(
    val at: Long, val wallAt: Long, val boot: String, val text: String, val timerId: Long?,
    val offsetMs: Long = 0, val delivered: Boolean = false,
)

@Serializable
data class RecipeSnapshot(
    val recipe: Recipe, val runId: String, val index: Int, val instruction: String,
    val waiting: Boolean, val waitingTimer: Long?, val timerIds: Map<String, Long>,
    val messages: List<RecipeScheduledMessage>,
)

interface RecipeStore {
    fun load(): RecipeSnapshot?
    fun save(snapshot: RecipeSnapshot?)
}

class RecipeEngine(
    private val clock: KitchenClock,
    private val startTimer: (String, Long, String) -> CookingTimer,
    private val speak: (String) -> Unit,
    private val store: RecipeStore? = null,
    private val lookup: ((Long) -> CookingTimer?)? = null,
    private val startRunTimer: ((String, Long, String, String, String) -> CookingTimer)? = null,
    private val findRunTimer: ((String, String) -> CookingTimer?)? = null,
    private val reminder: (String) -> Unit = speak,
) {
    private var recipe: Recipe? = null
    private var runId = ""
    private var needsRestore = false
    private var retryAt: Long? = null
    private var index = 0
    private var instruction = ""
    private var waiting = false
    private var waitingTimer: Long? = null
    private val timerIds = mutableMapOf<String, Long>()
    private val messages = mutableListOf<RecipeScheduledMessage>()

    init {
        store?.load()?.let { saved ->
            recipe = saved.recipe
            runId = saved.runId
            index = saved.index
            instruction = saved.instruction
            waiting = saved.waiting
            waitingTimer = saved.waitingTimer
            timerIds.putAll(saved.timerIds)
            messages.addAll(saved.messages.map {
                if (it.boot == clock.boot) it else it.copy(
                    at = clock.elapsed() + (it.wallAt - clock.wall()).coerceAtLeast(0), boot = clock.boot)
            })
            needsRestore = true
        }
    }

    private fun persist() {
        store?.save(recipe?.let { RecipeSnapshot(it, runId, index, instruction, waiting,
            waitingTimer, timerIds.toMap(), messages.toList()) })
    }

    /** Reconcile an interrupted recipe/timer write; never silently recreate a cancelled timer. */
    fun restore() {
        if (!needsRestore) return
        needsRestore = false
        if (waitingTimer != null) {
            if (lookup != null && lookup.invoke(waitingTimer!!)?.recipeRunId != runId) {
                stop()
                speak("Рецепт остановлен: связанный таймер больше недоступен.")
            }
        } else if (!waiting) advance()
        persist()
    }

    private fun deadline(message: RecipeScheduledMessage): Long? {
        if (message.delivered) return null
        if (message.timerId == null || lookup == null) return message.at
        val timer = lookup.invoke(message.timerId)?.takeIf { it.recipeRunId == runId } ?: return null
        if (timer.status != TimerStatus.RUNNING) return null
        return clock.elapsed() + (message.offsetMs - timer.cookingElapsed(clock.elapsed())).coerceAtLeast(0)
    }

    private fun message(text: String, seconds: Long, timerId: Long? = null) =
        RecipeScheduledMessage(clock.elapsed() + seconds * 1000, clock.wall() + seconds * 1000,
            clock.boot, text, timerId, seconds * 1000)

    fun timerChanged(old: CookingTimer, updated: CookingTimer, action: Command.Action) {
        if (action == Command.Action.CANCEL) {
            timerEnded(updated)
        } else if (action == Command.Action.RESET) {
            messages.indices.filter { messages[it].timerId == old.id }.forEach { i ->
                val m = messages[i]
                messages[i] = message(m.text, m.offsetMs / 1000, old.id)
            }
            persist()
        }
    }

    fun progress(): RecipeProgress? = recipe?.let {
        RecipeProgress(it, (index + 1).coerceAtMost(it.steps.size), instruction, waiting, messages.mapNotNull { m -> deadline(m)?.let { it to m.text } }.minByOrNull { it.first }?.second, runId)
    }

    fun expectedReplies() = if (waiting) recipe?.steps?.getOrNull(index)?.replies.orEmpty() else emptyList()

    fun start(value: Recipe) {
        stop()
        recipe = value
        runId = "${clock.wall()}-${kotlin.random.Random.nextLong()}-${kotlin.random.Random.nextLong()}"
        persist()
        advance()
    }

    fun confirm(): Boolean {
        if (!waiting) return false
        waiting = false
        index++
        persist()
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
        runId = ""
        needsRestore = false
        retryAt = null
        persist()
        return hadRecipe
    }

    fun timerEnded(timer: CookingTimer) {
        if (lookup != null && timer.recipeRunId != runId) return
        messages.removeAll { it.timerId == timer.id }
        if (timer.id != waitingTimer) {
            persist()
            return
        }
        if (timer.status == TimerStatus.CANCELLED) {
            stop()
            speak("Рецепт остановлен. Связанный таймер отменён.")
            return
        }
        waitingTimer = null
        index++
        persist()
        advance()
    }

    fun nextDeadline() = messages.mapNotNull(::deadline).minOrNull()?.let { maxOf(it, retryAt ?: it) }
    fun tick() {
        if (retryAt?.let { it > clock.elapsed() } == true) return
        retryAt = null
        val due = messages.mapIndexedNotNull { i, m ->
            deadline(m)?.takeIf { it <= clock.elapsed() }?.let { i to it }
        }.sortedBy { it.second }
        due.forEach { (i, _) ->
            try {
                reminder(messages[i].text)
                messages[i] = messages[i].copy(delivered = true)
                persist()
            } catch (failure: Exception) {
                retryAt = clock.elapsed() + 5000
                throw failure
            }
        }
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
                    persist()
                    return
                }
                "start_timer" -> {
                    val timer = findRunTimer?.invoke(runId, step.id)
                        ?: startRunTimer?.invoke(step.name, step.seconds, current.id, runId, step.id)
                        ?: startTimer(step.name, step.seconds, current.id)
                    timerIds[step.id] = timer.id
                    step.events.forEach { messages.add(message(it.message, it.after, timer.id)) }
                    announce("Таймер ${timer.name} запущен на ${spokenTime(timer.originalMs)}.")
                }
                "wait_timer" -> {
                    waitingTimer = timerIds.getValue(step.timerId)
                    persist()
                    return
                }
                "schedule_message" -> messages.add(message(step.text, step.after))
                "complete" -> {
                    announce(step.text.ifBlank { "Рецепт завершён. Приятного аппетита!" })
                    stop()
                    return
                }
                else -> error("Неизвестный этап: ${step.type}")
            }
            index++
            persist()
        }
        stop()
    }

    private fun announce(text: String) {
        if (text.isBlank()) return
        instruction = text
        speak(text)
    }
}
