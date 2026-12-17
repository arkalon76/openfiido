package org.openfiido.android.dash

import org.openfiido.android.protocol.Reg
import org.openfiido.android.protocol.Snapshot
import java.util.Locale

/** What a data tile on the Ride screen can show. [id] is stored in prefs; never change it. */
enum class TileKind(val id: String, val label: String) {
    TRIP("trip", "Trip"),
    ODOMETER("odo", "Odometer"),
    AVG_SPEED("avg", "Average speed"),
    TOP_SPEED("top", "Top speed"),
    RIDE_TIME("time", "Ride time"),
    RANGE("range", "Range (est.)"),
    BATTERY("batt", "Battery"),
    MOTOR_TEMP("motor", "Motor temp"),
    CONTROLLER_TEMP("ctrl", "Controller temp"),
    CADENCE("cadence", "Pedal cadence"),
    RIDER_POWER("rider", "Rider power"),
    BATTERY_POWER("bpower", "Battery power"),
    CLOCK("clock", "Clock");

    companion object {
        const val COUNT = 4
        val DEFAULT = listOf(TRIP, ODOMETER, AVG_SPEED, RIDE_TIME)

        fun byId(id: String): TileKind? = entries.firstOrNull { it.id == id }

        /** Always [COUNT] tiles; a missing or unknown entry falls back to that slot's default. */
        fun parse(text: String?): List<TileKind> {
            val parts = text?.split(',') ?: emptyList()
            return List(COUNT) { i -> parts.getOrNull(i)?.trim()?.let(::byId) ?: DEFAULT[i] }
        }

        fun encode(tiles: List<TileKind>): String = parse(tiles.joinToString(",") { it.id }).joinToString(",") { it.id }
    }
}

/** A tile's text: [value] is "--" when missing; [stale] dims it. */
data class TileValue(val value: String, val unit: String, val stale: Boolean)

object TileFormat {
    const val MISSING = "--"

    fun one(v: Double?): String =
        if (v == null || !v.isFinite()) MISSING else String.format(Locale.US, "%.1f", v)

    fun duration(s: Int?): String {
        if (s == null || s < 0) return MISSING
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%d:%02d", m, sec)
    }

    fun range(r: RangeEstimate): String = when (r) {
        is RangeEstimate.Km -> "≈ ${r.km}"
        RangeEstimate.Learning -> "Learning…"
        RangeEstimate.Unknown -> MISSING
    }

    /**
     * The tile text for [kind]. [clockText] is the wall time (formatted by the caller, so this
     * stays free of time zones). Fast values are stale after [Freshness.FAST_MS], slow ones after
     * [Freshness.SLOW_MS].
     */
    fun value(kind: TileKind, snap: Snapshot, nowMs: Long, range: RangeEstimate, clockText: String): TileValue {
        fun stale(addr: Int, size: Int, slow: Boolean = false): Boolean {
            val age = snap.ageMs(addr, nowMs, size) ?: return true
            return age > if (slow) Freshness.SLOW_MS else Freshness.FAST_MS
        }
        fun int(v: Int?) = v?.toString() ?: MISSING
        return when (kind) {
            TileKind.TRIP -> TileValue(one(snap.tripKm), "km", stale(Reg.TRIP, 2))
            TileKind.ODOMETER -> TileValue(one(snap.odometerKm), "km", stale(Reg.ODOMETER, 4))
            TileKind.AVG_SPEED -> TileValue(one(snap.avgSpeedKmh), "km/h", stale(Reg.AVG_SPEED, 2))
            TileKind.TOP_SPEED -> TileValue(one(snap.maxSpeedKmh), "km/h", stale(Reg.MAX_SPEED, 2))
            TileKind.RIDE_TIME -> TileValue(duration(snap.rideTimeS), "", stale(Reg.RIDE_TIME, 2, slow = true))
            TileKind.RANGE -> {
                val text = range(range)
                TileValue(text, if (range is RangeEstimate.Km) "km" else "", stale(Reg.BATTERY, 1))
            }
            TileKind.BATTERY -> TileValue(int(snap.batteryPct), "%", stale(Reg.BATTERY, 1))
            TileKind.MOTOR_TEMP -> TileValue(int(snap.motorTempC), "°C", stale(Reg.MOTOR_TEMP, 2, slow = true))
            TileKind.CONTROLLER_TEMP -> TileValue(int(snap.controllerTempC), "°C", stale(Reg.CTRL_TEMP, 1, slow = true))
            TileKind.CADENCE -> TileValue(int(snap.crankRpm), "rpm", stale(Reg.CRANK_RPM, 2))
            TileKind.RIDER_POWER -> TileValue(int(snap.pedalPowerW), "W", stale(Reg.CRANK_TORQUE, 4))
            TileKind.BATTERY_POWER -> TileValue(int(snap.batteryPowerW), "W", stale(Reg.BATT_VOLTAGE, 4))
            TileKind.CLOCK -> TileValue(clockText.ifEmpty { MISSING }, "", false)
        }
    }
}
