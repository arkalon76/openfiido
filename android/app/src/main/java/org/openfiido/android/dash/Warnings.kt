package org.openfiido.android.dash

/** The glanceable warnings, most severe first (the banner shows them in this order). */
enum class WarningKind(val urgent: Boolean) {
    BATTERY_CRITICAL(true),
    CONNECTION_LOST(true),
    MOTOR_HOT(false),
    CONTROLLER_HOT(false),
    BATTERY_LOW(false),
}

/** Settings for [WarningMonitor]. [sanitized] keeps every value in a sane range. */
data class WarningConfig(
    val enabled: Boolean = true,
    val batteryLowPct: Int = 20,
    val batteryCriticalPct: Int = 10,
    val motorHotC: Int = 85,
    val controllerHotC: Int = 70,
) {
    fun sanitized(): WarningConfig {
        val low = batteryLowPct.coerceIn(BATTERY_LOW_RANGE)
        return copy(
            batteryLowPct = low,
            batteryCriticalPct = batteryCriticalPct.coerceIn(BATTERY_CRITICAL_RANGE).coerceAtMost(low - 1),
            motorHotC = motorHotC.coerceIn(MOTOR_RANGE),
            controllerHotC = controllerHotC.coerceIn(CONTROLLER_RANGE),
        )
    }

    companion object {
        val BATTERY_LOW_RANGE = 10..50
        val BATTERY_CRITICAL_RANGE = 5..30
        val MOTOR_RANGE = 50..150
        val CONTROLLER_RANGE = 40..120
    }
}

/**
 * A threshold with hysteresis. It turns on (and fires once) when the value has been past the
 * threshold for at least [confirmMs] and [confirm] distinct readings, with no reading in
 * between back on the safe side; it turns off only when the value is back by [hysteresis].
 * Missing readings change nothing; the same reading seen twice (same arrival time) counts once.
 * A value flapping across the threshold therefore never fires.
 */
internal class Latch(
    private val above: Boolean,
    private val hysteresis: Int,
    private val confirm: Int = 2,
    private val confirmMs: Long = WarningMonitor.CONFIRM_MS,
) {
    var active = false
        private set
    private var count = 0
    private var since = 0L
    private var lastId: Long? = null

    /** True when the latch has just turned on. */
    fun update(value: Int?, threshold: Int, readingId: Long?, now: Long): Boolean {
        if (value == null) return false
        if (readingId != null && readingId == lastId) return false
        lastId = readingId
        if (active) {
            val back = if (above) value <= threshold - hysteresis else value >= threshold + hysteresis
            if (back) { active = false; count = 0 }
            return false
        }
        val past = if (above) value >= threshold else value <= threshold
        if (!past) { count = 0; return false }
        if (count == 0 || now < since) since = now
        count++
        if (count < confirm || now - since < confirmMs) return false
        active = true
        return true
    }

    /** Turns on without firing (a more severe warning covers it). */
    fun setQuietly() { active = true; count = 0 }

    fun reset() { active = false; count = 0; lastId = null }
}

/**
 * Watches the samples and fires each warning once per crossing. Battery uses [BATTERY_HYST]
 * points of hysteresis and temperatures [TEMP_HYST] °C, and a value must stay past its limit
 * for [CONFIRM_MS]. "Connection lost" fires only when the link drops (not by the user) while
 * the bike was moving: the last connected sample, at most [LOST_RECENT_MS] before, showed at
 * least [RideRecorder.START_KMH]. It clears when data is back.
 */
class WarningMonitor(private val clock: () -> Long, config: WarningConfig = WarningConfig()) {
    var config: WarningConfig = config.sanitized()
        set(v) {
            val old = field
            val n = v.sanitized()
            field = n
            if (old.enabled != n.enabled) { resetAll(); return }
            // Only a latch whose own limit changed starts over.
            if (old.batteryLowPct != n.batteryLowPct) battLow.reset()
            if (old.batteryCriticalPct != n.batteryCriticalPct) battCrit.reset()
            if (old.motorHotC != n.motorHotC) motor.reset()
            if (old.controllerHotC != n.controllerHotC) ctrl.reset()
        }

    private val battLow = Latch(above = false, hysteresis = BATTERY_HYST)
    private val battCrit = Latch(above = false, hysteresis = BATTERY_HYST)
    private val motor = Latch(above = true, hysteresis = TEMP_HYST)
    private val ctrl = Latch(above = true, hysteresis = TEMP_HYST)
    private var lost = false
    private var lastConnectedAt: Long? = null
    private var lastConnectedSpeed: Double? = null

