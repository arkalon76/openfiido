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
import org.openfiido.android.restricted.SavedLegal
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.WireGuard
import org.openfiido.android.safety.WritePermit

/** Final review items (adversarial and security). */
class FinalReviewTest {
    private val open = FakeBike.T2_DEFAULTS + mapOf(0x27 to 0x80, 0x2C to 0x40, 0x3C to 100)

    private fun refused(why: String = "", block: () -> Unit) {
        try { block(); fail("expected SafetyException ($why)") } catch (e: SafetyException) {
            assertTrue("'${e.message}' does not say '$why'", e.message!!.contains(why))
        }
    }

    private fun isStatusRead(f: IntArray) = f[2] == 0x55 && f[3] == 0x26 && f[4] == 0x1C
    private fun aa(address: Int, value: Int) = Hex.toBytes(FrameCodec.writeFrame(0xAA, address, value))

    @Test fun wireRecordsOnlyStatusBlockRepliesToAStatusRequest() {
        val wire = WireGuard()
        wire.seeStatus(0x27 to 0xA0)
        // A one-byte 0x27 reply, a sweep block holding 0x27, and a status reply nobody asked for.
        wire.ingest(Hex.toBytes(FrameCodec.encode(0xAA, 0x27, intArrayOf(0x80))))
        wire.ingest(Hex.toBytes(FrameCodec.encode(0xAA, 0x0F, IntArray(0x20) { if (0x0F + it == 0x27) 0x80 else 0 })))
        wire.check(Hex.toBytes(FrameCodec.readRequest(0x82, 4)), null) // another request in flight
        wire.ingest(StatusFrames.reply(mapOf(0x27 to 0x80)))
        // The record still says A0: a light-on computed from 80 is refused, one from A0 passes.
        refused { wire.check(aa(0x27, 0x88), WritePermit(0xAA, 0x27, 0x80, 0x88, null)) }
        wire.check(aa(0x27, 0xA8), WritePermit(0xAA, 0x27, 0xA0, 0xA8, null))
    }

    // ---- 2: a quiet block is skipped, not waited for inside the lock ----

