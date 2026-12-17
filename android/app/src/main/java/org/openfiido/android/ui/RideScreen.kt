package org.openfiido.android.ui

import android.text.format.DateFormat
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.unit.TextUnit
import org.openfiido.android.dash.RangeEstimate
import org.openfiido.android.dash.TileFormat
import org.openfiido.android.dash.TileKind
import org.openfiido.android.dash.TileValue
import org.openfiido.android.dash.WarningKind
import java.util.Date
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import org.openfiido.android.capture.CaptureController
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.openfiido.android.BikeViewModel
import org.openfiido.android.ble.Link
import org.openfiido.android.ble.LinkState
import org.openfiido.android.protocol.Reg
import org.openfiido.android.protocol.Snapshot
import org.openfiido.android.restricted.TapCounter
import java.util.Locale

/*
 * The Ride screen is for riding: plain words, no register names or write results. Write
 * outcomes show as a light haptic tick (changed) or a short Snackbar (failed). The power-user
 * detail (results, raw values, V/A) stays on the Settings and Info screens.
 */


/** Digits of equal width, so changing numbers do not jitter. */
private fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

private val FAIL_TEXT = mapOf(
    "assist" to "Couldn't change assist. Try again.",
    "light" to "Couldn't switch the headlight. Try again.",
)

