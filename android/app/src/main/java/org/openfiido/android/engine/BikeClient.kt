package org.openfiido.android.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.FiidoFrame
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.FrameReassembler
import org.openfiido.android.protocol.Hex
import org.openfiido.android.protocol.ReadBlock
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.protocol.WriteCommand
import org.openfiido.android.restricted.RestrictedGrant
import org.openfiido.android.safety.Redactor
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.SafetyFloors
import org.openfiido.android.safety.WritePermit

/** The link to the bike: write-without-response to ffe2, notifications from ffe1. */
interface BikeTransport {
    /**
     * Sends one frame; suspends until the GATT queue has taken it. [permit] is set for writes:
     * the transport checks the frame again on its own (WireGuard) and may use the permit once.
     */
    suspend fun write(bytes: ByteArray, permit: WritePermit? = null)
}

/** What one poll read did. */
enum class PollResult { ANSWERED, SKIPPED, TIMED_OUT, FAILED }

class ReadTimeoutException(val address: Int) : Exception("no reply for ${Hex.address(address)}")
class DisconnectedException : Exception("the bike disconnected")

/** What a read-back says about a write. */
enum class Outcome(val label: String) {
    TOOK_EFFECT("took effect"),
    UNCHANGED("unchanged"),
    DIFFERS("differs"),
    NO_READBACK("no read-back"),
    NOT_SENT("nothing to change"),
}

data class WriteResult(
    val label: String,
    val address: Int,
    val before: Int,
    val sent: Int?,
    val after: Int?,
    val outcome: Outcome,
) {
    fun describe(): String = buildString {
        append("$label: ${outcome.label}")
        append(" (${Hex.address(address)} ${Hex.byte(before)}")
        if (sent != null) append(" -> sent ${Hex.byte(sent)}")
        if (after != null) append(", reads ${Hex.byte(after)}")
        append(")")
    }
}

/**
 * Request/reply engine (port of BikeConnection.swift).
 *
 * - One register request on the wire at a time (a FIFO [Mutex]); the poller and user writes never interleave.
 * - A read `46 64 55 n addr` is answered by the first good `AA` frame with the same addr and n
 *   whose first byte arrived after the request was put on the wire.
 * - After a read of (addr, n) times out or is cancelled, that (addr, n) is quiet for [quietMs]:
 *   replies for it are dropped before they reach the snapshot. A poll of a quiet (addr, n) is
 *   skipped ([poll]); a user read or write of it waits, outside nothing but its own (addr, n).
 * - Every byte a write depends on that lies in the status block (0x1C-0x41: 0x25-0x28, 0x2B,
 *   0x2C, 0x38, 0x39, 0x3C) is read through the status block 0x1C+0x26, never as (addr, 1). The
 *   app sends no (addr, 1) read of those registers, so a reply to one (late, or not asked for)
 *   cannot stand in for the fresh read, and the transport (WireGuard) records them only from
 *   status-block replies to a status-block request.
 * - The fresh read before a write to 0x27, 0x2B, 0x2C or 0x3C is two status-block reads in a
 *   row that agree on that byte (up to [STABLE_TRIES] disagreements and [STABLE_TIMEOUTS] lost
 *   replies); otherwise the write is refused.
 *   Limit: a status-block reply later than the timeout plus the quiet period (3x the timeout by
 *   default) can still answer a later status-block read. The transport then still refuses any
 *   write without a grant whose 0x27 bit 5 or 0x2C bit 7 differs from what it last wrote there.
 * - A byte-identical reply received again within [dupWindowMs] of the first is a duplicate
 *   and is dropped. So that this never drops a real reply, a request is sent no sooner than
 *   [dupWindowMs] + 5 ms after the last reply.
 * - Every write: fresh read right before, [SafetyFloors.checkWrite], write, settle, read back.
 * - Every outgoing frame passes [SafetyFloors.checkOutgoing]; every frame is logged redacted.
 */
