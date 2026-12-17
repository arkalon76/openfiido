package org.openfiido.android.safety

import org.openfiido.android.protocol.FiidoFrame
import org.openfiido.android.protocol.FrameCodec
import org.openfiido.android.protocol.Hex
import org.openfiido.android.restricted.RestrictedGrant

/** Every refusal. Nothing is sent to the bike when one is thrown. */
class SafetyException(message: String) : Exception(message)

/**
 * Hard-coded safety rules (port of FiidoKit SafetyFloors.swift / SafetyPolicy.swift, made
 * stricter for this app). Nothing here is loaded from data, and no setting turns it off.
 */
object SafetyFloors {
    const val SERVICE = "00010203-0405-0607-0809-0a0b0c0dffe0"
    const val NOTIFY_CHAR = "00010203-0405-0607-0809-0a0b0c0dffe1"
    const val WRITE_CHAR = "00010203-0405-0607-0809-0a0b0c0dffe2"
    const val CCCD = "00002902-0000-1000-8000-00805f9b34fb"

    /** Firmware-update / OTA services: never written, never subscribed. */
    val DENY_SERVICES = setOf(
        "0000fe59-0000-1000-8000-00805f9b34fb",   // Nordic Secure DFU
        "00001530-1212-efde-1523-785feabcd123",   // Nordic legacy DFU
        "00010203-0405-0607-0809-0a0b0c0d1912",   // Telink OTA
    )

    val WRITE_TYPES = setOf(FrameCodec.TYPE_WRITE_L0, FrameCodec.TYPE_WRITE_J0)

    /** 0x09-0x0E companion MAC, 0xD4-0xD9 six-digit code. Never read, written, shown or logged. */
    val SENSITIVE_RANGES = listOf(0x09..0x0E, 0xD4..0xD9)

    fun isSensitive(address: Int): Boolean = SENSITIVE_RANGES.any { address in it }

    fun touchesSensitive(address: Int, count: Int): Boolean =
        (address until address + count).any { isSensitive(it) } || address + count > 0x100

    /** Bits every write must leave unchanged: 0x2B bit 6 (Bike Guard). */
    const val GUARD_REGISTER = 0x2B
    const val GUARD_MASK = 0x40

    /** Never written at all (boost level). */
    const val NEVER_WRITE = 0x52

    const val MAX_READ = 0x35

    // Restricted (legal) registers and bits.
    const val REG_STATE = 0x27
    const val REG_FLAGS_2C = 0x2C
    const val REG_SPEED_LIMIT = 0x3C
    const val BIT_LIMIT_FLAG = 0x20 // 0x27 bit 5
    const val BIT_6KMH = 0x80 // 0x2C bit 7
    /** Values the mode switch may put into 0x3C. */
    val SPEED_LIMIT_VALUES = setOf(6, 25, 100)

    // ---- reads ----

    fun checkRead(address: Int, count: Int) {
        if (address !in 0..0xFF || count < 1 || count > MAX_READ || address + count > 0x100) {
            throw SafetyException("read ${Hex.address(address)}+$count is outside the register space")
        }
        if (touchesSensitive(address, count)) {
            throw SafetyException("read ${Hex.address(address)}+$count touches a closed range (0x09-0x0E or 0xD4-0xD9)")
        }
    }

    // ---- writes ----

    /**
     * Why writing [after] over [before] at [address] crosses a legal limit, or null.
     * Same rules as FiidoKit: 0x27 bit 5 changes; 0x2B bit 1 cleared or bit 5 set; 0x2C bit 7
     * changes or bit 6 cleared; any write to 0x3C.
     */
    fun restriction(address: Int, before: Int, after: Int): String? = when (address) {
        REG_STATE -> if ((before xor after) and BIT_LIMIT_FLAG != 0) "changes 0x27 bit 5 (speed-limit flag)" else null
        0x2B -> when {
            after and 0x02 == 0 && before and 0x02 != 0 -> "clears 0x2B bit 1 (enables the throttle)"
            after and 0x20 != 0 && before and 0x20 == 0 -> "sets 0x2B bit 5 (double speed)"
            else -> null
        }
        REG_FLAGS_2C -> when {
            (before xor after) and BIT_6KMH != 0 -> "changes 0x2C bit 7 (6 km/h limit)"
            before and 0x40 != 0 && after and 0x40 == 0 -> "clears 0x2C bit 6 (slow mode)"
            else -> null
        }
        REG_SPEED_LIMIT -> "writes 0x3C (speed limit)"
        else -> null
    }

    /**
     * The full check for a one-byte write. [before] must come from a fresh read made right
     * before the write. A restricted effect is refused unless [grant] is given, and the grant
     * covers only 0x3C (6/25/100), 0x27 bit 5 and 0x2C bit 7.
     */
    fun checkWrite(type: Int, address: Int, before: Int?, after: Int, grant: RestrictedGrant? = null) {
        if (type !in WRITE_TYPES) throw SafetyException("write type ${Hex.byte(type)} is not AA or FF")
        if (address !in 0..0xFF) throw SafetyException("address out of range")
        if (isSensitive(address)) throw SafetyException("${Hex.address(address)} is closed (companion MAC / code)")
        if (address == NEVER_WRITE) throw SafetyException("0x52 is never written")
        if (after !in 0..0xFF) throw SafetyException("value out of range")
        if (before == null) throw SafetyException("no fresh read of ${Hex.address(address)} before the write")
        if (address == GUARD_REGISTER && (before xor after) and GUARD_MASK != 0) {
            throw SafetyException("the write would change 0x2B bit 6 (Bike Guard)")
        }
        if (grant == null) {
            val why = restriction(address, before, after) ?: return
            throw SafetyException("restricted: $why")
        }
        // Only the grant of a running mode-switch sequence counts; it is revoked when it ends,
        // and a build without the switch never has a live one.
        if (!RestrictedGrant.isLive(grant)) throw SafetyException("the grant is not valid (no sequence running)")
        // The grant covers exactly the mode-switch registers and bits, AA writes only.
        if (type != FrameCodec.TYPE_WRITE_L0) throw SafetyException("restricted writes use type AA")
        val diff = before xor after
        when (address) {
            REG_SPEED_LIMIT -> if (after !in SPEED_LIMIT_VALUES) throw SafetyException("0x3C value $after not allowed")
            REG_STATE -> if (diff and BIT_LIMIT_FLAG.inv() and 0xFF != 0) throw SafetyException("0x27: only bit 5 may change")
            REG_FLAGS_2C -> if (diff and BIT_6KMH.inv() and 0xFF != 0) throw SafetyException("0x2C: only bit 7 may change")
            else -> throw SafetyException("the mode switch writes only 0x27, 0x2C and 0x3C")
        }
    }

