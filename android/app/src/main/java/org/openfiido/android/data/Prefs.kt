package org.openfiido.android.data

import android.content.Context
import org.openfiido.android.dash.TileKind
import org.openfiido.android.dash.WarningConfig
import org.openfiido.android.restricted.ModeStore
import org.openfiido.android.restricted.SavedLegal

/** The app's colours: follow the phone, always dark, or black on white for bright sun. */
enum class ThemeMode(val id: String, val label: String) {
    SYSTEM("system", "Follow system"),
    DARK("dark", "Dark"),
    HIGH_CONTRAST_LIGHT("sun", "High-contrast light");

    companion object {
        /** Unknown text falls back to [legacySunlight] (the old on/off sunlight switch). */
        fun parse(id: String?, legacySunlight: Boolean): ThemeMode =
            entries.firstOrNull { it.id == id } ?: if (legacySunlight) HIGH_CONTRAST_LIGHT else DARK
    }
}

/**
 * App storage (SharedPreferences): the remembered bike, display choices, warning settings,
 * the learned range totals, and the mode switch's saved legal values.
 */
class Prefs(context: Context) : ModeStore {
    private val sp = context.getSharedPreferences("openfiido", Context.MODE_PRIVATE)

    var lastAddress: String?
        get() = sp.getString("last_address", null)
        set(v) = sp.edit().putString("last_address", v).apply()

    var lastName: String?
        get() = sp.getString("last_name", null)
        set(v) = sp.edit().putString("last_name", v).apply()

    var sunlight: Boolean
        get() = sp.getBoolean("sunlight", false)
        set(v) = sp.edit().putBoolean("sunlight", v).apply()

    var theme: ThemeMode
        get() = ThemeMode.parse(sp.getString("theme", null), sunlight)
        set(v) = sp.edit().putString("theme", v.id).apply()

    /** Keep the screen on while connected (default on). */
    var keepScreenOn: Boolean
        get() = sp.getBoolean("keep_screen_on", true)
        set(v) = sp.edit().putBoolean("keep_screen_on", v).apply()

    var bigNumbers: Boolean
        get() = sp.getBoolean("big_numbers", false)
        set(v) = sp.edit().putBoolean("big_numbers", v).apply()

    var tiles: List<TileKind>
        get() = TileKind.parse(sp.getString("tiles", null))
        set(v) = sp.edit().putString("tiles", TileKind.encode(v)).apply()

    var warnings: WarningConfig
        get() {
            val d = WarningConfig()
            return WarningConfig(
                enabled = sp.getBoolean("warn_on", d.enabled),
                batteryLowPct = sp.getInt("warn_batt_low", d.batteryLowPct),
                batteryCriticalPct = sp.getInt("warn_batt_crit", d.batteryCriticalPct),
                motorHotC = sp.getInt("warn_motor", d.motorHotC),
                controllerHotC = sp.getInt("warn_ctrl", d.controllerHotC),
            ).sanitized()
        }
        set(v) {
            val c = v.sanitized()
            sp.edit().putBoolean("warn_on", c.enabled).putInt("warn_batt_low", c.batteryLowPct)
                .putInt("warn_batt_crit", c.batteryCriticalPct).putInt("warn_motor", c.motorHotC)
                .putInt("warn_ctrl", c.controllerHotC).apply()
        }

    /** Learned km per battery-% ([org.openfiido.android.dash.RangeTotals.encode]). */
    var rangeTotals: String?
        get() = sp.getString("range_totals", null)
        set(v) = sp.edit().putString("range_totals", v).apply()

    var askedPermissions: Boolean
        get() = sp.getBoolean("asked_permissions", false)
        set(v) = sp.edit().putBoolean("asked_permissions", v).apply()

    fun forgetBike() = sp.edit().remove("last_address").remove("last_name").apply()

    override fun load(): SavedLegal? {
        if (!sp.getBoolean("ms_saved", false)) return null
        return SavedLegal(sp.getInt("ms_3c", 6), sp.getBoolean("ms_27b5", true), sp.getBoolean("ms_2cb7", true))
    }

    /** Written with commit(), so it is on disk before the sequence's first write. */
    override var incomplete: Boolean
        get() = sp.getBoolean("ms_incomplete", false)
        set(v) { sp.edit().putBoolean("ms_incomplete", v).commit() }

    override fun save(s: SavedLegal) {
        sp.edit().putBoolean("ms_saved", true).putInt("ms_3c", s.speedLimit)
            .putBoolean("ms_27b5", s.limitFlag27).putBoolean("ms_2cb7", s.flag6kmh2C).commit()
    }
}

/** Auto-connect to the remembered bike at most once per scan, only on the same address and name. */
class AutoConnect(private val address: String?, private val name: String?) {
    private var used = false
    fun shouldConnect(foundAddress: String, foundName: String): Boolean {
        if (used || address == null || name == null) return false
        if (foundAddress != address || foundName != name) return false
        used = true
        return true
    }
}
