package org.openfiido.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.SafetyFloors

class SafetyFloorsTest {
    private fun refused(block: () -> Unit) {
        try { block(); fail("expected SafetyException") } catch (_: SafetyException) {}
    }

    @Test fun refusesWritesToClosedRanges() {
        for (a in (0x09..0x0E) + (0xD4..0xD9)) {
            refused { SafetyFloors.checkWrite(0xAA, a, 0, 1) }
            refused { SafetyFloors.checkWrite(0xFF, a, 0, 1) }
        }
    }

    @Test fun refusesReadsTouchingClosedRanges() {
        refused { SafetyFloors.checkRead(0x09, 1) }
        refused { SafetyFloors.checkRead(0x05, 0x35) } // read_stats
        refused { SafetyFloors.checkRead(0x0D, 0x0D) } // read_handshake
        refused { SafetyFloors.checkRead(0x08, 2) }
        refused { SafetyFloors.checkRead(0xD0, 5) }
        refused { SafetyFloors.checkRead(0xD9, 1) }
        refused { SafetyFloors.checkRead(0xF0, 0x20) } // past 0xFF
        refused { SafetyFloors.checkRead(0x00, 0x36) } // too long
        SafetyFloors.checkRead(0x00, 9)
        SafetyFloors.checkRead(0x0F, 0x20)
        SafetyFloors.checkRead(0xC8, 0x0C) // ends at 0xD3
        SafetyFloors.checkRead(0xDA, 0x09)
    }

    @Test fun neverWrites0x52() {
        refused { SafetyFloors.checkWrite(0xAA, 0x52, 6, 6) }
        refused { SafetyFloors.checkWrite(0xFF, 0x52, 6, 3) }
        refused { SafetyFloors.checkOutgoing(FrameCodec.writeFrame(0xAA, 0x52, 1)) }
    }

    @Test fun neverChanges0x2BBit6() {
        refused { SafetyFloors.checkWrite(0xAA, 0x2B, 0x40, 0x00) }
        refused { SafetyFloors.checkWrite(0xAA, 0x2B, 0x00, 0x40) }
        refused { SafetyFloors.checkWrite(0xAA, 0x2B, 0x40, 0x02, grant = null) }
        SafetyFloors.checkWrite(0xAA, 0x2B, 0x40, 0x42) // throttle off keeps bit 6
    }

    @Test fun onlyAaAndFfWriteTypes() {
        refused { SafetyFloors.checkWrite(0x55, 0x26, 1, 2) }
        refused { SafetyFloors.checkWrite(0x00, 0x26, 1, 2) }
        refused { SafetyFloors.checkOutgoing(FrameCodec.encode(0x11, 0x26, intArrayOf(2))) }
        SafetyFloors.checkWrite(0xAA, 0x26, 1, 2)
        SafetyFloors.checkWrite(0xFF, 0x25, 0x50, 0x30)
    }

    @Test fun writeNeedsFreshRead() {
        refused { SafetyFloors.checkWrite(0xAA, 0x26, null, 2) }
    }

    @Test fun restrictedWritesRefusedWithoutGrant() {
        refused { SafetyFloors.checkWrite(0xAA, 0x27, 0xA0, 0x80) } // clears bit 5
        refused { SafetyFloors.checkWrite(0xAA, 0x27, 0x80, 0xA0) } // sets bit 5
        refused { SafetyFloors.checkWrite(0xAA, 0x2C, 0xC0, 0x40) } // 0x2C bit 7
        refused { SafetyFloors.checkWrite(0xAA, 0x2C, 0x40, 0x00) } // 0x2C bit 6 cleared
        refused { SafetyFloors.checkWrite(0xAA, 0x3C, 6, 6) } // any 0x3C write
        refused { SafetyFloors.checkWrite(0xAA, 0x2B, 0x42, 0x40) } // throttle back on
        refused { SafetyFloors.checkWrite(0xAA, 0x2B, 0x40, 0x60) } // 0x2B bit 5 set
        // Normal 0x27 writes keep bit 5.
        SafetyFloors.checkWrite(0xAA, 0x27, 0xA0, 0xA8)
        SafetyFloors.checkWrite(0xAA, 0x27, 0xA8, 0x20)
        SafetyFloors.checkWrite(0xAA, 0x2C, 0xC0, 0xD0)
    }

    @Test fun restrictionRules() {
        assertNotNull(SafetyFloors.restriction(0x27, 0xA0, 0x80))
        assertNull(SafetyFloors.restriction(0x27, 0xA0, 0xA8))
        assertNotNull(SafetyFloors.restriction(0x3C, 6, 25))
        assertNull(SafetyFloors.restriction(0x26, 1, 5))
    }

    @Test fun outgoingChecks() {
        SafetyFloors.checkOutgoing(FrameCodec.readRequest(0x1C, 0x26))
        refused { SafetyFloors.checkOutgoing(FrameCodec.readRequest(0x05, 0x35)) }
        refused { SafetyFloors.checkOutgoing(FrameCodec.writeFrame(0xAA, 0x0B, 1)) }
        refused { SafetyFloors.checkOutgoing(FrameCodec.encode(0xAA, 0x26, intArrayOf(1, 2))) }
        val bad = FrameCodec.readRequest(0x1C, 0x26).also { it[it.size - 1] = it.last() xor 1 }
        refused { SafetyFloors.checkOutgoing(bad) }
        val badHeader = FrameCodec.readRequest(0x1C, 0x26).also { it[0] = 0x47 }
        refused { SafetyFloors.checkOutgoing(badHeader) }
    }

    // Review round 1, item 4 (now at the transport's WireGuard, see WireGuardTest): with no
    // grant, checkWrite refuses every speed-limit change.
    @Test fun restrictedChangesNeedAGrant() {
        refused { SafetyFloors.checkWrite(0xAA, 0x3C, 6, 100) }
        refused { SafetyFloors.checkWrite(0xAA, 0x27, 0xA0, 0x80) }
        refused { SafetyFloors.checkWrite(0xAA, 0x2C, 0xC0, 0x40) }
        refused { SafetyFloors.checkWrite(0xAA, 0x2B, 0x40, 0x00) }
        SafetyFloors.checkWrite(0xAA, 0x27, 0xA0, 0xA8) // light on
        SafetyFloors.checkWrite(0xAA, 0x2B, 0x40, 0x42) // throttle bit, bit 6 kept
    }

    @Test fun appReadBlocksAvoidClosedRanges() {
        val all = Blocks.ON_CONNECT + Blocks.SLOW_POLL + Blocks.STATUS + Blocks.sweep()
        for (b in all) SafetyFloors.checkRead(b.address, b.count)
        // The sweep covers every open address exactly once.
        val covered = Blocks.sweep().flatMap { b -> (b.address until b.address + b.count).toList() }
        assertEquals(covered.size, covered.toSet().size)
        for (a in 0..0xFF) assertEquals("0x%02X".format(a), !SafetyFloors.isSensitive(a), a in covered)
    }

    @Test fun deniedServices() {
        assertTrue(SafetyFloors.isDeniedService("0000FE59-0000-1000-8000-00805F9B34FB"))
        assertFalse(SafetyFloors.isDeniedService(SafetyFloors.SERVICE.toString()))
    }
}
