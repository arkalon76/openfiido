package org.openfiido.android.protocol

import org.openfiido.android.restricted.Legal
import org.openfiido.android.safety.SafetyFloors

/** Status tags from protocol/fiido.yaml. */
enum class Status(val label: String) {
    VERIFIED("verified"),
    DOCUMENTED("documented"),
    EXPERIMENTAL("experimental"),
}

/** Register addresses used by the app (protocol/fiido.yaml, docs/PROTOCOL.md §4). */
object Reg {
    const val ODOMETER = 0x1C // u32 0.1 km
    const val TRIP = 0x20 // u16 0.1 km
    const val SPEED = 0x22 // u16 0.1 km/h
    const val BATTERY = 0x24 // u8 %
    const val LEVELS = 0x25 // 0x30 / 0x50
    const val ASSIST = 0x26
    const val STATE = 0x27 // b7 power, b6 cruise, b5 limit flag, b3 light
    const val DISPLAY = 0x28 // b7 mph
    const val FLAGS_2B = 0x2B // b6 guard (closed), b1 throttle disabled
    const val FLAGS_2C = 0x2C // b7 6 km/h, b4 key sound off
    const val SOUND = 0x38 // b2 horn silent
    const val FLAGS_39 = 0x39 // b3 auto screen off
    const val SPEED_LIMIT = 0x3C
    const val MAX_SPEED = 0x3E
    const val AVG_SPEED = 0x40
    const val BRIGHTNESS = 0x57
    const val METER = 0x60
    const val BATTERY_BLOCK = 0x7B
    const val BATT_CAPACITY = 0x7D
    const val BATT_NOMINAL_V = 0x7F
    const val BATT_VOLTAGE = 0x82
    const val BATT_CURRENT = 0x84
    const val MOTOR_BLOCK = 0x96
    const val WHEEL = 0x9B
    const val MOTOR_TEMP = 0x9D // i16 °C, verified
    const val MOTOR_POWER = 0x9F
    const val CTRL_BLOCK = 0xAF
    const val CTRL_TEMP = 0xB8 // u8 °C, documented (source B)
    const val ENERGY_BLOCK = 0xC8
    const val CRANK_TORQUE = 0xC8 // u16 0.1 Nm, source B
    const val CRANK_RPM = 0xCA // u16 rpm, source B
    const val RIDE_TIME = 0xD2
    const val NAME_LEN = 0xDA
}

/** A read the app makes. None touches 0x09-0x0E or 0xD4-0xD9 (checked in tests). */
data class ReadBlock(val name: String, val address: Int, val count: Int, val status: Status)

object Blocks {
    val STATUS = ReadBlock("status", 0x1C, 0x26, Status.VERIFIED)
    val RIDE_TIME = ReadBlock("ride time", 0xC8, 0x0C, Status.VERIFIED)
    val METER = ReadBlock("meter", 0x60, 0x0D, Status.VERIFIED)
    val BATTERY = ReadBlock("battery", 0x7B, 0x0D, Status.VERIFIED)
    val MOTOR = ReadBlock("motor", 0x96, 0x0C, Status.VERIFIED)
    val CONTROLLER = ReadBlock("controller", 0xAF, 0x0C, Status.VERIFIED)
    val DISPLAY = ReadBlock("display", 0x57, 0x02, Status.VERIFIED)
    val FLAGS_39 = ReadBlock("flags 0x39", 0x39, 0x01, Status.EXPERIMENTAL)
    val NAME = ReadBlock("name", 0xDA, 0x09, Status.VERIFIED)

    val ON_CONNECT = listOf(METER, BATTERY, MOTOR, CONTROLLER, DISPLAY, FLAGS_39, NAME, RIDE_TIME)
    val SLOW_POLL = listOf(RIDE_TIME, MOTOR, CONTROLLER, BATTERY)

    /** Power now: battery V and A (0x82-0x85) and crank torque and rpm (0xC8-0xCB). Source B. */
    val POWER_BATTERY = ReadBlock("power battery", 0x82, 0x04, Status.DOCUMENTED)
    val POWER_PEDALS = ReadBlock("power pedals", 0xC8, 0x04, Status.DOCUMENTED)

