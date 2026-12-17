package org.openfiido.android.dash

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.openfiido.android.ble.LinkState
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** What the dashboard keeps between runs (the app's prefs, or a fake in tests). */
interface DashSettings {
    var rangeTotals: String?
    var warnings: WarningConfig
}

/** One look at the bike and the link for [DashCore.step]. */
data class DashInput(val sample: Sample, val state: LinkState)

/**
 * The dashboard logic without Android: range estimate, ride log and warnings. [step] runs on
 * one thread (about once a second), as do the public calls. Every disk operation goes through
 * [exec], which must run them one at a time in the order given (a single background thread in
 * the app, inline in tests), so the log, its checkpoint and their order are always consistent.
 */
class DashCore(
    dir: File,
    private val settings: DashSettings,
    private val read: (Long) -> DashInput,
    private val vibrate: (WarningKind) -> Unit,
    /** True while warning vibrations must wait (a mode sequence or its feedback). */
    private val modeBusy: () -> Boolean = { false },
    private val exec: (() -> Unit) -> Unit = { it() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val store = RideStore(File(dir, LOG_NAME), clock)
    private val estimator = RangeEstimator(clock, RangeTotals.decode(settings.rangeTotals))
    private val recorder = RideRecorder(clock)
    private val monitor = WarningMonitor(clock, settings.warnings)
    private val alerts = WarningAlerts(clock)
    private var lastCheckpointAt = 0L
    private var finishedAt = 0L
    private var lastTouchAt: Long? = null
    private var prevState = LinkState.IDLE
    /** A checkpointed ride to continue, handed from the loader to [step]. */
    private val seed = AtomicReference<Ride?>(null)

    /** The log as on disk; touched only inside [exec]. */
    private var log: List<Ride> = emptyList()

    private val _range = MutableStateFlow<RangeEstimate>(RangeEstimate.Unknown)
    val range: StateFlow<RangeEstimate> = _range

    private val _rides = MutableStateFlow<List<Ride>>(emptyList())
    /** Oldest first. */
    val rides: StateFlow<List<Ride>> = _rides

    private val _finished = MutableStateFlow<Ride?>(null)
    /**
     * The ride that just ended, for the summary. Cleared when the rider closes it
     * ([summaryShown]), when the next ride starts, or after [SUMMARY_MS].
     */
    val finished: StateFlow<Ride?> = _finished

    private val dismissed = HashSet<WarningKind>()
    private val _warnings = MutableStateFlow<List<WarningKind>>(emptyList())
    /** Active warnings the rider has not dismissed, most severe first. */
    val warnings: StateFlow<List<WarningKind>> = _warnings

    private val _warningConfig = MutableStateFlow(monitor.config)
    val warningConfig: StateFlow<WarningConfig> = _warningConfig

    val rideInProgress: Boolean get() = recorder.inProgress

    /** Loads the log and picks up a ride left by a killed app. Call once, before [step]. */
    fun start() = exec {
        val now = clock()
        var list = store.load()
        val cp = store.readCheckpoint()
        if (cp != null) {
            val dup = list.any { it.startMs == cp.startMs }
            if (!dup && now - cp.endMs in 0..RideRecorder.END_AFTER_MS) {
                seed.set(cp) // recent: the ride goes on (the checkpoint stays until it is replaced)
            } else {
                if (!dup && RideRecorder.keep(cp)) { list = RideStore.capped(list + cp); store.save(list) }
                store.clearCheckpoint()
            }
        }
        if (store.recovered) store.save(list) // put what was recovered back on disk as a good log
        log = list
        _rides.value = list
    }

    /** One tick. Never throws for bad bike data (the caller still guards it). */
    fun step() {
        val now = clock()
        val input = read(now)
        val s = input.sample

        if (estimator.update(s)) settings.rangeTotals = estimator.totals.encode()
        _range.value = estimator.estimate(s.batteryPct, s.assist)

        seed.getAndSet(null)?.let { cp ->
            if (recorder.resume(cp)) lastCheckpointAt = now
            else exec { addRide(cp) } // a new ride has started meanwhile: keep the old one as it was
        }
        val wasRiding = recorder.inProgress
        // The rider disconnected: the ride is over now, not in a few minutes. Only on the change
        // to IDLE, so a ride carried over from a killed app is not ended before the bike is back.
        val disconnected = input.state == LinkState.IDLE && prevState != LinkState.IDLE
        prevState = input.state
        val ended = if (disconnected) recorder.endNow() else recorder.update(s)
        if (ended != null) {
            _finished.value = ended
            finishedAt = now
            exec { addRide(ended); store.clearCheckpoint() } // saved first, then the checkpoint goes
        } else if (wasRiding && !recorder.inProgress) {
            exec { store.clearCheckpoint() } // too short to keep
        }
        if (recorder.inProgress) {
            if (!wasRiding) lastCheckpointAt = now
            // The unseen summary stays until the new ride is one worth keeping (not a brief push).
            if (_finished.value != null && recorder.checkpoint()?.let(RideRecorder::keep) == true) _finished.value = null
            if (now - lastCheckpointAt >= CHECKPOINT_MS || now < lastCheckpointAt) {
                lastCheckpointAt = now
                recorder.checkpoint()?.let { cp -> exec { store.saveCheckpoint(cp) } }
            }
        }
        if (_finished.value != null && (now - finishedAt > SUMMARY_MS || now < finishedAt)) _finished.value = null

        val fired = monitor.update(s)
        val active = monitor.active
        dismissed.retainAll(active.toSet())
        for (k in fired) dismissed.remove(k)
        _warnings.value = active.filter { it !in dismissed }
        alerts.offer(fired)
        alerts.next(blocked = held(now))?.let { vibrate(it) }
    }

    private fun held(now: Long): Boolean {
        val touch = lastTouchAt
        if (touch != null && now >= touch && now - touch <= TOUCH_HOLD_MS) return true
        return try { modeBusy() } catch (e: Exception) { false }
    }

    /** Inside [exec]: adds a ride unless it is already there or too short, and saves. */
    private fun addRide(r: Ride) {
        if (!RideRecorder.keep(r) || log.any { it.startMs == r.startMs }) return
        log = RideStore.capped(log + r)
        _rides.value = log
        store.save(log)
    }

    /** A touch on the ride screen's speed number: warning vibrations wait a moment. */
    fun noteTouch() { lastTouchAt = clock() }

    fun summaryShown() { _finished.value = null }

    private val _problem = MutableStateFlow<String?>(null)
    /** A short message for the rider when the log could not be changed on disk. */
    val problem: StateFlow<String?> = _problem

    fun problemShown() { _problem.value = null }

    /** Deletes one ride for good: it cannot come back from a recovery copy. */
    fun deleteRide(ride: Ride) = exec {
        log = log.filterNot { it == ride }
        _rides.value = log
        if (!store.saveAfterDelete(log, ride.startMs)) _problem.value = "Could not delete the ride from storage."
    }

    /** Deletes the log and every recovery copy, and the checkpoint unless a ride is in progress. */
    fun clearRides() {
        val keepCheckpoint = recorder.inProgress
        exec {
            log = emptyList()
            _rides.value = log
            if (!store.clearAll(alsoCheckpoint = !keepCheckpoint)) _problem.value = "Could not delete every ride file from storage."
        }
    }

    fun dismissWarning(kind: WarningKind) {
        dismissed += kind
        alerts.drop(kind)
        _warnings.value = _warnings.value - kind
    }

    fun setWarningConfig(c: WarningConfig) {
        val s = c.sanitized()
        settings.warnings = s
        monitor.config = s
        if (!s.enabled) alerts.clear()
        _warningConfig.value = s
        _warnings.value = monitor.active.filter { it !in dismissed }
    }

    fun resetRange() {
        estimator.reset()
        settings.rangeTotals = null
        _range.value = RangeEstimate.Unknown
    }

    companion object {
        const val LOG_NAME = "rides.json"
        /** How often the ride in progress is saved. */
        const val CHECKPOINT_MS = 60_000L
        /** The end-of-ride summary is dropped after this long. */
        const val SUMMARY_MS = 600_000L
        /** Warning vibrations wait this long after a touch on the speed number. */
        const val TOUCH_HOLD_MS = 3_000L
    }
}
