package org.openfiido.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openfiido.android.ble.SeenBike
import org.openfiido.android.ble.GuardedWrite
import org.openfiido.android.ble.ScanList
import org.openfiido.android.engine.PollResult
import org.openfiido.android.engine.Poller
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.Commands
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.Hex
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.restricted.MemoryModeStore
import org.openfiido.android.restricted.ModeResult
import org.openfiido.android.restricted.ModeSwitch
import org.openfiido.android.restricted.SavedLegal
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.WireGuard
import org.openfiido.android.safety.WritePermit

/** Final review items (adversarial and security). */
class FinalReviewRestrictedTest {
    private val open = FakeBike.T2_DEFAULTS + mapOf(0x27 to 0x80, 0x2C to 0x40, 0x3C to 100)

    private fun switch(bike: AsyncFakeBike, store: MemoryModeStore = MemoryModeStore(), timeoutMs: Long = 200) =
        ModeSwitch(asyncClient(bike, timeoutMs), store, stepDelayMs = 1, recheckDelayMs = 1, verifyDelayMs = 1, bikeName = { "FIIDO T2 test" })

    private fun refused(why: String = "", block: () -> Unit) {
        try { block(); fail("expected SafetyException ($why)") } catch (e: SafetyException) {
            assertTrue("'${e.message}' does not say '$why'", e.message!!.contains(why))
        }
    }

    private fun isStatusRead(f: IntArray) = f[2] == 0x55 && f[3] == 0x26 && f[4] == 0x1C
    private fun aa(address: Int, value: Int) = Hex.toBytes(FrameCodec.writeFrame(0xAA, address, value))

    // ---- 1: stale replies can not stand in for the two agreeing reads ----

    @Test fun lateRepliesAfterSeqBCannotClearTheLimitFlag() = runBlocking {
        val bike = AsyncFakeBike(this, open)
        val store = MemoryModeStore(SavedLegal(6, true, true)).apply { incomplete = true }
        val ms = switch(bike, store, timeoutMs = 100)
        // Seq B: its first two state reads are lost and come back much later, carrying the
        // unrestricted 0x27 = 80 of when they were asked.
        bike.plan = { _, _, n -> if (n < 2) HOLD else 5L }
        assertEquals(ModeSwitch.Resume.DONE, ms.resumeIfNeeded())
        assertEquals(0xA0, bike.regs[0x27])
        assertEquals(2, bike.held.size)
        delay(300) // past the quiet period: the late replies are no longer dropped as quiet
        val writesAfterSeqB = bike.writes.size
        // Headlight on. The two late replies (and stale one-byte 0x27 replies) land exactly when
        // the two fresh reads are asked; the bike's own replies to those two reads are lost.
        var headlightReads = 0
        bike.onRead = { a ->
            if (a == 0x1C && headlightReads++ < 2) {
                bike.notify(Hex.toBytes(FrameCodec.encode(0xAA, 0x27, intArrayOf(0x80))))
                bike.releaseOneHeld()
            }
        }
        bike.plan = { _, _, _ -> if (headlightReads <= 2) null else 5L }
        try { bike.client.run(Commands.LIGHT_ON) } catch (_: SafetyException) {}
        assertTrue("0x27 bit 5 cleared: ${Hex.byte(bike.regs[0x27])}", bike.regs[0x27] and 0x20 != 0)
        assertTrue(bike.writes.drop(writesAfterSeqB).all { (a, v) -> a != 0x27 || v and 0x20 != 0 })
        assertTrue(bike.sent.none { it[2] == 0x55 && it[4] in setOf(0x27, 0x2B, 0x2C, 0x3C) }) // never read as (addr, 1)
    }

    // ---- 3: seq B accepts any fully legal state; the watch gives up after 5 tries ----

    @Test fun seqBAcceptsTheBikeSettlingOn25() = runBlocking {
        val bike = AsyncFakeBike(this, open)
        bike.afterWrite = { a, v -> if (a == 0x3C && v == 6) bike.regs[0x3C] = 25 }
        val store = MemoryModeStore(SavedLegal(6, true, true))
        assertEquals(ModeResult.NOW_LEGAL, switch(bike, store).toggle())
        assertEquals(25, bike.regs[0x3C])
        assertEquals(0xA0, bike.regs[0x27]); assertEquals(0xC0, bike.regs[0x2C])
        assertFalse(store.incomplete)
        assertEquals(1, bike.writes.count { it.first == 0x3C }) // the saved 6 was tried, 25 accepted
    }

    @Test fun watchStopsAfterFiveFailedTries() = runBlocking {
        val bike = AsyncFakeBike(this, open)
        bike.ignoreWritesTo += 0x27 // seq B never verifies
        val store = MemoryModeStore().apply { incomplete = true }
        val ms = switch(bike, store)
        val gaveUp = withTimeout(10_000) { !ms.watch(retryMs = 1) }
        assertTrue(gaveUp)
        assertEquals(5, bike.writes.count { it.first == 0x27 })
        assertTrue(store.incomplete)
        assertTrue(bike.client.log.export(includeSteps = true).contains("stopped until the next connect"))
    }

    // ---- 4: if the 0x2C step sent nothing, 0x3C and 0x27 are not written ----

    @Test fun seqBWritesNothingElseIf2cSentNothing() = runBlocking {
        val bike = AsyncFakeBike(this, open)
        // The state reads agree (3 x 2 status reads); from then on 0x2C changes on every read,
        // so the 0x2C step never gets two agreeing reads and sends nothing.
        var statusReads = 0
        bike.onRead = { a -> if (a == 0x1C && ++statusReads > 6) bike.regs[0x2C] = bike.regs[0x2C] xor 0x01 }
        val store = MemoryModeStore()
        assertEquals(ModeResult.FAILED, switch(bike, store).toggle())
        assertTrue(bike.writes.isEmpty())
        assertTrue(store.incomplete)
        assertTrue(bike.client.log.export(includeSteps = true).contains("sent nothing; 2/3 and 3/3 skipped"))
    }

    // ---- R1: a failed seq A does not lock the headlight, power or key sound ----

    @Test fun ignored0x27WriteDuringAToggleLeavesHeadlightAndPowerWorking() = runBlocking {
        val bike = AsyncFakeBike(this) // legal: 27=A0, 2C b7 set, 3C=6
        bike.ignoreWritesTo += 0x27 // seq A's 27=80 is ignored; seq B finds A0 and still sends it
        assertEquals(ModeResult.FAILED, switch(bike).toggle())
        assertEquals(0xA0, bike.regs[0x27])
        assertTrue(bike.writes.filter { it.first == 0x27 }.map { it.second }.containsAll(listOf(0x80, 0xA0)))
        bike.ignoreWritesTo.clear()
        bike.client.run(Commands.LIGHT_ON)
        assertEquals(0xA8, bike.regs[0x27])
        bike.client.run(Commands.POWER_OFF)
        assertTrue(bike.regs[0x27] and 0x20 != 0)
    }

    @Test fun ignored0x2cWriteDuringAToggleLeavesKeySoundWorking() = runBlocking {
        val bike = AsyncFakeBike(this)
        bike.ignoreWritesTo += 0x2C
        assertEquals(ModeResult.FAILED, switch(bike).toggle())
        assertTrue(bike.regs[0x2C] and 0x80 != 0)
        assertEquals(2, bike.writes.count { it.first == 0x2C }) // A's b7=0, then B's b7=1 though already set
        bike.ignoreWritesTo.clear()
        val before = bike.regs[0x2C]
        bike.client.run(Commands.KEY_SOUND_OFF)
        assertEquals(before or 0x10, bike.regs[0x2C])
    }
}
