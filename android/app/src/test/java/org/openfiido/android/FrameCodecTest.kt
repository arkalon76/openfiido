package org.openfiido.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.FrameException
import org.openfiido.android.protocol.FrameReassembler
import org.openfiido.android.protocol.Hex

class FrameCodecTest {
    private fun hex(s: String) = s.split(" ").map { it.toInt(16) }.toIntArray()

    @Test fun readRequestMatchesDocumentedBytes() {
        assertEquals("46 64 55 26 1C 4D", Hex.string(FrameCodec.readRequest(0x1C, 0x26)))
    }

    @Test fun writeFrameMatchesDocumentedExamples() {
        assertEquals("46 64 AA 01 26 03 AC", Hex.string(FrameCodec.writeFrame(0xAA, 0x26, 3)))
        assertEquals("46 64 FF 01 25 30 C9", Hex.string(FrameCodec.writeFrame(0xFF, 0x25, 0x30)))
        assertEquals("46 64 AA 01 27 A8 06", Hex.string(FrameCodec.writeFrame(0xAA, 0x27, 0xA8)))
    }

    @Test fun checksumIsXorOfAllPrecedingBytes() {
        val f = FrameCodec.encode(0xAA, 0x24, intArrayOf(0x57, 0x30))
        assertEquals(FrameCodec.xor(f, 0, f.size - 1), f.last())
        var x = 0
        for (i in 0 until f.size - 1) x = x xor f[i]
        assertEquals(x, f.last())
    }

    @Test fun decodeRoundTripAndBadChecksum() {
        val good = FrameCodec.decode(hex("46 64 AA 02 24 57 30 C9"))
        assertTrue(good.checksumOk)
        assertEquals(0x24, good.address)
        assertArrayEquals(intArrayOf(0x57, 0x30), good.payload)
        val bad = FrameCodec.decode(hex("46 64 AA 02 24 57 30 C8"))
        assertFalse(bad.checksumOk)
    }

    @Test(expected = FrameException::class) fun decodeRejectsBadHeader() {
        FrameCodec.decode(hex("47 64 55 01 26 74"))
    }

    @Test(expected = FrameException::class) fun decodeRejectsTrailingBytes() {
        FrameCodec.decode(hex("46 64 55 01 26 74 00"))
    }

    @Test fun readRequestHasNoPayload() {
        assertEquals(6, FrameCodec.readRequest(0x60, 0x0D).size)
        assertEquals(6, FrameCodec.frameLength(0x55, 0x0D))
        assertEquals(19, FrameCodec.frameLength(0xAA, 0x0D))
    }

    // ---- reassembly ----

    @Test fun reassemblesFrameSplitAcrossTwentyByteChunks() {
        val payload = IntArray(0x26) { it }
        val frame = FrameCodec.encode(0xAA, 0x1C, payload)
        assertEquals(44, frame.size)
        val r = FrameReassembler()
        val chunks = frame.toList().chunked(20)
        assertEquals(3, chunks.size)
        val outs = chunks.mapIndexed { i, c -> r.ingest(c.toIntArray(), 1000L + i) }
        assertTrue(outs[0].frames.isEmpty()); assertTrue(outs[1].frames.isEmpty())
        assertEquals(1, outs[2].frames.size)
        val f = outs[2].frames[0]
        assertTrue(f.checksumOk)
        assertArrayEquals(payload, f.payload)
        assertEquals(0, r.pendingByteCount)
    }

    @Test fun twoFramesInOneChunkAndGarbageBetween() {
        val a = FrameCodec.encode(0xAA, 0x26, intArrayOf(3))
        val b = FrameCodec.encode(0xAA, 0x27, intArrayOf(0xA0))
        val chunk = a + intArrayOf(0x00, 0x13) + b
        val out = FrameReassembler().ingest(chunk, 0)
        assertEquals(2, out.frames.size)
        assertEquals(0x27, out.frames[1].address)
        assertEquals(listOf(2), out.dropped)
    }

    @Test fun staleHalfFrameIsDropped() {
        val r = FrameReassembler(staleAfterMs = 2000)
        val f = FrameCodec.encode(0xAA, 0x1C, IntArray(0x26))
        r.ingest(f.copyOfRange(0, 20), 0)
        val out = r.ingest(f.copyOfRange(20, f.size), 5000)
        assertTrue(out.frames.isEmpty())
        assertEquals(20, out.dropped.first())
    }

    @Test fun headerByteInsideGarbageResyncs() {
        val f = FrameCodec.encode(0xAA, 0x24, intArrayOf(80))
        val out = FrameReassembler().ingest(intArrayOf(0x46, 0x46) + f.copyOfRange(1, f.size), 0)
        assertEquals(1, out.frames.size)
    }
}
