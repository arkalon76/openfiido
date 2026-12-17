package org.openfiido.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import org.openfiido.android.dash.WarningConfig
import org.openfiido.android.data.ThemeMode
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openfiido.android.BikeViewModel
import org.openfiido.android.ble.LinkState
import org.openfiido.android.protocol.Commands
import org.openfiido.android.protocol.Status
import org.openfiido.android.protocol.WriteCommand

@Composable
fun SettingsScreen(vm: BikeViewModel, onForgotten: () -> Unit) {
    val snap by vm.snapshot.collectAsStateWithLifecycle()
    val link by vm.link.collectAsStateWithLifecycle()
    val results by vm.results.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val theme by vm.theme.collectAsStateWithLifecycle()
    val keepOn by vm.keepScreenOn.collectAsStateWithLifecycle()
    val warn by vm.dash.warningConfig.collectAsStateWithLifecycle()
    var confirmRangeReset by remember { mutableStateOf(false) }
    val ready = link.state == LinkState.READY
    var confirmPower by remember { mutableStateOf<WriteCommand?>(null) }
    val stoppedNow = snap.speedKmh?.let { it < org.openfiido.android.BikeSession.STOPPED_KMH } == true

    @Composable
    fun Toggle(group: String, title: String, status: Status, value: Boolean?, on: WriteCommand, off: WriteCommand, note: String? = null) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.padding(start = 8.dp))
                        StatusBadge(status)
                    }
                    note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                Switch(
                    checked = value == true,
                    onCheckedChange = { want -> vm.run(if (want) on else off, group = group) },
                    enabled = ready && value != null && group !in busy,
                )
            }
            ResultText(results[group])
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.titleLarge)
        Text(
            "Every change is read back from the bike. The line under it says whether it took effect.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!ready) Text("Connect to the bike to change settings.", color = LocalSignals.current.warn)

        SectionCard("Display") {
            Toggle("units", "Show mph on the display", Commands.UNITS_MPH.status, snap.mph, Commands.UNITS_MPH, Commands.UNITS_KMH,
                note = "This app always shows km/h.")
            Toggle("autooff", "Auto screen off", Commands.AUTO_OFF_ON.status, snap.autoScreenOff, Commands.AUTO_OFF_ON, Commands.AUTO_OFF_OFF)
            BrightnessRow(snap.brightness, ready && "brightness" !in busy) { vm.run(Commands.BRIGHTNESS, group = "brightness", arg = it) }
            ResultText(results["brightness"])
        }

        SectionCard("Sound") {
            Toggle("keysound", "Key sound", Commands.KEY_SOUND_ON.status, snap.keySoundOff?.not(), Commands.KEY_SOUND_ON, Commands.KEY_SOUND_OFF)
            Toggle("horn", "Horn audible", Commands.HORN_AUDIBLE.status, snap.hornSilent?.not(), Commands.HORN_AUDIBLE, Commands.HORN_SILENT)
        }

        SectionCard("Riding") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Assist levels", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.padding(start = 8.dp))
                StatusBadge(Commands.LEVELS_3.status)
                Spacer(Modifier.weight(1f))
                Text(snap.levelCount?.toString() ?: "--", style = MaterialTheme.typography.titleMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { vm.run(Commands.LEVELS_3, group = "levels") }, enabled = ready && "levels" !in busy && snap.levelCount != 3, modifier = Modifier.weight(1f)) { Text("3 levels") }
                OutlinedButton(onClick = { vm.run(Commands.LEVELS_5, group = "levels") }, enabled = ready && "levels" !in busy && snap.levelCount != 5, modifier = Modifier.weight(1f)) { Text("5 levels") }
            }
            ResultText(results["levels"])

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Throttle", style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.padding(start = 8.dp))
                        StatusBadge(Commands.THROTTLE_OFF.status)
                    }
                    Text(
                        when (snap.throttleDisabled) { true -> "Off. Turn it back on in the Fiido app."; false -> "On"; null -> "--" },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = { vm.run(Commands.THROTTLE_OFF, group = "throttle") },
                    enabled = ready && snap.throttleDisabled == false && "throttle" !in busy,
                ) { Text("Turn off") }
            }
            ResultText(results["throttle"])
        }

        SectionCard("Power") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Bike power", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.padding(start = 8.dp))
                StatusBadge(Commands.POWER_OFF.status)
                Spacer(Modifier.weight(1f))
                Text(when (snap.powerOn) { true -> "On"; false -> "Off"; null -> "--" }, style = MaterialTheme.typography.titleMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { confirmPower = Commands.POWER_ON }, enabled = ready && "power" !in busy, modifier = Modifier.weight(1f)) { Text("Power on") }
                OutlinedButton(onClick = { confirmPower = Commands.POWER_OFF }, enabled = ready && "power" !in busy && stoppedNow, modifier = Modifier.weight(1f)) { Text("Power off") }
            }
            if (ready && !stoppedNow) Text("Power off works only when the bike reads 0 km/h.", style = MaterialTheme.typography.bodySmall)
            ResultText(results["power"])
        }

        SectionCard("Warnings") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Ride warnings", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Vibration and a coloured banner on the Ride screen, once each time a limit is crossed.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = warn.enabled, onCheckedChange = { vm.dash.setWarningConfig(warn.copy(enabled = it)) })
            }
            Stepper("Battery low", warn.batteryLowPct, "%", WarningConfig.BATTERY_LOW_RANGE, warn.enabled, step = 5) {
                vm.dash.setWarningConfig(warn.copy(batteryLowPct = it))
            }
            Stepper("Battery critical", warn.batteryCriticalPct, "%", WarningConfig.BATTERY_CRITICAL_RANGE.first..(warn.batteryLowPct - 1), warn.enabled, step = 5) {
                vm.dash.setWarningConfig(warn.copy(batteryCriticalPct = it))
            }
            Stepper("Motor hot", warn.motorHotC, "°C", WarningConfig.MOTOR_RANGE, warn.enabled, step = 5) {
                vm.dash.setWarningConfig(warn.copy(motorHotC = it))
            }
            Stepper("Controller hot", warn.controllerHotC, "°C", WarningConfig.CONTROLLER_RANGE, warn.enabled, step = 5) {
                vm.dash.setWarningConfig(warn.copy(controllerHotC = it))
            }
            Text(
                "The motor and controller temperature readings are not verified on a T2 (controller temperature is " +
                    "documented only), so treat these two warnings as a hint. A warning clears when the battery is 2 % " +
                    "above, or the temperature 5 °C below, its limit. \"Connection lost\" warns only when the link drops " +
                    "unexpectedly while you were moving (at least 3 km/h within the last 15 seconds), not when you " +
                    "disconnect.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("Range estimate") {
            Text(
                "Learned from your own riding: distance against battery-% used, for each assist level. " +
                    "It needs about 3 km and 3 % of battery before it shows a number.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = { confirmRangeReset = true }) { Text("Forget learned range") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusBadge(Status.EXPERIMENTAL)
                Text(
                    "An estimate from battery % alone, which the T2 reports in whole steps and which dips under load. Use it as a guide.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard("App") {
            Text("Theme", style = MaterialTheme.typography.bodyLarge)
            Column(Modifier.selectableGroup()) {
                for (t in ThemeMode.entries) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(selected = theme == t, role = Role.RadioButton) { vm.setTheme(t) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = theme == t, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(t.label, style = MaterialTheme.typography.bodyLarge)
                            if (t == ThemeMode.HIGH_CONTRAST_LIGHT) {
                                Text("Black on white for bright sun.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Keep the screen on", style = MaterialTheme.typography.bodyLarge)
                    Text("While the bike is connected.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = keepOn, onCheckedChange = vm::setKeepScreenOn)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { vm.disconnect() }, enabled = link.state != LinkState.IDLE, modifier = Modifier.weight(1f)) { Text("Disconnect") }
                OutlinedButton(onClick = { vm.disconnect(); vm.forgetBike(); onForgotten() }, modifier = Modifier.weight(1f)) { Text("Forget bike") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusBadge(Status.VERIFIED); Text("tested on a T2", style = MaterialTheme.typography.bodyMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusBadge(Status.DOCUMENTED); Text("from the Fiido app, not tested on a T2", style = MaterialTheme.typography.bodyMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusBadge(Status.EXPERIMENTAL); Text("low confidence; watch the result line", style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(16.dp))
    }

    if (confirmRangeReset) {
        AlertDialog(
            onDismissRequest = { confirmRangeReset = false },
            title = { Text("Forget learned range?") },
            text = { Text("The range estimate starts learning again from zero.") },
            confirmButton = { Button(onClick = { vm.dash.resetRange(); confirmRangeReset = false }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { confirmRangeReset = false }) { Text("Cancel") } },
        )
    }

    confirmPower?.let { cmd ->
        AlertDialog(
            onDismissRequest = { confirmPower = null },
            title = { Text(cmd.label + "?") },
            text = {
                Text(
                    if (cmd == Commands.POWER_OFF) "The bike turns off (and the headlight with it). Do not do this while riding. The connection will drop."
                    else "Sends the power-on command to the bike."
                )
            },
            confirmButton = { Button(onClick = { vm.run(cmd, group = "power"); confirmPower = null }) { Text(cmd.label) } },
            dismissButton = { TextButton(onClick = { confirmPower = null }) { Text("Cancel") } },
        )
    }
}

/** A number with − and + buttons (48 dp), clamped to [range]. */
@Composable
private fun Stepper(label: String, value: Int, unit: String, range: IntRange, enabled: Boolean, step: Int = 1, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        OutlinedButton(
            onClick = { onChange((value - step).coerceIn(range.first, maxOf(range.first, range.last))) },
            enabled = enabled && value > range.first,
            modifier = Modifier.size(48.dp),
            contentPadding = PaddingValues(0.dp),
        ) { Text("−") }
        Text(
            "$value $unit",
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            textAlign = TextAlign.Center,
            modifier = Modifier.width(76.dp),
        )
        OutlinedButton(
            onClick = { onChange((value + step).coerceIn(range.first, maxOf(range.first, range.last))) },
            enabled = enabled && value < range.last,
            modifier = Modifier.size(48.dp),
            contentPadding = PaddingValues(0.dp),
        ) { Text("+") }
    }
}

@Composable
private fun BrightnessRow(current: Int?, enabled: Boolean, onApply: (Int) -> Unit) {
    var pos by remember(current) { mutableFloatStateOf((current ?: 128).toFloat()) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Brightness", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.padding(start = 8.dp))
            StatusBadge(Commands.BRIGHTNESS.status)
            Spacer(Modifier.weight(1f))
            Text("bike: ${current ?: "--"}", style = MaterialTheme.typography.bodyMedium)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Slider(value = pos, onValueChange = { pos = it }, valueRange = 0f..255f, enabled = enabled && current != null, modifier = Modifier.weight(1f))
            Text(pos.toInt().toString(), modifier = Modifier.padding(horizontal = 8.dp))
            Button(onClick = { onApply(pos.toInt()) }, enabled = enabled && current != null && pos.toInt() != current) { Text("Set") }
        }
    }
}