private fun rangeLine(r: RangeEstimate): String = when (r) {
    is RangeEstimate.Km -> "≈ ${r.km} km · est."
    RangeEstimate.Learning -> "Range: learning…"
    RangeEstimate.Unknown -> "Range --"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RideScreen(vm: BikeViewModel, onOpenHistory: () -> Unit = {}) {
    val snap by vm.snapshot.collectAsStateWithLifecycle()
    val link by vm.link.collectAsStateWithLifecycle()
    val lastRx by vm.lastRxMs.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val range by vm.dash.range.collectAsStateWithLifecycle()
    val warnings by vm.dash.warnings.collectAsStateWithLifecycle()
    val big by vm.bigNumbers.collectAsStateWithLifecycle()
    val tiles by vm.tiles.collectAsStateWithLifecycle()
    val cap by vm.capture.collectAsStateWithLifecycle()
    val now by rememberNow()
    val context = LocalContext.current
    val ready = link.state == LinkState.READY
    val taps = remember { TapCounter() }
    LaunchedEffect(ready) { if (!ready) taps.reset() }
    var pickSlot by remember { mutableStateOf<Int?>(null) }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        vm.notice.collect { text ->
            if (text == null) return@collect
            vm.noticeShown()
            launch {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(text, withDismissAction = true, duration = SnackbarDuration.Long)
            }
        }
    }
    LaunchedEffect(Unit) {
        vm.feedback.collect { f ->
            val fail = FAIL_TEXT[f.group] ?: return@collect
            when {
                f.changed -> Haptics.tick(context)
                f.failed -> launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(fail) }
            }
        }
    }

    /** Fast values (status block, every second) dim after [STALE_MS]; slow blocks after [SLOW_STALE_MS]. */
    fun stale(addr: Int, size: Int = 1, slow: Boolean = false): Boolean {
        val age = snap.ageMs(addr, now, size) ?: return true
        return age > if (slow) SLOW_STALE_MS else STALE_MS
    }

    // Only in the restricted build: taps on the speed feed the hidden 7-tap gesture, in both
    // layouts. Seven taps while not ready, busy or moving still reach the session, which
    // refuses them with the "failed" haptic.
    val onSpeedTap: () -> Unit = {
        vm.dash.noteTouch()
        if (vm.modeSwitchBuilt && taps.tap(System.currentTimeMillis())) {
            vm.toggleMode { r -> Haptics.play(context, r) }
        }
    }
    val speedText = snap.speedKmh?.let { String.format(Locale.US, "%.1f", it) } ?: "--"
    val speedStale = stale(Reg.SPEED, 2)
    val unrestricted = snap.unrestricted == true
    val assistEnabled = ready && "assist" !in busy

    Box(Modifier.fillMaxSize()) {
        if (big) {
            // Scrolls on a short screen; otherwise fills it, speed in the middle. The banner has
            // a fixed one-row slot, so warnings coming and going never move the speed or assist.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val screen = maxHeight
                Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = screen)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Header(link, lastRx, now, big = true, onOpenHistory = onOpenHistory, onToggleBig = { vm.setBigNumbers(false) })
                        if (cap.running) CaptureBar(cap, now, onMark = { vm.markCapture(); Haptics.tick(context) })
                        Box(Modifier.fillMaxWidth().height(56.dp)) {
                            WarningBanner(warnings.take(1), snap, onDismiss = vm.dash::dismissWarning, more = warnings.size - 1)
                        }
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                        val density = LocalDensity.current
                        val size = with(density) { (maxWidth / 2.4f).toSp() }.value.coerceAtMost(190f).sp
                        SpeedNumber(speedText, size, speedStale, unrestricted, onSpeedTap)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            BigStat("Battery", snap.batteryPct?.toString() ?: "--", "%", stale(Reg.BATTERY), Modifier.weight(1f))
                            val km = range as? RangeEstimate.Km
                            BigStat(
                                "Range · est.",
                                if (km != null) "≈ ${km.km}" else if (range == RangeEstimate.Learning) "Learning…" else "--",
                                if (km != null) "km" else "",
                                stale(Reg.BATTERY),
                                Modifier.weight(1f),
                            )
                        }
                        AssistCard(
                            level = snap.assist,
                            max = snap.levelCount,
                            stale = stale(Reg.ASSIST),
                            working = "assist" in busy,
                            enabled = assistEnabled,
                            onMinus = { vm.assist(-1) },
                            onPlus = { vm.assist(+1) },
                            big = true,
                        )
                    }
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Header(link, lastRx, now, big = false, onOpenHistory = onOpenHistory, onToggleBig = { vm.setBigNumbers(true) })
                if (cap.running) CaptureBar(cap, now, onMark = { vm.markCapture(); Haptics.tick(context) })
                // A fixed one-row slot, so warnings coming and going never move the speed.
                Box(Modifier.fillMaxWidth().height(56.dp)) {
                    WarningBanner(warnings.take(1), snap, onDismiss = vm.dash::dismissWarning, more = warnings.size - 1)
                }

                SpeedNumber(speedText, 120.sp, speedStale, unrestricted, onSpeedTap)

                PowerCard(snap, staleBattery = stale(Reg.BATT_VOLTAGE, 4), stalePedals = stale(Reg.CRANK_TORQUE, 4))

                BatteryCard(
                    snap,
                    range = range,
                    stalePct = stale(Reg.BATTERY),
                    staleMotor = stale(Reg.MOTOR_TEMP, 2, slow = true),
                    staleCtrl = stale(Reg.CTRL_TEMP, slow = true),
                )

                AssistCard(
                    level = snap.assist,
                    max = snap.levelCount,
                    stale = stale(Reg.ASSIST),
                    working = "assist" in busy,
                    enabled = assistEnabled,
                    onMinus = { vm.assist(-1) },
                    onPlus = { vm.assist(+1) },
                )

                HeadlightCard(
                    on = snap.headlight,
                    stale = stale(Reg.STATE),
                    working = "light" in busy,
                    enabled = ready && snap.headlight != null && "light" !in busy,
                    onToggle = { vm.toggleLight() },
                )

                val clock = remember(now / 1000) { DateFormat.getTimeFormat(context).format(Date(now)) }
                TileGrid(tiles.map { TileFormat.value(it, snap, now, range, clock) }, tiles, onPick = { pickSlot = it })
                Spacer(Modifier.height(8.dp))
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
    }

    pickSlot?.let { slot ->
        TilePicker(
            current = tiles.getOrNull(slot),
            onPick = { vm.setTile(slot, it); pickSlot = null },
            onDismiss = { pickSlot = null },
        )
    }
}

