package org.openfiido.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openfiido.android.ble.BikeNames
import org.openfiido.android.engine.BikeClient
import org.openfiido.android.engine.BikeTransport
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.FrameReassembler
import org.openfiido.android.protocol.Hex
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.restricted.MemoryModeStore
import org.openfiido.android.restricted.ModeResult
import org.openfiido.android.restricted.RestrictedGrant
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.SafetyFloors
import org.openfiido.android.safety.WireGuard
import org.openfiido.android.safety.WritePermit

/** Review round 3, items A-H. */
class Round3Test {
    private fun legal(bike: AsyncFakeBike) {
        assertEquals(0xC0, bike.regs[0x2C])
        assertEquals(6, bike.regs[0x3C])
        assertEquals(0xA0, bike.regs[0x27])
    }

    private fun refused(block: () -> Unit) {
        try { block(); fail("expected SafetyException") } catch (_: SafetyException) {}
    }

    /** Refused for the reason that contains [why]. */
    private fun refused(why: String, block: () -> Unit) {
        try { block(); fail("expected SafetyException ($why)") } catch (e: SafetyException) {
            assertTrue("${e.message} does not say \"$why\"", e.message!!.contains(why))
        }
    }

    private suspend fun untilTrue(ms: Long = 5000, cond: () -> Boolean) = withTimeout(ms) { while (!cond()) delay(1) }

    private val mixed = FakeBike.T2_DEFAULTS + mapOf(0x2C to 0x40, 0x3C to 25)

    // ---- B: the transport floor uses its own record ----

    private fun reply(address: Int, value: Int) = Hex.toBytes(FrameCodec.encode(0xAA, address, intArrayOf(value)))
    private fun frame(address: Int, value: Int) = Hex.toBytes(FrameCodec.writeFrame(0xAA, address, value))

    @Test fun forgedBeforeIsRefusedAtTheWire() {
        val wire = WireGuard()
        wire.seeStatus(0x27 to 0xA0, 0x2B to 0x40, 0x2C to 0xC0)
        // The caller claims the value already is what it writes: no change, no grant needed.
        refused { wire.check(frame(0x27, 0x80), WritePermit(0xAA, 0x27, 0x80, 0x80, null)) } // bit 5
        refused { wire.check(frame(0x2B, 0x00), WritePermit(0xAA, 0x2B, 0x00, 0x00, null)) } // bit 6
        refused { wire.check(frame(0x2C, 0x40), WritePermit(0xAA, 0x2C, 0x40, 0x40, null)) } // bit 7
        // An honest light-on write passes once; a second write needs a new reply first.
        val ok = WireGuard().apply { seeStatus(0x27 to 0xA0) }
        ok.send(frame(0x27, 0xA8), WritePermit(0xAA, 0x27, 0xA0, 0xA8, null))
        refused("since the last write", { ok.check(frame(0x27, 0xA0), WritePermit(0xAA, 0x27, 0xA8, 0xA0, null)) })
        ok.seeStatus(0x27 to 0xA8)
        ok.check(frame(0x27, 0xA0), WritePermit(0xAA, 0x27, 0xA8, 0xA0, null))
    }

    @Test fun staleOrMissingRecordIsRefused() {
        var now = 0L
        val wire = WireGuard(clock = { now })
        refused { wire.check(frame(0x27, 0xA8), WritePermit(0xAA, 0x27, 0xA0, 0xA8, null)) } // never seen
        wire.seeStatus(0x27 to 0xA0)
        now = 1500
        refused { wire.check(frame(0x27, 0xA8), WritePermit(0xAA, 0x27, 0xA0, 0xA8, null)) } // too old
        refused { wire.check(frame(0x27, 0xA8), null) } // no permit
    }

    // ---- C: grant hygiene ----

    private class SpyTransport(val inner: AsyncFakeBike) : BikeTransport {
        val permits = ArrayList<WritePermit>()
        override suspend fun write(bytes: ByteArray, permit: WritePermit?) {
            if (permit != null) permits += permit
            inner.write(bytes, permit)
        }
    }

    // ---- D: transport allowlist ----

    @Test fun undocumentedWritesAreRefusedAtTheWire() {
        val wire = WireGuard()
        for (type in listOf(0xAA, 0xFF)) for (a in listOf(0x9B, 0x9C)) refused { wire.check(Hex.toBytes(FrameCodec.writeFrame(type, a, 0x1A)), null) }
        assertFalse(WireGuard.isAllowed(0xFF, 0x3C))
        assertTrue(WireGuard.isAllowed(0xAA, 0x3C))
        assertTrue(WireGuard.isAllowed(0xAA, 0x26))
        wire.check(Hex.toBytes(FrameCodec.writeFrame(0xAA, 0x26, 3)), WritePermit(0xAA, 0x26, 2, 3, null)) // assist level
    }

    // ---- E: a cancelled read leaves nothing armed ----

