package org.openfiido.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openfiido.android.engine.Outcome
import org.openfiido.android.engine.ReadTimeoutException
import org.openfiido.android.protocol.Commands
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.Hex
import org.openfiido.android.protocol.WriteOp
import org.openfiido.android.safety.SafetyException

class BikeClientTest {
    @Test fun rmwKeepsOtherBits() {
        for (before in 0..0xFF) {
            val on = WriteOp.Rmw(0x08, 0).apply(before)
            assertEquals(before or 0x08, on)
            val off = WriteOp.Rmw(0, 0x88).apply(before)
            assertEquals(before and 0x77, off)
            val mixed = WriteOp.Rmw(0x08, 0xE0).apply(before)
            assertEquals((before or 0x08) and 0x1F, mixed)
        }
    }

    @Test fun lightOnKeepsPowerAndLimitBits() = runBlocking {
        val (c, bike) = fakeClient()
        val r = c.run(Commands.LIGHT_ON)
        assertEquals(Outcome.TOOK_EFFECT, r.outcome)
        assertEquals(0xA8, bike.regs[0x27])
        assertEquals(listOf(0x27 to 0xA8), bike.writes)
        // On the wire: fresh read twice (0x27 is guarded, the two must agree), write, read back.
        assertEquals(listOf(0x55, 0x55, 0xAA, 0x55), bike.sent.map { it[2] })
    }

    @Test fun keySoundOffKeeps6kmhFlag() = runBlocking {
        val (c, bike) = fakeClient()
        c.run(Commands.KEY_SOUND_OFF)
        assertEquals(0xD0, bike.regs[0x2C])
    }

    @Test fun throttleOffKeepsGuardBit() = runBlocking {
        val (c, bike) = fakeClient()
        c.run(Commands.THROTTLE_OFF)
        assertEquals(0x42, bike.regs[0x2B])
    }

    @Test fun usesFreshValueNotCachedOne() = runBlocking {
        val (c, bike) = fakeClient()
        c.read(0x27, 1)
        bike.regs[0x27] = 0x80 // changed on the bike since the last read
        c.run(Commands.LIGHT_ON)
        assertEquals(0x88, bike.regs[0x27])
    }

    @Test fun reportsUnchangedWhenBikeIgnoresWrite() = runBlocking {
        val (c, bike) = fakeClient()
        bike.ignoreWritesTo += 0x38
        val r = c.run(Commands.HORN_SILENT)
        assertEquals(Outcome.UNCHANGED, r.outcome)
    }

    @Test fun reportsNoReadbackWhenReplyMissing() = runBlocking {
        val (c, bike) = fakeClient()
        bike.afterWrite = { _, _ -> bike.dropReplies = true }
        val r = c.run(Commands.LEVELS_5)
        assertEquals(Outcome.NO_READBACK, r.outcome)
        assertEquals(0x50, bike.regs[0x25])
    }

    @Test fun reportsDiffers() = runBlocking {
        val (c, bike) = fakeClient()
        bike.afterWrite = { a, _ -> bike.regs[a] = 0x55 }
        val r = c.run(Commands.LEVELS_5)
        assertEquals(Outcome.DIFFERS, r.outcome)
    }

    @Test fun assistComputeSkipsWhenUnchanged() = runBlocking {
        val (c, bike) = fakeClient()
        val r = c.runCompute(Commands.SET_ASSIST) { it.takeIf { false } }
        assertEquals(Outcome.NOT_SENT, r.outcome)
        assertTrue(bike.writes.isEmpty())
    }

    @Test fun normalUiCannotWriteRestricted() = runBlocking {
        val (c, bike) = fakeClient()
        try {
            c.runCompute(Commands.LIGHT_ON) { it and 0x20.inv() }
            fail("expected refusal")
        } catch (_: SafetyException) {}
        assertTrue(bike.writes.isEmpty())
        assertEquals(0xA0, bike.regs[0x27])
    }

    @Test fun readsReturnBlockAndUpdateSnapshot() = runBlocking {
        val (c, bike) = fakeClient()
        bike.regs[0x22] = 0x00; bike.regs[0x23] = 0xFA
        val b = c.read(0x1C, 0x26)
        assertEquals(0x26, b.size)
        assertEquals(25.0, c.snapshot.value.speedKmh!!, 0.001)
        assertEquals(87, c.snapshot.value.batteryPct)
        assertEquals(false, c.snapshot.value.unrestricted)
        assertArrayEquals(intArrayOf(87), c.read(0x24, 1))
    }

    @Test fun oneLostReplyDoesNotShiftLaterReads() = runBlocking {
        val (c, bike) = fakeClient()
        bike.dropReplies = true
        try { c.read(0x24, 1); fail() } catch (_: ReadTimeoutException) {}
        bike.dropReplies = false
        for (v in listOf(10, 20, 30)) {
            bike.regs[0x24] = v
            assertArrayEquals(intArrayOf(v), c.read(0x24, 1))
        }
    }

    @Test fun repliesForOtherAddressesDoNotAnswerARead() = runBlocking {
        val (c, bike) = fakeClient()
        bike.beforeReply = { c.onNotification(Hex.toBytes(FrameCodec.encode(0xAA, 0x24, intArrayOf(9)))) }
        assertArrayEquals(intArrayOf(2), c.read(0x26, 1))
    }
}
