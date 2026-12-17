package org.openfiido.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.openfiido.android.ResultLine
import org.openfiido.android.ble.Link
import org.openfiido.android.ble.LinkState
import org.openfiido.android.protocol.Status

/** Values older than this are dimmed. */
const val STALE_MS = org.openfiido.android.dash.Freshness.FAST_MS

/** Values from the slow blocks (read every ~5 s: battery, motor, controller, energy) dim after this. */
const val SLOW_STALE_MS = org.openfiido.android.dash.Freshness.SLOW_MS

/** Current time, ticking every [periodMs]. */
@Composable
fun rememberNow(periodMs: Long = 500): State<Long> {
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(periodMs) {
        while (true) {
            now.longValue = System.currentTimeMillis()
            delay(periodMs)
        }
    }
    return now
}

fun Modifier.staleIf(stale: Boolean): Modifier = alpha(if (stale) 0.35f else 1f)

@Composable
fun StatusBadge(status: Status) {
    val s = LocalSignals.current
    val c = when (status) {
        Status.VERIFIED -> s.verified
        Status.DOCUMENTED -> s.documented
        Status.EXPERIMENTAL -> s.experimental
    }
    Text(
        status.label.uppercase(),
        color = c,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .border(1.dp, c, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
fun SectionCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title.uppercase(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = 1.sp)
            content()
        }
    }
}

@Composable
fun ResultText(line: ResultLine?) {
    if (line == null) return
    val s = LocalSignals.current
    Text(line.text, color = if (line.good) s.good else s.warn, style = MaterialTheme.typography.bodyMedium)
}

@Composable
fun Tile(label: String, value: String, unit: String, stale: Boolean, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(18.dp), modifier = modifier) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp).staleIf(stale)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(value, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                if (unit.isNotEmpty()) {
                    Spacer(Modifier.width(4.dp))
                    Text(unit, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
                }
            }
        }
    }
}

/** Link state dot, RSSI bars and data age. */
@Composable
fun LinkIndicator(link: Link, lastRxMs: Long, now: Long) {
    val s = LocalSignals.current
    val age = if (lastRxMs == 0L) null else now - lastRxMs
    val color = when {
        link.state != LinkState.READY -> s.warn
        age == null || age > STALE_MS -> s.bad
        else -> s.good
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(12.dp).background(color, CircleShape))
        SignalBars(link.rssi)
        val text = when (link.state) {
            LinkState.READY -> if (age == null) "waiting for data" else if (age < 1500) "live" else "${age / 1000}s ago"
            LinkState.RECONNECTING -> "reconnecting (${link.attempt}/3)"
            LinkState.CONNECTING, LinkState.SETTING_UP -> "connecting"
            LinkState.FAILED -> "connection lost"
            LinkState.IDLE -> "not connected"
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun SignalBars(rssi: Int?, modifier: Modifier = Modifier) {
    val bars = when {
        rssi == null -> 0
        rssi >= -60 -> 4
        rssi >= -70 -> 3
        rssi >= -80 -> 2
        rssi >= -90 -> 1
        else -> 0
    }
    val on = MaterialTheme.colorScheme.onSurface
    val off = MaterialTheme.colorScheme.outline
    Row(modifier, verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for (i in 1..4) {
            Box(Modifier.width(4.dp).height((4 + i * 4).dp).background(if (i <= bars) on else off, RoundedCornerShape(1.dp)))
        }
    }
}

@Composable
fun Dot(color: Color, size: Int = 6) {
    Box(Modifier.size(size.dp).background(color, CircleShape))
}
