package org.openfiido.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.openfiido.android.protocol.Commands
import org.openfiido.android.protocol.Status
import org.openfiido.android.protocol.WriteOp
import org.openfiido.android.safety.SafetyFloors
import java.io.File

/** Checks the app's command table against the generated fiido.json (from protocol/fiido.yaml). */
class CommandsTableTest {
    private val json: Map<*, *>? by lazy {
        val f = listOf("../../app/Sources/FiidoKit/Resources/fiido.json", "../app/Sources/FiidoKit/Resources/fiido.json")
            .map(::File).firstOrNull { it.isFile } ?: return@lazy null
        MiniJson(f.readText()).parse() as Map<*, *>
    }

    @Test fun everyCommandMatchesTheYaml() {
        val root = json
        assumeTrue("fiido.json not found", root != null)
        val cmds = root!!["commands"] as Map<*, *>
        for (c in Commands.ALL) {
            val y = cmds[c.id] as? Map<*, *>
            assertNotNull("${c.id} missing from fiido.json", y)
            val frame = y!!["frame"] as Map<*, *>
            assertEquals(c.id, (frame["type"] as Number).toInt(), c.type)
            assertEquals(c.id, (frame["addr"] as Number).toInt(), c.address)
            assertNull("${c.id} is restricted", y["restricted"])
            assertNull("${c.id} is closed", y["closed"])
            when (val op = c.op) {
                is WriteOp.Rmw -> {
                    val rmw = y["rmw"] as Map<*, *>
                    assertEquals(c.id, (rmw["set"] as? Number)?.toInt() ?: 0, op.set)
                    assertEquals(c.id, (rmw["clear"] as? Number)?.toInt() ?: 0, op.clear)
                }
                is WriteOp.Fixed -> assertEquals(c.id, (y["payload"] as String).toInt(16), op.value)
                is WriteOp.Param -> {
                    val p = (y["params"] as List<*>)[0] as Map<*, *>
                    assertEquals(c.id, (p["min"] as Number).toInt(), op.min)
                    assertEquals(c.id, (p["max"] as Number).toInt(), op.max)
                }
            }
            val status = y["status"] as? String
            val want = when {
                status == null -> Status.DOCUMENTED
                status.startsWith("verified") -> Status.VERIFIED
                status == "experimental" -> Status.EXPERIMENTAL
                else -> null
            }
            assertEquals(c.id, want, c.status)
        }
    }

    @Test fun noCommandTouchesClosedOrNeverWrittenRegisters() {
        for (c in Commands.ALL) {
            assertTrue(c.id, !SafetyFloors.isSensitive(c.address))
            assertTrue(c.id, c.address != SafetyFloors.NEVER_WRITE)
            assertTrue(c.id, c.address != SafetyFloors.REG_SPEED_LIMIT)
            if (c.op is WriteOp.Rmw && c.address == 0x2B) assertEquals(0, (c.op as WriteOp.Rmw).clear and 0x40)
        }
    }
}

/** Just enough JSON for the test (objects, arrays, strings, numbers, booleans, null). */
private class MiniJson(private val s: String) {
    private var i = 0
    fun parse(): Any? { val v = value(); ws(); return v }
    private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
    private fun value(): Any? {
        ws()
        return when (val c = s[i]) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> { i += 4; true }
            'f' -> { i += 5; false }
            'n' -> { i += 4; null }
            else -> if (c == '-' || c.isDigit()) num() else error("bad json at $i")
        }
    }
    private fun obj(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>(); i++; ws()
        if (s[i] == '}') { i++; return m }
        while (true) {
            ws(); val k = str(); ws(); i++ // ':'
            m[k] = value(); ws()
            if (s[i++] == '}') return m
        }
    }
    private fun arr(): List<Any?> {
        val l = ArrayList<Any?>(); i++; ws()
        if (s[i] == ']') { i++; return l }
        while (true) {
            l += value(); ws()
            if (s[i++] == ']') return l
        }
    }
    private fun str(): String {
        val b = StringBuilder(); i++
        while (s[i] != '"') {
            if (s[i] == '\\') {
                i++
                when (s[i]) {
                    'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000C')
                    'u' -> { b.append(s.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                    else -> b.append(s[i])
                }
            } else b.append(s[i])
            i++
        }
        i++
        return b.toString()
    }
    private fun num(): Number {
        val start = i
        while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
        val t = s.substring(start, i)
        return if (t.any { it in ".eE" }) t.toDouble() else t.toLong()
    }
}
