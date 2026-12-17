package org.openfiido.android.capture

import org.openfiido.android.protocol.Hex
import org.openfiido.android.protocol.Reg
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.safety.SafetyFloors

/**
 * Ride capture: records every register byte that changes while the rider rides, so we can
 * find which registers carry live values (motor current, power, cadence) on a real bike.
 *
 * Pure: it is fed [Snapshot]s and writes text lines to [sink]; the caller owns the file.
 * The output is line based so a capture cut short by the app dying is still readable:
 *
 * ```
 * # OpenFiido ride capture v1
 * # started 1793873756548
 * base 0x10=16 0x11=17 ...          (first value of every register, one row of 16 per line)
 * 1234 0x23 3C s=60 a=2            (ms since start, register, its new byte, speed, assist)
 * 1250 mark 1 pedalling hard        (a mark the rider set)
 * 1300 note link lost               (the app's own state)
 * # summary ...                     (written by [stop])
 * ```
 *
 * The speed (0x22, 0.1 km/h) and assist (0x26) on a change line are the values at that
 * moment, so lines can be read on their own. Closed registers never get here ([Snapshot] drops them).
 */
class RideCapture(
    private val sink: (String) -> Unit,
    private val maxChanges: Int = MAX_CHANGES,
) {
    private val last = IntArray(0x100) { -1 }
    private var startMs = 0L
    private var marks = 0
    private var truncated = false
    private val stats = HashMap<Int, Stat>()

    var active: Boolean = false
        private set
    var changes: Int = 0
        private set

    private class Stat(var n: Int = 0, var min: Int = 0xFF, var max: Int = 0, val values: HashSet<Int> = HashSet())

    /** Starts a capture; the bytes already in [snap] become the baseline. */
    fun start(nowMs: Long, snap: Snapshot, header: List<String> = emptyList()) {
        last.fill(-1); stats.clear()
        startMs = nowMs; marks = 0; changes = 0; truncated = false
        active = true
        sink("# OpenFiido ride capture v1")
        sink("# started $nowMs")
        for (h in header) sink("# $h")
        sink("# change lines: <ms since start> <reg> <new byte> s=<speed 0.1 km/h> a=<assist>")
        baseline(snap)
    }

    private fun baseline(snap: Snapshot) {
        val known = snap.bytes.keys.filter { !SafetyFloors.isSensitive(it) }.sorted()
        for (a in known) last[a] = snap.bytes.getValue(a)
        for (row in known.groupBy { it / 16 }.toSortedMap().values) {
            sink("base " + row.joinToString(" ") { Hex.address(it) + "=" + Hex.byte(last[it]) })
        }
    }

    /** Diff [snap] against what was seen; writes one line per changed byte. */
    fun observe(snap: Snapshot) {
        if (!active) return
        val speed = snap.u16(Reg.SPEED)
        val assist = snap.u8(Reg.ASSIST)
        for ((a, v) in snap.bytes) {
            if (a !in 0..0xFF || SafetyFloors.isSensitive(a)) continue
            val old = last[a]
            if (old == v) continue
            last[a] = v
            if (old < 0) { // first sight after start: a block that was not read before
                sink("base ${Hex.address(a)}=${Hex.byte(v)}")
                continue
            }
            if (changes >= maxChanges) {
                if (!truncated) { truncated = true; sink("# truncated after $maxChanges changes") }
                continue
            }
            changes++
            val t = (snap.at[a] ?: startMs) - startMs
            sink("$t ${Hex.address(a)} ${Hex.byte(v)} s=${speed ?: "-"} a=${assist ?: "-"}")
            val st = stats.getOrPut(a) { Stat().also { it.values += old; it.min = old; it.max = old } }
            st.n++; st.values += v
            if (v < st.min) st.min = v
            if (v > st.max) st.max = v
        }
    }

    /** A marker the rider sets ("now pedalling", "throttle"); numbered from 1. */
    fun mark(nowMs: Long, label: String = ""): Int {
        if (!active) return 0
        marks++
        val clean = label.filter { it.code in 0x20..0x7E }.take(60)
        sink("${nowMs - startMs} mark $marks $clean".trimEnd())
        return marks
    }

    /** A line about the app's own state (link lost, reconnected), for reading the capture later. */
    fun note(nowMs: Long, text: String) {
        if (!active) return
        sink("${nowMs - startMs} note ${text.filter { it.code in 0x20..0x7E }.take(80)}")
    }

    /** Ends the capture without writing anything more (the sink failed). */
    fun abort() {
        active = false
    }

    /** Ends the capture and writes the per-register summary. */
    fun stop(nowMs: Long) {
        if (!active) return
        active = false
        sink("# stopped after ${(nowMs - startMs) / 1000} s, $changes changes, $marks marks" + if (truncated) " (truncated)" else "")
        sink("# summary: reg changes distinct min max")
        for (a in stats.keys.sorted()) {
            val s = stats.getValue(a)
            sink("# ${Hex.address(a)} ${s.n} ${s.values.size} ${Hex.byte(s.min)} ${Hex.byte(s.max)}")
        }
    }

    companion object {
        /** About 10 hours of riding with ~10 changing bytes a second. */
        const val MAX_CHANGES = 400_000
    }
}
