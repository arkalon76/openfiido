package org.openfiido.android.protocol

/** How a write computes its byte from the value read just before it. */
sealed interface WriteOp {
    /** Read-modify-write: `(before | set) & ~clear`. Every other bit is kept. */
    data class Rmw(val set: Int, val clear: Int) : WriteOp
    /** A fixed byte (only for registers that are not shared flag bytes). */
    data class Fixed(val value: Int) : WriteOp
    /** A value given by the caller, within [min, max]. */
    data class Param(val min: Int, val max: Int) : WriteOp

    fun apply(before: Int, arg: Int? = null): Int = when (this) {
        is Rmw -> ((before or set) and clear.inv()) and 0xFF
        is Fixed -> value
        is Param -> {
            val v = requireNotNull(arg) { "missing value" }
            require(v in min..max) { "value $v outside $min..$max" }
            v
        }
    }
}

/**
 * A documented, non-restricted, non-closed write from protocol/fiido.yaml. The id is the
 * YAML command name (tests check this table against the generated fiido.json).
 */
data class WriteCommand(
    val id: String,
    val label: String,
    val type: Int,
    val address: Int,
    val op: WriteOp,
    val status: Status,
)

object Commands {
    private const val AA = FrameCodec.TYPE_WRITE_L0
    private const val FF = FrameCodec.TYPE_WRITE_J0

    val SET_ASSIST = WriteCommand("set_assist", "Assist level", AA, Reg.ASSIST, WriteOp.Param(0, 5), Status.VERIFIED)
    val LIGHT_ON = WriteCommand("light_on", "Headlight on", AA, Reg.STATE, WriteOp.Rmw(0x08, 0), Status.VERIFIED)
    val LIGHT_OFF = WriteCommand("light_off", "Headlight off", AA, Reg.STATE, WriteOp.Rmw(0, 0x08), Status.VERIFIED)
    val POWER_ON = WriteCommand("power_on", "Power on", AA, Reg.STATE, WriteOp.Rmw(0x80, 0), Status.DOCUMENTED)
    val POWER_OFF = WriteCommand("power_off", "Power off", AA, Reg.STATE, WriteOp.Rmw(0, 0x88), Status.DOCUMENTED)
    val UNITS_MPH = WriteCommand("units_mph_rmw", "Display in mph", AA, Reg.DISPLAY, WriteOp.Rmw(0x80, 0), Status.EXPERIMENTAL)
    val UNITS_KMH = WriteCommand("units_kmh_rmw", "Display in km/h", AA, Reg.DISPLAY, WriteOp.Rmw(0, 0x80), Status.EXPERIMENTAL)
    val LEVELS_3 = WriteCommand("levels_3", "3 assist levels", FF, Reg.LEVELS, WriteOp.Fixed(0x30), Status.DOCUMENTED)
    val LEVELS_5 = WriteCommand("levels_5", "5 assist levels", FF, Reg.LEVELS, WriteOp.Fixed(0x50), Status.DOCUMENTED)
    val HORN_SILENT = WriteCommand("horn_silent_rmw", "Horn silent", AA, Reg.SOUND, WriteOp.Rmw(0x04, 0), Status.EXPERIMENTAL)
    val HORN_AUDIBLE = WriteCommand("horn_audible_rmw", "Horn audible", AA, Reg.SOUND, WriteOp.Rmw(0, 0x0C), Status.EXPERIMENTAL)
    val THROTTLE_OFF = WriteCommand("throttle_disable_rmw", "Throttle off", AA, Reg.FLAGS_2B, WriteOp.Rmw(0x02, 0), Status.EXPERIMENTAL)
    val KEY_SOUND_OFF = WriteCommand("key_sound_off", "Key sound off", AA, Reg.FLAGS_2C, WriteOp.Rmw(0x10, 0), Status.EXPERIMENTAL)
    val KEY_SOUND_ON = WriteCommand("key_sound_on", "Key sound on", AA, Reg.FLAGS_2C, WriteOp.Rmw(0, 0x10), Status.EXPERIMENTAL)
    val AUTO_OFF_ON = WriteCommand("auto_screen_off_on", "Auto screen off on", FF, Reg.FLAGS_39, WriteOp.Rmw(0x08, 0xE0), Status.EXPERIMENTAL)
    val AUTO_OFF_OFF = WriteCommand("auto_screen_off_off", "Auto screen off off", FF, Reg.FLAGS_39, WriteOp.Rmw(0, 0xE8), Status.EXPERIMENTAL)
    val BRIGHTNESS = WriteCommand("set_display_brightness", "Display brightness", FF, Reg.BRIGHTNESS, WriteOp.Param(0, 255), Status.EXPERIMENTAL)

    val ALL = listOf(
        SET_ASSIST, LIGHT_ON, LIGHT_OFF, POWER_ON, POWER_OFF, UNITS_MPH, UNITS_KMH, LEVELS_3, LEVELS_5,
        HORN_SILENT, HORN_AUDIBLE, THROTTLE_OFF, KEY_SOUND_OFF, KEY_SOUND_ON, AUTO_OFF_ON, AUTO_OFF_OFF, BRIGHTNESS,
    )
}
