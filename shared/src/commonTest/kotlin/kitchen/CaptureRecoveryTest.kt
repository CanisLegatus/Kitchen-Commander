package kitchen

import kotlin.test.*

class CaptureRecoveryTest {
    @Test fun consecutiveZeroOnlySourcesNeverBecomeHealthy() {
        val retry = CaptureRecovery()
        for (start in listOf(0L, 30_400L)) {
            val e = CaptureEvidence(start)
            e.screenChanged(true, start)
            for (now in start..start+30_000 step 32) {
                e.frameArrived(now)
                e.signal(now, false)
                assertFalse(e.healthy(now))
            }
            assertTrue(e.uncertain(start + 30_000))
            retry.failed()
        }
        assertEquals(2, retry.failures)
    }
    @Test fun boundedBackoffAndRecoveryOnlyOnEvidence() {
        val retry = CaptureRecovery()
        assertEquals(listOf(400L, 800L, 1600L, 3200L, 60000L, 60000L), List(6) { retry.failed() })
        assertTrue(retry.degraded)
        val e = CaptureEvidence(0)
        e.screenChanged(true, 0)
        e.signal(1, true)
        assertFalse(e.healthy(24_001))
        e.signal(24_001, true)
        assertTrue(e.healthy(24_001))
        retry.healthy()
        assertEquals(400L, retry.failed())
    }
    @Test fun callbackAndScreenChangeDoNotResetReadStall() {
        val e = CaptureEvidence(0)
        e.frameArrived(24)
        e.screenChanged(true, 2499)
        assertTrue(e.stalled(2524))
        assertFalse(e.uncertain(2524))
    }
    @Test fun ordinarySilenceOnScreenIsNotAnError() {
        val e = CaptureEvidence(0)
        e.frameArrived(999_999)
        assertFalse(e.stalled(999_999))
        assertFalse(e.uncertain(999_999))
    }
    @Test fun queuedReadRetainsOrderAndTimestampAndBounds() {
        val q = CaptureSpill(4)
        val out = ShortArray(4)
        q.append(shortArrayOf(1,2,3), 3, 10)
        assertEquals(CaptureSpill.Read(2, 10), q.read(out, 0, 2))
        q.append(shortArrayOf(4,5,6), 3, 20)
        assertEquals(CaptureSpill.Read(1, 10), q.read(out, 2, 2))
        assertEquals(CaptureSpill.Read(1, 20), q.read(out, 3, 1))
        assertContentEquals(shortArrayOf(1,2,3,4), out)
        q.append(shortArrayOf(7,8,9), 3, 30)
        assertTrue(q.overflowed)
        assertNull(q.read(out,0,4))
        q.clear()
        q.append(shortArrayOf(8), 1, 40)
        assertEquals(CaptureSpill.Read(1,40), q.read(out,0,4))
    }
}