class BikeClient(
    private val transport: BikeTransport,
    val log: FrameLog,
    /** Wall clock: snapshot and last-reply stamps the UI compares with its own time. */
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Monotonic clock for all protocol timing (quiet periods, duplicate window, waits), so a
     * phone clock change can never stall the wire.
     */
    private val mono: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    var readTimeoutMs: Long = 1000
    var settleMs: Long = 300
    /** How long an (addr, n) stays quiet after a timeout. Null: twice [readTimeoutMs]. */
    var quietMs: Long? = null
    private val quietPeriodMs: Long get() = quietMs ?: (2 * readTimeoutMs)
    /** Identical replies this close together are one reply delivered twice. */
    var dupWindowMs: Long = 30

    /** [armedAt]: the chunk number when the request was armed; only later chunks can answer it. */
    private class Pending(val address: Int, val count: Int, val reply: CompletableDeferred<IntArray>, val armedAt: Long)

    private val mutex = Mutex()
    private val lock = Any()
    private var pending: Pending? = null
    /** key(addr, n) -> end of its quiet period ([mono] ms). */
    private val quietUntil = HashMap<Int, Long>()
    private val reassembler = FrameReassembler()
    /** Number of the last notification chunk received. */
    private var chunkNo = 0L
    private var lastReply: IntArray? = null
    private var lastReplyAt = Long.MIN_VALUE / 2

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot

    private val _lastRxMs = MutableStateFlow(0L)
    val lastRxMs: StateFlow<Long> = _lastRxMs

    /** Called by the transport for every notification chunk from ffe1. */
    fun onNotification(chunk: ByteArray) {
        val out = synchronized(lock) { reassembler.ingest(chunk, mono(), ++chunkNo) }
        for (d in out.dropped) log.info("rx dropped $d bytes")
        out.frames.forEachIndexed { i, f -> deliver(f, out.starts[i]) }
    }

    private fun deliver(f: FiidoFrame, startChunk: Long) {
        val now = mono()
        val wall = clock()
        val isReply = f.checksumOk && f.type == FrameCodec.TYPE_REPLY && f.payload.size == f.count
        if (!isReply) { log.rx(f); return }
        val safe = Redactor.safePayload(f)
        // One critical section: duplicate check, quiet check, snapshot update and matching, so
        // linkDown (same lock) can never be overtaken by a reply that was already in here.
        var late = false
        val dup: Boolean
        val target: Pending?
        synchronized(lock) {
            dup = lastReply?.contentEquals(f.bytes) == true && now - lastReplyAt < dupWindowMs
            if (dup) {
                target = null
            } else {
                lastReply = f.bytes; lastReplyAt = now
                val q = quietUntil[key(f.address, f.count)]
                val p = pending
                if (q != null && now < q) {
                    late = true
                    target = null
                } else {
                    _lastRxMs.value = wall
                    _snapshot.value = _snapshot.value.with(f.address, safe, wall)
                    target = if (p != null && p.address == f.address && p.count == f.count && startChunk > p.armedAt) {
                        pending = null; p
                    } else null
                }
            }
        }
        if (dup) {
            log.info("duplicate reply ${Hex.address(f.address)}+${f.count} dropped")
            return
        }
        log.rx(f)
        if (late) {
            log.info("late reply ${Hex.address(f.address)}+${f.count} dropped (quiet)")
            return
        }
        target?.reply?.complete(IntArray(safe.size) { safe[it] ?: Redactor.MASK })
    }

    /**
     * The link went down: fail the pending read, forget partial frames, and clear the snapshot
     * and the last-reply time so the UI shows nothing old (speed, light, the dot) until fresh
     * replies arrive. Atomic with [deliver].
     */
    fun linkDown() {
        val p = synchronized(lock) {
            reassembler.reset()
            quietUntil.clear()
            lastReply = null
            lastReplyAt = Long.MIN_VALUE / 2
            _snapshot.value = Snapshot()
            _lastRxMs.value = 0L
            pending.also { pending = null }
        }
        p?.reply?.completeExceptionally(DisconnectedException())
    }

    // ---- public API ----

    suspend fun read(address: Int, count: Int): IntArray = mutex.withLock { performRead(address, count) }

    suspend fun read(block: ReadBlock): IntArray = read(block.address, block.count)

    /**
     * One poll read. While its (addr, n) is quiet it is skipped at once, so the poller never
     * waits out a quiet period while holding the wire.
     */
    suspend fun poll(block: ReadBlock): PollResult = mutex.withLock {
        val quiet = synchronized(lock) { quietUntil[key(block.address, block.count)]?.let { mono() < it } == true }
        if (quiet) return@withLock PollResult.SKIPPED
        try {
            performRead(block.address, block.count)
            PollResult.ANSWERED
        } catch (e: CancellationException) {
            throw e
        } catch (e: ReadTimeoutException) {
            PollResult.TIMED_OUT
        } catch (e: Exception) {
            PollResult.FAILED
        }
    }

    /** A documented write from the normal UI. Restricted effects are always refused here. */
    suspend fun run(cmd: WriteCommand, arg: Int? = null): WriteResult =
        exclusive { write(cmd.type, cmd.address, cmd.label, null) { cmd.op.apply(it, arg) } }

    /** Like [run], computing the byte from the fresh value (null = nothing to change). */
    suspend fun runCompute(cmd: WriteCommand, compute: (Int) -> Int?): WriteResult =
        exclusive { write(cmd.type, cmd.address, cmd.label, null, compute = compute) }

    /** Runs [block] while holding the wire, so a multi-step sequence is not interleaved. */
    suspend fun <T> exclusive(block: suspend Ops.() -> T): T = mutex.withLock { Ops().block() }

    inner class Ops {
        suspend fun read(address: Int, count: Int): IntArray = performRead(address, count)
        /** One fresh byte; a register in the status block is read through the status block. */
        suspend fun readByte(address: Int): Int = freshByte(address)

        /** Write frames this hold of the wire has handed to the transport. */
        var writesSent: Int = 0
            private set

        /** Two reads in a row that agree; throws [SafetyException] after [STABLE_TRIES] tries that do not. */
        suspend fun readStable(address: Int): Int = stableRead(address)

        /**
         * read -> modify -> write -> read back. [compute] gets the byte from a fresh read made
         * right before the write. [grant] is only ever non-null inside ModeSwitch.
         */
        suspend fun write(
            type: Int,
            address: Int,
            label: String,
            grant: RestrictedGrant?,
            settle: Long = settleMs,
            compute: (Int) -> Int?,
        ): WriteResult {
            val before = if (address in SafetyFloors.GUARDED_WRITES) stableRead(address) else freshByte(address)
            val after = compute(before)
                ?: return WriteResult(label, address, before, null, before, Outcome.NOT_SENT)
            try {
                SafetyFloors.checkWrite(type, address, before, after, grant)
            } catch (e: SafetyException) {
                log.error("refused $label: ${e.message}")
                throw e
            }
            sendFrame(FrameCodec.writeFrame(type, address, after), "write $label", WritePermit(type, address, before, after, grant))
            writesSent++
            delay(settle)
            val readBack = try {
                freshByte(address)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val outcome = when (readBack) {
                null -> Outcome.NO_READBACK
                after -> Outcome.TOOK_EFFECT
                before -> Outcome.UNCHANGED
                else -> Outcome.DIFFERS
            }
            val r = WriteResult(label, address, before, after, readBack, outcome)
            log.info(r.describe())
            return r
        }
    }

    // ---- internals (caller holds the mutex) ----

    private fun key(address: Int, count: Int) = (address shl 8) or count

    private fun inStatusBlock(address: Int) = address - Blocks.STATUS.address in 0 until Blocks.STATUS.count

    /** [address] from a status-block read if it lies there, else a one-byte read. */
    private suspend fun freshByte(address: Int): Int =
        if (inStatusBlock(address)) performRead(Blocks.STATUS.address, Blocks.STATUS.count)[address - Blocks.STATUS.address]
        else performRead(address, 1)[0]

    /** Two status-block reads in a row that agree on [address]. */
    private suspend fun stableRead(address: Int): Int {
        if (!inStatusBlock(address)) throw SafetyException("${Hex.address(address)} is not in the status block")
        var disagreements = 0
        var timeouts = 0
        suspend fun one(): Int? = try {
            freshByte(address)
        } catch (e: ReadTimeoutException) {
            if (++timeouts > STABLE_TIMEOUTS) throw e
            log.info("${Hex.address(address)} reply lost; reading again ($timeouts of $STABLE_TIMEOUTS)")
            null
        }
        while (true) {
            val a = one() ?: continue
            val b = one() ?: continue
            if (a == b) return a
            if (++disagreements >= STABLE_TRIES) break
            log.info("${Hex.address(address)} read ${Hex.byte(a)} then ${Hex.byte(b)}; reading again")
        }
        val msg = "${Hex.address(address)} did not read the same twice in $STABLE_TRIES tries"
        log.error("refused: $msg")
        throw SafetyException(msg)
    }

    private suspend fun performRead(address: Int, count: Int): IntArray {
        SafetyFloors.checkRead(address, count)
        val k = key(address, count)
        // Wait out the quiet period after a lost reply of this (addr, n) (only this one: the
        // poller skips quiet blocks instead), and keep requests apart from the last reply so the
        // duplicate filter never hits a real reply.
        val wait = synchronized(lock) {
            val now = mono()
            val q = quietUntil[k]
            if (q != null && now >= q) quietUntil.remove(k)
            maxOf((q ?: 0L) - now, lastReplyAt + dupWindowMs + 5 - now)
        }
        if (wait > 0) delay(wait)
        val reply = CompletableDeferred<IntArray>()
        val p = synchronized(lock) { Pending(address, count, reply, chunkNo).also { pending = it } }
        var answered = false
        try {
            sendFrame(FrameCodec.readRequest(address, count), "read ${Hex.address(address)}+$count")
            val got = withTimeoutOrNull(readTimeoutMs) { reply.await() }
            if (got != null) {
                answered = true
                return got
            }
            log.info("timeout ${Hex.address(address)}+$count")
            throw ReadTimeoutException(address)
        } finally {
            // Timed out, cancelled or failed to send: forget the request and keep its
            // (addr, n) quiet, so its late reply cannot answer the next read.
            if (!answered) synchronized(lock) {
                if (pending === p) pending = null
                quietUntil[k] = mono() + quietPeriodMs
            }
        }
    }

    companion object {
        const val STABLE_TRIES = 3
        const val STABLE_TIMEOUTS = 3
    }

    private suspend fun sendFrame(frame: IntArray, reason: String, permit: WritePermit? = null) {
        SafetyFloors.checkOutgoing(frame)
        log.tx(FrameCodec.decode(frame), reason)
        transport.write(Hex.toBytes(frame), permit)
    }
}
