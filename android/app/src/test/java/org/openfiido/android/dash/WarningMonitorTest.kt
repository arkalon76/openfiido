package org.openfiido.android.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WarningMonitorTest {
    private var t = 0L
    private var id = 0L
    private val mon = WarningMonitor({ t })

    private fun batt(pct: Int?, speed: Double = 15.0): List<WarningKind> {
        t += 10_000; id++
        return mon.update(Sample(connected = true, linkLost = false, speedKmh = speed, batteryPct = pct, batteryAt = id))
    }

    private fun temps(motor: Int?, ctrl: Int? = null): List<WarningKind> {
        t += 10_000; id++
        return mon.update(Sample(connected = true, linkLost = false, motorTempC = motor, motorTempAt = id, controllerTempC = ctrl, controllerTempAt = id))
    }

    @Test fun batteryLowFiresOncePerCrossing() {
        assertEquals(emptyList<WarningKind>(), batt(25))
        assertEquals(emptyList<WarningKind>(), batt(20)) // first reading at the limit: wait for a second
        assertEquals(listOf(WarningKind.BATTERY_LOW), batt(20))
        repeat(10) { assertEquals(emptyList<WarningKind>(), batt(19)) }
        assertEquals(emptyList<WarningKind>(), batt(21)) // inside the hysteresis: stays on
        assertEquals(emptyList<WarningKind>(), batt(20))
        assertEquals(listOf(WarningKind.BATTERY_LOW), mon.active)
        batt(22) // back by 2 %: clears
        assertEquals(emptyList<WarningKind>(), mon.active)
        batt(20)
        assertEquals(listOf(WarningKind.BATTERY_LOW), batt(19)) // a new crossing fires again
    }

    @Test fun singleGlitchDoesNotFire() {
        batt(60)
        assertEquals(emptyList<WarningKind>(), batt(5))
        assertEquals(emptyList<WarningKind>(), batt(60))
        assertEquals(emptyList<WarningKind>(), mon.active)
    }

    @Test fun sameReadingCountsOnce() {
        t += 1000
        val s = Sample(connected = true, linkLost = false, batteryPct = 15, batteryAt = 42)
        assertEquals(emptyList<WarningKind>(), mon.update(s))
        assertEquals(emptyList<WarningKind>(), mon.update(s)) // the same reading seen on the next tick
    }

    @Test fun criticalCoversLow() {
        batt(50)
        batt(9)
        assertEquals(listOf(WarningKind.BATTERY_CRITICAL), batt(9))
        assertEquals(listOf(WarningKind.BATTERY_CRITICAL), mon.active)
        batt(12) // critical clears; low is still on but never fired separately
        assertEquals(listOf(WarningKind.BATTERY_LOW), mon.active)
    }

    @Test fun lowThenCritical() {
        batt(18); assertEquals(listOf(WarningKind.BATTERY_LOW), batt(18))
        batt(10); assertEquals(listOf(WarningKind.BATTERY_CRITICAL), batt(10))
    }

    @Test fun nullAndStaleChangeNothing() {
        batt(15); batt(15)
        repeat(5) { assertEquals(emptyList<WarningKind>(), batt(null)) }
        assertEquals(listOf(WarningKind.BATTERY_LOW), mon.active)
    }

    @Test fun temperaturesWithHysteresis() {
        temps(84, 60)
        temps(86, 60)
        assertEquals(listOf(WarningKind.MOTOR_HOT), temps(90, 60))
        assertEquals(emptyList<WarningKind>(), temps(82, 60)) // within 5 °C: stays
        assertTrue(WarningKind.MOTOR_HOT in mon.active)
        temps(80, 70)
        assertEquals(listOf(WarningKind.CONTROLLER_HOT), temps(80, 71))
        assertEquals(listOf(WarningKind.CONTROLLER_HOT), mon.active) // motor cleared at 80
    }

    @Test fun connectionLostOnlyWhileRiding() {
        // Standing still, then the link drops: no warning.
        batt(80, speed = 0.0)
        t += 1000
        assertEquals(emptyList<WarningKind>(), mon.update(Sample(connected = false, linkLost = true)))

        val m = WarningMonitor({ t })
        t += 1000; m.update(Sample(connected = true, linkLost = false, speedKmh = 20.0))
        t += 1000
        assertEquals(listOf(WarningKind.CONNECTION_LOST), m.update(Sample(connected = false, linkLost = true)))
        t += 1000
        assertEquals(emptyList<WarningKind>(), m.update(Sample(connected = false, linkLost = true))) // once
        t += 1000; m.update(Sample(connected = true, linkLost = false))
        assertEquals(emptyList<WarningKind>(), m.active)
    }

    @Test fun userDisconnectIsNotLost() {
        t += 1000; mon.update(Sample(connected = true, linkLost = false, speedKmh = 20.0))
        t += 1000
        assertEquals(emptyList<WarningKind>(), mon.update(Sample.OFFLINE))
    }

    @Test fun lostLongAfterStoppingIsQuiet() {
        t += 1000; mon.update(Sample(connected = true, linkLost = false, speedKmh = 20.0))
        t += 120_000
        assertEquals(emptyList<WarningKind>(), mon.update(Sample(connected = false, linkLost = true)))
    }

    @Test fun disabledIsSilent() {
        mon.config = WarningConfig(enabled = false)
        batt(5); assertEquals(emptyList<WarningKind>(), batt(5))
        assertEquals(emptyList<WarningKind>(), mon.active)
    }

    @Test fun configIsSanitized() {
        val c = WarningConfig(batteryLowPct = 15, batteryCriticalPct = 25, motorHotC = 900, controllerHotC = -5).sanitized()
        assertEquals(15, c.batteryLowPct)
        assertEquals(14, c.batteryCriticalPct)
        assertEquals(150, c.motorHotC)
        assertEquals(40, c.controllerHotC)
        assertEquals(WarningConfig(), WarningConfig().sanitized())
    }

    @Test fun customThresholds() {
        mon.config = WarningConfig(batteryLowPct = 30)
        batt(30); assertEquals(listOf(WarningKind.BATTERY_LOW), batt(29))
    }

    @Test fun flappingAcrossTheLimitNeverFires() {
        batt(50)
        repeat(60) {
            t += 1000; id++
            val v = if (it % 2 == 0) 19 else 21
            assertEquals(emptyList<WarningKind>(), mon.update(Sample(connected = true, linkLost = false, batteryPct = v, batteryAt = id)))
        }
        assertEquals(emptyList<WarningKind>(), mon.active)
    }

    @Test fun needsTenSecondsPastTheLimit() {
        batt(50)
        t += 1000; id++; mon.update(Sample(connected = true, linkLost = false, batteryPct = 15, batteryAt = id))
        repeat(9) { // up to 9 s past the limit: not yet
            t += 1000; id++
            assertEquals(emptyList<WarningKind>(), mon.update(Sample(connected = true, linkLost = false, batteryPct = 15, batteryAt = id)))
        }
        t += 1000; id++
        assertEquals(listOf(WarningKind.BATTERY_LOW), mon.update(Sample(connected = true, linkLost = false, batteryPct = 15, batteryAt = id)))
    }

    @Test fun changingOneLimitKeepsTheOthers() {
        batt(15); batt(15) // battery low on
        temps(90); temps(90) // motor hot on
        assertEquals(listOf(WarningKind.MOTOR_HOT, WarningKind.BATTERY_LOW), mon.active)
        mon.config = mon.config.copy(controllerHotC = 80)
        assertEquals(listOf(WarningKind.MOTOR_HOT, WarningKind.BATTERY_LOW), mon.active)
        assertEquals(emptyList<WarningKind>(), batt(15)) // not fired again
        mon.config = mon.config.copy(motorHotC = 95)
        assertEquals(listOf(WarningKind.BATTERY_LOW), mon.active) // only the motor latch started over
        mon.config = mon.config.copy(enabled = false)
        mon.config = mon.config.copy(enabled = true)
        assertEquals(emptyList<WarningKind>(), mon.active)
    }

    @Test fun parkingThenSwitchingOffIsQuiet() {
        t += 1000; mon.update(Sample(connected = true, linkLost = false, speedKmh = 20.0))
        repeat(10) { t += 1000; mon.update(Sample(connected = true, linkLost = false, speedKmh = 0.0)) }
        t += 1000
        assertEquals(emptyList<WarningKind>(), mon.update(Sample(connected = false, linkLost = true)))
    }

    @Test fun lostAfterSilenceWhileMovingFires() {
        t += 1000; mon.update(Sample(connected = true, linkLost = false, speedKmh = 20.0))
        t += 5000; mon.update(Sample(connected = false, linkLost = false)) // stale, not yet lost
        t += 5000
        assertEquals(listOf(WarningKind.CONNECTION_LOST), mon.update(Sample(connected = false, linkLost = true)))
    }

    @Test fun alertsAreRateLimited() {
        var now = 0L
        val a = WarningAlerts({ now })
        a.offer(listOf(WarningKind.BATTERY_LOW))
        assertEquals(WarningKind.BATTERY_LOW, a.next(blocked = false))
        // Same kind again within 5 min: banner only.
        now += 60_000; a.offer(listOf(WarningKind.BATTERY_LOW))
        assertEquals(null, a.next(false))
        // Another kind within 30 s of the last vibration waits for the gap.
        now = 300_000; a.offer(listOf(WarningKind.MOTOR_HOT)); assertEquals(WarningKind.MOTOR_HOT, a.next(false))
        now += 5_000; a.offer(listOf(WarningKind.CONTROLLER_HOT))
        assertEquals(null, a.next(false))
        now += 25_000
        assertEquals(WarningKind.CONTROLLER_HOT, a.next(false))
        // Blocked (another vibration has priority): kept, then played.
        now += 40_000; a.offer(listOf(WarningKind.BATTERY_CRITICAL))
        assertEquals(null, a.next(blocked = true))
        now += 2_000
        assertEquals(WarningKind.BATTERY_CRITICAL, a.next(false))
        // A waiting warning is dropped after a minute.
        now += 40_000; a.offer(listOf(WarningKind.CONNECTION_LOST))
        now += 61_000
        assertEquals(null, a.next(false))
    }

    @Test fun alternatingWarningVibratesRarely() {
        var now = 0L
        val a = WarningAlerts({ now })
        var buzzes = 0
        repeat(600) { // ten minutes of a warning firing every second
            now += 1000
            a.offer(listOf(WarningKind.MOTOR_HOT))
            if (a.next(false) != null) buzzes++
        }
        assertEquals(2, buzzes)
    }

    @Test fun alertsClearAndDrop() {
        var now = 1_000_000L
        val a = WarningAlerts({ now })
        a.offer(listOf(WarningKind.BATTERY_LOW))
        a.clear()
        assertEquals(null, a.next(blocked = false))
        now += WarningAlerts.PER_KIND_MS + 1
        a.offer(listOf(WarningKind.BATTERY_LOW))
        a.drop(WarningKind.MOTOR_HOT) // a different kind: kept
        a.drop(WarningKind.BATTERY_LOW)
        assertEquals(null, a.next(blocked = false))
        now += WarningAlerts.PER_KIND_MS + 1
        a.offer(listOf(WarningKind.BATTERY_LOW))
        a.drop(WarningKind.MOTOR_HOT)
        assertEquals(WarningKind.BATTERY_LOW, a.next(blocked = false))
    }
}
