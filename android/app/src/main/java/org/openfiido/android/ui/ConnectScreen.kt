package org.openfiido.android.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openfiido.android.BikeViewModel
import org.openfiido.android.ble.LinkState

/** The runtime permissions BLE needs on this API level. */
fun blePermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

fun hasBlePermissions(context: Context): Boolean =
    blePermissions().all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

/** On API 30 and below, BLE scans return nothing while location services are off. */
fun locationNeededButOff(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 31) return false
    val lm = context.getSystemService(LocationManager::class.java) ?: return false
    return if (Build.VERSION.SDK_INT >= 28) !lm.isLocationEnabled
    else !(lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
}

@Composable
fun PermissionScreen(onGranted: () -> Unit, askedBefore: Boolean, onAsked: () -> Unit) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        onAsked()
        if (hasBlePermissions(context)) onGranted()
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(24.dp))
        Text("Bluetooth access", style = MaterialTheme.typography.titleLarge)
        if (Build.VERSION.SDK_INT >= 31) {
            Text("OpenFiido talks to your bike over Bluetooth Low Energy. Android asks you to allow two things:", style = MaterialTheme.typography.bodyLarge)
            Text("• Nearby devices: scan. Finds your bike. The app tells Android it does not use the scan to work out where you are.", style = MaterialTheme.typography.bodyLarge)
            Text("• Nearby devices: connect. Reads the bike's speed, battery and settings, and sends the changes you choose.", style = MaterialTheme.typography.bodyLarge)
        } else {
            Text("OpenFiido talks to your bike over Bluetooth Low Energy.", style = MaterialTheme.typography.bodyLarge)
            Text("On this Android version, finding Bluetooth devices requires the location permission. The app never reads your location; it only uses the permission to scan for the bike.", style = MaterialTheme.typography.bodyLarge)
        }
        Text("Nothing leaves your phone. There is no internet access in this app.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = { launcher.launch(blePermissions()) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
            Text("Allow Bluetooth access", fontSize = 18.sp)
        }
        if (askedBefore) {
            Text("If Android no longer shows the prompt, allow the permission in the app's settings.", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            }, modifier = Modifier.fillMaxWidth()) { Text("Open app settings") }
        }
    }
}

@Composable
fun ConnectScreen(vm: BikeViewModel, onOpenHistory: () -> Unit = {}) {
    val context = LocalContext.current
    val bikes by vm.bikes.collectAsStateWithLifecycle()
    val scanning by vm.scanner.scanning.collectAsStateWithLifecycle()
    val scanError by vm.scanner.error.collectAsStateWithLifecycle()
    val btOn by vm.bluetoothOn.collectAsStateWithLifecycle()
    val link by vm.link.collectAsStateWithLifecycle()
    val now by rememberNow(1000)
    val enableBt = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { vm.refreshBluetooth() }

    val remembered = vm.prefs.lastAddress
    val busyLink = link.state in setOf(LinkState.CONNECTING, LinkState.SETTING_UP, LinkState.RECONNECTING)
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Connect", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = onOpenHistory) { Text("Ride history") }
            }
        }

        if (!btOn) {
            item {
                SectionCard("Bluetooth is off") {
                    Text("Turn Bluetooth on to find your bike.", style = MaterialTheme.typography.bodyLarge)
                    Button(onClick = {
                        try { enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } catch (_: SecurityException) {}
                    }) { Text("Turn on Bluetooth") }
                }
            }
            return@LazyColumn
        }

        if (locationNeededButOff(context)) item {
            SectionCard("Location is off") {
                Text("On this Android version the phone finds no Bluetooth devices while location is off. Turn location on; the app does not read it.", style = MaterialTheme.typography.bodyLarge)
                OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) { Text("Location settings") }
            }
        }

        when (link.state) {
            LinkState.CONNECTING, LinkState.SETTING_UP, LinkState.RECONNECTING -> item {
                SectionCard("Connecting") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.padding(4.dp))
                        Text(
                            (link.name ?: "bike") + if (link.attempt > 0) " (try ${link.attempt} of 3)" else "",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    link.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    TextButton(onClick = { vm.disconnect() }) { Text("Cancel") }
                }
            }
            LinkState.FAILED -> item {
                SectionCard("Could not connect") {
                    Text(link.message ?: "The connection failed.", style = MaterialTheme.typography.bodyLarge)
                }
            }
            else -> {}
        }

        item {
            SectionCard("Before connecting") {
                Text("1. Turn the bike on (display lit).", style = MaterialTheme.typography.bodyLarge)
                Text("2. Close the Fiido app on every phone. The bike accepts one connection at a time.", style = MaterialTheme.typography.bodyLarge)
                Text("3. Stay within a few metres of the bike.", style = MaterialTheme.typography.bodyLarge)
            }
        }

        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Bikes nearby", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (scanning) {
                    CircularProgressIndicator(Modifier.padding(end = 8.dp).height(20.dp), strokeWidth = 2.dp)
                    TextButton(onClick = { vm.stopScan() }) { Text("Stop") }
                } else {
                    TextButton(onClick = { vm.startScan() }) { Text("Find") }
                }
            }
        }
        scanError?.let { e -> item { Text(e, color = LocalSignals.current.warn, style = MaterialTheme.typography.bodyLarge) } }

        if (bikes.isEmpty()) item {
            Text(
                if (scanning) "Looking for bikes named Fiido_..." else "Not scanning. Press Find to look for your bike.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(bikes, key = { it.address }) { b ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth().clickable(enabled = !busyLink) { vm.connect(b) },
            ) {
                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(b.name, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        val age = (now - b.lastSeenMs) / 1000
                        Text(
                            (if (b.address == remembered) "Your bike · " else "") + "${b.rssi} dBm" + if (age > 3) " · seen ${age}s ago" else "",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    SignalBars(b.rssi)
                }
            }
        }
    }
}