    val active: List<WarningKind> get() {
        if (!config.enabled) return emptyList()
        val out = ArrayList<WarningKind>()
        if (battCrit.active) out += WarningKind.BATTERY_CRITICAL
        if (lost) out += WarningKind.CONNECTION_LOST
        if (motor.active) out += WarningKind.MOTOR_HOT
        if (ctrl.active) out += WarningKind.CONTROLLER_HOT
        if (battLow.active && !battCrit.active) out += WarningKind.BATTERY_LOW
        return out
    }

    private fun resetAll() {
        battLow.reset(); battCrit.reset(); motor.reset(); ctrl.reset(); lost = false
    }

    /** Feeds one sample; returns the warnings that just fired (most severe first). */
    fun update(s: Sample): List<WarningKind> {
        val now = clock()
        if (s.connected) { lastConnectedAt = now; lastConnectedSpeed = s.speedKmh }
        if (!config.enabled) return emptyList()
        val c = config
        val fired = ArrayList<WarningKind>()

        val crit = battCrit.update(s.batteryPct, c.batteryCriticalPct, s.batteryAt, now)
        val low = battLow.update(s.batteryPct, c.batteryLowPct, s.batteryAt, now)
        if (crit) {
            fired += WarningKind.BATTERY_CRITICAL
            if (!battLow.active) battLow.setQuietly()
        } else if (low) fired += WarningKind.BATTERY_LOW

        val at = lastConnectedAt
        val wasMoving = at != null && now - at in 0..LOST_RECENT_MS &&
            (lastConnectedSpeed ?: 0.0) >= RideRecorder.START_KMH
        if (!lost && s.linkLost && wasMoving) { lost = true; fired += WarningKind.CONNECTION_LOST }
        else if (lost && !s.linkLost) lost = false

        if (motor.update(s.motorTempC, c.motorHotC, s.motorTempAt, now)) fired += WarningKind.MOTOR_HOT
        if (ctrl.update(s.controllerTempC, c.controllerHotC, s.controllerTempAt, now)) fired += WarningKind.CONTROLLER_HOT
        return fired.sortedBy { it.ordinal }
    }

    companion object {
        const val BATTERY_HYST = 2
        const val TEMP_HYST = 5
        /** A value must stay past its limit this long before the warning fires. */
        const val CONFIRM_MS = 10_000L
        /** The last connected sample must be this recent for "connection lost". */
        const val LOST_RECENT_MS = 15_000L
    }
}

/**
 * Decides when a fired warning may vibrate, so the phone never buzzes over and over: each kind
 * at most once per [PER_KIND_MS], any warning at most once per [GAP_MS], and never while
 * [next] is told it is blocked (another vibration has priority). A warning that has to wait is
 * kept, most severe first, for up to [PENDING_MAX_MS]. The banner is not affected.
 */
class WarningAlerts(private val clock: () -> Long) {
    private val lastByKind = HashMap<WarningKind, Long>()
    private var lastAny: Long? = null
    private var pending: WarningKind? = null
    private var pendingSince = 0L

    private fun recent(at: Long?, now: Long, window: Long) = at != null && now >= at && now - at < window

    /** Offers the warnings that just fired. */
    fun offer(fired: List<WarningKind>) {
        val now = clock()
        val k = fired.filter { !recent(lastByKind[it], now, PER_KIND_MS) }.minByOrNull { it.ordinal } ?: return
        val p = pending
        if (p == null || k.ordinal < p.ordinal) { pending = k; pendingSince = now }
    }

    /** The warning to vibrate now, if any. */
    fun next(blocked: Boolean): WarningKind? {
        val k = pending ?: return null
        val now = clock()
        if (now < pendingSince || now - pendingSince > PENDING_MAX_MS) { pending = null; return null }
        if (blocked || recent(lastAny, now, GAP_MS)) return null
        pending = null
        lastAny = now
        lastByKind[k] = now
        return k
    }

    /** Forgets the waiting warning (warnings were switched off). */
    fun clear() { pending = null }

    /** Forgets the waiting warning if it is [kind] (the rider dismissed it). */
    fun drop(kind: WarningKind) { if (pending == kind) pending = null }

    companion object {
        const val PER_KIND_MS = 300_000L
        const val GAP_MS = 30_000L
        const val PENDING_MAX_MS = 60_000L
    }
}
