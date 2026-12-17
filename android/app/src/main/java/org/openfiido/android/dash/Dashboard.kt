package org.openfiido.android.dash

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.openfiido.android.ble.Link
import org.openfiido.android.data.Prefs
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.ui.Haptics
import java.util.concurrent.Executors

/**
 * Runs [DashCore] in the session scope (main thread), so the range estimate, the ride log and
 * the warnings keep going whichever screen is open. Reads only the snapshot the poller already
 * fills: no reads or writes of its own. Ticks once a second; disk work runs on one background
 * thread in order.
 */
class Dashboard(
    private val context: Context,
    scope: CoroutineScope,
    prefs: Prefs,
    snapshot: StateFlow<Snapshot>,
    link: StateFlow<Link>,
    /** True while a mode sequence runs; warning vibrations wait for it (and its feedback). */
    modeBusy: () -> Boolean = { false },
) {
    private val disk = Executors.newSingleThreadExecutor { r -> Thread(r, "dash-io").apply { isDaemon = true } }

    private val core = DashCore(
        dir = context.filesDir,
        settings = object : DashSettings {
            override var rangeTotals: String?
                get() = prefs.rangeTotals
                set(v) { prefs.rangeTotals = v }
            override var warnings: WarningConfig
                get() = prefs.warnings
                set(v) { prefs.warnings = v }
        },
        read = { now -> val state = link.value.state; DashInput(Sample.of(snapshot.value, state, now), state) },
        vibrate = { Haptics.warning(context, it) },
        modeBusy = { modeBusy() || Haptics.modeFeedbackRecent() },
        exec = { op -> disk.execute { try { op() } catch (e: Exception) { } } },
    )

    val range = core.range
    val rides = core.rides
    val finished = core.finished
    val warnings = core.warnings
    val warningConfig = core.warningConfig
    val problem = core.problem

    init {
        core.start()
        scope.launch {
            while (true) {
                try {
                    core.step()
                } catch (e: Exception) {
                    // Never let a bad value stop the loop.
                }
                delay(TICK_MS)
            }
        }
    }

    fun noteTouch() = core.noteTouch()
    fun summaryShown() = core.summaryShown()
    fun problemShown() = core.problemShown()
    fun deleteRide(ride: Ride) = core.deleteRide(ride)
    fun clearRides() = core.clearRides()
    fun dismissWarning(kind: WarningKind) = core.dismissWarning(kind)
    fun setWarningConfig(c: WarningConfig) = core.setWarningConfig(c)
    fun resetRange() = core.resetRange()

    companion object {
        const val TICK_MS = 1000L
    }
}
