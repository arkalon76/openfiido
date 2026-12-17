package org.openfiido.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Advertised names of Fiido bikes. Fiido_S3 is the Fiido watch, not a bike. */
object BikeNames {
    private val pattern = Regex("^(Fiido_(?!S3)|FIIDO(?![_ ]?S3))")
    fun isBike(name: String?): Boolean = name != null && pattern.containsMatchIn(name)

    /**
     * A name as it may be logged, stored or shown: every character outside printable ASCII
     * (below 0x20 or above 0x7E) becomes '?', and it is cut to 32 characters. Null stays null.
     */
    fun clean(name: String?): String? =
        name?.take(MAX_LEN)?.map { if (it.code in 0x20..0x7E) it else '?' }?.joinToString("")

    private const val MAX_LEN = 32
}

/** What the scan list needs to know about a bike it has seen. */
interface SeenBike {
    val address: String
    val rssi: Int
    val lastSeenMs: Long
}

data class FoundBike(
    override val address: String,
    val name: String,
    override val rssi: Int,
    override val lastSeenMs: Long,
    val device: BluetoothDevice,
) : SeenBike

/** The scan list's rules: at most [MAX] bikes, strongest first, none unseen for [STALE_MS]. */
object ScanList {
    const val MAX = 20
    const val STALE_MS = 10_000L

    fun <T : SeenBike> add(list: List<T>, bike: T, nowMs: Long): List<T> =
        prune(list.filter { it.address != bike.address } + bike, nowMs)

    fun <T : SeenBike> prune(list: List<T>, nowMs: Long): List<T> =
        list.filter { nowMs - it.lastSeenMs <= STALE_MS }.sortedByDescending { it.rssi }.take(MAX)
}

@SuppressLint("MissingPermission")
class BleScanner(private val context: Context) {
    private val _bikes = MutableStateFlow<List<FoundBike>>(emptyList())
    val bikes: StateFlow<List<FoundBike>> = _bikes
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    var onFound: ((FoundBike) -> Unit)? = null

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::handle)
        override fun onScanFailed(errorCode: Int) {
            _scanning.value = false
            _error.value = when (errorCode) {
                SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "Scan failed to start. Turn Bluetooth off and on."
                SCAN_FAILED_ALREADY_STARTED -> null
                else -> "Scan failed (error $errorCode). Try again in a few seconds."
            }
        }
    }

    private fun handle(r: ScanResult) {
        val name = r.scanRecord?.deviceName ?: try { r.device.name } catch (_: SecurityException) { null }
        if (!BikeNames.isBike(name)) return
        val now = System.currentTimeMillis()
        val bike = FoundBike(r.device.address, BikeNames.clean(name)!!, r.rssi, now, r.device)
        _bikes.value = ScanList.add(_bikes.value, bike, now)
        onFound?.invoke(bike)
    }

    fun start(): Boolean {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            _error.value = "Bluetooth is off."
            return false
        }
        stop()
        _bikes.value = emptyList()
        _error.value = null
        return try {
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(null, settings, callback)
            _scanning.value = true
            true
        } catch (e: SecurityException) {
            _error.value = "Bluetooth permission missing."
            false
        } catch (e: IllegalStateException) {
            _error.value = "Bluetooth is off."
            false
        }
    }

    /** Drops bikes not seen for [ScanList.STALE_MS] (called every few seconds). */
    fun prune() {
        val now = System.currentTimeMillis()
        val pruned = ScanList.prune(_bikes.value, now)
        if (pruned.size != _bikes.value.size) _bikes.value = pruned
    }

    fun stop() {
        if (!_scanning.value) return
        _scanning.value = false
        try {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Exception) {
        }
    }
}
