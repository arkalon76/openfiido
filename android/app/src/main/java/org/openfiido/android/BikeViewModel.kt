package org.openfiido.android

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.openfiido.android.ble.BleScanner
import org.openfiido.android.ble.FoundBike
import org.openfiido.android.ble.LinkState
import org.openfiido.android.data.AutoConnect
import org.openfiido.android.data.ThemeMode
import org.openfiido.android.dash.TileKind
import org.openfiido.android.engine.Outcome
import org.openfiido.android.engine.Poller
import org.openfiido.android.engine.WriteResult
import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.Commands
import org.openfiido.android.protocol.Hex
import org.openfiido.android.protocol.WriteCommand
import org.openfiido.android.restricted.ModeResult

/** What the UI shows after a write. */
data class ResultLine(val commandId: String, val text: String, val good: Boolean, val atMs: Long)

/** One finished write, for the Ride screen's plain feedback: [changed] = it took effect. */
data class WriteFeedback(val group: String, val changed: Boolean, val failed: Boolean)

class BikeViewModel(app: Application) : AndroidViewModel(app) {
    private val session = (app as OpenFiidoApp).session
    val prefs = session.prefs
    val log = session.log
    val client = session.client
    val scanner = BleScanner(app)

    val link = session.link
    val snapshot = client.snapshot
    val lastRxMs = client.lastRxMs
    val bikes = scanner.bikes

    val bluetoothOn: StateFlow<Boolean> = session.bluetoothOn

    /** A message for the Ride screen's Snackbar (null when there is none). */
    val notice: StateFlow<String?> = session.notice
    fun noticeShown() = session.noticeShown()

    private val _results = MutableStateFlow<Map<String, ResultLine>>(emptyMap())
    val results: StateFlow<Map<String, ResultLine>> = _results

    private val _feedback = MutableSharedFlow<WriteFeedback>(extraBufferCapacity = 8)
    /** Not replayed: only screens collecting when a write ends see it. */
    val feedback: SharedFlow<WriteFeedback> = _feedback

    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    val busy: StateFlow<Set<String>> = _busy

    val dash = session.dash

    private val _theme = MutableStateFlow(prefs.theme)
    val theme: StateFlow<ThemeMode> = _theme

    private val _keepScreenOn = MutableStateFlow(prefs.keepScreenOn)
    val keepScreenOn: StateFlow<Boolean> = _keepScreenOn

    private val _bigNumbers = MutableStateFlow(prefs.bigNumbers)
    val bigNumbers: StateFlow<Boolean> = _bigNumbers

    private val _tiles = MutableStateFlow(prefs.tiles)
    val tiles: StateFlow<List<TileKind>> = _tiles

    private val _sweep = MutableStateFlow<Map<Int, Int>?>(null)
    val sweep: StateFlow<Map<Int, Int>?> = _sweep
    private val _sweeping = MutableStateFlow(false)
    val sweeping: StateFlow<Boolean> = _sweeping

    private var pollJob: Job? = null
    /** Armed only by the one auto-scan per app start and by the user's Find; disarmed by Disconnect and FAILED. */
    private var autoConnect = AutoConnect(null, null)
    private var autoScanDone = false

    init {
        viewModelScope.launch {
            bluetoothOn.collect { on -> if (!on) scanner.stop() else autoScanOnce() }
        }
        scanner.onFound = { bike ->
            if (link.value.state == LinkState.IDLE) {
                if (autoConnect.shouldConnect(bike.address, bike.name)) {
                    log.info("remembered bike seen; connecting")
                    connect(bike)
                }
            }
        }
        viewModelScope.launch {
            link.collect { l ->
                if (l.state == LinkState.FAILED) autoConnect = AutoConnect(null, null)
                if (l.state == LinkState.READY) {
                    if (pollJob?.isActive != true) pollJob = viewModelScope.launch { Poller(client, capturing = { session.capture.running }).run() }
                } else {
                    pollJob?.cancel(); pollJob = null
                }
            }
        }
        viewModelScope.launch {
            while (true) { delay(2000); scanner.prune() }
        }
        autoScanOnce()
    }

    /** The single automatic scan of this app start (once permissions and Bluetooth allow it). */
    fun autoScanOnce() {
        if (autoScanDone || !bluetoothOn.value) return
        if (!org.openfiido.android.ui.hasBlePermissions(getApplication())) return
        if (link.value.state != LinkState.IDLE) return
        autoScanDone = true
        startScan()
    }

    fun refreshBluetooth() = session.refreshBluetooth()

    /** Scans and arms auto-connect to the remembered bike (the auto-scan and the Find button). */
    fun startScan() {
        autoConnect = AutoConnect(prefs.lastAddress, prefs.lastName)
        scanner.start()
    }

    fun stopScan() = scanner.stop()

