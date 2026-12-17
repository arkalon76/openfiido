package org.openfiido.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.openfiido.android.engine.BikeClient
import org.openfiido.android.engine.BikeTransport
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.safety.WireGuard
import org.openfiido.android.safety.WritePermit

/**
 * A fake T2 that answers on another coroutine, like the real notify callback. Each reply
 * carries the register values at the time the request arrived, and is delivered after a delay
 * chosen per request by [plan] (null = dropped), so replies can be late, lost or out of order.
 */
class AsyncFakeBike(
    private val scope: CoroutineScope,
    initial: Map<Int, Int> = FakeBike.T2_DEFAULTS,
) : BikeTransport {
    val regs = IntArray(0x100).also { r -> initial.forEach { (a, v) -> r[a] = v } }
    val sent = ArrayList<IntArray>()
    val writes = ArrayList<Pair<Int, Int>>()
    val ignoreWritesTo = HashSet<Int>()

    /** Default delay for a reply. */
    var replyDelayMs: Long = 5
    /** Per read: (address, count, read number from 0) -> delay in ms, null to drop it, or [HOLD]. */
    var plan: ((address: Int, count: Int, n: Int) -> Long?)? = null
    /** While set, the bike answers nothing (out of range, Bluetooth off). */
    var silent = false
    /** Called when a read request arrives, before its values are taken. */
    var onRead: ((address: Int) -> Unit)? = null
    /** When set, every reply is delivered a second time this many ms after the first. */
    var duplicateAfterMs: Long? = null
    /** Called after each write, for scripted bike behaviour. */
    var afterWrite: ((address: Int, value: Int) -> Unit)? = null

    /** Replies held back by [HOLD], oldest first, with the values of when they were asked. */
    val held = ArrayList<ByteArray>()

    /** Delivers the oldest held reply now (a reply that comes back very late). */
    fun releaseOneHeld() {
        val r = synchronized(this) { if (held.isEmpty()) null else held.removeAt(0) } ?: return
        deliver(r)
    }

    private fun deliver(reply: ByteArray) {
        for (chunk in reply.toList().chunked(20)) notify(ByteArray(chunk.size) { chunk[it] })
    }

    private var reads = 0
    lateinit var client: BikeClient

    /** The transport's own floor, fed with every notification like AndroidBleTransport. */
    val wire = WireGuard()

    /** Delivers one notification chunk the way the radio does (guard first, then client). */
    fun notify(chunk: ByteArray) {
        wire.ingest(chunk)
        client.onNotification(chunk)
    }

    override suspend fun write(bytes: ByteArray, permit: WritePermit?) {
        val checked = wire.check(bytes, permit).also { wire.accepted(it) } // same last-line check as AndroidBleTransport
        val ints = IntArray(checked.size) { checked[it].toInt() and 0xFF }
        val f = FrameCodec.decode(ints)
        synchronized(this) { sent += f.bytes }
        if (f.type == FrameCodec.TYPE_READ) {
            val n = reads++
            onRead?.invoke(f.address)
            if (silent) return
            val d = plan?.invoke(f.address, f.count, n) ?: if (plan == null) replyDelayMs else return
            val payload = IntArray(f.count) { regs[f.address + it] }
            val reply = FrameCodec.encode(FrameCodec.TYPE_REPLY, f.address, payload)
            if (d == HOLD) {
                synchronized(this) { held += ByteArray(reply.size) { reply[it].toByte() } }
                return
            }
            scope.launch {
                delay(d)
                for (chunk in reply.toList().chunked(20)) {
                    notify(ByteArray(chunk.size) { chunk[it].toByte() })
                }
                duplicateAfterMs?.let { again ->
                    delay(again)
                    for (chunk in reply.toList().chunked(20)) {
                        notify(ByteArray(chunk.size) { chunk[it].toByte() })
                    }
                }
            }
        } else {
            if (silent) return
            val v = f.payload[0]
            synchronized(this) { writes += f.address to v }
            if (f.address !in ignoreWritesTo) regs[f.address] = v
            afterWrite?.invoke(f.address, v)
        }
    }
}

/** [AsyncFakeBike.plan] value: keep the reply until [AsyncFakeBike.releaseOneHeld]. */
const val HOLD = -1L

fun asyncClient(bike: AsyncFakeBike, timeoutMs: Long = 200): BikeClient {
    val c = BikeClient(bike, FrameLog())
    c.settleMs = 0
    c.readTimeoutMs = timeoutMs
    c.dupWindowMs = 10
    bike.client = c
    return c
}
