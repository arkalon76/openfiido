package org.openfiido.android.dash

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

/**
 * The ride log's file format: {"version":1,"rides":[{...},...]}, newest last. A small
 * hand-written codec, so it runs in plain JVM tests (org.json is a stub there).
 */
object RideJson {
    const val VERSION = 1

    fun encode(rides: List<Ride>): String {
        val sb = StringBuilder("{\"version\":$VERSION,\"rides\":[")
        rides.forEachIndexed { i, r ->
            if (i > 0) sb.append(',')
            sb.append('{')
            sb.append("\"start\":").append(r.startMs)
            sb.append(",\"end\":").append(r.endMs)
            sb.append(",\"km\":").append(num(r.distanceKm))
            sb.append(",\"movingS\":").append(r.movingS)
            sb.append(",\"avg\":").append(num(r.avgKmh))
            sb.append(",\"top\":").append(num(r.topKmh))
            sb.append(",\"battStart\":").append(r.batteryStart ?: "null")
            sb.append(",\"battEnd\":").append(r.batteryEnd ?: "null")
            sb.append(",\"motor\":").append(r.peakMotorC ?: "null")
            sb.append(",\"ctrl\":").append(r.peakControllerC ?: "null")
            sb.append(",\"assist\":").append(num(r.avgAssist))
            sb.append('}')
        }
        return sb.append("]}").toString()
    }

    private fun num(v: Double?): String =
        if (v == null || !v.isFinite()) "null" else String.format(Locale.US, "%.3f", v)

    /** Throws [IllegalArgumentException] if the text is not a ride log; skips bad rides. */
    fun decode(text: String): List<Ride> {
        val root = Parser(text).parseDocument() as? Map<*, *> ?: throw IllegalArgumentException("not an object")
        val list = root["rides"] as? List<*> ?: throw IllegalArgumentException("no rides")
        return list.mapNotNull { (it as? Map<*, *>)?.let(::ride) }
    }

    /**
     * Best effort for a damaged file: every complete ride object that can still be read, in
     * order, skipping what cannot. Never throws.
     */
    fun salvage(text: String): List<Ride> {
        val out = ArrayList<Ride>()
        var i = 0
        while (i < text.length) {
            if (text[i] != '{') { i++; continue }
            val p = Parser(text, i)
            val v = try { p.parseValue() } catch (e: Exception) { null }
            val m = v as? Map<*, *>
            if (m == null) { i++; continue }
            val list = m["rides"] as? List<*>
            if (list != null) out += list.mapNotNull { (it as? Map<*, *>)?.let(::ride) }
            else ride(m)?.let { out += it }
            i = maxOf(p.i, i + 1)
        }
        return out
    }

    private fun ride(m: Map<*, *>): Ride? {
        fun d(k: String): Double? = (m[k] as? Double)?.takeIf { it.isFinite() }
        fun l(k: String): Long? = d(k)?.takeIf { it in 0.0..9.0e15 }?.toLong()
        fun i(k: String, range: IntRange): Int? = d(k)?.toInt()?.takeIf { it in range }
        val start = l("start") ?: return null
        val end = l("end") ?: return null
        val km = d("km")?.takeIf { it in 0.0..10_000.0 } ?: return null
        if (end < start) return null
        return Ride(
            startMs = start,
            endMs = end,
            distanceKm = km,
            movingS = l("movingS") ?: 0,
            avgKmh = d("avg")?.takeIf { it in 0.0..100.0 },
            topKmh = d("top")?.takeIf { it in 0.0..100.0 },
            batteryStart = i("battStart", 0..100),
            batteryEnd = i("battEnd", 0..100),
            peakMotorC = i("motor", -40..200),
            peakControllerC = i("ctrl", -40..200),
            avgAssist = d("assist")?.takeIf { it in 0.0..5.0 },
        )
    }

    /** Minimal JSON reader: objects, arrays, strings, numbers (as Double), true/false/null. */
    private class Parser(private val s: String, start: Int = 0) {
        var i = start
            private set
        private var depth = 0

        /** One value from the start index, with no check of what follows it. */
        fun parseValue(): Any? = value()

