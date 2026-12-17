package org.openfiido.android.log

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.openfiido.android.protocol.FiidoFrame
import org.openfiido.android.safety.Redactor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app log. Frames only ever enter through [tx]/[rx], which redact them, so a masked byte
 * (and the checksum that would give it back) never reaches the log or the export.
 * Raw chunks are logged by size only.
 */
class FrameLog(private val capacity: Int = 3000, private val clock: () -> Long = System::currentTimeMillis) {
    enum class Kind { TX, RX, INFO, STEP, ERROR }

    data class Entry(val timeMs: Long, val kind: Kind, val text: String)

    private val lock = Any()
    private val entries = ArrayDeque<Entry>()
    private val _version = MutableStateFlow(0L)
    /** Bumps on every new entry (for the UI). */
    val version: StateFlow<Long> = _version

    fun tx(frame: FiidoFrame, reason: String) = add(Kind.TX, "${Redactor.redactedHex(frame)}  ($reason)")

    fun rx(frame: FiidoFrame) {
        val note = buildString {
            if (!frame.checksumOk) append("  (bad checksum)")
            if (Redactor.isRedacted(frame)) append("  (redacted)")
        }
        add(Kind.RX, Redactor.redactedHex(frame) + note)
    }

    fun info(text: String) = add(Kind.INFO, text)
    fun step(text: String) = add(Kind.STEP, text)
    fun error(text: String) = add(Kind.ERROR, text)

    private fun add(kind: Kind, text: String) {
        synchronized(lock) {
            entries.addLast(Entry(clock(), kind, printable(text)))
            while (entries.size > capacity) entries.removeFirst()
        }
        _version.value = _version.value + 1
    }

    /** Characters below 0x20 or above 0x7E (e.g. in a bike's advertised name) become '?'. */
    private fun printable(text: String): String =
        if (text.all { it.code in 0x20..0x7E }) text else text.map { if (it.code in 0x20..0x7E) it else '?' }.joinToString("")

    fun snapshot(): List<Entry> = synchronized(lock) { entries.toList() }

    fun clear() {
        synchronized(lock) { entries.clear() }
        _version.value = _version.value + 1
    }

    /** The text for sharing. STEP lines are left out unless [includeSteps]; the in-app log keeps them. */
    fun export(header: String = "OpenFiido log (redacted)", includeSteps: Boolean = false): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return buildString {
            appendLine(header)
            appendLine("Closed ranges 0x09-0x0E and 0xD4-0xD9 and their checksums are masked as **.")
            for (e in snapshot()) {
                if (e.kind == Kind.STEP && !includeSteps) continue
                appendLine("${fmt.format(Date(e.timeMs))}  ${e.kind.name.padEnd(5)}  ${e.text}")
            }
        }
    }
}
