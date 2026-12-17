package org.openfiido.android.ui

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openfiido.android.BikeViewModel
import org.openfiido.android.dash.Ride
import org.openfiido.android.dash.TileFormat
import java.util.Date
import java.util.Locale

private fun TextStyle.tnum(): TextStyle = copy(fontFeatureSettings = "tnum")

/** "12.3 km" style helpers for rides; "--" for anything missing. */
private object RideText {
    fun km(v: Double) = TileFormat.one(v) + " km"
    fun kmh(v: Double?) = if (v == null) TileFormat.MISSING else TileFormat.one(v) + " km/h"
    fun temp(v: Int?) = v?.let { "$it °C" } ?: TileFormat.MISSING
    fun assist(v: Double?) = if (v == null || !v.isFinite()) TileFormat.MISSING else String.format(Locale.US, "%.1f", v)
    fun battery(r: Ride): String {
        val a = r.batteryStart; val b = r.batteryEnd
        if (a == null || b == null) return TileFormat.MISSING
        return "$a → $b %  (${r.batteryUsed} % used)"
    }
    fun duration(s: Long) = TileFormat.duration(s.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
}

/** The numbers of one ride, as label/value rows (used by the summary and the history detail). */
@Composable
fun RideStats(ride: Ride) {
    val context = LocalContext.current
    val date = DateFormat.getMediumDateFormat(context).format(Date(ride.startMs))
    val time = DateFormat.getTimeFormat(context)
    val rows = listOf(
        "When" to "$date, ${time.format(Date(ride.startMs))}–${time.format(Date(ride.endMs))}",
        "Distance" to RideText.km(ride.distanceKm),
        "Moving time" to RideText.duration(ride.movingS),
        "Average speed" to RideText.kmh(ride.avgKmh),
        "Top speed" to RideText.kmh(ride.topKmh),
        "Battery" to RideText.battery(ride),
        "Peak motor temp" to RideText.temp(ride.peakMotorC),
        "Peak controller temp" to RideText.temp(ride.peakControllerC),
        "Average assist" to RideText.assist(ride.avgAssist),
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((label, value) in rows) {
            Row {
                Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                Text(value, style = MaterialTheme.typography.bodyMedium.tnum())
            }
        }
    }
}

@Composable
fun RideHistoryScreen(vm: BikeViewModel, onBack: () -> Unit) {
    val rides by vm.dash.rides.collectAsStateWithLifecycle()
    val problem by vm.dash.problem.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var open by remember { mutableStateOf<Ride?>(null) }
    var confirmDelete by remember { mutableStateOf<Ride?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val newestFirst = remember(rides) { rides.sortedByDescending { it.startMs } }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Text("Ride history", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { confirmClear = true }, enabled = rides.isNotEmpty()) { Text("Clear all") }
        }
        problem?.let { text ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.dash.problemShown() }) { Text("OK") }
            }
        }
        if (newestFirst.isEmpty()) {
            Text(
                "No rides yet. Rides are recorded by themselves while the bike is connected: one starts when you move off and ends after three minutes standing still or without a connection.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        }
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(newestFirst) { r ->
                val date = DateFormat.getMediumDateFormat(context).format(Date(r.startMs))
                val time = DateFormat.getTimeFormat(context).format(Date(r.startMs))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().clickable { open = r },
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("$date, $time", style = MaterialTheme.typography.titleMedium)
                            Text(
                                RideText.duration(r.movingS) + " moving · avg " + RideText.kmh(r.avgKmh) +
                                    (r.batteryUsed?.let { " · $it % battery" } ?: ""),
                                style = MaterialTheme.typography.bodyMedium.tnum(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(RideText.km(r.distanceKm), style = MaterialTheme.typography.titleLarge.tnum())
                    }
                }
            }
        }
    }

    open?.let { r ->
        AlertDialog(
            onDismissRequest = { open = null },
            title = { Text("Ride") },
            text = { RideStats(r) },
            confirmButton = { TextButton(onClick = { open = null }) { Text("Close") } },
            dismissButton = { TextButton(onClick = { confirmDelete = r; open = null }) { Text("Delete") } },
        )
    }

    confirmDelete?.let { r ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this ride?") },
            text = { Text("It is removed from the history. This cannot be undone.") },
            confirmButton = {
                Button(
                    onClick = { vm.dash.deleteRide(r); confirmDelete = null },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear ride history?") },
            text = { Text("All ${rides.size} rides and their recovery copies are removed. This cannot be undone.") },
            confirmButton = {
                Button(
                    onClick = { vm.dash.clearRides(); confirmClear = false },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("Clear all") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}
