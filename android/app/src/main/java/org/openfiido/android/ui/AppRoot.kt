package org.openfiido.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openfiido.android.BikeViewModel
import org.openfiido.android.ble.LinkState

private enum class Tab(val label: String) { RIDE("Ride"), SETTINGS("Settings"), INFO("Info") }

@Composable
fun AppRoot(vm: BikeViewModel) {
    val context = LocalContext.current
    val link by vm.link.collectAsStateWithLifecycle()
    var permitted by rememberSaveable { mutableStateOf(hasBlePermissions(context)) }
    var tab by rememberSaveable { mutableStateOf(Tab.RIDE) }
    var history by rememberSaveable { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        permitted = hasBlePermissions(context)
        vm.refreshBluetooth()
        vm.autoScanOnce()
    }

    if (!permitted) {
        Scaffold { pad ->
            Box(Modifier.padding(pad)) {
                PermissionScreen(
                    onGranted = { permitted = true; vm.autoScanOnce() },
                    askedBefore = vm.prefs.askedPermissions,
                    onAsked = { vm.prefs.askedPermissions = true },
                )
            }
        }
        return
    }

    // Keep the screen on while connected (Settings switch, on by default).
    val view = LocalView.current
    val keepOn by vm.keepScreenOn.collectAsStateWithLifecycle()
    val connected = link.state == LinkState.READY || link.state == LinkState.RECONNECTING
    DisposableEffect(connected, keepOn) {
        view.keepScreenOn = connected && keepOn
        onDispose { view.keepScreenOn = false }
    }

    // The end-of-ride summary, on whichever screen is showing (Connect included).
    val finished by vm.dash.finished.collectAsStateWithLifecycle()
    finished?.let { ride ->
        AlertDialog(
            onDismissRequest = { vm.dash.summaryShown() },
            title = { Text("Ride finished") },
            text = { RideStats(ride) },
            confirmButton = { TextButton(onClick = { vm.dash.summaryShown() }) { Text("Done") } },
            dismissButton = { TextButton(onClick = { vm.dash.summaryShown(); history = true }) { Text("History") } },
        )
    }

    if (history) {
        BackHandler { history = false }
        Scaffold { pad ->
            Box(Modifier.fillMaxSize().padding(pad)) { RideHistoryScreen(vm, onBack = { history = false }) }
        }
        return
    }

    val showConnect = link.state in setOf(LinkState.IDLE, LinkState.FAILED, LinkState.CONNECTING, LinkState.SETTING_UP)
    LaunchedEffect(showConnect) { if (!showConnect) tab = Tab.RIDE }

    Scaffold(
        bottomBar = {
            if (!showConnect) NavigationBar {
                for (t in Tab.entries) {
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = {
                            Icon(
                                when (t) { Tab.RIDE -> Icons.Filled.PlayArrow; Tab.SETTINGS -> Icons.Filled.Settings; Tab.INFO -> Icons.Filled.Info },
                                contentDescription = null,
                            )
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            if (showConnect) ConnectScreen(vm, onOpenHistory = { history = true })
            else when (tab) {
                Tab.RIDE -> RideScreen(vm, onOpenHistory = { history = true })
                Tab.SETTINGS -> SettingsScreen(vm, onForgotten = { tab = Tab.RIDE })
                Tab.INFO -> InfoScreen(vm)
            }
        }
    }
}
