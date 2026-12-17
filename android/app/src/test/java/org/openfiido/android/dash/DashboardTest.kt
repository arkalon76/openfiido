package org.openfiido.android.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.openfiido.android.ble.LinkState
import java.io.File

/** [DashCore] with a fake bike, clock, settings and storage dir; disk work runs inline. */
class DashboardTest {
    @get:Rule val tmp = TemporaryFolder()

    private var t = 1_700_000_000_000L
    private var state = LinkState.IDLE
    private var speed: Double? = null
    private var odo = 100.0
    private var batt = 80
    private var busy = false
    private val buzzed = ArrayList<WarningKind>()

    private val settings = object : DashSettings {
        override var rangeTotals: String? = null
        override var warnings: WarningConfig = WarningConfig()
    }

    private fun sample(): Sample =
        if (state != LinkState.READY) Sample(connected = false, linkLost = state == LinkState.RECONNECTING || state == LinkState.FAILED)
        else Sample(
            connected = true, linkLost = false, speedKmh = speed, odometerKm = Math.floor(odo * 10) / 10,
            batteryPct = batt, batteryAt = t, assist = 2,
        )

    private fun core() = DashCore(
        dir = tmp.root,
        settings = settings,
        read = { DashInput(sample(), state) },
        vibrate = { buzzed += it },
        modeBusy = { busy },
        clock = { t },
    ).also { it.start() }

    private lateinit var dash: DashCore

    @Before fun setUp() { dash = core() }

    private fun tick(n: Int = 1) = repeat(n) { t += 1000; dash.step() }

    /** Rides [seconds] at [kmh] with the link READY. */
    private fun ride(seconds: Int, kmh: Double = 20.0) {
        state = LinkState.READY
        speed = kmh
        repeat(seconds) { t += 1000; odo += kmh / 3600; dash.step() }
        speed = 0.0
    }

    private val checkpoint get() = File(tmp.root, RideStore.CHECKPOINT_NAME)

    @Test fun rideEndsOnDisconnectAndIsSaved() {
        tick(3)
        ride(300)
        assertTrue(dash.rideInProgress)
        state = LinkState.IDLE
        tick()
        assertFalse(dash.rideInProgress)
        val r = dash.rides.value.single()
        assertEquals(r, dash.finished.value)
        assertFalse(checkpoint.exists())
        // Saved: a fresh start reads it back.
        assertEquals(RideJson.encode(listOf(r)), RideJson.encode(core().rides.value))
    }

    @Test fun rideEndsAfterStandingStill() {
        ride(300)
        tick(RideRecorder.END_AFTER_MS.toInt() / 1000 + 2)
        assertEquals(1, dash.rides.value.size)
        assertFalse(checkpoint.exists())
    }

    @Test fun shortRideIsDroppedWithItsCheckpoint() {
        ride(70) // checkpointed after a minute, but too short to keep
        assertTrue(checkpoint.exists())
        state = LinkState.IDLE
        tick()
        assertTrue(dash.rides.value.isEmpty())
        assertFalse(checkpoint.exists())
        assertNull(dash.finished.value)
    }

    @Test fun checkpointIsWrittenAndTheRideContinuesAfterProcessDeath() {
        ride(130)
        assertTrue(checkpoint.exists())
        val start = RideJson.decode(checkpoint.readText()).single().startMs
        // The app is killed and restarted 30 s later, not yet connected.
        t += 30_000
        state = LinkState.IDLE
        dash = core()
        tick(5)
        assertTrue(dash.rideInProgress) // not ended by the IDLE it starts in
        assertTrue(dash.rides.value.isEmpty())
        ride(300)
        state = LinkState.IDLE
        tick()
        val r = dash.rides.value.single() // one ride, not two
        assertEquals(start, r.startMs)
        assertEquals(430.0 * 20 / 3600, r.distanceKm, 0.3)
        assertFalse(checkpoint.exists())
    }

    @Test fun oldCheckpointIsFinalisedIntoTheLog() {
        ride(300)
        val cp = RideJson.decode(checkpoint.readText()).single()
        t += RideRecorder.END_AFTER_MS + 60_000
        dash = core()
        assertEquals(listOf(cp.startMs), dash.rides.value.map { it.startMs })
        assertFalse(checkpoint.exists())
        tick(3)
        assertFalse(dash.rideInProgress)
        assertEquals(1, core().rides.value.size) // not added twice
    }

    @Test fun summaryShownOnceAndClearedOnDismiss() {
        ride(300); state = LinkState.IDLE; tick()
        assertNotNull(dash.finished.value)
        dash.summaryShown()
        tick(30)
        assertNull(dash.finished.value)
    }

    @Test fun summaryClearedAfterTenMinutes() {
        ride(300); state = LinkState.IDLE; tick()
        tick((DashCore.SUMMARY_MS / 1000).toInt() - 5)
        assertNotNull(dash.finished.value)
        tick(10)
        assertNull(dash.finished.value)
    }

