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
import org.openfiido.android.restricted.ModeSwitch
import org.openfiido.android.restricted.SavedLegal
import org.openfiido.android.safety.SafetyException

/** Timing tests: replies arrive on another coroutine, late, lost or out of order. */
class TimingRestrictedTest {
    private fun legal(bike: AsyncFakeBike) {
        assertEquals(0xC0, bike.regs[0x2C])
        assertEquals(6, bike.regs[0x3C])
        assertEquals(0xA0, bike.regs[0x27])
    }

    private fun switch(bike: AsyncFakeBike, store: MemoryModeStore = MemoryModeStore()) =
        ModeSwitch(asyncClient(bike), store, stepDelayMs = 1, recheckDelayMs = 1, verifyDelayMs = 1, bikeName = { "FIIDO T2 test" })

    private suspend fun untilTrue(cond: () -> Boolean) = withTimeout(5000) { while (!cond()) delay(1) }

    // ---- review round 2, item 1: an interrupted mode switch ----

    @Test fun cancelledSwitchStillRestoresLegal() = runBlocking {
        val bike = AsyncFakeBike(this)
        bike.replyDelayMs = 30 // slow enough that the cancel lands mid-sequence
        // Source B: clearing 0x2C bit 7 makes the bike set 0x3C = 25 itself.
        bike.afterWrite = { a, v -> if (a == 0x2C && v and 0x80 == 0) bike.regs[0x3C] = 25 }
        val store = MemoryModeStore()
        val ms = switch(bike, store)
        val job = launch { ms.toggle() }
        untilTrue { bike.writes.isNotEmpty() }
        delay(50)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        legal(bike)
        assertFalse(store.incomplete)
        assertEquals(SavedLegal(6, true, true), store.load())
        assertTrue(bike.client.log.export(includeSteps = true).contains("seq A stopped"))
    }

    @Test fun flagIsStoredBeforeTheFirstWrite() = runBlocking {
        val bike = AsyncFakeBike(this)
        val store = MemoryModeStore()
        var flagAtFirstWrite: Boolean? = null
        bike.afterWrite = { _, _ -> if (flagAtFirstWrite == null) flagAtFirstWrite = store.incomplete }
        assertEquals(ModeResult.NOW_UNRESTRICTED, switch(bike, store).toggle())
        assertEquals(true, flagAtFirstWrite)
        assertFalse(store.incomplete)
    }

    @Test fun linkLostMidSwitchIsFinishedOnNextConnect() = runBlocking {
        val bike = AsyncFakeBike(this)
        bike.afterWrite = { a, v ->
            if (a == 0x2C && v and 0x80 == 0) { bike.regs[0x3C] = 25; bike.silent = true } // then the link drops
        }
        val store = MemoryModeStore()
        val ms = switch(bike, store)
        assertEquals(ModeResult.FAILED, ms.toggle())
        assertTrue(store.incomplete)
        assertEquals(0x40, bike.regs[0x2C]); assertEquals(25, bike.regs[0x3C]) // mixed
        // Reconnect: the bike answers again, the session calls resumeIfNeeded on READY.
        bike.silent = false; bike.afterWrite = null
        assertEquals(ModeSwitch.Resume.DONE, ms.resumeIfNeeded())
        legal(bike)
        assertFalse(store.incomplete)
        val text = bike.client.log.export(includeSteps = true)
        assertTrue(text.contains("seq check, bike FIIDO T2 test: flag=1"))
        for (line in text.lines().filter { it.contains("STEP") }) {
            val l = line.lowercase()
            assertFalse(line, l.contains("unrestricted") || l.contains("legal") || l.contains("mode"))
        }
    }

    @Test fun mixedStateWithoutFlagIsMadeLegalOnConnect() = runBlocking {
        val bike = AsyncFakeBike(this, FakeBike.T2_DEFAULTS + mapOf(0x2C to 0x40, 0x3C to 25))
        val ms = switch(bike)
        assertEquals(ModeSwitch.Resume.DONE, ms.resumeIfNeeded())
        legal(bike)
    }

    @Test fun consistentStatesAreLeftAloneOnConnect() = runBlocking {
        val open = AsyncFakeBike(this, FakeBike.T2_DEFAULTS + mapOf(0x2C to 0x40, 0x3C to 100, 0x27 to 0x80))
        assertEquals(ModeSwitch.Resume.NOTHING, switch(open).resumeIfNeeded())
        assertTrue(open.writes.isEmpty())
        val legal = AsyncFakeBike(this)
        assertEquals(ModeSwitch.Resume.NOTHING, switch(legal).resumeIfNeeded())
        assertTrue(legal.writes.isEmpty())
    }

    @Test fun disconnectWaitsForTheRunningSwitch() = runBlocking {
        val bike = AsyncFakeBike(this)
        val ms = switch(bike)
        var writesWhenRun = -1
        val job = launch { ms.toggle() }
        untilTrue { bike.writes.isNotEmpty() }
        assertTrue(ms.isRunning)
        ms.runWhenIdle { writesWhenRun = bike.writes.size }
        assertEquals(-1, writesWhenRun)
        job.join()
        assertEquals(3, writesWhenRun) // ran after all three steps
        var ranNow = false
        ms.runWhenIdle { ranNow = true }
        assertTrue(ranNow)
    }
}
