package org.openfiido.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.openfiido.android.engine.BikeTransport
import org.openfiido.android.engine.DisconnectedException
import org.openfiido.android.log.FrameLog
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.SafetyFloors
import org.openfiido.android.safety.WireGuard
import org.openfiido.android.safety.WritePermit
import java.io.IOException
import java.util.UUID

enum class LinkState { IDLE, CONNECTING, SETTING_UP, READY, RECONNECTING, FAILED }

data class Link(
    val state: LinkState = LinkState.IDLE,
    val name: String? = null,
    val attempt: Int = 0,
    val message: String? = null,
    val rssi: Int? = null,
)

/**
 * Android GATT transport (counterpart of CoreBluetoothTransport.swift).
 *
 * - Android GATT runs one operation at a time: writes, the CCCD write, MTU and RSSI requests go
 *   through one queue ([opMutex]); each waits for its callback (or a timeout) before the next.
 * - Writes go only to ffe2 (write without response); the only descriptor written is ffe1's CCCD.
 *   DFU/OTA services are never touched.
 * - Status 133 and other failures: close the GATT and retry, 3 tries. A link that drops after it
 *   was ready is reconnected the same way unless the user disconnected, and shows RECONNECTING
 *   until it is ready again.
 * - Bluetooth turned off ends the link at once in FAILED ("Bluetooth is off").
 * - Every outgoing frame passes [WireGuard.check], which keeps its own record of the guarded
 *   registers from the notifications this class receives (see [received]).
 */