    @Test fun cancelledReadClearsPendingAndGoesQuiet() = runBlocking {
        val bike = AsyncFakeBike(this)
        bike.plan = { _, _, n -> if (n == 0) 100L else 2L }
        val c = asyncClient(bike, timeoutMs = 60)
        val job = launch { c.read(0x26, 1) }
        delay(20)
        job.cancel(); job.join()
        bike.regs[0x26] = 7
        // The old reply (2) lands at 100 ms; the new read must get the fresh 7.
        assertArrayEquals(intArrayOf(7), c.read(0x26, 1))
        delay(120)
        assertArrayEquals(intArrayOf(7), c.read(0x26, 1))
    }

    // ---- F: duplicated notifications ----

    /** A transport the test drives by hand. */
    private class ManualTransport : BikeTransport {
        val sent = ArrayList<IntArray>()
        var onSend: ((IntArray) -> Unit)? = null
        override suspend fun write(bytes: ByteArray, permit: WritePermit?) {
            val ints = IntArray(bytes.size) { bytes[it].toInt() and 0xFF }
            sent += ints
            onSend?.invoke(ints)
        }
    }

    @Test fun aReplyThatStartedBeforeTheRequestIsNotCounted() = runBlocking {
        val t = ManualTransport()
        val c = BikeClient(t, FrameLog()).also { it.settleMs = 0; it.readTimeoutMs = 300; it.dupWindowMs = 30 }
        val old = FrameCodec.encode(0xAA, 0x1C, IntArray(0x26) { 1 })
        val fresh = FrameCodec.encode(0xAA, 0x1C, IntArray(0x26) { 2 })
        c.onNotification(Hex.toBytes(old.copyOfRange(0, 20))) // a reply already on its way
        val sentOnce = CompletableDeferred<Unit>()
        t.onSend = { sentOnce.complete(Unit) }
        val r = async { c.read(0x1C, 0x26) }
        sentOnce.await()
        c.onNotification(Hex.toBytes(old.copyOfRange(20, old.size)))
        for (ch in fresh.toList().chunked(20)) c.onNotification(Hex.toBytes(ch.toIntArray()))
        assertArrayEquals(IntArray(0x26) { 2 }, r.await())
    }

    @Test fun aByteIdenticalReplyAgainIsDropped() = runBlocking {
        val t = ManualTransport()
        val c = BikeClient(t, FrameLog()).also { it.settleMs = 0; it.readTimeoutMs = 300; it.dupWindowMs = 30 }
        val r = reply(0x26, 2)
        t.onSend = { c.onNotification(r); c.onNotification(r) }
        assertArrayEquals(intArrayOf(2), c.read(0x26, 1))
        assertTrue(c.log.export(includeSteps = true).contains("duplicate reply"))
    }

    // ---- G: reassembler ----

    @Test fun badHeadersAreRejectedEarly() {
        val real = FrameCodec.encode(0xAA, 0x27, intArrayOf(0xA0))
        val badType = FrameCodec.ingestAll(intArrayOf(0x46, 0x64, 0x12) + real)
        assertEquals(1, badType.size); assertEquals(0x27, badType[0].address)
        val bigN = FrameCodec.ingestAll(intArrayOf(0x46, 0x64, 0xAA, 0x40, 0x00) + real)
        assertEquals(1, bigN.size); assertEquals(0x27, bigN[0].address)
    }

    @Test fun aBogusHeaderSwallowingARealFrameIsRecovered() {
        // 46 64 AA 01 26 looks like a 7-byte frame; its "payload" and checksum are the start
        // of a real frame, so the checksum fails and the scan starts again one byte on.
        val a = FrameCodec.encode(0xAA, 0x27, intArrayOf(0xA0))
        val b = FrameCodec.encode(0xAA, 0x26, intArrayOf(3))
        val out = FrameCodec.ingestAll(intArrayOf(0x46, 0x64, 0xAA, 0x01, 0x26) + a + b)
        assertEquals(listOf(0x27, 0x26), out.map { it.address })
    }

    // ---- H: names and log text ----

    @Test fun namesAndLogLinesArePrintable() {
        assertEquals("Fiido?T2??", BikeNames.clean("Fiido\u0007T2\né"))
        assertEquals(null, BikeNames.clean(null))
        assertEquals(32, BikeNames.clean("F".repeat(100))!!.length)
        val log = FrameLog()
        log.info("bike Fiido\u001b[2JT2")
        assertFalse(log.export(includeSteps = true).contains("\u001b"))
        assertTrue(log.export(includeSteps = true).contains("bike Fiido?[2JT2"))
    }

    @Test fun linkDownClearsTheSnapshot() = runBlocking {
        val (c, _) = fakeClient()
        c.read(0x24, 1)
        assertNotEquals(Snapshot(), c.snapshot.value)
        c.linkDown()
        assertEquals(Snapshot(), c.snapshot.value)
    }
}

/** All frames from one chunk through a fresh reassembler. */
private fun FrameCodec.ingestAll(bytes: IntArray) = FrameReassembler().ingest(bytes, 0).frames
