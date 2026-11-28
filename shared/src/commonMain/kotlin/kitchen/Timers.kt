package kitchen

import kotlinx.serialization.Serializable

@Serializable
enum class TimerStatus { RUNNING, PAUSED, COMPLETED, CANCELLED }

@Serializable
data class CookingTimer(
    val id: Long,
    val name: String,
    val originalMs: Long,
    val createdAt: Long,
    val deadlineMs: Long,
    val wallDeadlineMs: Long,
    val boot: String,
    val durationMs: Long = originalMs,
    val heldMs: Long = 0,
    val status: TimerStatus = TimerStatus.RUNNING,
    val recipeId: String? = null,
) {
    fun remaining(now: Long): Long = when (status) {
        TimerStatus.RUNNING -> (deadlineMs - now).coerceAtLeast(0)
        TimerStatus.PAUSED -> heldMs
        else -> 0
    }
}

interface KitchenClock {
    fun elapsed(): Long
    fun wall(): Long
    val boot: String
}

interface TimerStore {
    fun load(): List<CookingTimer>
    fun save(timer: CookingTimer)
    fun delete(id: Long)
}

class TimerEngine(private val clock: KitchenClock, private val store: TimerStore) {
    private val timers = store.load().associateByTo(linkedMapOf(), CookingTimer::id)
    private var nextId = (timers.keys.maxOrNull() ?: 0) + 1

    init {
        timers.values.toList().filter { it.boot != clock.boot && it.status == TimerStatus.RUNNING }
            .forEach { timer ->
                val remaining = (timer.wallDeadlineMs - clock.wall()).coerceIn(0, timer.durationMs)
                put(timer.copy(boot = clock.boot, deadlineMs = clock.elapsed() + remaining))
            }
    }

    fun active() = timers.values.filter { it.status == TimerStatus.RUNNING || it.status == TimerStatus.PAUSED }
    fun due() = active().filter { it.status == TimerStatus.RUNNING && it.remaining(clock.elapsed()) == 0L }
        .map { remove(it, TimerStatus.COMPLETED) }
    fun nextDeadline() = active().filter { it.status == TimerStatus.RUNNING }.minOfOrNull { it.deadlineMs }

    fun start(name: String, seconds: Long, recipeId: String? = null): CookingTimer {
        require(seconds in 1..86400 && name.isNotBlank())
        val duration = seconds * 1000
        return put(CookingTimer(nextId++, name, duration, clock.wall(), clock.elapsed() + duration,
            clock.wall() + duration, clock.boot, recipeId = recipeId))
    }

    fun change(timer: CookingTimer, action: Command.Action, seconds: Long): CookingTimer {
        val remaining = timer.remaining(clock.elapsed())
        return when (action) {
            Command.Action.PAUSE -> if (timer.status == TimerStatus.RUNNING)
                put(timer.copy(status = TimerStatus.PAUSED, heldMs = remaining)) else timer
            Command.Action.RESUME -> if (timer.status == TimerStatus.PAUSED)
                schedule(timer, remaining, TimerStatus.RUNNING) else timer
            Command.Action.RESET -> schedule(timer.copy(durationMs = timer.originalMs), timer.originalMs, timer.status)
            Command.Action.SET -> {
                require(seconds in 1..86400)
                val duration = seconds * 1000
                schedule(timer.copy(durationMs = duration), duration, timer.status)
            }
            Command.Action.ADD, Command.Action.SUBTRACT -> {
                val delta = seconds * 1000 * if (action == Command.Action.ADD) 1 else -1
                schedule(timer.copy(durationMs = (timer.durationMs + delta).coerceIn(1, 86400000)),
                    (remaining + delta).coerceIn(0, 86400000), timer.status)
            }
            Command.Action.CANCEL -> remove(timer, TimerStatus.CANCELLED)
            Command.Action.STATUS -> timer
        }
    }

    private fun schedule(timer: CookingTimer, remaining: Long, status: TimerStatus) =
        put(timer.copy(deadlineMs = clock.elapsed() + remaining, wallDeadlineMs = clock.wall() + remaining,
            heldMs = remaining, status = status, boot = clock.boot))

    private fun put(timer: CookingTimer): CookingTimer {
        store.save(timer)
        timers[timer.id] = timer
        return timer
    }

    private fun remove(timer: CookingTimer, status: TimerStatus): CookingTimer {
        store.delete(timer.id)
        timers.remove(timer.id)
        return timer.copy(status = status)
    }
}

fun spokenTime(milliseconds: Long): String {
    val seconds = (milliseconds + 999) / 1000
    fun part(value: Long, one: String, few: String, many: String, female: Boolean = false): String {
        val singular = value % 10 == 1L && value % 100 != 11L
        val form = when {
            value % 100 in 11..14 -> many
            singular -> one
            value % 10 in 2..4 -> few
            else -> many
        }
        val count = russianNumber(value, female)
        return "$count $form"
    }
    return buildList {
        if (seconds >= 3600) add(part(seconds / 3600, "час", "часа", "часов"))
        if (seconds / 60 % 60 > 0) add(part(seconds / 60 % 60, "минута", "минуты", "минут", true))
        if (seconds % 60 > 0 || seconds == 0L) add(part(seconds % 60, "секунда", "секунды", "секунд", true))
    }.joinToString(" и ")
}
