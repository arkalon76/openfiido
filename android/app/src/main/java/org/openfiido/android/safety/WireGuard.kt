package org.openfiido.android.safety

import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.Commands
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.FrameReassembler
import org.openfiido.android.protocol.Hex
import org.openfiido.android.protocol.WriteOp

/**
 * The transport's own floor, independent of everything above it.
 *
 * - It reassembles the notifications itself and keeps, for every byte of the status block
 *   (0x1C-0x41, which holds all the registers a read-modify-write depends on), the last value
 *   the bike sent and when. It records them only from a status-block reply while the last read
 *   request sent was a status-block request that has not been answered yet, so a reply of
 *   another shape (a late one-byte reply, a sweep block) never changes the record.
 * - A write passes only if [SafetyFloors.checkOutgoing] passes, its (type, addr) is in
 *   [Commands.ALL] or is one of the three mode-switch registers (type AA), and it carries its
 *   one-use [WritePermit].
 * - Without a grant the value must be one the command can produce: its fixed value, a value
 *   in its parameter range, or for a read-modify-write exactly the recorded byte with only the
 *   command's bits changed.
 * - A write to a guarded register (0x27, 0x2B, 0x2C, 0x3C), and every read-modify-write, needs a
 *   recorded reply received after the transport's last write to that register and at most
 *   [freshMs] ago. [SafetyFloors.checkWrite] then runs on that recorded value through the
 *   permit, so a caller's wrong or forged "before" cannot get a restricted change past it.
 * - Without a grant, a write never sets 0x27 bit 5 or 0x2C bit 7 differently from the last
 *   value the transport itself wrote to that register on this link, whatever the record says.
 */
class WireGuard(
    /** Monotonic: a phone clock change never makes an old reply look fresh. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val freshMs: Long = 1000,
) {
    private class Seen(val value: Int, val atMs: Long, val seq: Long)

    private val lock = Any()
    private val reassembler = FrameReassembler()
    private var seq = 0L
    private val seen = HashMap<Int, Seen>()
    private val lastWriteSeq = HashMap<Int, Long>()
    private val lastWritten = HashMap<Int, Int>()
    /** A status-block request was sent and no status-block reply has been recorded for it yet. */
    private var statusAsked = false
    /** The last write that passed [check] and has not been handed to the radio yet. */
    private class Pending(val bytes: ByteArray, val address: Int, val seq: Long, val value: Int)
    private var pending: Pending? = null

    /** Every notification chunk, as received from the radio. */
    fun ingest(chunk: ByteArray) {
        synchronized(lock) {
            val now = clock()
            val out = reassembler.ingest(chunk, now)
            for (f in out.frames) {
                if (!f.checksumOk || f.type != FrameCodec.TYPE_REPLY || f.payload.size != f.count) continue
                if (f.address != STATUS.address || f.count != STATUS.count || !statusAsked) continue
                statusAsked = false
                val s = ++seq
                for (i in 0 until f.count) seen[f.address + i] = Seen(f.payload[i], now, s)
            }
        }
    }

    /** The link went down: forget everything. */
    fun reset() {
        synchronized(lock) {
            reassembler.reset()
            seen.clear()
            lastWriteSeq.clear()
            lastWritten.clear()
            statusAsked = false
        }
    }

    /** Checks [bytes] right before they are sent; returns the exact copy to send. */
    fun check(bytes: ByteArray, permit: WritePermit?): ByteArray {
        val copy = bytes.copyOf()
        val ints = IntArray(copy.size) { copy[it].toInt() and 0xFF }
        SafetyFloors.checkOutgoing(ints)
        val f = FrameCodec.decode(ints)
        if (f.type == FrameCodec.TYPE_READ) {
            synchronized(lock) { statusAsked = f.address == STATUS.address && f.count == STATUS.count }
            return copy
        }
        if (!isAllowed(f.type, f.address)) {
            throw SafetyException("write ${Hex.byte(f.type)} to ${Hex.address(f.address)} is not a documented command")
        }
        if (permit == null) throw SafetyException("write to ${Hex.address(f.address)} without a permit")
        val value = f.payload[0]
        synchronized(lock) {
            val needsRecord = f.address in SafetyFloors.GUARDED_WRITES || isRmw(f.type, f.address)
            val rec: Int? = if (needsRecord) {
                val s = seen[f.address] ?: throw SafetyException("no reply for ${Hex.address(f.address)} seen before the write")
                if (s.seq <= (lastWriteSeq[f.address] ?: 0L)) {
                    throw SafetyException("no reply for ${Hex.address(f.address)} since the last write to it")
                }
                if (clock() - s.atMs > freshMs) throw SafetyException("the last reply for ${Hex.address(f.address)} is too old")
                s.value
            } else null
            if (!permit.hasGrant) {
                checkCommandValue(f.type, f.address, value, rec)
                STICKY[f.address]?.let { mask ->
                    val last = lastWritten[f.address]
                    if (last != null && (last xor value) and mask != 0) {
                        throw SafetyException("${Hex.address(f.address)}: the write would change a limit bit this link last wrote")
                    }
                }
            }
            permit.authorize(f.type, f.address, value, rec)
            pending = Pending(copy, f.address, seq, value)
        }
        return copy
    }

    /**
     * The radio accepted [sent], the exact copy [check] returned. Only now does the write count
     * (a new reply is needed before the next write to it; the sticky bits follow it). A write
     * the radio refused leaves both as they were.
     */
    fun accepted(sent: ByteArray) {
        synchronized(lock) {
            val p = pending
            if (p == null || p.bytes !== sent) return
            pending = null
            lastWriteSeq[p.address] = p.seq
            lastWritten[p.address] = p.value
        }
    }

    companion object {
        private val STATUS = Blocks.STATUS
        private val MODE_REGISTERS = setOf(SafetyFloors.REG_STATE, SafetyFloors.REG_FLAGS_2C, SafetyFloors.REG_SPEED_LIMIT)
        /** Limit bits a write without a grant never changes against the transport's own last write. */
        private val STICKY = mapOf(SafetyFloors.REG_STATE to SafetyFloors.BIT_LIMIT_FLAG, SafetyFloors.REG_FLAGS_2C to SafetyFloors.BIT_6KMH)
        private val ALLOWED: Set<Int> by lazy {
            Commands.ALL.map { key(it.type, it.address) }.toSet() + MODE_REGISTERS.map { key(FrameCodec.TYPE_WRITE_L0, it) }
        }

        private fun key(type: Int, address: Int) = (type shl 8) or address

        /** (type, addr) of a documented command, or AA to one of the mode-switch registers. */
        fun isAllowed(type: Int, address: Int): Boolean = key(type, address) in ALLOWED

        private fun isRmw(type: Int, address: Int) =
            Commands.ALL.any { it.type == type && it.address == address && it.op is WriteOp.Rmw }

        /**
         * [value] must be what one of the commands for (type, addr) produces: its fixed value, a
         * value in its range, or [recorded] with only its bits changed.
         */
        internal fun checkCommandValue(type: Int, address: Int, value: Int, recorded: Int?) {
            val cmds = Commands.ALL.filter { it.type == type && it.address == address }
            val ok = cmds.any { c ->
                when (val op = c.op) {
                    is WriteOp.Fixed -> value == op.value
                    is WriteOp.Param -> value in op.min..op.max
                    is WriteOp.Rmw -> recorded != null && value == op.apply(recorded)
                }
            }
            if (!ok) throw SafetyException("${Hex.byte(value)} to ${Hex.address(address)} is not what a documented command sends")
        }
    }
}
