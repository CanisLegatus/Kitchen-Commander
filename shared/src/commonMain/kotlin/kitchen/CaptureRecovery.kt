package kitchen

/** Pure transport policy. Silence is evidence of uncertainty, not proof of OS denial. */
class CaptureRecovery {
    var failures = 0
        private set
    fun failed(): Long {
        failures = (failures + 1).coerceAtMost(5)
        return if (failures >= 5) 60_000L else 400L * (1 shl (failures - 1))
    }
    fun healthy() { failures = 0 }
    val degraded get() = failures >= 5
}

class CaptureEvidence(private val startedAt: Long) {
    var lastReadAt = startedAt
        private set
    private var lastSignalAt = startedAt
    private var firstSignalAt: Long? = null
    private var screenOff = false
    private var signalSeen = false

    fun screenChanged(off: Boolean, now: Long) {
        if (screenOff == off) return
        screenOff = off
        discontinuity(now)
    }
    fun discontinuity(now: Long) {
        lastSignalAt = now
        signalSeen = false
        firstSignalAt = null
    }
    fun frameArrived(now: Long) { lastReadAt = now }
    fun signal(now: Long, nonzero: Boolean) {
        if (!nonzero) return
        lastSignalAt = now
        signalSeen = true
        if (firstSignalAt == null) firstSignalAt = now
    }
    val hasSignal get() = signalSeen
    fun stalled(now: Long) = now - lastReadAt >= 2_500
    fun uncertain(now: Long) = screenOff && now - lastSignalAt >= if (signalSeen) 12_000 else 30_000
    fun healthy(now: Long) = firstSignalAt?.let { now - it >= 24_000 && now - lastSignalAt < 12_000 } == true
}

/** One producer while inference runs, then one consumer after producer has joined.
 * If capacity is exceeded, discard the epoch rather than splice disjoint speech. */
class CaptureSpill(private val maxSamples: Int) {
    private data class Chunk(val data: ShortArray, val time: Long, var offset: Int = 0)
    data class Read(val count: Int, val capturedAt: Long)
    private val chunks = ArrayDeque<Chunk>()
    private var samples = 0
    val hasPending get() = samples > 0
    var lastCapturedAt: Long? = null
        private set
    var overflowed = false
        private set
    fun append(input: ShortArray, count: Int, time: Long) {
        lastCapturedAt = time
        if (overflowed) return
        if (count > maxSamples - samples) {
            chunks.clear()
            samples = 0
            overflowed = true
            return
        }
        chunks.addLast(Chunk(input.copyOf(count), time))
        samples += count
    }
    fun read(out: ShortArray, offset: Int, count: Int): Read? {
        val chunk = chunks.firstOrNull() ?: return null
        val n = minOf(count, chunk.data.size - chunk.offset)
        chunk.data.copyInto(out, offset, chunk.offset, chunk.offset+n)
        chunk.offset += n
        samples -= n
        if (chunk.offset == chunk.data.size) chunks.removeFirst()
        return Read(n, chunk.time)
    }
    fun clear() { chunks.clear(); samples = 0; overflowed = false; lastCapturedAt = null }
}
