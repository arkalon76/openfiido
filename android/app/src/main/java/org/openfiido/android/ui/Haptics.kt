package org.openfiido.android.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.openfiido.android.dash.WarningKind
import org.openfiido.android.restricted.ModeResult

/**
 * Feedback for the hidden mode switch: two short = unrestricted, one long = legal, three fast =
 * failed. [tick] is the light confirmation for assist and headlight on the Ride screen.
 * [warning] plays the ride warnings: four even medium pulses (heads-up) and six longer, closer
 * pulses (urgent). Every warning pulse is longer than the short ones above and shorter than the
 * long one, and neither pattern starts with a long pulse or has a run of short ones.
 */
object Haptics {
    private val UNRESTRICTED = longArrayOf(0, 60, 120, 60)
    private val LEGAL = longArrayOf(0, 400)
    private val FAILED = longArrayOf(0, 40, 60, 40, 60, 40)

    /** Battery low, motor or controller hot: four even medium pulses. */
    val WARN = longArrayOf(0, 150, 150, 150, 150, 150, 150, 150)
    /** Battery critical, connection lost: six longer, closer pulses. */
    val URGENT = longArrayOf(0, 250, 100, 250, 100, 250, 100, 250, 100, 250, 100, 250)

    /** Pulse lengths (the odd entries of a waveform). */
    fun pulses(p: LongArray): List<Long> = p.filterIndexed { i, _ -> i % 2 == 1 }

    @Volatile private var lastModeAt = 0L

    /** True for a moment after mode feedback played, so nothing else vibrates over it. */
    fun modeFeedbackRecent(now: Long = android.os.SystemClock.elapsedRealtime()): Boolean =
        lastModeAt != 0L && now <= lastModeAt + MODE_QUIET_MS

    private const val MODE_QUIET_MS = 2_000L

    fun warningPattern(kind: WarningKind): LongArray = if (kind.urgent) URGENT else WARN

    fun warning(context: Context, kind: WarningKind) {
        val v = vibrator(context) ?: return
        try {
            val p = warningPattern(kind)
            warnUntil = android.os.SystemClock.elapsedRealtime() + p.sum()
            v.vibrate(VibrationEffect.createWaveform(p, -1))
        } catch (_: Exception) {
        }
    }

    /** End of the warning vibration playing now (elapsed-realtime ms), or 0. */
    @Volatile private var warnUntil = 0L

    /** Silence between a cut-off warning vibration and the next pattern. */
    private const val GAP_AFTER_WARNING_MS = 300L

    fun pattern(r: ModeResult): LongArray = when (r) {
        ModeResult.NOW_UNRESTRICTED -> UNRESTRICTED
        ModeResult.NOW_LEGAL -> LEGAL
        ModeResult.FAILED -> FAILED
    }

    fun play(context: Context, r: ModeResult) {
        val now = android.os.SystemClock.elapsedRealtime()
        lastModeAt = now
        val v = vibrator(context) ?: return
        val effect = try { VibrationEffect.createWaveform(pattern(r), -1) } catch (_: Exception) { return }
        if (now < warnUntil) {
            // A warning is still vibrating: stop it, then play this after a short silence.
            warnUntil = 0L
            try { v.cancel() } catch (_: Exception) {}
            lastModeAt = now + GAP_AFTER_WARNING_MS
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try { v.vibrate(effect) } catch (_: Exception) {}
            }, GAP_AFTER_WARNING_MS)
            return
        }
        try {
            v.vibrate(effect)
        } catch (_: Exception) {
        }
    }

    /** A light tick when a setting on the Ride screen changed. */
    fun tick(context: Context) {
        val v = vibrator(context) ?: return
        try {
            val e = if (Build.VERSION.SDK_INT >= 29) VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            else VibrationEffect.createOneShot(15, VibrationEffect.DEFAULT_AMPLITUDE)
            v.vibrate(e)
        } catch (_: Exception) {
        }
    }

    private fun vibrator(context: Context): Vibrator? {
        val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        return v?.takeIf { it.hasVibrator() }
    }
}