    /** Registers whose writes depend on the value before: the transport checks them against its own record. */
    val GUARDED_WRITES = setOf(REG_SPEED_LIMIT, REG_STATE, REG_FLAGS_2C, GUARD_REGISTER)

    /**
     * Structural check on raw bytes before they are sent: header, documented type, length,
     * checksum, and no closed address in range. Writes are one byte and never 0x52. The
     * transport adds its own checks on top (WireGuard: allowlist and its own fresh value).
     */
    fun checkOutgoing(frame: IntArray) {
        val f = try {
            FrameCodec.decode(frame)
        } catch (e: Exception) {
            throw SafetyException("outgoing frame does not decode: ${e.message}")
        }
        if (!f.checksumOk) throw SafetyException("outgoing frame has a bad checksum")
        when (f.type) {
            FrameCodec.TYPE_READ -> checkRead(f.address, f.count)
            in WRITE_TYPES -> {
                if (f.count != 1 || f.payload.size != 1) throw SafetyException("only one-byte writes are sent")
                if (isSensitive(f.address)) throw SafetyException("write to a closed range")
                if (f.address == NEVER_WRITE) throw SafetyException("0x52 is never written")
            }
            else -> throw SafetyException("frame type ${Hex.byte(f.type)} is never sent")
        }
    }

    fun isDeniedService(uuid: String): Boolean = uuid.lowercase() in DENY_SERVICES
}

/**
 * What one write carries down to the transport: the frame it is for, the client's fresh
 * value, and (only inside the mode switch) the grant. The grant is private: the transport can
 * only ask the permit to check the frame, once. Only BikeClient makes one.
 */
class WritePermit internal constructor(
    val type: Int,
    val address: Int,
    val before: Int,
    val value: Int,
    private val grant: RestrictedGrant?,
) {
    @Volatile private var used = false

    /** True only inside the mode switch. */
    internal val hasGrant: Boolean get() = grant != null

    /**
     * Checks [type]/[address]/[value] against the frame this permit was made for, and runs
     * [SafetyFloors.checkWrite] with [recorded], the value the transport itself last received
     * (null for a register it keeps no record of: then the client's value is used). Usable once.
     */
    internal fun authorize(type: Int, address: Int, value: Int, recorded: Int?) {
        val seenBefore = recorded ?: before
        synchronized(this) {
            if (used) throw SafetyException("permit already used")
            used = true
        }
        if (type != this.type || address != this.address || value != this.value) {
            throw SafetyException("permit is for a different frame")
        }
        if (seenBefore != before) {
            throw SafetyException("${Hex.address(address)}: the bike last sent ${Hex.byte(seenBefore)}, the write assumed ${Hex.byte(before)}")
        }
        SafetyFloors.checkWrite(type, address, seenBefore, value, grant)
    }
}

/** Masks sensitive bytes before anything is shown or logged. */
object Redactor {
    const val MASK = 0x2A

    /**
     * Masks every payload byte whose address is sensitive, and then the checksum too (it would
     * give the masked bytes back). A non-read frame with a bad checksum, or one that runs past
     * 0xFF, has its whole payload and checksum masked. Read requests are unchanged.
     */
    fun redact(f: FiidoFrame): IntArray {
        val flags = maskFlags(f)
        return IntArray(f.bytes.size) { if (flags[it]) MASK else f.bytes[it] }
    }

    /** True for every byte position of [f] that must not be shown. */
    fun maskFlags(f: FiidoFrame): BooleanArray {
        val flags = BooleanArray(f.bytes.size)
        if (f.type == FrameCodec.TYPE_READ) return flags
        val h = FrameCodec.HEADER_LENGTH
        val maskAll = !f.checksumOk || f.address + f.payload.size > 0x100
        var changed = false
        for (i in f.payload.indices) {
            if (maskAll || SafetyFloors.isSensitive(f.address + i)) {
                if (h + i < flags.size) flags[h + i] = true
                changed = true
            }
        }
        if (changed || maskAll) flags[flags.size - 1] = true
        return flags
    }

    /** Hex for display and logs; masked bytes print as `**`. */
    fun redactedHex(f: FiidoFrame): String {
        val flags = maskFlags(f)
        return f.bytes.indices.joinToString(" ") { if (flags[it]) "**" else Hex.byte(f.bytes[it]) }
    }

    /** True if anything in [f] was masked. */
    fun isRedacted(f: FiidoFrame): Boolean = maskFlags(f).any { it }

    /** Payload with sensitive bytes as null. */
    fun safePayload(f: FiidoFrame): List<Int?> = f.payload.mapIndexed { i, b ->
        if (SafetyFloors.isSensitive(f.address + i) || !f.checksumOk) null else b
    }
}
