package org.openfiido.android.dash

import java.util.Locale
import kotlin.math.roundToInt

/** Learned distance against battery-% used. */
data class Pool(val km: Double = 0.0, val pct: Double = 0.0) {
    /** Enough data to trust: at least [RangeEstimator.MIN_KM] and [RangeEstimator.MIN_PCT]. */
    val enough: Boolean get() = km >= RangeEstimator.MIN_KM && pct >= RangeEstimator.MIN_PCT

    /** Between the least and the most km per % a T2 can do. */
    val believable: Boolean get() = pct > 0.0 && (km / pct).let { it >= RangeEstimator.MIN_KM_PER_PCT && it <= RangeEstimator.MAX_KM_PER_PCT }

    operator fun plus(o: Pool) = Pool(km + o.km, pct + o.pct)

    /** Scales an old pool down so new riding still counts (batteries age, seasons change). */
    fun capped(maxPct: Double): Pool = if (pct > maxPct && pct > 0) Pool(km * maxPct / pct, maxPct) else this
}

/** Totals per assist level (0..5) plus an overall pool; stored as a short text in prefs. */
data class RangeTotals(val levels: Map<Int, Pool> = emptyMap(), val overall: Pool = Pool()) {
    /** Drops pools that are not believable (for example learned from bad data by an older version). */
    fun plausible(): RangeTotals {
        fun ok(p: Pool) = p.km.isFinite() && p.pct.isFinite() && p.km >= 0 && p.pct >= 0 &&
            ((p.km == 0.0 && p.pct == 0.0) || p.believable)
        return RangeTotals(levels.filterValues(::ok), if (ok(overall)) overall else Pool())
    }

    fun encode(): String {
        val parts = ArrayList<String>()
        parts += "o:" + num(overall.km) + "," + num(overall.pct)
        for ((l, p) in levels.toSortedMap()) parts += "$l:" + num(p.km) + "," + num(p.pct)
        return parts.joinToString(";")
    }

    companion object {
        private fun num(v: Double) = String.format(Locale.US, "%.3f", v)

        /** Tolerant: a missing, empty or broken text gives empty totals; bad entries are dropped. */
        fun decode(text: String?): RangeTotals {
            if (text.isNullOrBlank()) return RangeTotals()
            val levels = HashMap<Int, Pool>()
            var overall = Pool()
            for (part in text.split(';')) {
                val kv = part.split(':')
                if (kv.size != 2) continue
                val nums = kv[1].split(',')
                if (nums.size != 2) continue
                val km = nums[0].toDoubleOrNull() ?: continue
                val pct = nums[1].toDoubleOrNull() ?: continue
                if (!km.isFinite() || !pct.isFinite() || km < 0 || pct < 0) continue
                val p = Pool(km, pct)
                if (kv[0] == "o") overall = p
                else kv[0].toIntOrNull()?.takeIf { it in 0..RangeEstimator.MAX_LEVEL }?.let { levels[it] = p }
            }
            return RangeTotals(levels, overall).plausible()
        }
    }
}

/** What the Ride screen shows next to the battery %. */
sealed class RangeEstimate {
    /** No battery reading (missing or stale): show "--". */
    object Unknown : RangeEstimate()
    /** Not enough riding learned yet. */
    object Learning : RangeEstimate()
    /** [km] left at the current battery %; [forLevel] = learned for the current assist level. */
    data class Km(val km: Int, val forLevel: Boolean) : RangeEstimate()
}

