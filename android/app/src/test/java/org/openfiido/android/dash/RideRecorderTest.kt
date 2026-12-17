package org.openfiido.android.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideRecorderTest {
    private var t = 1_000_000L
    private val rec = RideRecorder({ t })

    private fun s(speed: Double?, odo: Double?, batt: Int? = 80, assist: Int? = 2, motor: Int? = 40, ctrl: Int? = 35, connected: Boolean = true) =
        Sample(connected = connected, linkLost = !connected, speedKmh = speed, odometerKm = odo, batteryPct = batt, assist = assist,
            motorTempC = motor, controllerTempC = ctrl)

    /** One sample per second at [speed]; the odometer follows the speed. Returns the final odometer. */
    private fun ride(seconds: Int, speed: Double, odo0: Double, batt: Int = 80, assist: Int = 2, out: MutableList<Ride>? = null): Double {
        var odo = odo0
        repeat(seconds) {
            t += 1000
            odo += speed / 3600.0
            rec.update(s(speed, Math.floor(odo * 10) / 10, batt, assist))?.let { out?.add(it) }
        }
        return odo
    }

    private fun stand(seconds: Int, odo: Double, out: MutableList<Ride>, connected: Boolean = true, batt: Int = 80) {
        repeat(seconds) {
            t += 1000
            rec.update(if (connected) s(0.0, Math.floor(odo * 10) / 10, batt) else s(null, null, null, null, null, null, connected = false))?.let { out += it }
        }
    }

    @Test fun recordsARide() {
        val out = ArrayList<Ride>()
        stand(10, 500.0, out)
        assertFalse(rec.inProgress)
        val start = t
        val odo = ride(600, 20.0, 500.0, batt = 80, out = out) // 10 min at 20 km/h ≈ 3.3 km
        assertTrue(rec.inProgress)
        stand(179, odo, out)
        assertTrue(out.isEmpty())
        stand(2, odo, out)
        assertEquals(1, out.size)
        val r = out[0]
        assertEquals(start + 1000, r.startMs)
        assertEquals(start + 600_000, r.endMs) // last moving sample
        assertEquals(3.3, r.distanceKm, 0.11)
        assertEquals(599, r.movingS)
        assertEquals(20.0, r.avgKmh!!, 0.8)
        assertEquals(20.0, r.topKmh!!, 1e-9)
        assertEquals(2.0, r.avgAssist!!, 1e-9)
        assertEquals(40, r.peakMotorC)
        assertFalse(rec.inProgress)
    }

    @Test fun shortReconnectContinuesTheRide() {
        val out = ArrayList<Ride>()
        var odo = ride(300, 20.0, 100.0, out = out)
        stand(60, odo, out, connected = false) // a one-minute drop while riding on
        odo += 20.0 / 60 // 0.33 km ridden during the gap
        odo = ride(300, 20.0, odo, out = out)
        stand(200, odo, out)
        assertEquals(1, out.size)
        assertEquals(3.6, out[0].distanceKm, 0.15) // includes the gap distance
        assertEquals(598, out[0].movingS) // the gap is not moving time
    }

    @Test fun longDisconnectEndsTheRide() {
        val out = ArrayList<Ride>()
        ride(300, 20.0, 100.0, out = out)
        stand(181, 0.0, out, connected = false)
        assertEquals(1, out.size)
    }

    @Test fun noiseIsDropped() {
        val out = ArrayList<Ride>()
        ride(5, 8.0, 100.0, out = out) // a few seconds of a glitchy speed
        stand(200, 100.0, out)
        assertTrue(out.isEmpty())
        assertFalse(rec.inProgress)
    }

    @Test fun odometerIncreaseStartsARide() {
        t += 1000; rec.update(s(null, 100.0))
        t += 1000; rec.update(s(null, 100.1))
        assertTrue(rec.inProgress)
    }

    @Test fun odometerGlitchesAreSkipped() {
        val out = ArrayList<Ride>()
        var odo = ride(300, 20.0, 100.0, out = out)
        t += 1000; rec.update(s(20.0, 50.0)) // backwards
        t += 1000; rec.update(s(20.0, 5000.0)) // jump
        t += 1000; rec.update(s(20.0, 5000.1)) // 0.1 km in 1 s is too fast: re-based, not counted
        odo = ride(300, 20.0, 5000.1, out = out)
        stand(200, odo, out)
        assertEquals(1, out.size)
        assertEquals(3.33, out[0].distanceKm, 0.15)
    }

    @Test fun batteryUsedNeverNegativeAndPeaks() {
        val r = Ride(0, 1000, 1.0, 1, null, null, 50, 55, null, null, null)
        assertEquals(0, r.batteryUsed)
        assertNull(r.copy(batteryEnd = null).batteryUsed)

        val out = ArrayList<Ride>()
        t += 1000; rec.update(s(10.0, 1.0, batt = 90, motor = 50, ctrl = 30))
        t += 1000; rec.update(s(10.0, 1.0, batt = 89, motor = 95, ctrl = 40))
        t += 1000; rec.update(s(10.0, 1.0, batt = null, motor = null, ctrl = null))
        val odo = ride(120, 20.0, 1.0, batt = 85, out = out)
        stand(200, odo, out, batt = 85)
        val ride = out.single()
        assertEquals(90, ride.batteryStart)
        assertEquals(85, ride.batteryEnd)
        assertEquals(5, ride.batteryUsed)
        assertEquals(95, ride.peakMotorC)
        assertEquals(40, ride.peakControllerC)
    }

    @Test fun clockGoingBackDoesNotHang() {
        val out = ArrayList<Ride>()
        val odo = ride(200, 20.0, 1.0, out = out)
        t -= 3_600_000 // clock set back an hour
        stand(181, odo, out)
        assertNotNull(out.singleOrNull())
    }

    @Test fun odometerOnlyRideWithoutMovingTimeIsDropped() {
        val out = ArrayList<Ride>()
        // Starts by odometer, moves 0.3 km, but speed never reported: no moving time.
        t += 1000; rec.update(s(null, 10.0))
        for (i in 1..3) { t += 1000; rec.update(s(null, 10.0 + i / 10.0)) }
        assertTrue(rec.inProgress)
        stand(200, 10.3, out)
        assertTrue(out.isEmpty())
    }

    @Test fun shortRidesAreDropped() {
        val out = ArrayList<Ride>()
        // 0.6 km but only 90 s moving (a spoofed burst at 24 km/h).
        var odo = ride(90, 24.0, 100.0, out = out)
        stand(200, odo, out)
        // 3 min moving but only 0.25 km (walking the bike).
        odo = ride(180, 5.0, odo, out = out)
        stand(200, odo, out)
        assertTrue(out.isEmpty())
        assertFalse(RideRecorder.keep(Ride(0, 1, Double.NaN, 600, null, null, null, null, null, null, null)))
    }

    @Test fun endNowFinishesAtOnce() {
        val out = ArrayList<Ride>()
        ride(300, 20.0, 100.0, out = out)
        assertTrue(rec.inProgress)
        val r = rec.endNow()
        assertNotNull(r)
        assertFalse(rec.inProgress)
        assertEquals(1.6, r!!.distanceKm, 0.15)
        assertNull(rec.endNow())
    }

    @Test fun checkpointGivesTheRideSoFar() {
        val out = ArrayList<Ride>()
        assertNull(rec.checkpoint())
        ride(300, 20.0, 100.0, out = out)
        val c = rec.checkpoint()!!
        assertEquals(1.6, c.distanceKm, 0.15)
        assertTrue(RideRecorder.keep(c))
        assertTrue(rec.inProgress) // a checkpoint does not end the ride
    }

    @Test fun resumeContinuesACheckpointedRide() {
        val out = ArrayList<Ride>()
        stand(5, 100.0, out)
        val start = t + 1000
        var odo = ride(300, 20.0, 100.0, out = out)
        val cp = rec.checkpoint()!!
        // The app is killed; a new recorder picks the ride up a minute later.
        t += 60_000
        val again = RideRecorder({ t })
        assertTrue(again.resume(cp))
        assertFalse(again.resume(cp)) // one ride at a time
        assertTrue(again.inProgress)
        repeat(300) { t += 1000; odo += 20.0 / 3600; again.update(s(20.0, Math.floor(odo * 10) / 10))?.let { out += it } }
        repeat(200) { t += 1000; again.update(s(0.0, Math.floor(odo * 10) / 10))?.let { out += it } }
        val r = out.single()
        assertEquals(start, r.startMs)
        assertEquals(3.3, r.distanceKm, 0.25)
        assertEquals(599.0, r.movingS.toDouble(), 3.0)
    }

    @Test fun resumedRideEndsIfTheBikeNeverComesBack() {
        val out = ArrayList<Ride>()
        stand(5, 100.0, out)
        ride(300, 20.0, 100.0, out = out)
        val cp = rec.checkpoint()!!
        val again = RideRecorder({ t })
        assertTrue(again.resume(cp))
        var ended: Ride? = null
        repeat(200) { t += 1000; again.update(Sample.OFFLINE)?.let { ended = it } }
        assertNotNull(ended)
        assertEquals(cp.startMs, ended!!.startMs)
        assertFalse(again.inProgress)
    }

    @Test fun hostileValuesAreClampedAtRecordTime() {
        val out = ArrayList<Ride>()
        t += 1000; rec.update(s(150.0, 0.0, batt = 300, motor = 999, ctrl = -100, assist = 9))
        var odo = 0.0
        repeat(200) {
            t += 1000; odo += 0.0166 // ~60 km/h, the most a ride step allows
            rec.update(s(150.0, odo, batt = 300, motor = 999, ctrl = -100, assist = 9))?.let { out += it }
        }
        repeat(200) { t += 1000; rec.update(s(0.0, odo, batt = 300, motor = 999, ctrl = -100))?.let { out += it } }
        val r = out.single()
        assertNull(r.topKmh)
        assertNull(r.batteryStart)
        assertNull(r.peakMotorC)
        assertNull(r.peakControllerC)
        assertNull(r.avgAssist)
        assertTrue(r.distanceKm <= r.movingS / 3600.0 * RideRecorder.MAX_AVG_KMH + 1e-9)
        // What is shown is what reloads.
        val text = RideJson.encode(listOf(r))
        val back = RideJson.decode(text).single()
        assertEquals(text, RideJson.encode(listOf(back)))
        assertEquals(r.distanceKm, back.distanceKm, 1e-3)
    }

    @Test fun rideOdometerStepIsTight() {
        val out = ArrayList<Ride>()
        stand(5, 100.0, out)
        // The odometer says +0.1 km every second (360 km/h) while the speed says 20.
        var odo = 100.0
        repeat(300) { t += 1000; odo += 0.1; rec.update(s(20.0, odo))?.let { out += it } }
        repeat(200) { t += 1000; rec.update(s(0.0, odo))?.let { out += it } }
        // Every step is rejected, so nothing is counted (too short to keep).
        assertTrue(out.isEmpty() || out.single().distanceKm < 0.5)
    }
}
