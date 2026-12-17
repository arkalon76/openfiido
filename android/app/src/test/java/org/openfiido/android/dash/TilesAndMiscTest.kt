package org.openfiido.android.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openfiido.android.ble.LinkState
import org.openfiido.android.data.ThemeMode
import org.openfiido.android.protocol.Reg
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.restricted.ModeResult
import org.openfiido.android.ui.Haptics

class TilesAndMiscTest {
    private fun snapAt(now: Long, vararg regs: Pair<Int, Int>): Snapshot {
        var s = Snapshot()
        for ((a, v) in regs) s = s.with(a, listOf(v), now)
        return s
    }

    @Test fun tileParseFallsBackPerSlot() {
        assertEquals(TileKind.DEFAULT, TileKind.parse(null))
        assertEquals(TileKind.DEFAULT, TileKind.parse(""))
        assertEquals(listOf(TileKind.CLOCK, TileKind.ODOMETER, TileKind.RANGE, TileKind.RIDE_TIME), TileKind.parse("clock,bogus,range"))
        val tiles = listOf(TileKind.MOTOR_TEMP, TileKind.CADENCE, TileKind.BATTERY_POWER, TileKind.TOP_SPEED)
        assertEquals(tiles, TileKind.parse(TileKind.encode(tiles)))
        assertEquals(TileKind.COUNT, TileKind.parse("trip,trip,trip,trip,trip,trip").size)
        assertEquals(TileKind.entries.size, TileKind.entries.map { it.id }.toSet().size) // ids unique
    }

    @Test fun tileValuesShowDashesWhenMissingOrStale() {
        val empty = Snapshot()
        for (k in TileKind.entries) {
            val v = TileFormat.value(k, empty, 10_000, RangeEstimate.Unknown, "")
            assertEquals("$k", "--", v.value)
            if (k != TileKind.CLOCK) assertTrue("$k stale", v.stale)
            assertFalse(v.value.contains("NaN") || v.value.contains("Infinity"))
        }
        val s = snapAt(0, Reg.TRIP to 0, Reg.TRIP + 1 to 123, Reg.BATTERY to 55, Reg.CTRL_TEMP to 45)
        assertEquals(TileValue("12.3", "km", false), TileFormat.value(TileKind.TRIP, s, 1000, RangeEstimate.Unknown, ""))
        assertTrue(TileFormat.value(TileKind.TRIP, s, 6000, RangeEstimate.Unknown, "").stale)
        assertFalse(TileFormat.value(TileKind.CONTROLLER_TEMP, s, 10_000, RangeEstimate.Unknown, "").stale) // slow block
        assertEquals(TileValue("≈ 42", "km", false), TileFormat.value(TileKind.RANGE, s, 1000, RangeEstimate.Km(42, true), ""))
        assertEquals("Learning…", TileFormat.value(TileKind.RANGE, s, 1000, RangeEstimate.Learning, "").value)
        assertEquals(TileValue("14:05", "", false), TileFormat.value(TileKind.CLOCK, s, 1000, RangeEstimate.Unknown, "14:05"))
    }

    @Test fun formatHelpers() {
        assertEquals("--", TileFormat.one(Double.NaN))
        assertEquals("--", TileFormat.one(Double.POSITIVE_INFINITY))
        assertEquals("1:01:01", TileFormat.duration(3661))
        assertEquals("0:59", TileFormat.duration(59))
        assertEquals("--", TileFormat.duration(-1))
    }

    @Test fun sampleUsesOnlyFreshData() {
        val s = snapAt(0, Reg.SPEED to 0, Reg.SPEED + 1 to 150, Reg.BATTERY to 70, Reg.ASSIST to 2,
            Reg.ODOMETER to 0, Reg.ODOMETER + 1 to 0, Reg.ODOMETER + 2 to 0x27, Reg.ODOMETER + 3 to 0x10, Reg.CTRL_TEMP to 50)
        val a = Sample.of(s, LinkState.READY, 1000)
        assertTrue(a.connected)
        assertEquals(15.0, a.speedKmh!!, 1e-9)
        assertEquals(1000.0, a.odometerKm!!, 1e-9)
        assertEquals(70, a.batteryPct)
        assertEquals(0L, a.batteryAt)
        assertEquals(50, a.controllerTempC)
        assertNull(a.motorTempC)

        val stale = Sample.of(s, LinkState.READY, 7000)
        assertFalse(stale.connected)
        assertFalse(stale.linkLost)
        assertNull(stale.batteryPct)
        assertTrue(Sample.of(s, LinkState.READY, 11_000).linkLost)
        assertTrue(Sample.of(s, LinkState.RECONNECTING, 1000).linkLost)
        assertFalse(Sample.of(s, LinkState.IDLE, 1000).linkLost) // the user disconnected
        assertFalse(Sample.of(Snapshot(), LinkState.READY, 1000).linkLost) // just connected, no data yet
    }

    @Test fun odometerPlausibility() {
        assertTrue(Odometer.plausible(0.0, 1000))
        assertTrue(Odometer.plausible(1.9, 1000))
        assertFalse(Odometer.plausible(2.5, 1000))
        assertFalse(Odometer.plausible(-0.1, 1000))
        assertFalse(Odometer.plausible(Double.NaN, 1000))
        assertTrue(Odometer.plausible(3.5, 120_000)) // two minutes away at 50 km/h
    }

    @Test fun warningHapticsDifferFromTheModePatterns() {
        val mode = ModeResult.entries.map { Haptics.pulses(Haptics.pattern(it)) }
        val shortest = mode.flatten().filter { it < 200 }.maxOrNull()!! // the short mode pulses
        val longest = mode.flatten().maxOrNull()!! // the long mode pulse
        for (k in WarningKind.entries) {
            val p = Haptics.warningPattern(k)
            val pulses = Haptics.pulses(p)
            assertEquals("starts at once", 0L, p[0])
            for (m in mode) assertTrue("pulse count differs", pulses.size != m.size)
            // No leading long pulse and no run of short ones: every pulse sits clearly between.
            for (d in pulses) {
                assertTrue("not short like the mode pulses: $d", d >= shortest * 2)
                assertTrue("not long like the mode pulse: $d", d <= longest * 2 / 3)
            }
            assertTrue(pulses.size >= 4)
        }
        assertTrue(Haptics.pulses(Haptics.WARN).size != Haptics.pulses(Haptics.URGENT).size)
        assertTrue(Haptics.pulses(Haptics.WARN).max() < Haptics.pulses(Haptics.URGENT).min())
    }

    @Test fun themeParseKeepsTheOldSunlightSwitch() {
        assertEquals(ThemeMode.DARK, ThemeMode.parse(null, legacySunlight = false))
        assertEquals(ThemeMode.HIGH_CONTRAST_LIGHT, ThemeMode.parse(null, legacySunlight = true))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse("system", legacySunlight = true))
        assertEquals(ThemeMode.DARK, ThemeMode.parse("weird", legacySunlight = false))
    }
}