@SuppressLint("MissingPermission")
class AndroidBleTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val log: FrameLog,
) : BikeTransport {
    var onNotification: ((ByteArray) -> Unit)? = null
    var onLinkDown: (() -> Unit)? = null

    private val _link = MutableStateFlow(Link())
    val link: StateFlow<Link> = _link

    private val opMutex = Mutex()
    /** The GATT operations that wait for a callback; a callback only completes the op of its kind. */
    private enum class Op { WRITE, RSSI, MTU, CCCD }
    private class PendingOp(val tag: Op, val done: CompletableDeferred<Int>)
    @Volatile private var current: PendingOp? = null
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var writeChar: BluetoothGattCharacteristic? = null
    private var device: BluetoothDevice? = null
    private var deviceName: String? = null
    @Volatile private var userDisconnect = false
    private var attempts = 0
    /** True from a drop of a ready link until it is ready again: the UI keeps the Ride screen. */
    private var reconnecting = false
    private var connectTimeout: Job? = null
    private var rssiJob: Job? = null
    /** Bumped on every new GATT; callbacks from an older one are ignored. */
    @Volatile private var generation = 0
    /** The floor at this layer, with its own record of what the bike last sent. */
    private val wire = WireGuard()

    fun connect(target: BluetoothDevice, name: String?) {
        disconnectInternal(user = true)
        device = target
        deviceName = BikeNames.clean(name)
        userDisconnect = false
        attempts = 0
        reconnecting = false
        open()
    }

    fun disconnect() = disconnectInternal(user = true)

    /**
     * The user asked to disconnect, but the link must stay up a little longer (a mode switch is
     * finishing). From now on a dropped link is not reconnected; [disconnect] follows.
     */
    fun disconnectRequested() {
        userDisconnect = true
        log.info("disconnect requested; no reconnect from now on")
    }

    /**
     * Bluetooth was turned off: end the link now in FAILED, with no retries, instead of waiting
     * for the connect timeouts.
     */
    fun bluetoothOff() {
        val active = gatt != null || _link.value.state !in setOf(LinkState.IDLE, LinkState.FAILED)
        if (!active) return
        userDisconnect = true
        reconnecting = false
        connectTimeout?.cancel(); rssiJob?.cancel()
        val g = gatt
        gatt = null; writeChar = null
        generation++
        try { g?.close() } catch (_: SecurityException) {}
        wire.reset()
        failCurrent()
        onLinkDown?.invoke()
        log.info("link ended: Bluetooth is off")
        _link.update { Link(LinkState.FAILED, deviceName, attempts, BLUETOOTH_OFF) }
    }

    /** Bluetooth is back on: a "Bluetooth is off" failure becomes IDLE, ready to connect. */
    fun bluetoothOn() {
        _link.update { if (it.state == LinkState.FAILED && it.message == BLUETOOTH_OFF) Link(LinkState.IDLE, deviceName) else it }
    }

    /** Every notification goes through the floor's record first, then up to the client. */
    private fun received(chunk: ByteArray) {
        wire.ingest(chunk)
        onNotification?.invoke(chunk)
    }

    private fun disconnectInternal(user: Boolean) {
        userDisconnect = user
        reconnecting = false
        connectTimeout?.cancel(); rssiJob?.cancel()
        val g = gatt
        gatt = null; writeChar = null
        generation++
        wire.reset()
        if (g != null) {
            try { g.disconnect() } catch (_: SecurityException) {}
            try { g.close() } catch (_: SecurityException) {}
            failCurrent()
            onLinkDown?.invoke()
            log.info("disconnected")
        }
        _link.update { Link(LinkState.IDLE, deviceName) }
    }

    private fun open() {
        val d = device ?: return
        attempts++
        val gen = ++generation
        _link.update { Link(connectingState(reconnecting), deviceName, attempts) }
        log.info("connecting to ${deviceName ?: "bike"} (try $attempts of $MAX_TRIES)")
        try {
            gatt = d.connectGatt(context, false, Callback(gen), BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            _link.update { Link(LinkState.FAILED, deviceName, attempts, "Bluetooth permission missing") }
            return
        }
        connectTimeout?.cancel()
        connectTimeout = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (gen == generation && _link.value.state != LinkState.READY) {
                log.info("connect timed out")
                linkLost(gen, "timed out")
            }
        }
    }

    /** A GATT failed or dropped: close it, then retry (3 tries) unless the user disconnected. */
    private fun linkLost(gen: Int, why: String) {
        if (gen != generation) return
        val wasReady = _link.value.state == LinkState.READY
        connectTimeout?.cancel(); rssiJob?.cancel()
        val g = gatt
        gatt = null; writeChar = null
        generation++
        try { g?.close() } catch (_: SecurityException) {}
        wire.reset()
        failCurrent()
        onLinkDown?.invoke()
        log.info("link lost: $why")
        if (userDisconnect) {
            _link.update { Link(LinkState.IDLE, deviceName) }
            return
        }
        if (wasReady) { attempts = 0; reconnecting = true }
        if (attempts >= MAX_TRIES) {
            reconnecting = false
            _link.update { Link(LinkState.FAILED, deviceName, attempts, why) }
            return
        }
        _link.update { Link(connectingState(reconnecting), deviceName, attempts + 1, why) }
        scope.launch {
            delay(600L * (attempts + 1))
            if (!userDisconnect && gatt == null) open()
        }
    }

    private fun failCurrent() {
        current?.done?.completeExceptionally(DisconnectedException())
        current = null
    }

    private fun describe(status: Int): String = when (status) {
        133 -> "GATT error 133 (bike busy, out of range, or connected to another phone)"
        8 -> "connection timed out"
        19 -> "the bike closed the connection"
        22 -> "connection ended by this phone"
        else -> "GATT status $status"
    }

    // ---- the GATT operation queue ----

    /**
     * Runs one GATT operation and waits for its callback. [start] returns false if the stack
     * refused it. A non-zero GATT status throws. A missing callback throws unless
     * [timeoutOk] (write without response may not call back on every stack).
     */
    private suspend fun op(tag: Op, timeoutMs: Long, timeoutOk: Boolean = false, start: (BluetoothGatt) -> Boolean): Int = opMutex.withLock {
        val g = gatt ?: throw DisconnectedException()
        val p = PendingOp(tag, CompletableDeferred())
        current = p
        try {
            var started = false
            for (i in 0 until 5) {
                started = try { start(g) } catch (e: SecurityException) { false }
                if (started) break
                delay(20)
            }
            if (!started) {
                log.info("${tag.name.lowercase()}: the Bluetooth stack refused the operation")
                throw IOException("${tag.name.lowercase()} refused by the Bluetooth stack")
            }
            val status = withTimeoutOrNull(timeoutMs) { p.done.await() }
            when {
                status == null && timeoutOk -> BluetoothGatt.GATT_SUCCESS
                status == null -> throw IOException("${tag.name.lowercase()}: no callback")
                status != BluetoothGatt.GATT_SUCCESS -> throw IOException("${tag.name.lowercase()}: ${describe(status)}")
                else -> status
            }
        } finally {
            if (current === p) current = null
        }
    }

    /** Completes the pending op only if it is of kind [tag]; late or stray callbacks are ignored. */
    private fun complete(tag: Op, status: Int) {
        val p = current
        if (p != null && p.tag == tag) p.done.complete(status)
    }

    override suspend fun write(bytes: ByteArray, permit: WritePermit?) {
        // Cheap structural check first, so a malformed or closed frame never reaches the queue.
        SafetyFloors.checkOutgoing(IntArray(bytes.size) { bytes[it].toInt() and 0xFF })
        val gen = generation
        if (_link.value.state != LinkState.READY) throw DisconnectedException()
        val ch = writeChar ?: throw DisconnectedException()
        if (ch.uuid != WRITE_UUID || ch.service?.uuid != SERVICE_UUID) throw SafetyException("not the documented write characteristic")
        val guarded = GuardedWrite(wire, bytes, permit)
        op(Op.WRITE, WRITE_TIMEOUT_MS, timeoutOk = true) { g ->
            // The floor at the lowest layer, inside the GATT op: same link, still ready, and the
            // exact bytes about to reach the radio pass WireGuard.
            guarded.attempt(linkOk = gen == generation && g === gatt && _link.value.state == LinkState.READY) { data ->
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        ch.value = data
                        g.writeCharacteristic(ch)
                    }
                }
            }
        }
    }

    private suspend fun setUp(gen: Int, g: BluetoothGatt) {
        val service = g.getService(SERVICE_UUID)
        val notify = service?.getCharacteristic(NOTIFY_UUID)
        val write = service?.getCharacteristic(WRITE_UUID)
        if (service == null || notify == null || write == null) {
            log.error("no Fd channel (ffe0/ffe1/ffe2) on this device")
            userDisconnect = true
            disconnectInternal(user = true)
            _link.update { Link(LinkState.FAILED, deviceName, attempts, "This device does not have the Fiido channel (ffe0).") }
            return
        }
        for (s in g.services) if (SafetyFloors.isDeniedService(s.uuid.toString())) log.info("closed service ${s.uuid} present; never touched")
        try {
            op(Op.MTU, 3000) { it.requestMtu(MTU) }
        } catch (e: Exception) {
            log.info("mtu request $MTU failed (${e.message}); continuing with 20-byte chunks")
        }
        if (gen != generation) return
        // Subscribe: local flag, then the CCCD write (also a queued GATT op).
        try {
            if (!g.setCharacteristicNotification(notify, true)) throw IOException("could not enable notifications")
            val cccd = notify.getDescriptor(CCCD_UUID) ?: throw IOException("ffe1 has no CCCD")
            run {
                op(Op.CCCD, 3000) { gg ->
                    if (Build.VERSION.SDK_INT >= 33) {
                        gg.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            gg.writeDescriptor(cccd)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (gen == generation) linkLost(gen, "subscribe failed: ${e.message}")
            return
        }
        if (gen != generation) return
        writeChar = write
        connectTimeout?.cancel()
        attempts = 0
        reconnecting = false
        _link.update { Link(LinkState.READY, deviceName) }
        log.info("ready")
        rssiJob = scope.launch {
            while (isActive && gen == generation) {
                try { op(Op.RSSI, 2000) { it.readRemoteRssi() } } catch (_: Exception) {}
                delay(3000)
            }
        }
    }

    private inner class Callback(private val gen: Int) : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (gen != generation) {
                try { g.close() } catch (_: SecurityException) {}
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                _link.update { Link(settingUpState(reconnecting), deviceName, attempts) }
                scope.launch {
                    delay(300) // give the stack a moment; avoids some 133s on discovery
                    if (gen == generation) {
                        val ok = try { g.discoverServices() } catch (e: SecurityException) { false }
                        if (!ok) linkLost(gen, "service discovery did not start")
                    }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                scope.launch { linkLost(gen, describe(status)) }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (gen != generation) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                scope.launch { linkLost(gen, "service discovery: ${describe(status)}") }
                return
            }
            scope.launch { setUp(gen, g) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (gen == generation) { log.info("mtu $mtu (status $status)"); complete(Op.MTU, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (gen == generation && d.uuid == CCCD_UUID && d.characteristic?.uuid == NOTIFY_UUID) complete(Op.CCCD, status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (gen == generation && c.uuid == WRITE_UUID) complete(Op.WRITE, status)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (gen != generation) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                _link.update { if (it.state == LinkState.READY) it.copy(rssi = rssi) else it }
            }
            complete(Op.RSSI, status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (gen == generation && c.uuid == NOTIFY_UUID) received(value.copyOf())
        }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            if (gen == generation && c.uuid == NOTIFY_UUID) received(v.copyOf())
        }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString(SafetyFloors.SERVICE)
        val NOTIFY_UUID: UUID = UUID.fromString(SafetyFloors.NOTIFY_CHAR)
        val WRITE_UUID: UUID = UUID.fromString(SafetyFloors.WRITE_CHAR)
        val CCCD_UUID: UUID = UUID.fromString(SafetyFloors.CCCD)
        const val MTU = 185
        const val MAX_TRIES = 3
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val WRITE_TIMEOUT_MS = 500L
        const val BLUETOOTH_OFF = "Bluetooth is off"
    }
}

/**
 * One write's last step before the radio, run inside the GATT operation. [attempt] refuses
 * unless the link is the same and ready, then passes the bytes through [WireGuard.check] once
 * (a retry of the same operation reuses the checked copy: the permit is single-use) and hands
 * exactly the checked copy to [radio]. Only a copy the radio accepted counts as written.
 */
internal class GuardedWrite(private val wire: WireGuard, private val bytes: ByteArray, private val permit: WritePermit?) {
    private var checked: ByteArray? = null

    fun attempt(linkOk: Boolean, radio: (ByteArray) -> Boolean): Boolean {
        if (!linkOk) throw DisconnectedException()
        val data = checked ?: wire.check(bytes, permit).also { checked = it }
        return radio(data).also { if (it) wire.accepted(data) }
    }
}

/** RECONNECTING after a ready link dropped (every try until ready again); CONNECTING otherwise. */
internal fun connectingState(reconnecting: Boolean): LinkState =
    if (reconnecting) LinkState.RECONNECTING else LinkState.CONNECTING

/** While a dropped link is set up again it stays RECONNECTING, so the Ride screen stays up. */
internal fun settingUpState(reconnecting: Boolean): LinkState =
    if (reconnecting) LinkState.RECONNECTING else LinkState.SETTING_UP
