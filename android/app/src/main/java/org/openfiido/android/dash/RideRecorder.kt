package org.openfiido.android.dash

import kotlin.math.max

/** One finished ride. Times are wall-clock ms; any value can be null if the bike never sent it. */
data class Ride(
    val startMs: Long,
    val endMs: Long,
    val distanceKm: Double,
    val movingS: Long,
    val avgKmh: Double?,
    val topKmh: Double?,
    val batteryStart: Int?,
    val batteryEnd: Int?,
    val peakMotorC: Int?,
    val peakControllerC: Int?,
    val avgAssist: Double?,
) {
    /** % used; never negative (the battery can read higher at the end after a rest). */
    val batteryUsed: Int? get() {
        val a = batteryStart ?: return null
        val b = batteryEnd ?: return null
        return max(0, a - b)
    }
    val durationS: Long get() = ((endMs - startMs) / 1000).coerceAtLeast(0)
}

/**
 * Splits the data stream into rides.
 *
 * A ride starts when the bike is connected and moving (speed at least [START_KMH]) or the
 * odometer has gone up by 0.1 km while idle. It ends [endAfterMs] after the last moment of
 * movement, whether the bike stood still or the link dropped; moving again (after a reconnect,
 * too) within that window continues the same ride. The ride's end time is the last movement.
 *
 * Distance is the sum of believable odometer steps (at most [STEP_SLACK_KM] plus the time since
 * the odometer last changed at [MAX_KMH]); a backwards or too-fast step is skipped and the
 * odometer re-based. The total is capped at the moving time at [MAX_AVG_KMH]. Moving time counts gaps of at most [MAX_TICK_MS]
 * between connected samples while moving. Only rides of at least [MIN_KM] and [MIN_MOVING_MS]
 * of moving time are kept; anything shorter is noise (and cannot flood the log).
 *
 * [endNow] ends the ride at once (the rider disconnected). [checkpoint] gives the ride so far,
 * for saving in case the app is killed.
 */
class RideRecorder(private val clock: () -> Long, private val endAfterMs: Long = END_AFTER_MS) {
    private class Building(val startMs: Long, var lastOdo: Double?, var lastOdoAt: Long) {
        var lastMovingMs = startMs
        var prevSampleMs: Long? = null
        var distanceKm = 0.0
        var movingMs = 0L
        var topKmh: Double? = null
        var batteryStart: Int? = null
        var batteryEnd: Int? = null
        var peakMotor: Int? = null
        var peakCtrl: Int? = null
        var assistSum = 0.0
        var assistMs = 0L
    }

    private var ride: Building? = null
    private var idleOdo: Double? = null
    private var idleOdoAt = 0L

    val inProgress: Boolean get() = ride != null

    /** Feeds one sample (about once a second). Returns the ride that just ended, if any. */
    fun update(s: Sample): Ride? {
        val now = clock()
        val speed = if (s.connected) s.speedKmh else null
        val moving = speed != null && speed >= MOVING_KMH

        var r = ride
        if (r == null) {
            if (!s.connected) { idleOdo = null; return null }
            val odo = s.odometerKm
            val base = idleOdo
            val odoMoved = odo != null && base != null && odo - base >= ODO_START_KM - 1e-6 &&
                Odometer.plausible(odo - base, now - idleOdoAt)
            if (odo != null && (base == null || !Odometer.plausible(odo - base, now - idleOdoAt))) {
                idleOdo = odo; idleOdoAt = now
            }
            if (!(speed != null && speed >= START_KMH) && !odoMoved) return null
            r = Building(now, if (odoMoved) base else odo, now)
            ride = r
        }

        if (now < r.lastMovingMs) r.lastMovingMs = now // the clock went back: re-base
        if (s.connected) {
            s.odometerKm?.let { odo ->
                val last = r.lastOdo
                when {
                    last == null -> { r.lastOdo = odo; r.lastOdoAt = now }
                    odo == last -> {}
                    stepOk(odo - last, now - r.lastOdoAt) -> { r.distanceKm += odo - last; r.lastOdo = odo; r.lastOdoAt = now }
                    else -> { r.lastOdo = odo; r.lastOdoAt = now } // backwards or too fast: re-base
                }
            }
            val prev = r.prevSampleMs
            if (moving && prev != null) {
                val dt = now - prev
                if (dt in 1..MAX_TICK_MS) {
                    r.movingMs += dt
                    s.assist?.let { r.assistSum += it * dt.toDouble(); r.assistMs += dt }
                }
            }
            r.prevSampleMs = now
            if (speed != null) r.topKmh = maxOf(r.topKmh ?: speed, speed)
            s.batteryPct?.let { if (r.batteryStart == null) r.batteryStart = it; r.batteryEnd = it }
            s.motorTempC?.let { r.peakMotor = maxOf(r.peakMotor ?: it, it) }
            s.controllerTempC?.let { r.peakCtrl = maxOf(r.peakCtrl ?: it, it) }
            if (moving) r.lastMovingMs = now
        } else {
            r.prevSampleMs = null // a gap never counts as moving time
        }

        if (now - r.lastMovingMs < endAfterMs) return null
        ride = null
        idleOdo = if (s.connected) s.odometerKm else null
        idleOdoAt = now
        return finish(r).takeIf(::keep)
    }