/** Shown while a ride capture runs (Info screen): time, changes and a big Mark button. */
@Composable
private fun CaptureBar(cap: CaptureController.State, now: Long, onMark: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val secs = ((now - (cap.startedAt ?: now)) / 1000).coerceAtLeast(0)
            Text(
                String.format(Locale.US, "Capturing %d:%02d · %d changes · %d marks", secs / 60, secs % 60, cap.changes, cap.marks),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = onMark) { Text("Mark") }
        }
    }
}

/** The big speed number. Every tap goes to [onTap]; nothing about it is shown or said. */
@Composable
private fun SpeedNumber(text: String, size: TextUnit, stale: Boolean, dot: Boolean, onTap: () -> Unit) {
    val tap by rememberUpdatedState(onTap)
    Box(
        Modifier
            .fillMaxWidth()
            .pointerInput(Unit) { detectTapGestures(onTap = { tap() }) }
            .semantics { contentDescription = "Speed" },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text,
                fontSize = size,
                fontWeight = FontWeight.Black,
                lineHeight = size,
                textAlign = TextAlign.Center,
                maxLines = 1,
                style = LocalTextStyleTabular,
                modifier = Modifier.staleIf(stale),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("km/h", fontSize = 22.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (dot) {
                    Spacer(Modifier.width(4.dp))
                    Dot(MaterialTheme.colorScheme.onSurfaceVariant, size = 4)
                }
            }
        }
    }
}

private val LocalTextStyleTabular = TextStyle(fontFeatureSettings = "tnum")

