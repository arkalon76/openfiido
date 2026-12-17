package org.openfiido.android

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openfiido.android.ble.AndroidBleTransport
import org.openfiido.android.ble.GuardedWrite
import org.openfiido.android.ble.LinkState
import org.openfiido.android.ble.connectingState
import org.openfiido.android.ble.settingUpState
import org.openfiido.android.engine.DisconnectedException
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.Hex
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.SafetyFloors
import org.openfiido.android.safety.WireGuard
import org.openfiido.android.safety.WritePermit

/** The floor inside AndroidBleTransport.write, and its link states. */
class TransportGuardTest {
    private val forbidden = listOf(
        FrameCodec.writeFrame(0xAA, 0x0B, 1), // closed range
        FrameCodec.writeFrame(0xAA, 0xD5, 1), // closed range
        FrameCodec.writeFrame(0xAA, 0x52, 1), // never written
        FrameCodec.writeFrame(0xAA, 0x3C, 100), // guarded, no permit
        FrameCodec.writeFrame(0xFF, 0x27, 0x80), // guarded, no permit
        FrameCodec.readRequest(0x05, 0x35), // read across a closed range
        FrameCodec.encode(0x55, 0x1C, IntArray(0), 0x26).also { it[it.size - 1] = it.last() xor 1 }, // bad checksum
    )

    @Test fun guardRefusesForbiddenFrames() {
        val wire = WireGuard()
        for (f in forbidden) {
            try { wire.check(Hex.toBytes(f), null); fail(f.joinToString()) } catch (_: SafetyException) {}
        }
        val ok = Hex.toBytes(FrameCodec.readRequest(0x1C, 0x26))
        assertArrayEquals(ok, wire.check(ok, null))
    }

    @Test fun transportWriteRefusesMalformedFramesBeforeAnythingElse() = runBlocking {
        val t = AndroidBleTransport(ContextWrapper(null), this, FrameLog())
        // The structural check runs before the link state is looked at.
        for (f in forbidden.filter { isStructurallyBad(it) }) {
            try { t.write(Hex.toBytes(f)); fail(f.joinToString()) } catch (_: SafetyException) {}
        }
        // A good frame stops only because there is no link.
        try { t.write(Hex.toBytes(FrameCodec.readRequest(0x1C, 0x26))); fail() } catch (_: DisconnectedException) {}
    }

    private fun isStructurallyBad(f: IntArray) = try { SafetyFloors.checkOutgoing(f); false } catch (_: SafetyException) { true }

    // Final review, item 9/10: the step inside the GATT op, right before writeCharacteristic.
    @Test fun guardedWriteChecksTheExactBytesBeforeTheRadio() {
        val wire = WireGuard()
        for (f in forbidden) {
            var radioCalled = false
            try {
                GuardedWrite(wire, Hex.toBytes(f), null).attempt(linkOk = true) { radioCalled = true; true }
                fail(f.joinToString())
            } catch (_: SafetyException) {}
            assertFalse(radioCalled)
        }
        // A forged write with a permit: the transport's own record says 0x27 = A0, so a write
        // claiming A8 -> A0 (light off) is refused before the radio sees it.
        wire.seeStatus(0x27 to 0xA0)
        var radio: ByteArray? = null
        try {
            GuardedWrite(wire, Hex.toBytes(FrameCodec.writeFrame(0xAA, 0x27, 0x80)), WritePermit(0xAA, 0x27, 0x80, 0x80, null))
                .attempt(linkOk = true) { radio = it; true }
            fail()
        } catch (_: SafetyException) {}
        assertNull(radio)
        // An honest light-on reaches the radio byte for byte, and a retry of the same op reuses the check.
        val bytes = Hex.toBytes(FrameCodec.writeFrame(0xAA, 0x27, 0xA8))
        val g = GuardedWrite(wire, bytes, WritePermit(0xAA, 0x27, 0xA0, 0xA8, null))
        var calls = 0
        assertFalse(g.attempt(linkOk = true) { calls++; false }) // the stack was busy
        assertTrue(g.attempt(linkOk = true) { radio = it; calls++; true })
        assertEquals(2, calls)
        assertArrayEquals(bytes, radio)
    }

    @Test fun guardedWriteRefusesAnotherOrUnreadyLink() {
        val wire = WireGuard()
        var radioCalled = false
        try {
            GuardedWrite(wire, Hex.toBytes(FrameCodec.readRequest(0x1C, 0x26)), null).attempt(linkOk = false) { radioCalled = true; true }
            fail()
        } catch (_: DisconnectedException) {}
        assertFalse(radioCalled)
    }

    // Review round 2, item 5: a drop of a ready link reports RECONNECTING through set-up.
    @Test fun reconnectStates() {
        assertEquals(LinkState.CONNECTING, connectingState(reconnecting = false))
        assertEquals(LinkState.RECONNECTING, connectingState(reconnecting = true))
        assertEquals(LinkState.SETTING_UP, settingUpState(reconnecting = false))
        assertEquals(LinkState.RECONNECTING, settingUpState(reconnecting = true))
    }
}