    /** Ends the ride in progress now; returns it if it is worth keeping. */
    fun endNow(): Ride? {
        val r = ride ?: return null
        ride = null
        idleOdo = null
        return finish(r).takeIf(::keep)
    }

    /** The ride so far (not filtered), or null when no ride is in progress. */
    fun checkpoint(): Ride? = ride?.let(::finish)

    /**
     * Continues [r] (a checkpoint from before the app was killed) as the ride in progress. It
     * ends as usual [endAfterMs] after its last movement unless the bike moves again. Distance
     * ridden while the app was not running is not counted. False if a ride is already running.
     */
    fun resume(r: Ride): Boolean {
        if (ride != null) return false
        val b = Building(r.startMs, null, 0L)
        b.lastMovingMs = max(r.startMs, r.endMs)
        b.distanceKm = r.distanceKm
        b.movingMs = r.movingS * 1000
        b.topKmh = r.topKmh
        b.batteryStart = r.batteryStart
        b.batteryEnd = r.batteryEnd
        b.peakMotor = r.peakMotorC
        b.peakCtrl = r.peakControllerC
        r.avgAssist?.let { b.assistSum = it * b.movingMs; b.assistMs = b.movingMs }
        ride = b
        return true
    }

    /** Odometer step for a ride: at most [STEP_SLACK_KM] + the time since the last change at [MAX_KMH]. */
    private fun stepOk(d: Double, dtMs: Long): Boolean =
        d.isFinite() && d > 0.0 && dtMs >= 0 && d <= STEP_SLACK_KM + dtMs / 3_600_000.0 * MAX_KMH

    /** The ride as stored. Every field is clamped to what the log reads back, so what is shown is what reloads. */
    private fun finish(r: Building): Ride {
        val hours = r.movingMs / 3_600_000.0
        val km = r.distanceKm.takeIf { it.isFinite() }?.coerceIn(0.0, minOf(MAX_RIDE_KM, hours * MAX_AVG_KMH)) ?: 0.0
        val avg = if (r.movingMs >= 10_000) (km / hours).takeIf { it.isFinite() && it in 0.0..100.0 } else null
        val start = r.startMs.coerceIn(0L, MAX_TIME_MS)
        fun temp(v: Int?) = v?.takeIf { it in -40..200 }
        return Ride(
            startMs = start,
            endMs = max(start, r.lastMovingMs).coerceAtMost(MAX_TIME_MS),
            distanceKm = km,
            movingS = (r.movingMs / 1000).coerceAtLeast(0),
            avgKmh = avg,
            topKmh = r.topKmh?.takeIf { it.isFinite() && it in 0.0..100.0 },
            batteryStart = r.batteryStart?.takeIf { it in 0..100 },
            batteryEnd = r.batteryEnd?.takeIf { it in 0..100 },
            peakMotorC = temp(r.peakMotor),
            peakControllerC = temp(r.peakCtrl),
            avgAssist = if (r.assistMs > 0) (r.assistSum / r.assistMs).takeIf { it.isFinite() && it in 0.0..5.0 } else null,
        )
    }

    companion object {
        const val START_KMH = 3.0
        const val MOVING_KMH = 1.0
        const val ODO_START_KM = 0.1
        const val END_AFTER_MS = 180_000L
        const val MAX_TICK_MS = 5_000L
        /** Ride odometer steps: this slack plus the time since the last change at [MAX_KMH]. */
        const val STEP_SLACK_KM = 0.05
        const val MAX_KMH = 60.0
        /** A ride's distance is at most its moving time at this speed. */
        const val MAX_AVG_KMH = 100.0
        const val MAX_RIDE_KM = 10_000.0
        const val MAX_TIME_MS = 9_000_000_000_000_000L
        const val MIN_KM = 0.5
        const val MIN_MOVING_MS = 120_000L

        /** A ride worth keeping in the log. */
        fun keep(r: Ride): Boolean = r.distanceKm.isFinite() && r.distanceKm >= MIN_KM && r.movingS * 1000 >= MIN_MOVING_MS
    }
}