    @Test fun aSilentFastBlockDoesNotHoldUpStatusOrWrites() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike, timeoutMs = 1000) // the app's timeout
        bike.plan = { a, _, _ -> if (a == Blocks.POWER_BATTERY.address) null else 5L }
        val statusAt = ArrayList<Long>()
        val firstSilentRead = CompletableDeferred<Unit>()
        var silentReads = 0
        bike.onRead = { a ->
            if (a == 0x1C) synchronized(statusAt) { statusAt += System.currentTimeMillis() }
            if (a == Blocks.POWER_BATTERY.address) { silentReads++; firstSilentRead.complete(Unit) }
        }
        val poller = Poller(c, intervalMs = 1000, slowEvery = 5, onConnect = emptyList())
        val job = launch { poller.run() }
        // Worst moment: the poller has just asked the block that never answers.
        firstSilentRead.await()
        val t0 = System.currentTimeMillis()
        c.run(Commands.LIGHT_ON)
        val took = System.currentTimeMillis() - t0
        assertTrue("headlight took $took ms", took < 1200)
        assertEquals(0xA8, bike.regs[0x27])
        delay(8500) // 3 timeouts, each followed by a 2 s quiet period in which it is skipped
        job.cancel()
        val gaps = synchronized(statusAt) { statusAt.zipWithNext { a, b -> b - a } }
        assertTrue("status gaps $gaps", gaps.size >= 4 && gaps.all { it < 1500 })
        assertTrue(poller.isBackedOff(Blocks.POWER_BATTERY))
        assertTrue("silent block read $silentReads times", silentReads <= 4) // 3 timeouts, then with the slow blocks
    }

    @Test fun pollOfAQuietBlockIsSkippedAtOnce() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike, timeoutMs = 50)
        c.quietMs = 2000
        bike.plan = { _, _, n -> if (n == 0) null else 5L }
        assertEquals(PollResult.TIMED_OUT, c.poll(Blocks.POWER_PEDALS))
        val t0 = System.currentTimeMillis()
        assertEquals(PollResult.SKIPPED, c.poll(Blocks.POWER_PEDALS))
        assertTrue(System.currentTimeMillis() - t0 < 100)
        assertEquals(PollResult.ANSWERED, c.poll(Blocks.STATUS)) // another (addr, n) is not held up
    }

    // ---- 5, 6: late replies stay out of the snapshot; linkDown clears the last-reply time ----

    @Test fun lateReplyNeverReachesTheSnapshot() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike, timeoutMs = 50)
        c.quietMs = 1000
        bike.regs[0x22] = 0x01
        bike.plan = { _, _, n -> if (n == 0) 120L else 5L }
        try { c.read(0x22, 2); fail() } catch (_: Exception) {}
        delay(150) // the late reply has landed during the quiet period
        assertNull(c.snapshot.value.u16(0x22))
        assertTrue(c.log.export().contains("late reply"))
        c.read(0x26, 1)
        assertTrue(c.lastRxMs.value > 0)
        c.linkDown()
        assertEquals(0L, c.lastRxMs.value)
        assertEquals(Snapshot(), c.snapshot.value)
    }

    // ---- 7: pedal power over 2000 W shows -- ----

    @Test fun pedalPowerOver2000WIsNotShown() {
        fun snap(torqueRaw: Int, rpm: Int) = Snapshot().with(
            0xC8, listOf(torqueRaw shr 8, torqueRaw and 0xFF, rpm shr 8, rpm and 0xFF), 0,
        )
        assertNull(snap(2000, 200).pedalPowerW) // 200 Nm x 200 rpm = 4189 W
        assertNull(snap(1000, 200).pedalPowerW) // 2094 W
        assertEquals(1497, snap(1000, 143).pedalPowerW)
    }

    // ---- 9: the checks the mutation run found untested ----

    @Test fun wireNeedsAReplySinceItsLastWrite() {
        val wire = WireGuard()
        wire.seeStatus(0x26 to 2, 0x27 to 0xA0)
        wire.send(aa(0x27, 0xA8), WritePermit(0xAA, 0x27, 0xA0, 0xA8, null))
        refused("since the last write") { wire.check(aa(0x27, 0xA0), WritePermit(0xAA, 0x27, 0xA8, 0xA0, null)) }
        wire.seeStatus(0x27 to 0xA8)
        wire.check(aa(0x27, 0xA0), WritePermit(0xAA, 0x27, 0xA8, 0xA0, null))
    }

    @Test fun permitMustAssumeWhatTheBikeLastSent() {
        val wire = WireGuard()
        wire.seeStatus(0x27 to 0xA0)
        // 0xA0 is a valid light-off result from A0 itself, but the permit claims the bike sent A8.
        refused("the write assumed") { wire.check(aa(0x27, 0xA0), WritePermit(0xAA, 0x27, 0xA8, 0xA0, null)) }
    }

    // ---- 11: values for unguarded commands match the command ----

    @Test fun wireChecksValuesAgainstTheCommand() {
        val wire = WireGuard()
        wire.seeStatus(0x28 to 0x40, 0x38 to 0x01)
        // Fixed: only 0x30 or 0x50 for the level count.
        refused("not what a documented command") { wire.check(Hex.toBytes(FrameCodec.writeFrame(0xFF, 0x25, 0x40)), WritePermit(0xFF, 0x25, 0x30, 0x40, null)) }
        wire.check(Hex.toBytes(FrameCodec.writeFrame(0xFF, 0x25, 0x50)), WritePermit(0xFF, 0x25, 0x30, 0x50, null))
        // Param: assist 0..5.
        refused("not what a documented command") { wire.check(aa(0x26, 6), WritePermit(0xAA, 0x26, 2, 6, null)) }
        wire.check(aa(0x26, 5), WritePermit(0xAA, 0x26, 2, 5, null))
        // RMW: only the command's bit may change against the record (0x28 = 40).
        refused("not what a documented command") { wire.check(aa(0x28, 0xC1), WritePermit(0xAA, 0x28, 0x41, 0xC1, null)) }
        wire.check(aa(0x28, 0xC0), WritePermit(0xAA, 0x28, 0x40, 0xC0, null))
        // RMW without a record (no status reply seen) is refused.
        refused("no reply for 0x38") { WireGuard().check(aa(0x38, 0x05), WritePermit(0xAA, 0x38, 0x01, 0x05, null)) }
        // 0x3C has no command: without a grant nothing passes.
        refused("not what a documented command") { wire.check(aa(0x3C, 6), WritePermit(0xAA, 0x3C, 6, 6, null)) }
    }

    // ---- 12: the scan list ----

    @Test fun scanListIsCappedAndForgetsBikesNotSeen() {
        data class Seen(override val address: String, val name: String, override val rssi: Int, override val lastSeenMs: Long) : SeenBike
        fun bike(i: Int, seen: Long, rssi: Int = -50 - i) = Seen("AA:BB:CC:DD:EE:%02X".format(i), "Fiido_$i", rssi, seen)
        var list = emptyList<Seen>()
        for (i in 0 until 30) list = ScanList.add(list, bike(i, 1000), 1000)
        assertEquals(20, list.size)
        assertEquals(-50, list.first().rssi)
        list = ScanList.add(list, bike(99, 11_500, rssi = -90), 11_500)
        assertEquals(listOf("Fiido_99"), list.map { it.name }) // the others were last seen 10.5 s ago
    }

    // ---- 14: the export leaves STEP lines out unless asked ----

    @Test fun exportLeavesStepLinesOutByDefault() {
        val log = FrameLog()
        log.info("ready"); log.step("seq start, bike X")
        assertFalse(log.export().contains("STEP"))
        assertTrue(log.export().contains("ready"))
        assertTrue(log.export(includeSteps = true).contains("seq start"))
        assertEquals(2, log.snapshot().size) // the in-app log keeps them
    }

    @Test fun aWriteTheRadioRefusedDoesNotCount() {
        val wire = WireGuard()
        wire.seeStatus(0x27 to 0xA0)
        val bytes = aa(0x27, 0xA8)
        // Passes the check, but the radio refuses it: no "since the last write" lock afterwards.
        assertFalse(GuardedWrite(wire, bytes, WritePermit(0xAA, 0x27, 0xA0, 0xA8, null)).attempt(linkOk = true) { false })
        assertTrue(GuardedWrite(wire, bytes, WritePermit(0xAA, 0x27, 0xA0, 0xA8, null)).attempt(linkOk = true) { true })
        // That one went out, so now a new reply is needed first.
        refused("since the last write") { wire.check(aa(0x27, 0xA0), WritePermit(0xAA, 0x27, 0xA8, 0xA0, null)) }
        // A checked copy that never reached the radio changes nothing either.
        wire.seeStatus(0x27 to 0xA8)
        wire.check(aa(0x27, 0xA0), WritePermit(0xAA, 0x27, 0xA8, 0xA0, null))
        wire.check(aa(0x27, 0xA0), WritePermit(0xAA, 0x27, 0xA8, 0xA0, null))
    }

    // ---- R3: the status block (speed) is never backed off ----

    @Test fun statusBlockIsNeverBackedOff() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike, timeoutMs = 20)
        c.quietMs = 0
        bike.plan = { a, _, _ -> if (a == 0x1C) null else 5L }
        var statusReads = 0
        bike.onRead = { a -> if (a == 0x1C) statusReads++ }
        val poller = Poller(c, intervalMs = 50, slowEvery = 100, onConnect = emptyList())
        val job = launch { poller.run() }
        delay(1000)
        job.cancel()
        assertFalse(poller.isBackedOff(Blocks.STATUS))
        assertTrue("status read $statusReads times", statusReads >= 10)
    }
}