    /** Read every cycle (~1 s). */
    val FAST_POLL = listOf(STATUS, POWER_BATTERY, POWER_PEDALS)

    /**
     * Blocks that cover 0x00-0xFF for the raw register view, skipping the closed ranges
     * (0x09-0x0E and 0xD4-0xD9), each at most 0x20 bytes.
     */
    fun sweep(): List<ReadBlock> = chunked(0x00, 0xFF, 0x20, "sweep")

    /**
     * Ride capture (docs/PROTOCOL.md §11): 0x0F-0xD3 in reads of 0x30, so the whole live area
     * is read about once a second. 0x00-0x08 (fixed pattern) and 0xDA-0xFF (name, filler)
     * are left out; the closed ranges are skipped as in [sweep].
     */
    val CAPTURE: List<ReadBlock> = chunked(0x0F, 0xD3, 0x30, "capture")

    /** Blocks covering [from]..[toInclusive], at most [size] bytes each, skipping closed ranges. */
    private fun chunked(from: Int, toInclusive: Int, size: Int, name: String): List<ReadBlock> {
        val out = ArrayList<ReadBlock>()
        var start = -1
        fun flush(endExclusive: Int) {
            var a = start
            while (a < endExclusive) {
                val n = minOf(size, endExclusive - a)
                out += ReadBlock(name, a, n, Status.DOCUMENTED)
                a += n
            }
        }
        for (a in from..toInclusive) {
            if (SafetyFloors.isSensitive(a)) {
                if (start >= 0) { flush(a); start = -1 }
            } else if (start < 0) start = a
        }
        if (start >= 0) flush(toInclusive + 1)
        return out
    }
}

/**
 * Latest byte of every register seen, with the time it arrived. Sensitive addresses are
 * never stored. Port of BikeSnapshot.swift, decoding the registers the app shows.
 */
