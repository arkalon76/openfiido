package org.openfiido.android

import org.openfiido.android.engine.BikeClient
import org.openfiido.android.engine.BikeTransport
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.safety.WireGuard
import org.openfiido.android.safety.WritePermit

/**
 * A fake T2 behind the transport: answers reads from [regs] (split into 20-byte chunks like
 * the real notify characteristic) and applies one-byte writes.
 */
class FakeBike(initial: Map<Int, Int> = T2_DEFAULTS) : BikeTransport {
    val regs = IntArray(0x100).also { r -> initial.forEach { (a, v) -> r[a] = v } }
    val sent = ArrayList<IntArray>()
    val writes = ArrayList<Pair<Int, Int>>()

    /** Registers whose writes the bike silently ignores. */
    val ignoreWritesTo = HashSet<Int>()
    /** When set, the bike stops answering reads. */
    var dropReplies = false
    /** Called before answering a read, e.g. to inject a late reply. */
    var beforeReply: (() -> Unit)? = null
    /** Called after each write, for scripted failures. */
    var afterWrite: ((address: Int, value: Int) -> Unit)? = null

    lateinit var client: BikeClient

    /** The transport's own floor, fed with every notification like AndroidBleTransport. */
    val wire = WireGuard()

    /** Delivers one notification chunk the way the radio does (guard first, then client). */
    fun notify(chunk: ByteArray) {
        wire.ingest(chunk)
        client.onNotification(chunk)
    }

    override suspend fun write(bytes: ByteArray, permit: WritePermit?) {
        // Same last-line check as AndroidBleTransport.write.
        val checked = wire.check(bytes, permit).also { wire.accepted(it) }
        val ints = IntArray(checked.size) { checked[it].toInt() and 0xFF }
        val f = FrameCodec.decode(ints)
        sent += f.bytes
        when (f.type) {
            FrameCodec.TYPE_READ -> {
                if (dropReplies) return
                beforeReply?.also { beforeReply = null }?.invoke()
                val payload = IntArray(f.count) { regs[f.address + it] }
                val reply = FrameCodec.encode(FrameCodec.TYPE_REPLY, f.address, payload)
                for (chunk in reply.toList().chunked(20)) {
                    notify(ByteArray(chunk.size) { chunk[it].toByte() })
                }
            }
            else -> {
                val v = f.payload[0]
                writes += f.address to v
                if (f.address !in ignoreWritesTo) regs[f.address] = v
                afterWrite?.invoke(f.address, v)
            }
        }
    }

    companion object {
        /** Legal T2 as read: 0x27 = A0 (power, limit flag), 0x2C bit 7 set, 0x3C = 6. */
        val T2_DEFAULTS = mapOf(
            0x22 to 0x00, 0x23 to 0x00, 0x24 to 87, 0x25 to 0x30, 0x26 to 2, 0x27 to 0xA0,
            0x28 to 0x40, 0x2B to 0x40, 0x2C to 0xC0, 0x38 to 0x01, 0x3C to 6,
            0x09 to 0xDE, 0x0A to 0xAD, 0xD4 to 0x31, 0xD5 to 0x32,
        )
    }
}

fun fakeClient(bike: FakeBike = FakeBike()): Pair<BikeClient, FakeBike> {
    val c = BikeClient(bike, FrameLog())
    c.settleMs = 0
    c.readTimeoutMs = 200
    c.dupWindowMs = 0
    bike.client = c
    return c to bike
}