/**
 * Learns km per battery-% from the rider's own riding, using battery % only (the T2 reports
 * voltage and current as zeros).
 *
 * Battery % is a whole number and sags under load, so a lower reading only counts as a drop
 * once it has held for [HOLD_MS] and [HOLD_READINGS] distinct readings without going back up
 * to the last accepted %. The accepted % is the highest reading seen while it held, so a sag
 * inside the hold time never counts. If the battery then rises by [RISE_RESET_PCT] or more
 * within [ROLLBACK_MS] of a commit (a longer sag recovering, or charging), the commits of that
 * window that ended below the new reading are undone: the totals, the accepted % and the
 * distance go back to what they were before. If the new reading is still below where those
 * commits started (the charge really fell a little during the sag), only that real drop is
 * learned again, with all the distance ridden since. A rise beyond where they started is
 * charging and restarts the segment.
 * Distance before the first accepted drop of a segment is dropped (the
 * segment starts somewhere inside a % step). From then on, the distance ridden between
 * accepted drops is added to the pool of each assist level it was ridden at (and to the
 * overall pool), with the % drop shared out by distance.
 *
 * A segment restarts on missing or stale data, a gap of more than [MAX_GAP_MS], the odometer
 * going backwards or moving faster than allowed (a small credit, [CREDIT_MAX_KM], refilled at
 * the speed bound: the reported speed, at most [SPEED_CAP_KMH], plus a margin, else [MAX_KMH]), the battery
 * rising by [RISE_RESET_PCT] or more, or the battery falling more than [MAX_DROP_PCT] at once.
 * A drop is learned only with at least [MIN_SEG_KM] ridden and between [MIN_KM_PER_PCT] and
 * [MAX_KM_PER_PCT] km per % (what a T2 can do). A drop with too little distance or too few
 * km per % (a sag held long enough) is carried into the next drop and learned with it once the
 * two together are believable, so its % is not lost; a carry over [MAX_CARRY_PCT] is given up.
 * A drop with too many km per % is not learned.
 */
class RangeEstimator(private val clock: () -> Long, initial: RangeTotals = RangeTotals()) {
    var totals: RangeTotals = initial.plausible()
        private set

    private var lastOdo: Double? = null
    private var lastAt = 0L
    private var lastSpeed: Double? = null
    /** Odometer distance allowed right now; refilled with elapsed time at the speed bound. */
    private var credit = CREDIT_MAX_KM
    private var low = 0
    private var boundary = false
    private val pending = DoubleArray(MAX_LEVEL + 1)

    // A lower reading waiting to hold.
    private var cand: Int? = null
    private var candSince = 0L
    private var candReadings = 0
    private var candLastId = 0L
    private val candPending = DoubleArray(MAX_LEVEL + 1)

    /** A recent commit: when, the accepted % before and after it, the totals before it, and its distance. */
    private class Undo(
        val at: Long, val lowBefore: Int, val lowAfter: Int, val totals: RangeTotals, val seg: DoubleArray,
        /** The carry this commit used up (restored when it is undone). */
        val carryPct: Int, val carryFrom: Int, val carrySeg: DoubleArray,
    )

    // Drops too short or too dense to learn on their own (a sag, a short stretch), carried into
    // the next one so their % is not lost. At most [MAX_CARRY_PCT].
    private var carryPct = 0
    private var carryFrom = 0
    private val carrySeg = DoubleArray(MAX_LEVEL + 1)

    private fun clearCarry() { carryPct = 0; carrySeg.fill(0.0) }
    /** Recent commits, oldest first, for undoing a sag that recovered. */
    private val history = ArrayDeque<Undo>()

    fun reset() {
        totals = RangeTotals()
        history.clear()
        restart(null, 0, null)
    }

    private fun restart(odo: Double?, batt: Int, speed: Double?) {
        lastOdo = odo
        lastAt = clock()
        lastSpeed = speed
        credit = CREDIT_MAX_KM
        low = batt
        boundary = false
        pending.fill(0.0)
        cand = null
        history.clear() // the distance no longer joins up, so nothing before can be undone
        clearCarry()
    }

    /** Odometer step check: a token bucket, so slack is not granted again on every tick. */
    private fun stepOk(dOdo: Double, dtMs: Long, speed: Double?): Boolean {
        if (!dOdo.isFinite() || dOdo < 0.0) return false
        val a = speed
        val b = lastSpeed
        val kmh = if (a != null && b != null) {
            maxOf(a, b, 0.0).coerceAtMost(SPEED_CAP_KMH) * SPEED_FACTOR + SPEED_SLACK_KMH
        } else MAX_KMH
        credit = (credit + dtMs / 3_600_000.0 * kmh).coerceAtMost(CREDIT_MAX_KM)
        if (dOdo > credit + 1e-9) return false
        credit -= dOdo
        return true
    }

