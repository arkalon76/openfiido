package org.openfiido.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.openfiido.android.capture.RideCapture
import org.openfiido.android.engine.Poller
import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.Reg
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.safety.SafetyFloors

class RideCaptureTest {
    private val lines = ArrayList<String>()
    private fun capture(max: Int = RideCapture.MAX_CHANGES) = RideCapture({ lines += it }, max)

    private fun Snapshot.set(a: Int, v: Int, t: Long) = with(a, listOf(v), t)

    @Test fun baselineThenOneLinePerChangedByte() {
        val s0 = Snapshot().set(Reg.SPEED, 0, 0).set(Reg.SPEED + 1, 0, 0).set(Reg.ASSIST, 2, 0).set(0xB6, 0, 0)
        val c = capture()
        c.start(1000, s0, listOf("bike Fiido_T2"))
        assertTrue(lines.any { it == "# bike Fiido_T2" })
        assertTrue(lines.any { it.startsWith("base ") && "0xB6=00" in it })

        c.observe(s0) // nothing changed
        assertEquals(0, c.changes)

        val s1 = s0.set(Reg.SPEED + 1, 0x3C, 1500).set(0xB6, 0x12, 1600)
        c.observe(s1)
        assertEquals(2, c.changes)
        assertTrue(lines.contains("500 0x23 3C s=60 a=2"))
        assertTrue(lines.contains("600 0xB6 12 s=60 a=2"))

        c.observe(s1) // same bytes again: no new lines
        assertEquals(2, c.changes)
    }

    @Test fun blockFirstSeenAfterStartIsBaselineNotChange() {
        val c = capture()
        c.start(0, Snapshot(), emptyList())
        c.observe(Snapshot().set(0xC8, 7, 10))
        assertEquals(0, c.changes)
        assertTrue(lines.contains("base 0xC8=07"))
    }

    @Test fun marksAndSummary() {
        val s0 = Snapshot().set(0xB6, 1, 0)
        val c = capture()
        c.start(0, s0)
        assertEquals(1, c.mark(2000, "pedalling\nhard"))
        assertTrue(lines.contains("2000 mark 1 pedallinghard"))
        c.observe(s0.set(0xB6, 9, 3000))
        c.observe(s0.set(0xB6, 4, 4000))
        c.stop(65_000)
        assertFalse(c.active)
        assertTrue(lines.any { it.startsWith("# stopped after 65 s, 2 changes, 1 marks") })
        assertTrue(lines.contains("# 0xB6 2 3 01 09")) // 1 -> 9 -> 4
        c.observe(s0.set(0xB6, 5, 5000)) // stopped: ignored
        assertEquals(2, c.changes)
    }

    @Test fun truncatesAtLimit() {
        var s = Snapshot().set(0xB6, 0, 0)
        val c = capture(max = 2)
        c.start(0, s)
        for (v in 1..5) { s = s.set(0xB6, v, v.toLong()); c.observe(s) }
        assertEquals(2, c.changes)
        assertEquals(1, lines.count { it.startsWith("# truncated") })
    }

    @Test fun captureBlocksAreSafeAndCoverTheLiveArea() {
        for (b in Blocks.CAPTURE) SafetyFloors.checkRead(b.address, b.count)
        val covered = Blocks.CAPTURE.flatMap { (it.address until it.address + it.count).toList() }
        assertEquals(covered.size, covered.toSet().size)
        for (a in 0x0F..0xD3) assertEquals("0x%02X".format(a), !SafetyFloors.isSensitive(a), a in covered)
        assertTrue(0xB6 in covered && 0xCC in covered && 0x84 in covered)
    }

    @Test fun pollerReadsCaptureBlocksOnlyWhileCapturing() = runBlocking {
        val bike = AsyncFakeBike(this)
        val c = asyncClient(bike, timeoutMs = 200)
        bike.regs[0xB6] = 0x21
        val reads = ArrayList<Int>()
        bike.onRead = { a -> synchronized(reads) { reads += a } }
        var on = false
        val poller = Poller(c, intervalMs = 50, slowEvery = 1000, onConnect = emptyList(), capturing = { on })
        val job = launch { poller.run() }
        delay(300)
        val before = synchronized(reads) { reads.toSet().also { reads.clear() } }
        assertTrue(Blocks.POWER_BATTERY.address in before)
        assertFalse(Blocks.CAPTURE.any { it.address in before && it.address != Blocks.STATUS.address })
        on = true
        delay(200) // let the cycle that was running finish
        synchronized(reads) { reads.clear() }
        delay(400)
        job.cancel()
        val during = synchronized(reads) { reads.toSet() }
        for (b in Blocks.CAPTURE) assertTrue("0x%02X".format(b.address), b.address in during)
        assertTrue(Blocks.STATUS.address in during) // speed for the dashboard
        assertFalse(Blocks.POWER_BATTERY.address in during) // inside a capture block
        assertFalse(Blocks.POWER_PEDALS.address in during)
        assertEquals(0x21, c.snapshot.value.u8(0xB6))
    }
}