        fun parseDocument(): Any? {
            val v = value()
            ws()
            if (i != s.length) fail()
            return v
        }

        private fun fail(): Nothing = throw IllegalArgumentException("bad json at $i")

        private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

        private fun value(): Any? {
            ws()
            if (i >= s.length) fail()
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> number()
            }
        }

        private fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) fail()
            i += word.length
            return v
        }

        private fun obj(): Map<String, Any?> {
            if (++depth > 32) fail()
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') { i++; depth--; return m }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') fail()
                val k = str()
                ws()
                if (i >= s.length || s[i] != ':') fail()
                i++
                m[k] = value()
                ws()
                if (i >= s.length) fail()
                when (s[i++]) { ',' -> continue; '}' -> { depth--; return m }; else -> fail() }
            }
        }

        private fun arr(): List<Any?> {
            if (++depth > 32) fail()
            i++
            val l = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') { i++; depth--; return l }
            while (true) {
                l += value()
                ws()
                if (i >= s.length) fail()
                when (s[i++]) { ',' -> continue; ']' -> { depth--; return l }; else -> fail() }
            }
        }

        private fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail()
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail()
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                            'u' -> {
                                if (i + 4 > s.length) fail()
                                sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail()); i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun number(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            if (start == i) fail()
            return s.substring(start, i).toDoubleOrNull() ?: fail()
        }
    }
}

/**
 * The ride log on disk (app-private files dir). Keeps at most [MAX_RIDES], dropping the
 * oldest. Never loses history to one bad write or one bad byte:
 * - every save first copies the current, known-good log to `<name>.prev`, then writes a
 *   temporary file and moves it over the log in one atomic step (the log is never deleted
 *   first);
 * - a log that cannot be read or decoded is moved aside to a new `<name>.bad-<time>` (never
 *   overwriting one; the newest [MAX_BAD] are kept), and the load returns every ride that can
 *   still be salvaged from it, from `.prev` and from the kept `.bad` files. If the bad log
 *   cannot be moved aside, saving is refused for this run.
 *
 * After such a recovery [recovered] is true and the caller should save the result at once, so
 * it is on disk as a good log. A deleted ride is remembered (`<name>.deleted`) so salvage never
 * brings it back, and `.prev` is rewritten without it.
 *
 * The ride in progress is checkpointed to a separate file (`ride_current.json`).
 * Not thread-safe: the caller serialises access.
 */