    /** Feeds one sample. True when the learned totals changed (time to save them). */
    fun update(s: Sample): Boolean {
        val odo = s.odometerKm
        val batt = s.batteryPct
        val level = s.assist
        val speed = s.speedKmh?.takeIf { it.isFinite() && it >= 0.0 }
        if (!s.connected || odo == null || !odo.isFinite() || batt == null || batt !in 0..100 ||
            level == null || level !in 0..MAX_LEVEL
        ) {
            lastOdo = null
            return false
        }
        val now = clock()
        history.removeAll { now - it.at > ROLLBACK_MS || now < it.at }
        val prevOdo = lastOdo
        val dt = now - lastAt
        if (prevOdo == null || dt <= 0 || dt > MAX_GAP_MS) { restart(odo, batt, speed); return false }
        val dOdo = odo - prevOdo
        if (!stepOk(dOdo, dt, speed)) { restart(odo, batt, speed); return false }
        if (batt >= low + RISE_RESET_PCT) {
            if (history.isEmpty() && carryPct == 0) { restart(odo, batt, speed); return false }
            pending[level] += dOdo
            lastOdo = odo; lastAt = now; lastSpeed = speed
            return rollback(batt, level, odo, speed, now)
        }

        pending[level] += dOdo
        lastOdo = odo
        lastAt = now
        lastSpeed = speed

        if (batt >= low) { cand = null; return false }
        if (low - batt > MAX_DROP_PCT) { restart(odo, batt, speed); return false }

        val id = s.batteryAt ?: now
        val c = cand
        if (c == null) {
            cand = batt
            candSince = now
            candReadings = 1
            candLastId = id
            pending.copyInto(candPending)
        } else {
            if (id != candLastId) { candReadings++; candLastId = id }
            cand = maxOf(c, batt)
        }
        if (now - candSince < HOLD_MS || candReadings < HOLD_READINGS) return false

        // The lower % has held: accept it.
        val newLow = cand!!
        val drop = low - newLow
        cand = null
        low = newLow
        val seg = candPending.copyOf()
        for (i in pending.indices) pending[i] = (pending[i] - seg[i]).coerceAtLeast(0.0)
        if (!boundary) { boundary = true; return false }
        return learn(low + drop, low, seg, level, now)
    }

    /**
     * Learns the drop from [from] to [to] over [seg], together with any carried drop, if
     * believable, and keeps it undoable. A drop with too little distance or too few km per %
     * is carried into the next one instead (up to [MAX_CARRY_PCT]); one with too many km per %
     * is dropped.
     */
    private fun learn(from: Int, to: Int, seg: DoubleArray, level: Int, now: Long): Boolean {
        val own = from - to
        if (own <= 0) return false
        val cPct = carryPct
        val cFrom = carryFrom
        val cSeg = carrySeg.copyOf()
        val drop = own + cPct
        val all = DoubleArray(seg.size) { seg[it] + cSeg[it] }
        val km = all.sum()
        if (!km.isFinite() || km / drop > MAX_KM_PER_PCT) { clearCarry(); return false } // not believable
        if (km < MIN_SEG_KM || km / drop < MIN_KM_PER_PCT) {
            if (drop > MAX_CARRY_PCT) { clearCarry(); return false }
            if (cPct == 0) carryFrom = from
            carryPct = drop
            all.copyInto(carrySeg)
            return false
        }
        history.addLast(Undo(now, from, to, totals, seg, cPct, cFrom, cSeg))
        clearCarry()
        commit(drop.toDouble(), all, level)
        return true
    }

    /**
     * The battery is back up at [batt], [RISE_RESET_PCT] or more above the accepted %. Undoes
     * the recent commits that ended below it, and any carried drop (a sag, not use). If [batt]
     * is still below where they started, the drop that really held is learned again with all
     * the distance since; if it is well above, it is charging and the segment restarts.
     * True if the totals changed.
     */
    private fun rollback(batt: Int, level: Int, odo: Double, speed: Double?, now: Long): Boolean {
        val idx = history.indexOfFirst { it.lowAfter < batt }
        val base: Int
        if (idx >= 0) {
            val undone = history.subList(idx, history.size).toList()
            while (history.size > idx) history.removeLast()
            for (i in pending.indices) pending[i] += carrySeg[i] // carried since the last commit
            undone.forEachIndexed { n, u ->
                for (i in pending.indices) pending[i] += u.seg[i] + (if (n > 0) u.carrySeg[i] else 0.0)
            }
            val first = undone.first()
            totals = first.totals
            base = first.lowBefore
            carryPct = first.carryPct
            carryFrom = first.carryFrom
            first.carrySeg.copyInto(carrySeg)
        } else if (carryPct > 0) {
            for (i in pending.indices) pending[i] += carrySeg[i]
            base = carryFrom
            clearCarry()
        } else {
            restart(odo, batt, speed)
            return false
        }
        cand = null
        boundary = true
        val undid = idx >= 0
        return when {
            batt >= base + RISE_RESET_PCT -> { restart(odo, batt, speed); undid } // charging
            batt < base -> {
                low = batt
                val seg = pending.copyOf()
                pending.fill(0.0)
                learn(base, batt, seg, level, now) || undid
            }
            else -> { low = base; undid }
        }
    }

