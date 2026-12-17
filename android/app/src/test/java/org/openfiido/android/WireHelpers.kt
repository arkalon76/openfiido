package org.openfiido.android

import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.Hex
import org.openfiido.android.safety.WireGuard

/** Status-block frames for WireGuard tests. */
object StatusFrames {
    private val S = Blocks.STATUS

    fun request(): ByteArray = Hex.toBytes(FrameCodec.readRequest(S.address, S.count))

    /** A status-block reply with T2 defaults and [over] on top. */
    fun reply(over: Map<Int, Int> = emptyMap()): ByteArray {
        val regs = FakeBike.T2_DEFAULTS + over
        return Hex.toBytes(FrameCodec.encode(FrameCodec.TYPE_REPLY, S.address, IntArray(S.count) { regs[S.address + it] ?: 0 }))
    }
}

/** The transport sends a status-block request and receives its reply. */
fun WireGuard.seeStatus(vararg over: Pair<Int, Int>) {
    check(StatusFrames.request(), null)
    ingest(StatusFrames.reply(over.toMap()))
}

/** [WireGuard.check] and then the radio accepts the frame. */
fun WireGuard.send(bytes: ByteArray, permit: org.openfiido.android.safety.WritePermit?): ByteArray =
    check(bytes, permit).also { accepted(it) }
