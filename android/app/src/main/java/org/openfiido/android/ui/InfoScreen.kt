package org.openfiido.android.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openfiido.android.BikeViewModel
import org.openfiido.android.ble.LinkState
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.Hex
import org.openfiido.android.protocol.Reg
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.safety.SafetyFloors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun Snapshot.hex(a: Int): String = u8(a)?.let { Hex.byte(it) } ?: "--"
private fun Snapshot.tenths(a: Int, unit: String): String =
    u16(a)?.let { String.format(Locale.US, "%.1f %s", it / 10.0, unit) } ?: "--"

@Composable
private fun KV(k: String, v: String) {
    Row {
        Text(k, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(v, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
    }
}

@Composable
fun InfoScreen(vm: BikeViewModel) {
    val context = LocalContext.current
    val snap by vm.snapshot.collectAsStateWithLifecycle()
    val link by vm.link.collectAsStateWithLifecycle()
    val sweep by vm.sweep.collectAsStateWithLifecycle()
    val sweeping by vm.sweeping.collectAsStateWithLifecycle()
    val logVersion by vm.log.version.collectAsStateWithLifecycle()
    val ready = link.state == LinkState.READY
    val entries = remember(logVersion) { vm.log.snapshot().takeLast(200).asReversed() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Info", style = MaterialTheme.typography.titleLarge)

        SectionCard("Firmware and hardware bytes") {
            KV("Meter hw / sw / resource", "${snap.hex(0x60)} ${snap.hex(0x61)} ${snap.hex(0x62)}")
            KV("Meter protocol / CAN", "${snap.hex(0x68)} ${snap.hex(0x69)}")
            KV("Battery hw / sw", "${snap.hex(0x7B)} ${snap.hex(0x7C)}")
            KV("Motor version", snap.hex(0x96))
            KV("Controller hw / sw", "${snap.hex(Reg.CTRL_BLOCK)} ${snap.u8(0xB0)?.toString() ?: "--"}")
            KV("Wheel", snap.tenths(Reg.WHEEL, "in"))
            KV("Motor rated power", snap.u16(Reg.MOTOR_POWER)?.let { "$it W" } ?: "--")
            KV("BLE name", bleName(snap) ?: "--")
            Text("Source B decodes. Byte meanings are documented, not verified on a T2.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        SectionCard("Battery block (0x7B)") {
            KV("Capacity", snap.tenths(Reg.BATT_CAPACITY, "Ah"))
            KV("Nominal", snap.tenths(Reg.BATT_NOMINAL_V, "V"))
            KV("Voltage", snap.tenths(Reg.BATT_VOLTAGE, "V"))
            KV("Current", snap.tenths(Reg.BATT_CURRENT, "A"))
            KV("Raw", (0x7B until 0x7B + 13).joinToString(" ") { snap.hex(it) })
            Text("The T2 returns the same placeholder bytes as other models (11.6 Ah / 48.0 V). The dashboard shows V/A only when they look plausible.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        SectionCard("Power now (unverified)") {
            KV("Battery power", snap.batteryPowerW?.let { "$it W" } ?: "--")
            KV("Pedal power", snap.pedalPowerW?.let { "$it W" } ?: "--")
            KV("Crank torque (0xC8)", snap.tenths(Reg.CRANK_TORQUE, "Nm"))
            KV("Crank rpm (0xCA)", snap.u16(Reg.CRANK_RPM)?.toString() ?: "--")
            KV("Motor rated power (0x9F)", snap.motorRatedPowerW?.let { "$it W" } ?: "--")
            Text(
                "UNVERIFIED on the T2 (source B decodes). Battery = 0x82 V x 0x84 A; pedals = torque x rpm x 2\u03c0/60. " +
                    "Shown as -- when out of range (battery or pedals over 2000 W, torque over 200 Nm, rpm over 200, or no plausible voltage). " +
                    "On the C11 the voltage and current did not change: compare these with the bike before trusting them.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("Ride capture") {
            val cap by vm.capture.collectAsStateWithLifecycle()
            Text(
                "Records every register that changes while you ride, to find which ones carry motor current and power on your bike. " +
                    "Start it, then ride with the app open (screen on): pedal without assist, use assist 1 to max, try the throttle, brake. " +
                    "Tap Mark on the Ride screen when you change what you do. Reads 0x0F-0xD3 about once a second; closed ranges are never read.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (cap.running) {
                KV("Running for", cap.startedAt?.let { formatDuration(System.currentTimeMillis() - it) } ?: "--")
                KV("Changes / marks", "${cap.changes} / ${cap.marks}")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (cap.running) {
                    Button(onClick = { vm.stopCapture() }) { Text("Stop") }
                    OutlinedButton(onClick = { vm.markCapture() }) { Text("Mark") }
                } else {
                    Button(onClick = { vm.startCapture() }, enabled = ready) { Text("Start capture") }
                    val f = cap.file
                    if (f != null) OutlinedButton(onClick = { shareCapture(context, f, vm.log) }) { Text("Share last") }
                }
            }
            cap.file?.let { Text(it.name, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
        }

        SectionCard("Registers 0x00-0xFF") {
            Text("Closed ranges 0x09-0x0E and 0xD4-0xD9 are never read and show as **.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { vm.readAllRegisters() }, enabled = ready && !sweeping) { Text(if (sweeping) "Reading..." else "Read all registers") }
            val mem = sweep
            if (mem != null) RegisterGrid(mem)
        }

        SectionCard("Frame log") {
            Text("Redacted: closed bytes and their checksums are masked. The bike's address is not logged.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            var includeSteps by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.toggleable(includeSteps, role = Role.Checkbox) { includeSteps = it }) {
                Checkbox(checked = includeSteps, onCheckedChange = null)
                Spacer(Modifier.width(8.dp))
                Text("Include sequence steps", style = MaterialTheme.typography.bodyLarge)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { shareLog(context, vm.log, includeSteps) }) { Text("Export") }
                OutlinedButton(onClick = { vm.log.clear() }) { Text("Clear") }
            }
            val fmt = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }
            for (e in entries) {
                Text(
                    "${fmt.format(Date(e.timeMs))} ${e.kind.name} ${e.text}",
                    fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp,
                    color = if (e.kind == FrameLog.Kind.ERROR) LocalSignals.current.bad else MaterialTheme.colorScheme.onSurface,
                )
            }
            if (entries.isEmpty()) Text("Empty.", style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(16.dp))
    }
}

private fun bleName(s: Snapshot): String? {
    val len = s.u8(Reg.NAME_LEN)?.takeIf { it in 1..8 } ?: return null
    val chars = (0 until len).map { s.u8(Reg.NAME_LEN + 1 + it) ?: return null }
    if (chars.any { it !in 0x20..0x7E }) return null
    return chars.map { it.toChar() }.joinToString("")
}

@Composable
private fun RegisterGrid(mem: Map<Int, Int>) {
    Column {
        for (row in 0 until 16) {
            Row {
                Text(Hex.byte(row * 16).take(1) + "0", fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(26.dp))
                for (col in 0 until 16) {
                    val a = row * 16 + col
                    val text = when {
                        SafetyFloors.isSensitive(a) -> "**"
                        else -> mem[a]?.let { Hex.byte(it) } ?: "--"
                    }
                    Text(text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
}

private fun shareCapture(context: Context, f: File, log: FrameLog) {
    try {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".logs", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "OpenFiido ride capture")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Share capture").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        log.error("capture share failed: ${e.message}")
    }
}

private fun shareLog(context: Context, log: FrameLog, includeSteps: Boolean) {
    try {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        dir.listFiles()?.forEach { it.delete() }
        val f = File(dir, "openfiido-log-$stamp.txt")
        f.writeText(log.export(includeSteps = includeSteps))
        val uri = FileProvider.getUriForFile(context, context.packageName + ".logs", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "OpenFiido log")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Export log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        log.error("export failed: ${e.message}")
    }
}
