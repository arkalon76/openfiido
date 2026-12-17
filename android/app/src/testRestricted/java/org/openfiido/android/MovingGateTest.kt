package org.openfiido.android

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openfiido.android.restricted.MemoryModeStore
import org.openfiido.android.restricted.ModeResult
import org.openfiido.android.restricted.ModeSwitch

/** The restricted build's switch never writes while the bike moves. */
class MovingGateTest {
    @Test fun toggleIsRefusedWhileMoving() = runBlocking {
        val (c, bike) = fakeClient(FakeBike())
        val ms = ModeSwitch(c, MemoryModeStore(), stepDelayMs = 1, recheckDelayMs = 1, verifyDelayMs = 1, isStopped = { false })
        assertEquals(ModeResult.FAILED, ms.toggle())
        assertTrue(bike.writes.isEmpty())
        assertEquals(6, bike.regs[0x3C])
    }

    @Test fun resumeWaitsUntilTheBikeStops() = runBlocking {
        val (c, bike) = fakeClient(FakeBike(FakeBike.T2_DEFAULTS + (0x3C to 100)))
        var stopped = false
        val ms = ModeSwitch(c, MemoryModeStore(), stepDelayMs = 1, recheckDelayMs = 1, verifyDelayMs = 1, isStopped = { stopped })
        assertEquals(ModeSwitch.Resume.MOVING, ms.resumeIfNeeded())
        assertTrue(bike.writes.isEmpty())
        // The watch keeps waiting (not counted as failures) and finishes once stopped.
        val job = launch { ms.watch(retryMs = 5, maxAttempts = 2) }
        delay(50)
        assertTrue(bike.writes.isEmpty())
        stopped = true
        withTimeout(5000) { while (bike.regs[0x3C] == 100) delay(5) }
        job.cancel()
        assertTrue(bike.regs[0x3C] in setOf(6, 25))
    }
}
