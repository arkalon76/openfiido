package org.openfiido.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.safety.Redactor

class RedactorTest {
    @Test fun masksClosedBytesAndChecksum() {
        // A reply covering 0x05..0x10: 0x09..0x0E are the companion MAC.
        val payload = intArrayOf(1, 2, 3, 4, 0xDE, 0xAD, 0xBE, 0xEF, 0x12, 0x34, 5, 6)
        val f = FrameCodec.decode(FrameCodec.encode(0xAA, 0x05, payload))
        val hex = Redactor.redactedHex(f)
        assertEquals("46 64 AA 0C 05 01 02 03 04 ** ** ** ** ** ** 05 06 **", hex)
        assertTrue(Redactor.isRedacted(f))
        val r = Redactor.redact(f)
        assertEquals(Redactor.MASK, r.last())
        for (i in 9..14) assertEquals(Redactor.MASK, r[5 + i - 5])
        val safe = Redactor.safePayload(f)
        assertEquals(1, safe[0]); assertNull(safe[4]); assertNull(safe[9]); assertEquals(5, safe[10])
    }

    @Test fun masksCodeRange() {
        val f = FrameCodec.decode(FrameCodec.encode(0xAA, 0xD2, intArrayOf(0x00, 0x10, 0x31, 0x32, 0x33)))
        assertEquals("46 64 AA 05 D2 00 10 ** ** ** **", Redactor.redactedHex(f))
    }

    @Test fun genuine0x2AIsNotShownAsMasked() {
        val f = FrameCodec.decode(FrameCodec.encode(0xAA, 0x24, intArrayOf(0x2A)))
        assertFalse(Redactor.isRedacted(f))
        assertTrue(Redactor.redactedHex(f).contains("2A"))
    }

    @Test fun badChecksumMasksWholePayload() {
        val raw = FrameCodec.encode(0xAA, 0x24, intArrayOf(0x57, 0x30)).also { it[it.size - 1] = it.last() xor 0xFF }
        val f = FrameCodec.decode(raw)
        assertEquals("46 64 AA 02 24 ** ** **", Redactor.redactedHex(f))
        assertTrue(Redactor.safePayload(f).all { it == null })
    }

    @Test fun readRequestsAreNotMasked() {
        val f = FrameCodec.decode(FrameCodec.readRequest(0x1C, 0x26))
        assertEquals("46 64 55 26 1C 4D", Redactor.redactedHex(f))
    }

    @Test fun logAndSnapshotNeverHoldClosedBytes() {
        val log = FrameLog()
        val f = FrameCodec.decode(FrameCodec.encode(0xAA, 0x08, intArrayOf(0x77, 0xDE, 0xAD)))
        log.rx(f)
        val text = log.export(includeSteps = true)
        assertFalse(text.contains("DE")); assertFalse(text.contains("AD "))
        assertTrue(text.contains("46 64 AA 03 08 77 ** ** **"))
        val s = Snapshot().with(0x08, Redactor.safePayload(f), 0)
        assertEquals(0x77, s.u8(0x08)); assertNull(s.u8(0x09)); assertNull(s.u8(0x0A))
        // Even raw values are refused by the snapshot.
        val s2 = Snapshot().with(0xD4, listOf(0x31, 0x32), 0)
        assertNull(s2.u8(0xD4)); assertNull(s2.u8(0xD5))
    }
}
