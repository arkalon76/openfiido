package org.openfiido.android.restricted

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.openfiido.android.engine.BikeClient
import org.openfiido.android.engine.Outcome
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.Hex
import org.openfiido.android.safety.SafetyFloors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.openfiido.android.ble.BikeNames


/**
 * The owner's hidden switch, only in the restricted build. The only code that holds a
 * [RestrictedGrant]. Refuses to start while the bike moves ([isStopped]). It writes exactly
 * 0x2C bit 7, 0x3C and 0x27 bit 5, each as read -> modify -> write -> read back, under one
 * hold of the wire.
 *
 * Sequence from source B and docs/PROTOCOL.md §5. Not verified on the T2: every step is
 * logged (in neutral words) so the owner can check it on the bike.
 *
 * The bike is legal only when 0x27 bit 5 is set, 0x2C bit 7 is set and 0x3C is 6 or 25.
 * Anything else (including a half-finished switch) counts as not legal, so the next toggle
 * restores legal. Legal values are saved only from a fully legal bike, and a saved value is
 * never replaced by a less restrictive one.
 */
class ModeSwitch internal constructor(
    private val client: BikeClient,
    private val store: ModeStore,
    private val stepDelayMs: Long = 50,
    private val recheckDelayMs: Long = 250,
    private val verifyDelayMs: Long = 300,
    /** The connected bike's name, logged before every sequence. */
    private val bikeName: () -> String? = { null },
    /** True only when the bike reads 0 km/h; unknown speed counts as moving. */
    private val isStopped: () -> Boolean = { true },
) : ModeControl {
    private val running = MutableStateFlow(false)
    private val idleLock = Any()
    private val idleActions = ArrayList<() -> Unit>()
    private val log get() = client.log
    @Volatile private var token: RestrictedGrant? = null
    private val grant: RestrictedGrant get() = token ?: throw StepFailed("no grant (no sequence running)")
    /** Bumped when a sequence ends with the flag still set, so [watch] tries again. */
    private val incompleteEnds = MutableStateFlow(0)

    override val isRunning: Boolean get() = running.value

    private fun name(): String = BikeNames.clean(bikeName()) ?: "(unknown)"

    private class StepFailed(msg: String) : Exception(msg)

    /** Runs [action] now, or right after the running sequence ends (used to defer Disconnect). */
    override fun runWhenIdle(action: () -> Unit) {
        synchronized(idleLock) {
            if (running.value) {
                idleActions += action
                return
            }
        }
        action()
    }

    private fun begin(): Boolean = synchronized(idleLock) {
        running.compareAndSet(false, true).also { if (it) token = RestrictedGrant.issue() }
    }

    private fun end() {
        token?.let { RestrictedGrant.revoke(it) }
        token = null
        if (store.incomplete) incompleteEnds.value++
        val actions = synchronized(idleLock) {
            running.value = false
            idleActions.toList().also { idleActions.clear() }
        }
        for (a in actions) a()
    }

    /** Waits until no sequence runs, then starts one. */
    private suspend fun beginWhenIdle() {
        while (true) {
            running.first { !it }
            if (begin()) return
        }
    }

    /**
     * The hidden gesture. A fully legal bike goes to seq A (saved values first); anything else
     * goes to seq B. If seq A fails or the caller is cancelled during it, seq B runs to the end
     * without cancellation. Seq B itself always runs to the end.
     */
    override suspend fun toggle(): ModeResult {
        if (!isStopped()) {
            log.step("seq refused: the bike is moving or its speed is unknown")
            return ModeResult.FAILED
        }
        if (!begin()) return ModeResult.FAILED
        try {
            log.step("seq start, bike ${name()}")
            return client.exclusive {
                val ops = this
                val (st, f2c, lim) = readState(ops) ?: return@exclusive ModeResult.FAILED
                if (isFullyLegal(st, f2c, lim)) {
                    saveLegal(SavedLegal(lim, true, true))
                    markIncomplete()
                    try {
                        toOpen(ops)
                        markComplete()
                        ModeResult.NOW_UNRESTRICTED
                    } catch (e: Throwable) {
                        log.step("seq A stopped (${e.message ?: e.javaClass.simpleName}); running seq B")
                        runSeqB(ops)
                        if (e is CancellationException) throw e
                        ModeResult.FAILED
                    }
                } else {
                    markIncomplete()
                    if (runSeqB(ops)) ModeResult.NOW_LEGAL else ModeResult.FAILED
                }
            }.also { log.step("seq end: " + if (it == ModeResult.FAILED) "failed" else "ok") }
        } catch (e: CancellationException) {
            log.step("seq end: cancelled")
            throw e
        } finally {
            end()
        }
    }

    enum class Resume { NOTHING, DONE, FAILED, NO_READ, MOVING }

    /**
     * If the last sequence was cut off (the stored flag), or the bike reads a mixed state
     * (neither fully legal nor fully open), runs seq B on its own. If another sequence is
     * running, waits for it to end first. Writes nothing while the bike moves (MOVING).
     */
    suspend fun resumeIfNeeded(): Resume {
        beginWhenIdle()
        try {
            return client.exclusive {
                val ops = this
                val flag = store.incomplete
                val (st, f2c, lim) = readState(ops) ?: return@exclusive Resume.NO_READ
                val mixed = !isFullyLegal(st, f2c, lim) && !isFullyOpen(st, f2c, lim)
                if (!flag && !mixed) return@exclusive Resume.NOTHING
                if (!isStopped()) {
                    log.step("seq check, bike ${name()}: needs seq B, waiting until the bike stops")
                    return@exclusive Resume.MOVING
                }
                log.step("seq check, bike ${name()}: flag=${if (flag) 1 else 0} mixed=${if (mixed) 1 else 0}; running seq B")
                markIncomplete()
                (if (runSeqB(ops)) Resume.DONE else Resume.FAILED)
                    .also { log.step("seq end: " + if (it == Resume.FAILED) "failed" else "ok") }
            }
        } finally {
            end()
        }
    }

    /**
     * Runs while the link is ready (the session starts it once per connection and cancels it
     * when the link goes down). Checks once at once; while the check cannot read the bike or
     * seq B does not verify, tries again every [retryMs]; after that, checks again whenever a
     * sequence ends with the flag set. After [maxAttempts] failed tries on this connection it
     * gives up and returns false (the UI then says so); a new connection starts a new watch.
     */
    override suspend fun watch(retryMs: Long): Boolean = watch(retryMs, WATCH_ATTEMPTS)

    suspend fun watch(retryMs: Long = 3000, maxAttempts: Int = WATCH_ATTEMPTS): Boolean {
        var failed = 0
        while (true) {
            val seen = incompleteEnds.value
            when (resumeIfNeeded()) {
                Resume.NOTHING, Resume.DONE -> { failed = 0; incompleteEnds.first { it != seen } }
                Resume.MOVING -> delay(retryMs) // not a failure: try again once stopped
                Resume.FAILED, Resume.NO_READ -> {
                    if (++failed >= maxAttempts) {
                        log.step("seq check: $failed tries without a confirmed state; stopped until the next connect")
                        return false
                    }
                    delay(retryMs)
                }
            }
        }
    }

    private data class State(val st: Int, val f2c: Int, val lim: Int)

    /** Stable reads of 0x27, 0x2C, 0x3C; null (logged, nothing written) if they fail. */
    private suspend fun readState(ops: BikeClient.Ops): State? = try {
        State(ops.readStable(REG_27), ops.readStable(REG_2C), ops.readStable(REG_3C)).also {
            log.step("seq read 0x27=${Hex.byte(it.st)} 0x2C=${Hex.byte(it.f2c)} 0x3C=${it.lim}")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.step("seq read failed (${e.message}); nothing written")
        null
    }

    private fun markIncomplete() {
        store.incomplete = true
        log.step("seq flag set")
    }

    private fun markComplete() {
        store.incomplete = false
        log.step("seq flag cleared")
    }

    /** Seq B to the end, never cancelled. Clears the flag only if it verified. */
    private suspend fun runSeqB(ops: BikeClient.Ops): Boolean = withContext(NonCancellable) {
        try {
            toLegal(ops)
            markComplete()
            true
        } catch (e: Exception) {
            log.step("seq B failed (${e.message}); flag kept")
            false
        }
    }

    /** Saves [s] unless a stored value is at least as restrictive. */
    private fun saveLegal(s: SavedLegal) {
        val old = store.load()
        val merged = if (old == null) s else SavedLegal(
            speedLimit = minOf(old.speedLimit, s.speedLimit),
            limitFlag27 = old.limitFlag27 || s.limitFlag27,
            flag6kmh2C = old.flag6kmh2C || s.flag6kmh2C,
        )
        if (merged != old) {
            store.save(merged)
            log.step("seq saved 0x3C=${merged.speedLimit}")
        } else {
            log.step("seq kept saved 0x3C=${old.speedLimit}")
        }
    }

    private suspend fun toOpen(ops: BikeClient.Ops) {
        log.step("seq A")
        step(ops, "A 1/3 0x2C b7=0", REG_2C, { it and BIT7.inv() }) { it and BIT7 == 0 }
        step(ops, "A 2/3 0x3C=100", REG_3C, { 100 }) { it == 100 }
        step(ops, "A 3/3 0x27 b5=0", REG_27, { it and BIT5.inv() }) { it and BIT5 == 0 }
        verify(ops, want2cBit7 = false, want3c = 100, want27Bit5 = false)
    }

    /**
     * Best effort, 0x2C first: if the 0x2C step sent nothing (its read or the write failed),
     * nothing else is written in this attempt. Otherwise every step is tried even if an earlier
     * one fails; then verified. The saved 0x3C is preferred, but any fully legal state (0x27
     * bit 5 and 0x2C bit 7 set, 0x3C 6 or 25) counts: the bike may settle on 25 by itself.
     */
    private suspend fun toLegal(ops: BikeClient.Ops) {
        val want3c = store.load()?.speedLimit?.takeIf { it in LEGAL_LIMITS } ?: DEFAULT_LIMIT
        log.step("seq B (0x2C b7=1, 0x3C=$want3c, 0x27 b5=1)")
        val errors = ArrayList<String>()
        suspend fun attempt(block: suspend () -> Unit) {
            try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { errors += e.message ?: "error" }
        }
        val sentBefore = ops.writesSent
        // 0x2C and 0x27 are always sent, even when the legal bit is already set: the write
        // records the legal byte as this link's last write, so a failed seq A that the bike
        // ignored does not leave the wire's sticky check pointing at the open value.
        attempt { step(ops, "B 1/3 0x2C b7=1", REG_2C, { it or BIT7 }, always = true) { it and BIT7 != 0 } }
        if (errors.isNotEmpty() && ops.writesSent == sentBefore) {
            log.step("seq B 1/3 sent nothing; 2/3 and 3/3 skipped")
            throw StepFailed(errors.joinToString("; "))
        }
        attempt { step(ops, "B 2/3 0x3C=$want3c", REG_3C, { want3c }) { it in LEGAL_LIMITS } }
        attempt { step(ops, "B 3/3 0x27 b5=1", REG_27, { it or BIT5 }, always = true) { it and BIT5 != 0 } }
        verifyLegal(ops)
        if (errors.isNotEmpty()) throw StepFailed(errors.joinToString("; "))
    }

    /** One write ([always]: even if the byte is already right). Waits [stepDelayMs] (the 50 ms after 0x2C), reads back, re-checks once if wrong. */
    private suspend fun step(
        ops: BikeClient.Ops,
        name: String,
        address: Int,
        modify: (Int) -> Int,
        always: Boolean = false,
        ok: (Int) -> Boolean,
    ) {
        require(address == REG_2C || address == REG_3C || address == REG_27) { "only 0x27, 0x2C, 0x3C" }
        val r = ops.write(FrameCodec.TYPE_WRITE_L0, address, "seq $name", grant, settle = stepDelayMs) { before ->
            modify(before).takeIf { always || it != before }
        }
        if (r.outcome == Outcome.NOT_SENT) {
            log.step("seq $name: already ${Hex.byte(r.before)}")
            return
        }
        var after = r.after
        if (after == null || !ok(after)) {
            delay(recheckDelayMs)
            after = try { ops.readByte(address) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        }
        log.step("seq $name -> ${after?.let { Hex.byte(it) } ?: "no read-back"}")
        if (after == null || !ok(after)) throw StepFailed("$name read back ${after?.let { Hex.byte(it) } ?: "nothing"}")
    }

    /** Seq B's check: any fully legal state. */
    private suspend fun verifyLegal(ops: BikeClient.Ops) {
        delay(verifyDelayMs)
        val f2c = ops.readByte(REG_2C); val lim = ops.readByte(REG_3C); val st = ops.readByte(REG_27)
        log.step("seq verify 0x2C=${Hex.byte(f2c)} 0x3C=$lim 0x27=${Hex.byte(st)}")
        if (!isFullyLegal(st, f2c, lim)) throw StepFailed("verify failed")
    }

    private suspend fun verify(ops: BikeClient.Ops, want2cBit7: Boolean, want3c: Int, want27Bit5: Boolean) {
        delay(verifyDelayMs)
        val f2c = ops.readByte(REG_2C); val lim = ops.readByte(REG_3C); val st = ops.readByte(REG_27)
        log.step("seq verify 0x2C=${Hex.byte(f2c)} 0x3C=$lim 0x27=${Hex.byte(st)}")
        val good = ((f2c and BIT7 != 0) == want2cBit7) && lim == want3c && ((st and BIT5 != 0) == want27Bit5)
        if (!good) throw StepFailed("verify failed")
    }

    companion object {
        const val REG_27 = Legal.REG_27
        const val REG_2C = Legal.REG_2C
        const val REG_3C = Legal.REG_3C
        const val BIT5 = Legal.BIT5
        const val BIT7 = Legal.BIT7
        const val DEFAULT_LIMIT = Legal.DEFAULT_LIMIT
        val LEGAL_LIMITS = Legal.LEGAL_LIMITS
        /** Failed checks per connection before the watch gives up. */
        const val WATCH_ATTEMPTS = 5

        fun isLive(g: RestrictedGrant): Boolean = RestrictedGrant.isLive(g)
        fun isFullyLegal(st: Int, f2c: Int, lim: Int): Boolean = Legal.isFullyLegal(st, f2c, lim)
        fun isFullyOpen(st: Int, f2c: Int, lim: Int): Boolean = Legal.isFullyOpen(st, f2c, lim)
    }
}