class RideStore(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val dir: File = file.absoluteFile.parentFile
    private val prev = File(dir, file.name + ".prev")
    private val current = File(dir, CHECKPOINT_NAME)
    private val deletedFile = File(dir, file.name + ".deleted")
    private var blocked = false
    /** The log on disk is one this store wrote or read without error (safe to copy to .prev). */
    private var fileGood = false

    private fun readRides(f: File): List<Ride> {
        if (f.length() > MAX_FILE_BYTES) throw IllegalArgumentException("too big")
        val text = f.readText()
        return if (text.isBlank()) emptyList() else RideJson.decode(text)
    }

    private fun salvageFile(f: File): List<Ride> = try {
        if (!f.exists() || f.length() > MAX_FILE_BYTES) emptyList() else RideJson.salvage(f.readText())
    } catch (e: Exception) {
        emptyList()
    }

    private fun badFiles(): List<File> =
        (dir.listFiles { f -> f.name.startsWith(file.name + ".bad") }?.toList() ?: emptyList())
            .sortedBy { it.name.substringAfter(".bad", "").removePrefix("-").substringBefore('-').toLongOrNull() ?: 0L }

    /** True after a [load] that had to recover rides (the log was missing or damaged). */
    var recovered = false
        private set

    private fun deletedStarts(): Set<Long> = try {
        if (!deletedFile.exists() || deletedFile.length() > MAX_FILE_BYTES) emptySet()
        else deletedFile.readText().split(',', '\n').mapNotNull { it.trim().toLongOrNull() }.toSet()
    } catch (e: Exception) {
        emptySet()
    }

    /** Every ride that can be read from `.prev` and the kept `.bad` files (newest first), minus deleted ones. */
    private fun recover(first: List<Ride>): List<Ride> {
        val all = first + salvageFile(prev) + badFiles().reversed().flatMap(::salvageFile)
        val gone = deletedStarts()
        return capped(all.distinctBy { it.startMs }.filter { it.startMs !in gone })
    }

    fun load(): List<Ride> {
        fileGood = false
        recovered = false
        if (!file.exists()) {
            // A first run, or a damaged log moved aside by a run that was killed before it saved.
            val back = recover(emptyList())
            recovered = back.isNotEmpty()
            return back
        }
        return try {
            readRides(file).let(::capped).also { fileGood = true }
        } catch (e: Exception) {
            val salvaged = salvageFile(file)
            moveAside()
            recovered = true
            recover(salvaged)
        }
    }

    private fun moveAside() {
        val ts = clock().coerceAtLeast(0)
        var target = File(dir, "${file.name}.bad-$ts")
        var n = 1
        while (target.exists()) target = File(dir, "${file.name}.bad-$ts-${n++}")
        blocked = !try {
            Files.move(file.toPath(), target.toPath())
            true
        } catch (e: Exception) {
            false
        }
        val bad = badFiles()
        if (bad.size > MAX_BAD) bad.take(bad.size - MAX_BAD).forEach { try { it.delete() } catch (_: Exception) {} }
    }

    /** Returns false if the write failed or is refused (the old file stays). */
    fun save(rides: List<Ride>): Boolean {
        if (blocked) return false
        if (fileGood && file.exists()) {
            try {
                Files.copy(file.toPath(), prev.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                return false // never replace the log without a good copy
            }
        }
        val ok = write(file, RideJson.encode(capped(rides)))
        if (ok) fileGood = true
        return ok
    }

    /**
     * Saves [rides] after the ride starting at [removedStart] was deleted: it is remembered so
     * salvage never brings it back, and `.prev` is rewritten without it.
     */
    fun saveAfterDelete(rides: List<Ride>, removedStart: Long): Boolean {
        val gone = (deletedStarts() + removedStart).sorted().takeLast(MAX_RIDES * 2)
        if (!write(deletedFile, gone.joinToString(","))) return false
        if (!save(rides)) return false
        return write(prev, RideJson.encode(capped(rides)))
    }

    /**
     * Deletes the log and every copy of it (`.prev`, `.bad*`, the deleted list, temporary files)
     * and, if asked, the checkpoint, whatever happened before. False if a file could not be deleted.
     */
    fun clearAll(alsoCheckpoint: Boolean): Boolean {
        val names = listOf(file.name, prev.name, deletedFile.name, file.name + ".tmp", prev.name + ".tmp", deletedFile.name + ".tmp")
        val targets = names.map { File(dir, it) } + badFiles() +
            if (alsoCheckpoint) listOf(current, File(dir, current.name + ".tmp")) else emptyList()
        var ok = true
        for (f in targets) {
            val gone = try { !f.exists() || f.delete() } catch (e: Exception) { false }
            if (!gone || f.exists()) ok = false
        }
        blocked = false
        fileGood = false
        return ok
    }

    /** Saves the ride in progress. */
    fun saveCheckpoint(ride: Ride): Boolean = write(current, RideJson.encode(listOf(ride)))

    fun clearCheckpoint() {
        try { current.delete() } catch (_: Exception) {}
    }

    /** The checkpointed ride left by an earlier run, if any (the file stays). */
    fun readCheckpoint(): Ride? = try {
        if (!current.exists() || current.length() > MAX_FILE_BYTES) null
        else RideJson.decode(current.readText()).lastOrNull()
    } catch (e: Exception) {
        null
    }

    private fun write(target: File, text: String): Boolean = try {
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(text)
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (e: Exception) {
        false
    }

    companion object {
        const val MAX_RIDES = 500
        const val MAX_BAD = 3
        const val CHECKPOINT_NAME = "ride_current.json"
        private const val MAX_FILE_BYTES = 4L * 1024 * 1024

        /** Newest [MAX_RIDES] rides, oldest first. */
        fun capped(rides: List<Ride>): List<Ride> = rides.sortedBy { it.startMs }.takeLast(MAX_RIDES)
    }
}
