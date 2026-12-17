package org.openfiido.android

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openfiido.android.engine.ReadTimeoutException
import org.openfiido.android.protocol.Commands
import org.openfiido.android.restricted.MemoryModeStore
import org.openfiido.android.restricted.ModeResult
import org.openfiido.android.restricted.SavedLegal
import org.openfiido.android.safety.SafetyException

/** Timing tests: replies arrive on another coroutine, late, lost or out of order. */
class TimingTest {
    private fun legal(bike: AsyncFakeBike) {
        assertEquals(0xC0, bike.regs[0x2C])
        assertEquals(6, bike.regs[0x3C])
        assertEquals(0xA0, bike.regs[0x27])
    }

    private suspend fun untilTrue(cond: () -> Boolean) = withTimeout(5000) { while (!cond()) delay(1) }

    // ---- review round 2, item 2: a late reply standing in for the fresh read ----

    @Test fun lateReplyDuringQuietPeriodIsDropped() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike)
        bike.plan = { _, _, n -> if (n == 0) 300L else 5L } // first reply late (timeout 200)
        bike.regs[0x26] = 1
        try { c.read(0x26, 1); fail() } catch (_: ReadTimeoutException) {}
        bike.regs[0x26] = 3
        val t0 = System.currentTimeMillis()
        assertArrayEquals(intArrayOf(3), c.read(0x26, 1)) // not the late 1
        assertTrue(System.currentTimeMillis() - t0 >= 300) // waited out the quiet period
        assertTrue(c.log.export(includeSteps = true).contains("late reply"))
    }

    @Test fun staleReplyCannotClearTheLimitFlag() = runBlocking {
        // 0x27 reads 0x80 (bit 5 clear) and that reply is late. Then the bike is made legal
        // (0xA0). A light-on right after must use the fresh 0xA0, not the stale 0x80.
        val bike = AsyncFakeBike(this, FakeBike.T2_DEFAULTS + (0x27 to 0x80))
        val c = asyncClient(bike)
        bike.plan = { _, _, n -> if (n == 0) 250L else 5L }
        try { c.read(0x27, 1); fail() } catch (_: ReadTimeoutException) {}
        bike.regs[0x27] = 0xA0
        c.run(Commands.LIGHT_ON)
        assertEquals(0xA8, bike.regs[0x27])
        assertTrue(bike.writes.all { (a, v) -> a != 0x27 || v and 0x20 != 0 })
    }

    @Test fun outOfOrderRepliesAnswerOnlyTheirOwnRequest() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike)
        // Read 0x24 is lost; its reply comes after the reply to the next read of 0x26.
        bike.plan = { a, _, n -> if (n == 0 && a == 0x24) 260L else 5L }
        try { c.read(0x24, 1); fail() } catch (_: ReadTimeoutException) {}
        assertArrayEquals(intArrayOf(2), c.read(0x26, 1))
        delay(100)
        bike.regs[0x24] = 50
        assertArrayEquals(intArrayOf(50), c.read(0x24, 1))
    }

    @Test fun guardedWriteNeedsTwoAgreeingReads() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike)
        // 0x27 flips on every (status-block) read: the reads never agree, so nothing is written.
        bike.onRead = { a -> if (a == 0x1C) bike.regs[0x27] = bike.regs[0x27] xor 0x08 }
        try { c.run(Commands.LIGHT_ON); fail() } catch (_: SafetyException) {}
        assertTrue(bike.writes.isEmpty())
        assertEquals(6, bike.sent.count { it[2] == 0x55 && it[4] == 0x1C && it[3] == 0x26 }) // 3 tries of 2 reads
        assertTrue(bike.sent.none { it[2] == 0x55 && it[4] == 0x27 }) // never read as (0x27, 1)
    }

    @Test fun guardedWriteGoesAheadOnceReadsAgree() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike)
        // Reads A0 then A8 (disagree), then A8, A8 (agree): the write uses A8.
        var n = 0
        bike.onRead = { a -> if (a == 0x1C && ++n == 2) bike.regs[0x27] = 0xA8 }
        c.run(Commands.LIGHT_OFF)
        assertEquals(0xA0, bike.regs[0x27])
        assertEquals(listOf(0x27 to 0xA0), bike.writes)
        val reads27 = bike.sent.takeWhile { it[2] == 0x55 }.count { it[4] == 0x1C }
        assertEquals(4, reads27)
    }
}
