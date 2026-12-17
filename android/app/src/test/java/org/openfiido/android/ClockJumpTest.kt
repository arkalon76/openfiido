package org.openfiido.android

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.openfiido.android.engine.BikeClient
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.Blocks

/** A phone clock change must never stall the wire: protocol timing uses a monotonic clock. */
class ClockJumpTest {
    @Test fun wallClockGoingBackAnHourDoesNotStallReads() = runBlocking {
        var wall = 1_800_000_000_000L
        val bike = AsyncFakeBike(this)
        val c = BikeClient(bike, FrameLog(), clock = { wall })
        c.settleMs = 0; c.readTimeoutMs = 200; c.dupWindowMs = 30
        bike.client = c
        c.read(Blocks.STATUS)
        wall -= 3_600_000 // the phone's clock is set back an hour
        withTimeout(2_000) {
            c.read(Blocks.STATUS)
            c.read(Blocks.STATUS)
        }
        // The snapshot keeps using the wall clock, so the UI's ages still match.
        assertEquals(wall, c.lastRxMs.value)
    }
}