    private fun commit(drop: Double, seg: DoubleArray, level: Int) {
        val total = seg.sum()
        val levels = totals.levels.toMutableMap()
        if (total > 0.0) {
            for (l in seg.indices) {
                val km = seg[l]
                if (km <= 0.0) continue
                levels[l] = ((levels[l] ?: Pool()) + Pool(km, drop * km / total)).capped(MAX_POOL_PCT)
            }
        } else {
            levels[level] = ((levels[level] ?: Pool()) + Pool(0.0, drop)).capped(MAX_POOL_PCT)
        }
        totals = RangeTotals(levels, (totals.overall + Pool(total, drop)).capped(MAX_POOL_PCT))
    }

    /** Range at [batteryPct] for [assist]: the level's pool, else the overall pool, else Learning. */
    fun estimate(batteryPct: Int?, assist: Int?): RangeEstimate {
        if (batteryPct == null || batteryPct !in 0..100) return RangeEstimate.Unknown
        val levelPool = assist?.let { totals.levels[it] }?.takeIf { it.enough && it.believable }
        val pool = levelPool ?: totals.overall.takeIf { it.enough && it.believable } ?: return RangeEstimate.Learning
        val perPct = pool.km / pool.pct
        if (!perPct.isFinite() || perPct <= 0.0) return RangeEstimate.Learning
        val km = (batteryPct * perPct).takeIf { it.isFinite() } ?: return RangeEstimate.Learning
        return RangeEstimate.Km(km.coerceIn(0.0, MAX_RANGE_KM).roundToInt(), forLevel = levelPool != null)
    }

    companion object {
        const val MAX_LEVEL = 5
        const val MIN_KM = 3.0
        const val MIN_PCT = 3.0
        const val MAX_GAP_MS = 15_000L
        const val RISE_RESET_PCT = 3
        const val MAX_DROP_PCT = 5
        /** A lower % must hold this long, and for [HOLD_READINGS] readings, to count. */
        const val HOLD_MS = 25_000L
        const val HOLD_READINGS = 3
        /** A rise of [RISE_RESET_PCT] within this time of a commit undoes it. */
        const val ROLLBACK_MS = 180_000L
        /** Odometer step allowance: this much plus elapsed time at the speed bound. */
        /** Most odometer distance allowed at once (a 0.1 km step plus margin). */
        const val CREDIT_MAX_KM = 0.25
        /** Speed bound when the reported speed is unknown. */
        const val MAX_KMH = 60.0
        /** Reported speed used in the bound is capped here, then scaled and given a margin. */
        const val SPEED_CAP_KMH = 45.0
        const val SPEED_FACTOR = 1.3
        const val SPEED_SLACK_KMH = 8.0
        /** More km per % than this is not believable for a T2 (about 200 km on one battery). */
        const val MAX_KM_PER_PCT = 2.0
        /** Fewer km per % than this is not believable either (a stuck odometer, a hostile peer). */
        const val MIN_KM_PER_PCT = 0.15
        /** A drop is learned only with at least this much ridden. */
        const val MIN_SEG_KM = 0.1
        /** A carried drop is given up once it is this many % without becoming believable. */
        const val MAX_CARRY_PCT = 10
        /** A pool keeps about the last 200 % of riding (two full batteries). */
        const val MAX_POOL_PCT = 200.0
        const val MAX_RANGE_KM = 250.0
    }
}
