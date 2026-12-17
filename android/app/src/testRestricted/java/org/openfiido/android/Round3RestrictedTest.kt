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
import org.openfiido.android.restricted.ModeSwitch
import org.openfiido.android.restricted.RestrictedGrant
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.SafetyFloors
import org.openfiido.android.safety.WireGuard
import org.openfiido.android.safety.WritePermit

/** Review round 3, items A-H. */
class Round3RestrictedTest {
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

    private fun switch(client: BikeClient, store: MemoryModeStore) =
        ModeSwitch(client, store, stepDelayMs = 1, recheckDelayMs = 1, verifyDelayMs = 1, bikeName = { "FIIDO T2 test" })

    // ---- A: the resume check does not give up after a lost reply ----

    @Test fun resumeSurvivesTheFirstReplyLost() = runBlocking {
        val bike = AsyncFakeBike(this, mixed)
        bike.plan = { _, _, n -> if (n == 0) null else 2L }
        val store = MemoryModeStore().also { it.incomplete = true }
        val ms = switch(asyncClient(bike, timeoutMs = 50), store)
        assertEquals(ModeSwitch.Resume.DONE, ms.resumeIfNeeded())
        legal(bike)
        assertFalse(store.incomplete)
        assertTrue(bike.client.log.export(includeSteps = true).contains("reply lost; reading again"))
    }

    @Test fun watchRetriesAfterAWholeAttemptIsLost() = runBlocking {
        val bike = AsyncFakeBike(this, mixed)
        val t0 = System.currentTimeMillis()
        // Nothing comes back for the first 600 ms: the whole first check is lost.
        bike.plan = { _, _, _ -> if (System.currentTimeMillis() - t0 < 600) null else 2L }
        val store = MemoryModeStore().also { it.incomplete = true }
        val ms = switch(asyncClient(bike, timeoutMs = 30), store)
        val watch = launch { ms.watch(retryMs = 50) }
        untilTrue { !store.incomplete && !ms.isRunning }
        watch.cancel()
        legal(bike)
        assertTrue(bike.client.log.export(includeSteps = true).contains("nothing written"))
    }

    @Test fun watchWaitsForABusySequenceThenFinishesIt() = runBlocking {
        val bike = AsyncFakeBike(this)
        // The toggle clears 0x2C, the bike sets 0x3C = 25, then the bike goes quiet for a while.
        bike.afterWrite = { a, v ->
            if (a == 0x2C && v and 0x80 == 0) {
                bike.regs[0x3C] = 25
                bike.silent = true
                launch { delay(400); bike.silent = false }
            }
        }
        val store = MemoryModeStore()
        val ms = switch(asyncClient(bike, timeoutMs = 30), store)
        val toggle = async { ms.toggle() }
        untilTrue { ms.isRunning }
        // READY arrives while the toggle is running: the check waits, then runs.
        val watch = launch { ms.watch(retryMs = 50) }
        assertEquals(ModeResult.FAILED, toggle.await())
        bike.afterWrite = null
        untilTrue { !store.incomplete && !ms.isRunning }
        watch.cancel()
        legal(bike)
    }

    // ---- B: the transport floor uses its own record ----

    private fun reply(address: Int, value: Int) = Hex.toBytes(FrameCodec.encode(0xAA, address, intArrayOf(value)))
    private fun frame(address: Int, value: Int) = Hex.toBytes(FrameCodec.writeFrame(0xAA, address, value))

    // ---- C: grant hygiene ----

    private class SpyTransport(val inner: AsyncFakeBike) : BikeTransport {
        val permits = ArrayList<WritePermit>()
        override suspend fun write(bytes: ByteArray, permit: WritePermit?) {
            if (permit != null) permits += permit
            inner.write(bytes, permit)
        }
    }

    @Test fun aCapturedGrantIsUselessAfterTheSequence() = runBlocking {
        val bike = AsyncFakeBike(this)
        bike.afterWrite = { a, v -> if (a == 0x2C && v and 0x80 == 0) bike.regs[0x3C] = 25 }
        val spy = SpyTransport(bike)
        val c = BikeClient(spy, FrameLog()).also { it.settleMs = 0; it.readTimeoutMs = 200; it.dupWindowMs = 10 }
        bike.client = c
        assertEquals(ModeResult.NOW_UNRESTRICTED, switch(c, MemoryModeStore()).toggle())
        val p = spy.permits.first { it.address == 0x3C }
        val field = WritePermit::class.java.getDeclaredField("grant").also { it.isAccessible = true }
        val g = field.get(p) as RestrictedGrant
        assertFalse(ModeSwitch.isLive(g))
        refused { SafetyFloors.checkWrite(0xAA, 0x3C, 6, 100, g) }
        // Another client on a legal bike, with the stolen grant.
        val bike2 = AsyncFakeBike(this)
        val c2 = asyncClient(bike2)
        try {
            c2.exclusive { write(0xAA, 0x3C, "stolen", g) { 100 } }
            fail("the stolen grant wrote")
        } catch (_: SafetyException) {}
        assertEquals(6, bike2.regs[0x3C])
        assertTrue(bike2.writes.isEmpty())
        // A used permit cannot be sent again.
        bike2.wire.seeStatus(0x3C to 6)
        refused("already used", { bike2.wire.check(frame(0x3C, 100), p) })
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

    @Test fun duplicatedRepliesDoNotBreakAToggle() = runBlocking {
        val bike = AsyncFakeBike(this)
        bike.duplicateAfterMs = 5
        bike.afterWrite = { a, v -> if (a == 0x2C && v and 0x80 == 0) bike.regs[0x3C] = 25 }
        val c = asyncClient(bike).also { it.dupWindowMs = 30 }
        val store = MemoryModeStore()
        val ms = switch(c, store)
        assertEquals(ModeResult.NOW_UNRESTRICTED, ms.toggle())
        assertEquals(ModeResult.NOW_LEGAL, ms.toggle())
        legal(bike)
        assertFalse(store.incomplete)
    }
}

/** All frames from one chunk through a fresh reassembler. */
private fun FrameCodec.ingestAll(bytes: IntArray) = FrameReassembler().ingest(bytes, 0).frames