data class Snapshot(
    val bytes: Map<Int, Int> = emptyMap(),
    val at: Map<Int, Long> = emptyMap(),
) {
    fun with(address: Int, payload: List<Int?>, nowMs: Long): Snapshot {
        val b = bytes.toMutableMap(); val t = at.toMutableMap()
        payload.forEachIndexed { i, v ->
            val a = address + i
            if (v != null && a in 0..0xFF && !SafetyFloors.isSensitive(a)) {
                b[a] = v; t[a] = nowMs
            }
        }
        return Snapshot(b, t)
    }

    fun u8(a: Int): Int? = bytes[a]
    fun u16(a: Int): Int? {
        val hi = bytes[a] ?: return null; val lo = bytes[a + 1] ?: return null
        return (hi shl 8) or lo
    }
    fun i16(a: Int): Int? = u16(a)?.let { if (it >= 0x8000) it - 0x10000 else it }
    fun u32(a: Int): Long? {
        var v = 0L
        for (i in 0 until 4) v = (v shl 8) or (bytes[a + i] ?: return null).toLong()
        return v
    }
    fun bit(a: Int, mask: Int): Boolean? = bytes[a]?.let { it and mask != 0 }

    /** Age of the newest byte in [a, a+size), or null if never read. */
    fun ageMs(a: Int, nowMs: Long, size: Int = 1): Long? {
        val times = (a until a + size).mapNotNull { at[it] }
        if (times.size < size) return null
        return nowMs - times.min()
    }

    // ---- decoded values (range-checked like source B) ----
    val speedKmh: Double? get() = u16(Reg.SPEED)?.let { it / 10.0 }?.takeIf { it <= 100.0 }
    val batteryPct: Int? get() = u8(Reg.BATTERY)?.takeIf { it <= 100 }
    val assist: Int? get() = u8(Reg.ASSIST)?.takeIf { it <= 5 }
    val levelCount: Int? get() = when (u8(Reg.LEVELS)) { 0x30, 0x33 -> 3; 0x50, 0x55 -> 5; else -> null }
    val odometerKm: Double? get() = u32(Reg.ODOMETER)?.let { it / 10.0 }?.takeIf { it <= 200000.0 }
    val tripKm: Double? get() = u16(Reg.TRIP)?.let { it / 10.0 }?.takeIf { it <= 1000.0 }
    val maxSpeedKmh: Double? get() = u16(Reg.MAX_SPEED)?.let { it / 10.0 }?.takeIf { it <= 100.0 }
    val avgSpeedKmh: Double? get() = u16(Reg.AVG_SPEED)?.let { it / 10.0 }?.takeIf { it <= 100.0 }
    val powerOn: Boolean? get() = bit(Reg.STATE, 0x80)
    val headlight: Boolean? get() = bit(Reg.STATE, 0x08)
    val mph: Boolean? get() = bit(Reg.DISPLAY, 0x80)
    val keySoundOff: Boolean? get() = bit(Reg.FLAGS_2C, 0x10)
    val hornSilent: Boolean? get() = bit(Reg.SOUND, 0x04)
    val throttleDisabled: Boolean? get() = bit(Reg.FLAGS_2B, 0x02)
    val autoScreenOff: Boolean? get() = bit(Reg.FLAGS_39, 0x08)
    val brightness: Int? get() = u8(Reg.BRIGHTNESS)
    val motorTempC: Int? get() = i16(Reg.MOTOR_TEMP)?.takeIf { it in -40..200 }
    val controllerTempC: Int? get() = u8(Reg.CTRL_TEMP)?.takeIf { it in 1..200 }
    val rideTimeS: Int? get() = u16(Reg.RIDE_TIME)

    /** Battery voltage and current, only if the battery block looks live (not the placeholder). */
    val batteryVoltage: Double? get() = u16(Reg.BATT_VOLTAGE)?.let { it / 10.0 }?.takeIf { it in 20.0..80.0 }
    val batteryCurrent: Double? get() = if (batteryVoltage == null) null else u16(Reg.BATT_CURRENT)?.let { it / 10.0 }?.takeIf { it <= 100.0 }

    // ---- power now (source B, unverified on the T2; range-guarded) ----

    /** Crank torque, 0xC8 u16be x 0.1 Nm; null above 200 Nm. */
    val crankTorqueNm: Double? get() = u16(Reg.CRANK_TORQUE)?.let { it / 10.0 }?.takeIf { it <= MAX_TORQUE_NM }
    /** Crank cadence, 0xCA u16be rpm; null above 200 rpm. */
    val crankRpm: Int? get() = u16(Reg.CRANK_RPM)?.takeIf { it <= MAX_RPM }
    /** Rider power = torque x rpm x 2 pi / 60, whole watts. 0 when the cranks are still; null above 2000 W. */
    val pedalPowerW: Int? get() {
        val rpm = crankRpm ?: return null
        if (rpm == 0) return 0
        val nm = crankTorqueNm ?: return null
        return Math.round(nm * rpm * 2 * Math.PI / 60).toInt().takeIf { it <= MAX_PEDAL_W }
    }
    /** Battery power = voltage x current, whole watts; null without a plausible voltage or above 2000 W. */
    val batteryPowerW: Int? get() {
        val v = batteryVoltage ?: return null
        val a = batteryCurrent ?: return null
        return Math.round(v * a).toInt().takeIf { it in 0..MAX_BATTERY_W }
    }
    /** Motor rated power, 0x9F u16be W (750 on the T2); null if implausible. */
    val motorRatedPowerW: Int? get() = u16(Reg.MOTOR_POWER)?.takeIf { it in 100..5000 }

    companion object {
        const val MAX_TORQUE_NM = 200.0
        const val MAX_RPM = 200
        const val MAX_BATTERY_W = 2000
        const val MAX_PEDAL_W = 2000
    }

    /**
     * True unless the bike is fully legal (0x27 bit 5 and 0x2C bit 7 set, 0x3C 6 or 25), so a
     * half-finished switch also shows. Null until 0x27, 0x2C and 0x3C are read.
     */
    val unrestricted: Boolean? get() {
        val st = u8(Reg.STATE) ?: return null
        val f2c = u8(Reg.FLAGS_2C) ?: return null
        val lim = u8(Reg.SPEED_LIMIT) ?: return null
        return !Legal.isFullyLegal(st, f2c, lim)
    }
}
