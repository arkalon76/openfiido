package org.openfiido.android.protocol

/**
 * One `46 64 <type> <n> <addr> <data...> <xor>` frame. Bytes are kept as Ints 0..255.
 *
 * Port of FiidoKit's FrameCodec.swift. A read request (type 0x55) carries no data:
 * `n` is the number of bytes requested.
 */
class FiidoFrame(
    val type: Int,
    val count: Int,
    val address: Int,
    val payload: IntArray,
    val checksum: Int,
    val bytes: IntArray,
    val checksumOk: Boolean,
) {
    val hex: String get() = Hex.string(bytes)
    val isRead: Boolean get() = type == FrameCodec.TYPE_READ
}

class FrameException(message: String) : Exception(message)

object FrameCodec {
    val HEADER = intArrayOf(0x46, 0x64)
    const val TYPE_READ = 0x55
    const val TYPE_REPLY = 0xAA
    const val TYPE_WRITE_L0 = 0xAA
    const val TYPE_WRITE_J0 = 0xFF

    /** Header + type + n + addr. */
    const val HEADER_LENGTH = 5

    fun xor(bytes: IntArray, from: Int = 0, to: Int = bytes.size): Int {
        var x = 0
        for (i in from until to) x = x xor (bytes[i] and 0xFF)
        return x
    }

    fun encode(type: Int, address: Int, payload: IntArray = IntArray(0), count: Int = payload.size): IntArray {
        val out = IntArray(HEADER_LENGTH + payload.size + 1)
        out[0] = HEADER[0]; out[1] = HEADER[1]
        out[2] = type and 0xFF
        out[3] = count and 0xFF
        out[4] = address and 0xFF
        for (i in payload.indices) out[HEADER_LENGTH + i] = payload[i] and 0xFF
        out[out.size - 1] = xor(out, 0, out.size - 1)
        return out
    }

    /** The documented read request: `46 64 55 <n> <addr> <xor>`. */
    fun readRequest(address: Int, count: Int): IntArray = encode(TYPE_READ, address, IntArray(0), count)

    /** A one-byte write: `46 64 <AA|FF> 01 <addr> <value> <xor>`. */
    fun writeFrame(type: Int, address: Int, value: Int): IntArray = encode(type, address, intArrayOf(value and 0xFF))

    fun frameLength(type: Int, count: Int): Int = HEADER_LENGTH + (if (type == TYPE_READ) 0 else count) + 1

    fun decode(bytes: IntArray): FiidoFrame {
        if (bytes.size < HEADER_LENGTH + 1) throw FrameException("frame too short")
        if (bytes[0] != HEADER[0] || bytes[1] != HEADER[1]) throw FrameException("bad header")
        val type = bytes[2]; val count = bytes[3]; val addr = bytes[4]
        val want = frameLength(type, count)
        if (bytes.size < want) throw FrameException("payload length")
        if (bytes.size > want) throw FrameException("${bytes.size - want} trailing bytes")
        val payload = bytes.copyOfRange(HEADER_LENGTH, want - 1)
        val sum = bytes[want - 1]
        return FiidoFrame(type, count, addr, payload, sum, bytes.copyOf(), xor(bytes, 0, want - 1) == sum)
    }
}

/**
 * Reassembles notifications split across chunks (20 bytes at the default MTU).
 *
 * Byte by byte: find `46 64`, read type and n, wait for the rest. A header is dropped at once
 * unless the type is 55, AA or FF and n is 1..0x35. A frame that completes but does not
 * decode or has a bad checksum is dropped one byte at a time: the scan starts again at its
 * second byte, so a bogus length cannot swallow the good frames behind it. Complete frames
 * come out raw (redact before logging). Bytes that never formed a frame are reported by size
 * only, because a chunk can carry part of a sensitive register.
 *
 * Each chunk can carry a [tag] (the caller's chunk number); [Output.starts] gives, for each
 * frame, the tag of the chunk its first byte arrived in.
 */
class FrameReassembler(private val staleAfterMs: Long = 2000, private val maxGarbage: Int = 512) {
    class Output(val chunkSize: Int, val frames: List<FiidoFrame>, val dropped: List<Int>, val starts: List<Long>)

    private val buf = ArrayList<Int>(64)
    private val tags = ArrayList<Long>(64)
    private var garbage = 0
    private var lastByteAt = Long.MIN_VALUE / 2

    val pendingByteCount: Int get() = buf.size

    fun reset() {
        buf.clear(); tags.clear(); garbage = 0
    }

    fun ingest(chunk: ByteArray, nowMs: Long, tag: Long = 0): Output =
        ingest(IntArray(chunk.size) { chunk[it].toInt() and 0xFF }, nowMs, tag)

    fun ingest(chunk: IntArray, nowMs: Long, tag: Long = 0): Output {
        val frames = ArrayList<FiidoFrame>()
        val starts = ArrayList<Long>()
        val dropped = ArrayList<Int>()
        if (buf.isNotEmpty() && nowMs - lastByteAt > staleAfterMs) {
            dropped += buf.size
            buf.clear(); tags.clear()
        }
        lastByteAt = nowMs
        for (raw in chunk) {
            feed(raw and 0xFF, tag, frames, starts)
            if (garbage > maxGarbage) {
                dropped += garbage; garbage = 0
            }
        }
        if (garbage > 0 && buf.isEmpty()) {
            dropped += garbage; garbage = 0
        }
        return Output(chunk.size, frames, dropped, starts)
    }

    private fun feed(b: Int, tag: Long, frames: MutableList<FiidoFrame>, starts: MutableList<Long>) {
        val h = FrameCodec.HEADER
        if (buf.size < h.size) {
            if (b == h[buf.size]) {
                buf += b; tags += tag
            } else if (b == h[0]) {
                garbage += buf.size
                buf.clear(); tags.clear()
                buf += b; tags += tag
            } else {
                garbage += buf.size + 1
                buf.clear(); tags.clear()
            }
            return
        }
        buf += b; tags += tag
        when (buf.size) {
            3 -> if (b !in VALID_TYPES) return resync(frames, starts)
            4 -> if (b < 1 || b > MAX_COUNT) return resync(frames, starts)
        }
        if (buf.size >= FrameCodec.HEADER_LENGTH && buf.size == FrameCodec.frameLength(buf[2], buf[3])) {
            val f = try { FrameCodec.decode(buf.toIntArray()) } catch (_: FrameException) { null }
            if (f != null && f.checksumOk) {
                frames += f; starts += tags[0]
                buf.clear(); tags.clear()
            } else {
                resync(frames, starts)
            }
        }
    }

    /** Drops the first buffered byte and scans the rest again for the next `46 64`. */
    private fun resync(frames: MutableList<FiidoFrame>, starts: MutableList<Long>) {
        val rest = buf.drop(1)
        val restTags = tags.drop(1)
        garbage += 1
        buf.clear(); tags.clear()
        for (i in rest.indices) feed(rest[i], restTags[i], frames, starts)
    }

    companion object {
        val VALID_TYPES = setOf(FrameCodec.TYPE_READ, FrameCodec.TYPE_REPLY, FrameCodec.TYPE_WRITE_J0)
        const val MAX_COUNT = 0x35
    }
}

object Hex {
    fun byte(b: Int): String = String.format("%02X", b and 0xFF)
    fun string(bytes: IntArray): String = bytes.joinToString(" ") { byte(it) }
    fun address(a: Int): String = "0x" + byte(a)
    fun toBytes(ints: IntArray): ByteArray = ByteArray(ints.size) { ints[it].toByte() }
}
