package org.openfiido.android.capture

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.openfiido.android.ble.Link
import org.openfiido.android.ble.LinkState
import org.openfiido.android.log.FrameLog
import org.openfiido.android.protocol.Snapshot
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Runs a [RideCapture] for the session and writes it to `files/captures/`. The file is
 * flushed every few seconds, so a capture survives the app being closed mid-ride (it then
 * only lacks the summary). The newest [KEEP] captures are kept.
 *
 * All capture work runs on one background thread, so [RideCapture] is never used from two.
 * A write error (a full disk, say) ends the capture and is logged; it never stops the app.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CaptureController(
    private val dir: File,
    private val scope: CoroutineScope,
    private val snapshot: StateFlow<Snapshot>,
    private val link: StateFlow<Link>,
    private val log: FrameLog,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class State(
        val running: Boolean = false,
        val startedAt: Long? = null,
        val changes: Int = 0,
        val marks: Int = 0,
        /** The newest capture file, running or finished. */
        val file: File? = null,
    )

    private val io = Dispatchers.IO.limitedParallelism(1)
    private var writer: BufferedWriter? = null
    private var lastFlush = 0L
    private val capture = RideCapture(sink = { line -> writer?.apply { write(line); newLine() } })

    private val _state = MutableStateFlow(State(file = newest()))
    val state: StateFlow<State> = _state

    /** Read by the poller from its own thread; true from [start] until [stop]. */
    @Volatile var running: Boolean = false
        private set

    init {
        scope.launch(io) {
            snapshot.collect { s ->
                if (!capture.active) return@collect
                guarded {
                    capture.observe(s)
                    val now = clock()
                    if (now - lastFlush > FLUSH_MS) { writer?.flush(); lastFlush = now }
                    publish()
                }
            }
        }
        scope.launch(io) {
            var last: LinkState? = null
            link.collect { l ->
                if (capture.active && l.state != last) guarded { capture.note(clock(), "link ${l.state.name.lowercase()}") }
                last = l.state
            }
        }
    }

    fun start(bikeName: String?, appVersion: String) {
        if (running) return
        running = true
        scope.launch(io) {
            try {
                dir.mkdirs()
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(clock()))
                val f = File(dir, "openfiido-capture-$stamp.txt")
                writer = f.bufferedWriter()
                capture.start(clock(), snapshot.value, listOf("bike ${bikeName ?: "?"}", "app $appVersion"))
                writer?.flush(); lastFlush = clock()
                _state.value = State(running = true, startedAt = clock(), file = f)
                prune()
                log.info("ride capture started: ${f.name}")
            } catch (e: Exception) {
                running = false
                writer = null
                log.error("ride capture could not start: ${e.message}")
            }
        }
    }

    fun mark(label: String = "") {
        scope.launch(io) {
            if (!capture.active) return@launch
            guarded {
                val n = capture.mark(clock(), label)
                writer?.flush()
                _state.value = _state.value.copy(marks = n, changes = capture.changes)
            }
        }
    }

    fun stop() {
        running = false
        scope.launch(io) {
            if (!capture.active) return@launch
            try { capture.stop(clock()) } catch (e: Exception) { log.error("ride capture stop: ${e.message}") }
            try { writer?.close() } catch (e: Exception) { log.error("ride capture close: ${e.message}") }
            writer = null
            _state.value = _state.value.copy(running = false, changes = capture.changes)
            log.info("ride capture stopped: ${capture.changes} changes")
        }
    }

    /** Runs [block]; on a write error ends the capture (what was flushed stays on disk). */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: java.io.IOException) {
            log.error("ride capture stopped: ${e.message ?: "write error"}")
            running = false
            try { capture.abort() } catch (_: Exception) {}
            try { writer?.close() } catch (_: Exception) {}
            writer = null
            _state.value = _state.value.copy(running = false, changes = capture.changes)
        }
    }

    private fun publish() {
        val s = _state.value
        if (s.changes != capture.changes) _state.value = s.copy(changes = capture.changes)
    }

    private fun newest(): File? = dir.listFiles { f -> f.name.startsWith("openfiido-capture-") }?.maxByOrNull { it.name }

    private fun prune() {
        val all = dir.listFiles { f -> f.name.startsWith("openfiido-capture-") }?.sortedByDescending { it.name } ?: return
        all.drop(KEEP).forEach { it.delete() }
    }

    companion object {
        const val FLUSH_MS = 5_000L
        const val KEEP = 5
    }
}