    @Test fun summaryStaysThroughABriefPushAndGoesWhenTheNextRealRideRuns() {
        ride(300); state = LinkState.IDLE; tick()
        assertNotNull(dash.finished.value)
        ride(10) // pushing the bike a few metres
        assertTrue(dash.rideInProgress)
        assertNotNull(dash.finished.value)
        ride(150) // now a ride worth keeping
        assertNull(dash.finished.value)
    }

    @Test fun recoveredHistoryIsSavedAtOnce() {
        val f = File(tmp.root, "rides.json")
        RideStore(f).save((1..5).map { Ride(it * 1_000_000L, it * 1_000_000L + 600_000, 3.0, 500, null, null, null, null, null, null, null) })
        f.writeText(f.readText().dropLast(3))
        dash = core()
        assertEquals(4, dash.rides.value.size)
        assertEquals(4, RideJson.decode(f.readText()).size) // a good log again, not only in memory
    }

    @Test fun deleteAndClearReportNothingWhenTheyWork() {
        ride(300); state = LinkState.IDLE; tick()
        dash.deleteRide(dash.rides.value.single())
        assertTrue(dash.rides.value.isEmpty())
        assertTrue(core().rides.value.isEmpty())
        dash.clearRides()
        assertNull(dash.problem.value)
    }

    @Test fun clearReportsAFailure() {
        ride(300); state = LinkState.IDLE; tick()
        tmp.root.setWritable(false)
        try {
            dash.clearRides()
        } finally {
            tmp.root.setWritable(true)
        }
        assertNotNull(dash.problem.value)
        dash.problemShown()
        assertNull(dash.problem.value)
    }

    private fun lowBattery(seconds: Int) {
        state = LinkState.READY; speed = 0.0; batt = 15
        tick(seconds)
    }

    @Test fun warningVibratesWhenFree() {
        lowBattery(15)
        assertEquals(listOf(WarningKind.BATTERY_LOW), buzzed)
        assertEquals(listOf(WarningKind.BATTERY_LOW), dash.warnings.value)
    }

    @Test fun warningHeldWhileModeBusy() {
        busy = true
        lowBattery(20)
        assertTrue(buzzed.isEmpty())
        assertEquals(listOf(WarningKind.BATTERY_LOW), dash.warnings.value) // the banner is not held
        busy = false
        tick()
        assertEquals(listOf(WarningKind.BATTERY_LOW), buzzed)
    }

    @Test fun warningHeldWhileTheSpeedIsBeingTapped() {
        state = LinkState.READY; speed = 0.0; batt = 15
        repeat(20) { dash.noteTouch(); tick() }
        assertTrue(buzzed.isEmpty())
        tick(2)
        assertTrue(buzzed.isEmpty()) // within 3 s of the last touch
        tick(2)
        assertEquals(listOf(WarningKind.BATTERY_LOW), buzzed)
    }

    @Test fun pendingWarningClearedWhenWarningsAreSwitchedOff() {
        busy = true
        lowBattery(15)
        dash.setWarningConfig(settings.warnings.copy(enabled = false))
        busy = false
        tick(5)
        assertTrue(buzzed.isEmpty())
        assertFalse(settings.warnings.enabled)
    }

    @Test fun dismissedWarningDoesNotVibrateLater() {
        busy = true
        lowBattery(15)
        dash.dismissWarning(WarningKind.BATTERY_LOW)
        assertTrue(dash.warnings.value.isEmpty())
        busy = false
        tick(5)
        assertTrue(buzzed.isEmpty())
    }

    @Test fun clearAllRemovesRecoveryCopiesAndAStaleCheckpoint() {
        ride(300); state = LinkState.IDLE; tick()
        ride(300); state = LinkState.IDLE; tick() // second save leaves a .prev
        File(tmp.root, "rides.json.bad-1").writeText("old")
        checkpoint.writeText(RideJson.encode(dash.rides.value.take(1))) // stale, no ride in progress
        assertTrue(File(tmp.root, "rides.json.prev").exists())
        dash.clearRides()
        assertTrue(dash.rides.value.isEmpty())
        assertFalse(File(tmp.root, "rides.json.prev").exists())
        assertFalse(File(tmp.root, "rides.json.bad-1").exists())
        assertFalse(checkpoint.exists())
        assertTrue(core().rides.value.isEmpty())
    }

    @Test fun clearAllKeepsTheCheckpointOfARideInProgress() {
        ride(130)
        assertTrue(checkpoint.exists())
        dash.clearRides()
        assertTrue(checkpoint.exists())
        assertTrue(dash.rideInProgress)
    }

    @Test fun rangeTotalsAreSavedToSettings() {
        state = LinkState.READY
        for (b in 80 downTo 70) { batt = b; ride(60, 30.0) } // 0.5 km per %
        assertNotNull(settings.rangeTotals)
        dash.resetRange()
        assertNull(settings.rangeTotals)
        assertEquals(RangeEstimate.Unknown, dash.range.value)
    }
}
