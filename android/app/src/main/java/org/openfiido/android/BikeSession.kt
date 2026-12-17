package org.openfiido.android

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.openfiido.android.ble.AndroidBleTransport
import org.openfiido.android.ble.BikeNames
import org.openfiido.android.ble.Link
import org.openfiido.android.ble.LinkState
import org.openfiido.android.data.Prefs
import org.openfiido.android.engine.BikeClient
import org.openfiido.android.log.FrameLog
import org.openfiido.android.restricted.ModeResult
import org.openfiido.android.restricted.ModeControl
import org.openfiido.android.restricted.RestrictedFeature

/** The app's one session with the bike. Lives as long as the process, not a screen. */
class OpenFiidoApp : Application() {
    val session: BikeSession by lazy { BikeSession(this) }
}

/**
 * Owns the transport, the client and the mode switch in an application-level scope, so a
 * mode switch is never cut off by a screen going away. Disconnect waits for a running switch.
 */
class BikeSession(private val app: Application) {
    val prefs = Prefs(app)
    val log = FrameLog()

    /**
     * A failure in one background task (ride log, capture, warnings) is logged and ends only
     * that task: it never takes the app, and the ride screen with it, down mid-ride.
     */
    private val onFailure = CoroutineExceptionHandler { _, e ->
        log.error("background task failed: ${e.javaClass.simpleName}: ${e.message ?: ""}")
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + onFailure)
    private val transport = AndroidBleTransport(app, scope, log)
    val client = BikeClient(transport, log)
    /** The speed-limit switch: null unless built with -Popenfiido.restricted=true. */
    private val modeSwitch: ModeControl? = RestrictedFeature.create(
        client, prefs,
        bikeName = { transport.link.value.name },
        isStopped = { client.snapshot.value.speedKmh?.let { it < STOPPED_KMH } == true },
    )

    /** True when this build has the hidden speed-limit gesture. */
    val modeSwitchBuilt: Boolean get() = modeSwitch != null

    val link: StateFlow<Link> = transport.link

    /** Range estimate, ride log and warnings; read-only use of [client]'s snapshot. */
    val dash = org.openfiido.android.dash.Dashboard(app, scope, prefs, client.snapshot, link, modeBusy = { modeSwitch?.isRunning == true })

    /** Ride capture: records register changes while riding (Info screen). */
    val capture = org.openfiido.android.capture.CaptureController(
        java.io.File(app.filesDir, "captures"), scope, client.snapshot, link, log,
    )

    private val _notice = MutableStateFlow<String?>(null)
    /** A plain message for the Ride screen's Snackbar, kept until shown ([noticeShown]). */
    val notice: StateFlow<String?> = _notice

    fun noticeShown() { _notice.value = null }

    private val _bluetoothOn = MutableStateFlow(isBluetoothOn())
    val bluetoothOn: StateFlow<Boolean> = _bluetoothOn

    /** Bumped on every connect, so a deferred disconnect never ends a newer link. */
    private var connectGen = 0

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val on = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
            _bluetoothOn.value = on
            if (!on) transport.bluetoothOff() else transport.bluetoothOn()
        }
    }

    init {
        transport.onNotification = client::onNotification
        transport.onLinkDown = client::linkDown
        ContextCompat.registerReceiver(app, btReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        val ms = modeSwitch
        if (ms != null) scope.launch {
            // While the link is ready, the mode switch watches for a cut-off or mixed state and
            // keeps retrying seq B until it verifies; leaving READY stops the watch.
            var watch: Job? = null
            link.collect { l ->
                val ready = l.state == LinkState.READY
                if (ready && watch == null) watch = scope.launch {
                    if (!ms.watch(RESUME_RETRY_MS)) _notice.value = SPEED_UNCONFIRMED
                }
                if (!ready) { watch?.cancel(); watch = null }
            }
        }
    }

    val modeSwitchRunning: Boolean get() = modeSwitch?.isRunning == true

    private fun isBluetoothOn(): Boolean =
        app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    fun refreshBluetooth() {
        _bluetoothOn.value = isBluetoothOn()
        if (!_bluetoothOn.value) transport.bluetoothOff() else transport.bluetoothOn()
    }

    /** Refused (false) while a mode switch runs: connecting would end the link under it. */
    fun connect(device: BluetoothDevice, name: String?): Boolean {
        if (modeSwitchRunning) {
            log.info("connect deferred: sequence running")
            return false
        }
        connectGen++
        transport.connect(device, BikeNames.clean(name))
        return true
    }

    /** Disconnects now, or as soon as a running mode switch has finished. */
    fun disconnect() {
        val gen = connectGen
        if (modeSwitchRunning) {
            log.info("disconnect waits for the running sequence")
            transport.disconnectRequested() // a drop meanwhile is not reconnected
        }
        val ms = modeSwitch
        if (ms == null) transport.disconnect() else ms.runWhenIdle { if (gen == connectGen) transport.disconnect() }
    }

    /** Runs the hidden toggle in the session scope; [onDone] gets the result on the main thread. */
    fun toggleMode(onDone: (ModeResult) -> Unit) {
        val ms = modeSwitch
        if (ms == null || ms.isRunning || link.value.state != LinkState.READY) {
            log.info("mode switch refused: " + when {
                ms == null -> "not in this build"
                ms.isRunning -> "a sequence is running"
                else -> "link not ready"
            })
            onDone(ModeResult.FAILED) // three fast pulses, so 7 taps never pass silently
            return
        }
        scope.launch {
            val r = try {
                ms.toggle()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ModeResult.FAILED
            }
            onDone(r)
        }
    }

    companion object {
        const val RESUME_RETRY_MS = 3000L
        /** Below this the bike counts as stopped for the speed-limit switch. */
        const val STOPPED_KMH = 0.5
        const val SPEED_UNCONFIRMED = "Couldn't confirm the speed setting. Reconnect to try again."
    }
}
