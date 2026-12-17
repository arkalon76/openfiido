package org.openfiido.android.restricted

import org.openfiido.android.BuildConfig
import org.openfiido.android.safety.SafetyFloors
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * The parts of the speed-limit (legal) handling that every build has: how to read the legal
 * state, and the grant that [SafetyFloors.checkWrite] demands for a restricted write.
 *
 * The switch that changes the limit ([ModeControl], made by `RestrictedFeature`) is only in
 * builds made with `-Popenfiido.restricted=true`. In a normal build no grant can be issued,
 * [RestrictedGrant.isLive] is always false, and so every restricted write is refused.
 */
object Legal {
    const val REG_27 = SafetyFloors.REG_STATE
    const val REG_2C = SafetyFloors.REG_FLAGS_2C
    const val REG_3C = SafetyFloors.REG_SPEED_LIMIT
    const val BIT5 = SafetyFloors.BIT_LIMIT_FLAG
    const val BIT7 = SafetyFloors.BIT_6KMH
    /** The T2's factory 0x3C value. */
    const val DEFAULT_LIMIT = 6
    /** The 0x3C values that count as legal. */
    val LEGAL_LIMITS = setOf(6, 25)

    /** True when this build contains the speed-limit switch. */
    val switchBuilt: Boolean get() = BuildConfig.RESTRICTED

    /** Legal only when 0x27 bit 5 and 0x2C bit 7 are set and 0x3C is 6 or 25. */
    fun isFullyLegal(st: Int, f2c: Int, lim: Int): Boolean =
        st and BIT5 != 0 && f2c and BIT7 != 0 && lim in LEGAL_LIMITS

    /** Fully open: 0x27 bit 5 clear, 0x2C bit 7 clear and 0x3C = 100. */
    fun isFullyOpen(st: Int, f2c: Int, lim: Int): Boolean =
        st and BIT5 == 0 && f2c and BIT7 == 0 && lim == 100
}

/**
 * Permission to make a restricted (legal) write. The constructor is private; a grant is issued
 * when a mode-switch sequence starts and revoked when it ends, so a grant copied out during a
 * sequence is useless afterwards. [SafetyFloors.checkWrite] accepts only a live grant, and still
 * limits it to 0x3C (6/25/100), 0x27 bit 5 and 0x2C bit 7; the transport checks it again
 * through a one-use permit. Without the restricted build no grant is ever live.
 */
class RestrictedGrant private constructor() {
    companion object {
        private val live: MutableSet<RestrictedGrant> = Collections.newSetFromMap(ConcurrentHashMap())

        /** A new live grant. Refused in a build without the switch. */
        internal fun issue(): RestrictedGrant {
            check(BuildConfig.RESTRICTED) { "this build has no speed-limit switch" }
            return RestrictedGrant().also { live.add(it) }
        }

        internal fun revoke(g: RestrictedGrant) {
            live.remove(g)
        }

        /** True only for the grant of a sequence that is running now, in a restricted build. */
        fun isLive(g: RestrictedGrant): Boolean = BuildConfig.RESTRICTED && g in live
    }
}

/** The legal values saved from a fully legal bike before the first switch. */
data class SavedLegal(val speedLimit: Int, val limitFlag27: Boolean, val flag6kmh2C: Boolean)

interface ModeStore {
    fun load(): SavedLegal?
    fun save(s: SavedLegal)
    /**
     * Set (and stored synchronously) before a sequence's first write, cleared when it ends in a
     * known state. Still set at the next connect: the last sequence was cut off.
     */
    var incomplete: Boolean
}

class MemoryModeStore(var saved: SavedLegal? = null) : ModeStore {
    override fun load() = saved
    override fun save(s: SavedLegal) { saved = s }
    override var incomplete: Boolean = false
}

enum class ModeResult { NOW_UNRESTRICTED, NOW_LEGAL, FAILED }

/** The speed-limit switch, as the session uses it. Only the restricted build has one. */
interface ModeControl {
    val isRunning: Boolean
    /** Switches legal <-> open. Refused (FAILED) while the bike moves. */
    suspend fun toggle(): ModeResult
    /** Finishes a cut-off switch while the link is ready; false when it gave up. */
    suspend fun watch(retryMs: Long): Boolean
    /** Runs [action] now, or right after the running sequence ends. */
    fun runWhenIdle(action: () -> Unit)
}

/**
 * The 7-taps-in-3-seconds gesture. Pure timing logic: the UI passes the tap time, calls it
 * only while connected, and resets it when the link stops being ready.
 */
class TapCounter(private val taps: Int = 7, private val windowMs: Long = 3000) {
    private val times = ArrayDeque<Long>()

    /** Records a tap; true when this tap completes the gesture (the counter then restarts). */
    fun tap(nowMs: Long): Boolean {
        while (times.isNotEmpty() && nowMs - times.first() > windowMs) times.removeFirst()
        times.addLast(nowMs)
        if (times.size >= taps) {
            times.clear()
            return true
        }
        return false
    }

    fun reset() = times.clear()
}
