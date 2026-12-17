package org.openfiido.android.dash

import org.openfiido.android.ble.LinkState
import org.openfiido.android.protocol.Reg
import org.openfiido.android.protocol.Snapshot

/** How old a value may be before the dashboard treats it as missing. */
object Freshness {
    /** Status block and power blocks (read about every second). */
    const val FAST_MS = 5_000L
    /** Slow blocks (ride time, motor, controller, battery block; read about every 5 s). */
    const val SLOW_MS = 12_000L
    /** READY but no status data for this long counts as a lost connection. */
    const val LOST_AFTER_MS = 10_000L
}

/** Odometer sanity shared by the range estimator and the ride recorder. */
object Odometer {
    /** More than this between two samples a few seconds apart is a glitch, not riding. */
    const val MAX_JUMP_KM = 2.0
    /** Generous top speed for the allowance over longer gaps. */
    private const val MAX_KMH = 60.0

    /** True if [deltaKm] is a believable distance for [dtMs]: not backwards, not a jump. */
    fun plausible(deltaKm: Double, dtMs: Long): Boolean {
        if (!deltaKm.isFinite() || deltaKm < 0.0) return false
        val allowance = MAX_JUMP_KM + (dtMs.coerceAtLeast(0) / 3_600_000.0) * MAX_KMH
        return deltaKm <= allowance
    }
}

/**
 * One look at the bike for the dashboard logic. Every value is null when it is missing or
 * stale, so the pure classes never see old data as new. [batteryAt], [motorTempAt] and
 * [controllerTempAt] are the times the value arrived; they tell one reading from the next.
 */
data class Sample(
    /** Link READY and the status block is fresh. */
    val connected: Boolean,
    /** The link dropped without the user asking (reconnecting or failed), or READY but silent. */
    val linkLost: Boolean,
    val speedKmh: Double? = null,
    val odometerKm: Double? = null,
    val batteryPct: Int? = null,
    val batteryAt: Long? = null,
    val assist: Int? = null,
    val motorTempC: Int? = null,
    val motorTempAt: Long? = null,
    val controllerTempC: Int? = null,
    val controllerTempAt: Long? = null,
) {
    companion object {
        val OFFLINE = Sample(connected = false, linkLost = false)

        fun of(snap: Snapshot, state: LinkState, nowMs: Long): Sample {
            fun fresh(addr: Int, size: Int, limit: Long): Boolean {
                val age = snap.ageMs(addr, nowMs, size) ?: return false
                return age <= limit
            }
            val statusAge = snap.ageMs(Reg.SPEED, nowMs, 2)
            val ready = state == LinkState.READY
            val connected = ready && statusAge != null && statusAge <= Freshness.FAST_MS
            val lost = state == LinkState.RECONNECTING || state == LinkState.FAILED ||
                (ready && statusAge != null && statusAge > Freshness.LOST_AFTER_MS)
            if (!connected) return Sample(connected = false, linkLost = lost)
            val battOk = fresh(Reg.BATTERY, 1, Freshness.FAST_MS)
            val motorOk = fresh(Reg.MOTOR_TEMP, 2, Freshness.SLOW_MS)
            val ctrlOk = fresh(Reg.CTRL_TEMP, 1, Freshness.SLOW_MS)
            return Sample(
                connected = true,
                linkLost = false,
                speedKmh = snap.speedKmh?.takeIf { fresh(Reg.SPEED, 2, Freshness.FAST_MS) },
                odometerKm = snap.odometerKm?.takeIf { fresh(Reg.ODOMETER, 4, Freshness.FAST_MS) },
                batteryPct = if (battOk) snap.batteryPct else null,
                batteryAt = if (battOk) snap.at[Reg.BATTERY] else null,
                assist = snap.assist?.takeIf { fresh(Reg.ASSIST, 1, Freshness.FAST_MS) },
                motorTempC = if (motorOk) snap.motorTempC else null,
                motorTempAt = if (motorOk) snap.at[Reg.MOTOR_TEMP] else null,
                controllerTempC = if (ctrlOk) snap.controllerTempC else null,
                controllerTempAt = if (ctrlOk) snap.at[Reg.CTRL_TEMP] else null,
            )
        }
    }
}
