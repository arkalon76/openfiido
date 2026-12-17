package org.openfiido.android.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeEstimatorTest {
    private var t = 0L
    private val est = RangeEstimator({ t })

    private fun s(odo: Double?, batt: Int?, assist: Int? = 2, connected: Boolean = true) =
        Sample(connected = connected, linkLost = false, odometerKm = odo, batteryPct = batt, assist = assist)

    /** Rides [km] in 0.1 km steps of 12 s each (30 km/h) while the battery falls linearly from [from] to [to]. */
    private fun ride(startOdo: Double, km: Double, from: Int, to: Int, assist: Int = 2): Double {
        val steps = Math.round(km * 10).toInt()
        for (i in 0..steps) {
            t += 12_000
            val batt = from - ((from - to) * i / steps.toDouble()).toInt()
            est.update(s(startOdo + i / 10.0, batt, assist))
        }
        return startOdo + steps / 10.0
    }

    @Test fun learningUntilEnoughData() {
        assertEquals(RangeEstimate.Learning, est.estimate(80, 2))
        ride(100.0, 2.0, 80, 78) // 2 km and 1 % after the first boundary: not enough
        assertEquals(RangeEstimate.Learning, est.estimate(78, 2))
    }

    @Test fun learnsKmPerPercentForTheLevel() {
        ride(100.0, 20.0, 80, 60) // 1 km per % ridden
        val e = est.estimate(50, 2)
        assertTrue(e is RangeEstimate.Km)
        e as RangeEstimate.Km
        assertTrue(e.forLevel)
        assertEquals(50.0, e.km.toDouble(), 3.0)
        val pool = est.totals.levels[2]!!
        assertEquals(pool.km, est.totals.overall.km, 1e-9)
    }

    @Test fun fallsBackToOverallForAnUnlearnedLevel() {
        ride(100.0, 20.0, 80, 60, assist = 1)
        val e = est.estimate(50, 4) as RangeEstimate.Km
        assertFalse(e.forLevel)
    }

    private var odo = 100.0

    /** Rides [km] at 30 km/h in 10 s steps with the battery reading [batt] the whole time. */
    private fun at(batt: Int, km: Double = 0.5, assist: Int = 2, speed: Double? = null): Boolean {
        val steps = Math.max(1, Math.round(km / 0.08333).toInt())
        var changed = false
        for (i in 1..steps) {
            t += 10_000
            odo += km / steps
            if (est.update(Sample(connected = true, linkLost = false, odometerKm = odo, batteryPct = batt, assist = assist, speedKmh = speed))) changed = true
        }
        return changed
    }

    @Test fun firstPartialPercentIsDropped() {
        at(80, 1.5) // inside the 80 % step
        assertFalse(at(79, 1.0)) // boundary only, nothing learned
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
        assertTrue(at(78, 1.0))
        assertEquals(1.0, est.totals.overall.pct, 1e-9)
        assertEquals(1.0, est.totals.overall.km, 0.1)
    }

    @Test fun shortSagUnderLoadIsIgnored() {
        at(80, 0.5)
        at(79, 1.0) // boundary
        at(76, 0.08) // 10 s sag of 3 points
        at(79, 0.5) // back: no drop, no restart
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
        assertTrue(at(78, 1.0))
        assertEquals(1.0, est.totals.overall.pct, 1e-9)
        assertEquals(1.58, est.totals.overall.km, 0.1)
    }

    @Test fun periodicSagsKeepTheEstimateNearTruth() {
        // True consumption: 1 km per %. Every minute a 3-point sag for 10 s (a hill or a sprint).
        var batt = 90
        var km = 0.0
        at(batt, 0.5)
        while (batt > 50) {
            for (i in 0 until 12) { // 12 x 10 s at 30 km/h = 1 km per %
                t += 10_000; odo += 1.0 / 12; km += 1.0 / 12
                val sag = (i % 6 == 3)
                est.update(Sample(connected = true, linkLost = false, odometerKm = odo, batteryPct = if (sag) batt - 3 else batt, assist = 2))
            }
            batt--
        }
        val e = est.estimate(50, 2) as RangeEstimate.Km
        assertEquals(50.0, e.km.toDouble(), 6.0)
    }

    @Test fun longSagThatRecoversIsUndone() {
        at(80, 0.5)
        at(79, 1.0) // boundary
        at(78, 1.0) // learned 1 %
        val before = est.totals
        assertTrue(at(75, 0.3)) // a 30 s climb: 3 points held long enough to commit
        assertTrue(est.totals.overall.pct > before.overall.pct)
        assertTrue(at(78, 0.1)) // recovers by 3: the commit is undone
        assertEquals(before, est.totals)
    }

    @Test fun wobbleUnderLoadIsNotCountedTwice() {
        at(80); at(79) // boundary
        at(78) // +1 %
        at(79); at(78) // wobble up and back down: not a new low
        assertEquals(1.0, est.totals.overall.pct, 1e-9)
        at(77)
        assertEquals(2.0, est.totals.overall.pct, 1e-9)
    }

    @Test fun chargingRestartsTheSegment() {
        at(50); at(49)
        at(60) // charged
        assertFalse(at(59)) // new boundary, not a 10 % drop
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
    }

    @Test fun odometerBackwardsOrJumpRestarts() {
        at(50); at(49)
        t += 10_000; odo -= 1.0; est.update(s(odo, 49)) // backwards
        assertFalse(at(48)) // boundary again
        t += 10_000; odo += 50.0; est.update(s(odo, 48)) // jump of 50 km
        assertFalse(at(47))
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
    }

    @Test fun odometerFasterThanTimeAllowsRestarts() {
        at(80); at(79) // boundary
        // A spoofed peer: +1.9 km every second (6840 km/h). Never learned.
        repeat(40) { t += 1000; odo += 1.9; est.update(s(odo, 78)) }
        repeat(40) { t += 1000; odo += 1.9; est.update(s(odo, 77)) }
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
        assertEquals(RangeEstimate.Learning, est.estimate(100, 2))
    }

    @Test fun odometerFasterThanReportedSpeedRestarts() {
        at(80, speed = 5.0); at(79, speed = 5.0)
        // 0.25 km per 10 s is 90 km/h while the bike says 5 km/h.
        repeat(6) {
            t += 10_000; odo += 0.25
            assertFalse(est.update(Sample(connected = true, linkLost = false, odometerKm = odo, batteryPct = 78, assist = 2, speedKmh = 5.0)))
        }
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
    }

    @Test fun unbelievableKmPerPercentIsNotLearned() {
        at(80); at(79) // boundary
        at(79, 6.0) // 6 km at 79 % ...
        assertFalse(at(78, 0.3)) // ... is more than 3 km per %
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
    }

    @Test fun poisonedStoredTotalsAreDropped() {
        val bad = RangeTotals(mapOf(2 to Pool(1000.0, 5.0)), Pool(999.0, 3.0))
        assertEquals(RangeTotals(), RangeTotals.decode(bad.encode()))
        assertEquals(RangeEstimate.Learning, RangeEstimator({ 0L }, bad).estimate(100, 2))
    }

    @Test fun staleOrGapRestarts() {
        at(50); at(49)
        t += 1000; est.update(s(null, null, connected = false))
        assertFalse(at(48)) // boundary after the gap
        t += 60_000; est.update(s(odo, 48)) // long gap
        assertFalse(at(47))
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
    }

    @Test fun bigBatteryDropIsIgnored() {
        at(80); at(79)
        assertFalse(at(40))
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
    }

    @Test fun dropSharedByDistanceAcrossLevels() {
        at(80, assist = 1); at(79, 0.333, assist = 1) // boundary after 30 s
        at(79, 0.3, assist = 1)
        at(79, 0.5, assist = 3)
        at(78, 0.5, assist = 3) // drop: everything before this reading counts
        val l1 = est.totals.levels[1]!!
        val l3 = est.totals.levels[3]!!
        assertEquals(1.0, l1.pct + l3.pct, 1e-9)
        assertEquals(l1.km / (l1.km + l3.km), l1.pct, 1e-9)
        assertTrue(l3.km > l1.km)
    }

    @Test fun estimateNeverNaNOrNegative() {
        val e = RangeEstimator({ 0L }, RangeTotals(mapOf(2 to Pool(0.0, 10.0)), Pool(5.0, 0.0)))
        assertEquals(RangeEstimate.Learning, e.estimate(50, 2))
        assertEquals(RangeEstimate.Unknown, e.estimate(null, 2))
        assertEquals(RangeEstimate.Unknown, e.estimate(150, 2))
        val huge = RangeEstimator({ 0L }, RangeTotals(overall = Pool(1e9, 3.0)))
        assertEquals(RangeEstimate.Learning, huge.estimate(100, null)) // not believable
        val far = RangeEstimator({ 0L }, RangeTotals(overall = Pool(6.0, 3.0))) // 2 km/%, the most believed
        assertEquals(RangeEstimate.Km(200, false), far.estimate(100, null))
        val tooFar = RangeEstimator({ 0L }, RangeTotals(overall = Pool(7.5, 3.0)))
        assertEquals(RangeEstimate.Learning, tooFar.estimate(100, null))
        val zero = RangeEstimator({ 0L }, RangeTotals(overall = Pool(10.0, 10.0)))
        assertEquals(RangeEstimate.Km(0, false), zero.estimate(0, 0))
    }

    @Test fun poolIsCappedSoNewRidingCounts() {
        val p = Pool(400.0, 400.0).capped(200.0)
        assertEquals(200.0, p.pct, 1e-9)
        assertEquals(200.0, p.km, 1e-9)
    }

    @Test fun totalsRoundTripAndTolerateJunk() {
        val tot = RangeTotals(mapOf(0 to Pool(5.5, 3.0), 3 to Pool(30.0, 20.0)), Pool(35.5, 23.0))
        val back = RangeTotals.decode(tot.encode())
        assertEquals(tot.overall.km, back.overall.km, 1e-3)
        assertEquals(tot.levels[3]!!.pct, back.levels[3]!!.pct, 1e-3)
        assertEquals(RangeTotals(), RangeTotals.decode(null))
        assertEquals(RangeTotals(), RangeTotals.decode("garbage"))
        val bad = RangeTotals.decode("o:NaN,1;2:-5,3;9:1,1;1:4,2;x")
        assertEquals(Pool(), bad.overall)
        assertEquals(setOf(1), bad.levels.keys)
    }

    @Test fun resetForgets() {
        ride(100.0, 20.0, 80, 60)
        est.reset()
        assertEquals(RangeTotals(), est.totals)
        assertEquals(RangeEstimate.Learning, est.estimate(50, 2))
    }

    @Test fun repeatedSustainedSagsDoNotStarve() {
        // True consumption 1 km per %. Every other % a 3-point sag held 30 s (long enough to
        // commit) that then recovers. Each rollback keeps the distance ridden before the sag.
        var batt = 90
        at(batt, 0.5)
        while (batt > 60) {
            at(batt, 0.5)
            if (batt % 2 == 0) at(batt - 3, 0.25)
            at(batt, 0.5)
            batt--
        }
        at(batt, 0.5)
        val pool = est.totals.overall
        assertTrue("learned ${pool.pct} %", pool.pct >= 20.0)
        assertEquals(1.0, pool.km / pool.pct, 0.25)
    }

    @Test fun perTickSlackSpoofIsNeverLearned() {
        for (speed in listOf(null, 25.0, 200.0)) {
            est.reset()
            at(80, speed = speed); at(79, speed = speed) // boundary
            // +0.1 km every second (360 km/h), each step small on its own.
            for (b in 78 downTo 70) repeat(60) {
                t += 1000; odo += 0.1
                est.update(Sample(connected = true, linkLost = false, odometerKm = odo, batteryPct = b, assist = 2, speedKmh = speed))
            }
            assertEquals("speed $speed", 0.0, est.totals.overall.pct, 1e-9)
        }
    }

    @Test fun realRidingAtOneSecondTicksIsLearned() {
        // 25 km/h, the 0.1 km odometer stepping every 14.4 s, read every second.
        at(80, speed = 25.0); at(79, speed = 25.0)
        var exact = odo
        for (b in 78 downTo 70) repeat(72) { // 72 s at 25 km/h = 0.5 km per %
            t += 1000; exact += 25.0 / 3600
            est.update(Sample(connected = true, linkLost = false, odometerKm = Math.floor(exact * 10) / 10, batteryPct = b, assist = 2, speedKmh = 25.0))
        }
        assertTrue(est.totals.overall.pct >= 7.0)
    }

    @Test fun sagsWithPartialRecoveryStayNearTruth() {
        // True use 1 km per % at 25 km/h, read every second. Every 5 minutes the reading sags
        // 4 or 5 points for 40 to 90 s; the true charge keeps falling meanwhile, so the reading
        // often comes back one lower than before the sag.
        val kmh = 25.0
        var exact = odo
        var charge = 95.0
        val sags = listOf(4 to 40, 5 to 60, 4 to 90, 5 to 75, 4 to 55)
        var i = 0
        var sagLeft = 0
        var depth = 0
        while (charge > 25.0) {
            t += 1000; i++
            exact += kmh / 3600; charge -= kmh / 3600 // 1 % per km
            if (i % 300 == 0) { val (d, len) = sags[(i / 300) % sags.size]; depth = d; sagLeft = len }
            val shown = Math.floor(charge).toInt() - if (sagLeft > 0) depth else 0
            if (sagLeft > 0) sagLeft--
            est.update(Sample(connected = true, linkLost = false, odometerKm = Math.floor(exact * 10) / 10,
                batteryPct = shown, batteryAt = t, assist = 2, speedKmh = kmh))
        }
        val pool = est.totals.overall
        assertTrue("learned ${pool.pct} %", pool.pct >= 30.0)
        assertEquals(1.0, pool.km / pool.pct, 0.15)
        val e = est.estimate(50, 2) as RangeEstimate.Km
        assertEquals(50.0, e.km.toDouble(), 7.5)
    }

    @Test fun stuckOdometerCannotDriveTheEstimateDown() {
        ride(100.0, 20.0, 80, 60) // learned 1 km per %
        val before = est.estimate(50, 2)
        // Odometer held still while the battery steps down 5 % every 26 s, for 25 minutes.
        var b = 100
        repeat(25 * 60) { sec ->
            t += 1000
            if (sec % 26 == 0) { b -= 5; if (b < 5) b = 100 }
            est.update(Sample(connected = true, linkLost = false, odometerKm = 500.0, batteryPct = b, batteryAt = t, assist = 2, speedKmh = 20.0))
        }
        assertEquals(before, est.estimate(50, 2))
    }

    @Test fun tooFewKmPerPercentIsNotLearnedOrLoaded() {
        at(80); at(79) // boundary
        at(79, 0.05)
        at(78, 0.05) // 0.1 km for 1 %: below what a T2 can do
        assertEquals(0.0, est.totals.overall.pct, 1e-9)
        val poisoned = RangeTotals(mapOf(2 to Pool(0.5, 50.0)), Pool(0.0, 80.0))
        assertEquals(RangeTotals(), RangeTotals.decode(poisoned.encode()))
    }

    /**
     * 2.5 h at 20 km/h, 1 s ticks, odometer floored to 0.1 km, true use about 0.576 km per %.
     * Every 5 minutes a climb of 40 to 90 s sags the reading by [sag] points; it recovers by
     * less than [RangeEstimator.RISE_RESET_PCT] (the true charge keeps falling). A 40 s stop
     * every 10 minutes. Returns the estimate at 50 % and the true range at 50 %.
     */
    private fun climbsRide(sag: Int): Pair<Int, Double> {
        val e = RangeEstimator({ t })
        val kmPerPct = 0.576
        var exact = 1000.0
        var charge = 99.9
        val lens = listOf(40, 65, 90, 55)
        var sagLeft = 0
        var stopLeft = 0
        for (i in 1..(150 * 60)) {
            t += 1000
            if (i % 600 == 0) stopLeft = 40
            if (i % 300 == 150) sagLeft = lens[(i / 300) % lens.size]
            val kmh = if (stopLeft > 0) 0.0 else 20.0
            if (stopLeft > 0) stopLeft--
            exact += kmh / 3600
            charge -= kmh / 3600 / kmPerPct * (if (sagLeft > 0) 1.3 else 1.0) // climbs use a little more
            if (charge < 2) { exact -= kmh / 3600; break }
            val shown = Math.floor(charge).toInt() - if (sagLeft > 0) sag else 0
            if (sagLeft > 0) sagLeft--
            e.update(Sample(connected = true, linkLost = false, odometerKm = Math.floor(exact * 10) / 10,
                batteryPct = shown.coerceIn(0, 100), batteryAt = t, assist = 2, speedKmh = kmh))
        }
        val truth = 50 * (exact - 1000.0) / (99.9 - charge)
        return (e.estimate(50, 2) as RangeEstimate.Km).km to truth
    }

    @Test fun climbSagsThatPartlyRecoverDoNotInflateTheEstimate() {
        for (sag in 1..4) {
            val (km, truth) = climbsRide(sag)
            assertTrue("sag $sag: $km km vs ${truth.toInt()}", km <= truth * 1.15)
            assertTrue("sag $sag: $km km vs ${truth.toInt()}", km >= truth * 0.85)
        }
    }
}