/** Bike name, history and layout buttons, a small link dot, and a plain word only when something is not right. */
@Composable
private fun Header(link: Link, lastRxMs: Long, now: Long, big: Boolean, onOpenHistory: () -> Unit, onToggleBig: () -> Unit) {
    val s = LocalSignals.current
    val age = if (lastRxMs == 0L) null else now - lastRxMs
    val (color, words) = when (link.state) {
        LinkState.READY -> when {
            age == null -> s.warn to "Waiting for the bike…"
            age > STALE_MS -> s.bad to "No data from the bike"
            else -> s.good to null
        }
        LinkState.RECONNECTING -> s.warn to "Reconnecting…"
        LinkState.CONNECTING, LinkState.SETTING_UP -> s.warn to "Connecting…"
        LinkState.IDLE, LinkState.FAILED -> s.bad to "Not connected"
    }
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(link.name ?: "Bike", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f), maxLines = 1)
            if (!big) {
                IconButton(onClick = onOpenHistory, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Ride history", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            IconButton(onClick = onToggleBig, modifier = Modifier.size(48.dp)) {
                Icon(
                    if (big) RideIcons.Collapse else RideIcons.Expand,
                    contentDescription = if (big) "Show all data" else "Big numbers",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            Dot(color, size = 10)
        }
        if (words != null) {
            Text(words, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Fullscreen / fullscreen-exit glyphs (Material paths), so no extra icon library is needed. */
private object RideIcons {
    private fun icon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
        .build()

    val Expand = icon("expand", "M7,14H5v5h5v-2H7v-3zM5,10h2V7h3V5H5v5zM17,17h-3v2h5v-5h-2v3zM14,5v2h3v3h2V5h-5z")
    val Collapse = icon("collapse", "M5,16h3v3h2v-5H5v2zM8,8H5v2h5V5H8v3zM14,19h2v-3h3v-2h-5v5zM16,8V5h-2v5h5V8h-3z")
}

/** Active warnings as coloured rows, most severe first; each can be dismissed until it fires again. */
@Composable
private fun WarningBanner(warnings: List<WarningKind>, snap: Snapshot, onDismiss: (WarningKind) -> Unit, more: Int = 0) {
    if (warnings.isEmpty()) return
    val s = LocalSignals.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (w in warnings) {
            val bg = if (w.urgent) s.bad else s.warn
            val fg = if (bg.luminance() > 0.4f) Color.Black else Color.White
            val text = when (w) {
                WarningKind.BATTERY_CRITICAL -> "Battery critical" + (snap.batteryPct?.let { ": $it %" } ?: "")
                WarningKind.BATTERY_LOW -> "Battery low" + (snap.batteryPct?.let { ": $it %" } ?: "")
                WarningKind.MOTOR_HOT -> "Motor hot" + (snap.motorTempC?.let { ": $it °C" } ?: "")
                WarningKind.CONTROLLER_HOT -> "Controller hot" + (snap.controllerTempC?.let { ": $it °C" } ?: "")
                WarningKind.CONNECTION_LOST -> "Connection to the bike lost"
            }
            Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(
                        if (more > 0) "$text  +$more" else text,
                        style = MaterialTheme.typography.titleMedium.tabular(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { onDismiss(w) }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Dismiss")
                    }
                }
            }
        }
    }
}

/** A large labelled value for the big-numbers layout. */
@Composable
private fun BigStat(label: String, value: String, unit: String, stale: Boolean, modifier: Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(20.dp), modifier = modifier) {
        Column(Modifier.padding(16.dp).staleIf(stale)) {
            CardLabel(label)
            Row(verticalAlignment = Alignment.Bottom) {
                val style = if (value.length > 6) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.displayMedium
                Text(value, style = style.tabular(), fontWeight = FontWeight.SemiBold, maxLines = 1)
                if (unit.isNotEmpty()) {
                    Spacer(Modifier.width(4.dp))
                    Text(unit, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun CardLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A number with a small unit after it, in tabular digits. */
@Composable
private fun Value(value: String, unit: String, big: Boolean, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    val style = if (big) MaterialTheme.typography.displaySmall else MaterialTheme.typography.titleLarge
    Row(modifier, verticalAlignment = Alignment.Bottom) {
        Text(value, style = style.tabular(), fontWeight = FontWeight.SemiBold, color = color)
        if (unit.isNotEmpty()) {
            Spacer(Modifier.width(4.dp))
            Text(
                unit,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = if (big) 6.dp else 3.dp),
            )
        }
    }
}

@Composable
private fun SlimBar(fraction: Float?, color: Color) {
    if (fraction == null) return
    LinearProgressIndicator(
        progress = { fraction.coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth().height(4.dp),
        color = color,
        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        strokeCap = StrokeCap.Round,
        drawStopIndicator = {},
    )
}

@Composable
private fun PowerCard(snap: Snapshot, staleBattery: Boolean, stalePedals: Boolean) {
    val rated = snap.motorRatedPowerW
    Card {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CardLabel("Power")
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                PowerValue("Battery", snap.batteryPowerW, rated, staleBattery, MaterialTheme.colorScheme.primary, Modifier.weight(1f))
                PowerValue("You (pedals)", snap.pedalPowerW, rated, stalePedals, MaterialTheme.colorScheme.tertiary, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PowerValue(label: String, watts: Int?, rated: Int?, stale: Boolean, color: Color, modifier: Modifier) {
    Column(modifier.staleIf(stale), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Value(watts?.toString() ?: "--", "W", big = true)
        if (rated != null) SlimBar(watts?.let { it.toFloat() / rated } ?: 0f, color)
    }
}

@Composable
private fun BatteryCard(snap: Snapshot, range: RangeEstimate, stalePct: Boolean, staleMotor: Boolean, staleCtrl: Boolean) {
    val s = LocalSignals.current
    val pct = snap.batteryPct
    val color = when {
        pct == null -> MaterialTheme.colorScheme.onSurface
        pct <= 15 -> s.bad
        pct <= 30 -> s.warn
        else -> s.good
    }
    Card {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CardLabel("Battery")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.staleIf(stalePct)) {
                    Value(pct?.toString() ?: "--", "%", big = true)
                    Text(rangeLine(range), style = MaterialTheme.typography.titleMedium.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.End) {
                    SmallStat("Motor", snap.motorTempC?.let { "$it °C" } ?: "--", staleMotor)
                    SmallStat("Controller", snap.controllerTempC?.let { "$it °C" } ?: "--", staleCtrl)
                }
            }
            Box(Modifier.staleIf(stalePct)) { SlimBar(pct?.let { it / 100f }, color) }
        }
    }
}

@Composable
private fun SmallStat(label: String, value: String, stale: Boolean) {
    Row(Modifier.staleIf(stale), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium.tabular())
    }
}

@Composable
private fun AssistCard(
    level: Int?,
    max: Int?,
    stale: Boolean,
    working: Boolean,
    enabled: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    big: Boolean = false,
) {
    val button = if (big) 88.dp else 64.dp
    val sign = if (big) 44.sp else 32.sp
    Card {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CardLabel("Assist")
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalIconButton(
                    onClick = onMinus,
                    enabled = enabled && (level ?: 0) > 0,
                    modifier = Modifier.size(button).semantics { contentDescription = "Less assist" },
                    shape = RoundedCornerShape(18.dp),
                ) { Text("−", fontSize = sign, fontWeight = FontWeight.Medium) }
                Column(
                    Modifier.weight(1f).semantics {
                        contentDescription = if (level != null && max != null) "Assist $level of $max" else "Assist"
                    },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        level?.toString() ?: "--",
                        style = (if (big) MaterialTheme.typography.displayLarge else MaterialTheme.typography.displayMedium).tabular(),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.staleIf(stale || working),
                    )
                    Box(Modifier.height(20.dp), contentAlignment = Alignment.Center) {
                        if (working) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        else if (max != null) Text("of $max", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                FilledTonalIconButton(
                    onClick = onPlus,
                    enabled = enabled && level != null && level < (max ?: 3),
                    modifier = Modifier.size(button).semantics { contentDescription = "More assist" },
                    shape = RoundedCornerShape(18.dp),
                ) { Text("+", fontSize = sign, fontWeight = FontWeight.Medium) }
            }
        }
    }
}

@Composable
private fun HeadlightCard(on: Boolean?, stale: Boolean, working: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    Card {
        Row(
            Modifier.fillMaxWidth().toggleable(value = on == true, enabled = enabled, role = Role.Switch) { onToggle() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Headlight", style = MaterialTheme.typography.titleMedium)
                Text(
                    when (on) { true -> "On"; false -> "Off"; null -> "--" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.staleIf(stale),
                )
            }
            if (working) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
            }
            // The row handles the click, so the switch itself takes none.
            Switch(checked = on == true, onCheckedChange = null, enabled = enabled, modifier = Modifier.staleIf(stale))
        }
    }
}

/** The four rider-chosen tiles; long-press one to choose what it shows. */
@Composable
private fun TileGrid(values: List<TileValue>, kinds: List<TileKind>, onPick: (Int) -> Unit) {
    Card {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            for (row in 0 until TileKind.COUNT / 2) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    for (col in 0..1) {
                        val i = row * 2 + col
                        val v = values.getOrNull(i) ?: TileValue(TileFormat.MISSING, "", true)
                        val k = kinds.getOrNull(i) ?: TileKind.DEFAULT[i]
                        GridStat(k.label, v.value, v.unit, v.stale, Modifier.weight(1f).pickable { onPick(i) })
                    }
                }
            }
        }
    }
}

/** Long-press (and the accessibility long-click action) opens the tile picker. */
private fun Modifier.pickable(onLongPress: () -> Unit): Modifier = composed {
    val haptic = LocalHapticFeedback.current
    val action by rememberUpdatedState(onLongPress)
    this
        .heightIn(min = 48.dp)
        .pointerInput(Unit) {
            detectTapGestures(onLongPress = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                action()
            })
        }
        .semantics { onLongClick(label = "Choose what this tile shows") { action(); true } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TilePicker(current: TileKind?, onPick: (TileKind) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Text(
                "Show in this tile",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            for (k in TileKind.entries) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .selectable(selected = k == current, role = Role.RadioButton) { onPick(k) }
                        .padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = k == current, onClick = null)
                    Spacer(Modifier.width(16.dp))
                    Text(k.label, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
private fun GridStat(label: String, value: String, unit: String, stale: Boolean, modifier: Modifier) {
    Column(modifier.staleIf(stale), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Value(value, unit, big = false)
    }
}