    fun connect(bike: FoundBike) {
        autoConnect = AutoConnect(null, null)
        scanner.stop()
        if (!session.connect(bike.device, bike.name)) return
        prefs.lastAddress = bike.address
        prefs.lastName = bike.name
    }

    /**
     * User disconnect: stays disconnected (no auto-connect) until the user presses Find. If the
     * mode switch is running, the link ends right after it has finished.
     */
    fun disconnect() {
        autoConnect = AutoConnect(null, null)
        scanner.stop()
        session.disconnect()
        _sweep.value = null
    }

    fun forgetBike() = prefs.forgetBike()

    fun setTheme(t: ThemeMode) { prefs.theme = t; _theme.value = t }
    fun setKeepScreenOn(on: Boolean) { prefs.keepScreenOn = on; _keepScreenOn.value = on }
    fun setBigNumbers(on: Boolean) { prefs.bigNumbers = on; _bigNumbers.value = on }

    /** Sets tile [slot] (0..3) to [kind]. */
    fun setTile(slot: Int, kind: TileKind) {
        if (slot !in 0 until TileKind.COUNT) return
        val next = _tiles.value.toMutableList().also { it[slot] = kind }
        prefs.tiles = next
        _tiles.value = prefs.tiles
    }

    // ---- writes ----

    private fun record(id: String, r: WriteResult) {
        val good = r.outcome == Outcome.TOOK_EFFECT || r.outcome == Outcome.NOT_SENT
        _results.value = _results.value + (id to ResultLine(id, r.describe(), good, System.currentTimeMillis()))
        _feedback.tryEmit(WriteFeedback(id, changed = r.outcome == Outcome.TOOK_EFFECT, failed = !good))
    }

    private fun recordError(id: String, label: String, e: Exception) {
        _results.value = _results.value + (id to ResultLine(id, "$label: not written (${e.message})", false, System.currentTimeMillis()))
        _feedback.tryEmit(WriteFeedback(id, changed = false, failed = true))
    }

    /** Runs a write; [group] keys the result line so a pair of commands shares one line. */
    fun run(cmd: WriteCommand, group: String = cmd.id, arg: Int? = null) {
        if (group in _busy.value) return
        if (cmd == Commands.POWER_OFF && !stopped()) {
            recordError(group, cmd.label, IllegalStateException("only when the bike reads 0 km/h"))
            return
        }
        _busy.value = _busy.value + group
        viewModelScope.launch {
            try {
                record(group, client.run(cmd, arg))
            } catch (e: Exception) {
                recordError(group, cmd.label, e)
            } finally {
                _busy.value = _busy.value - group
            }
        }
    }

    /** True only when the bike reads 0 km/h; unknown speed counts as moving. */
    fun stopped(): Boolean = client.snapshot.value.speedKmh?.let { it < BikeSession.STOPPED_KMH } == true

    fun assist(delta: Int) {
        val group = "assist"
        if (group in _busy.value) return
        _busy.value = _busy.value + group
        viewModelScope.launch {
            try {
                val max = client.snapshot.value.levelCount ?: 3
                val r = client.runCompute(Commands.SET_ASSIST) { before ->
                    (before + delta).coerceIn(0, max).takeIf { it != before }
                }
                record(group, r)
            } catch (e: Exception) {
                recordError(group, "Assist", e)
            } finally {
                _busy.value = _busy.value - group
            }
        }
    }

    fun toggleLight() {
        val on = snapshot.value.headlight ?: return
        run(if (on) Commands.LIGHT_OFF else Commands.LIGHT_ON, group = "light")
    }

    /** True when this build has the hidden speed-limit gesture (restricted build only). */
    val modeSwitchBuilt: Boolean get() = session.modeSwitchBuilt

    /** The hidden gesture's action. Returns via [onDone] for haptics. */
    fun toggleMode(onDone: (ModeResult) -> Unit) {
        session.toggleMode(onDone)
    }

    // ---- ride capture ----

    val capture = session.capture.state

    fun startCapture() = session.capture.start(link.value.name, appVersion())

    private fun appVersion(): String = try {
        val app = getApplication<Application>()
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
    fun stopCapture() = session.capture.stop()
    fun markCapture() = session.capture.mark()

    // ---- info ----

    fun readAllRegisters() {
        if (_sweeping.value) return
        _sweeping.value = true
        viewModelScope.launch {
            val mem = HashMap<Int, Int>()
            try {
                for (b in Blocks.sweep()) {
                    try {
                        val bytes = client.read(b)
                        bytes.forEachIndexed { i, v -> mem[b.address + i] = v }
                    } catch (e: Exception) {
                        log.info("sweep ${Hex.address(b.address)}+${b.count}: ${e.message}")
                    }
                    _sweep.value = HashMap(mem)
                }
            } finally {
                _sweeping.value = false
            }
        }
    }

    override fun onCleared() {
        scanner.stop()
        session.disconnect() // waits for a running mode switch
        super.onCleared()
    }
}
