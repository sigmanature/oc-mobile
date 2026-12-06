package dev.minios.ocremote.ui.mini

import android.content.Context
import android.os.Build
import dev.minios.ocremote.logging.AppLogger as Log

/**
 * MIUI renders a freeform task's app surface at a visual scale (0.7 on the
 * tested device), anchored at the task's top-left. That transform is applied by
 * the system shell *after* the app draws, so WindowMetrics, Configuration and
 * DisplayMetrics all keep reporting the unscaled task size. There is no public
 * API for it, which is why this cannot be expressed as a plain configuration
 * value inside the app.
 *
 * The best we can do is:
 *  1. a manual override from Settings (wins over everything),
 *  2. a value probed from `dumpsys` while Shizuku is available,
 *  3. an OEM fallback (Xiaomi 0.7, everything else 1.0).
 *
 * A wrong value must never break geometry: callers clamp to the work area, so
 * the worst case is a window that stops short of an edge. The long-term fix is
 * to own the window surface (overlay) and remove this coordinate transform
 * entirely.
 */
object FreeformScale {
    private const val PREFS = "mini_window_prefs"
    private const val KEY_OVERRIDE = "freeform_scale_override"
    private const val TAG = "MiniWindow"

    @Volatile
    private var probed: Float? = null

    @Volatile
    private var lastProbeAt: Long = 0L

    fun current(context: Context): Float =
        override(context) ?: probed ?: fallback()

    fun fallback(): Float =
        if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) 0.7f else 1f

    fun override(context: Context): Float? {
        val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getFloat(KEY_OVERRIDE, -1f)
        return value.takeIf { it in 0.1f..1.0f }
    }

    fun setOverride(context: Context, value: Float?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .apply {
                if (value == null) remove(KEY_OVERRIDE) else putFloat(KEY_OVERRIDE, value)
            }
            .apply()
        Log.i(TAG, "freeform scale override=${value ?: "auto"}")
    }

    fun updateProbe(value: Float?) {
        if (value != null && value in 0.1f..1.0f) {
            probed = value
            lastProbeAt = System.currentTimeMillis()
            Log.i(TAG, "freeform scale probe=$value")
        }
    }

    /**
     * Reads the last TaskSnapshot for this package in freeform mode. The field
     * is primarily used for recents thumbnails, so this is best-effort: it can
     * be stale or absent, in which case we keep the previous value.
     */
    suspend fun probe(context: Context): Float? {
        if (!ShizukuShell.isRunning() || !ShizukuShell.hasPermission()) return null
        val packageName = context.packageName.replace(".", "\\.")
        val command = "dumpsys window windows | " +
            "grep \"mTopActivityComponent=$packageName/\" | " +
            "grep \"mWindowingMode=5\" | " +
            "grep -o \"mFreeformScale=[0-9.]*\" | head -1"
        val result = ShizukuShell.runCommand(command)
        if (result !is ShizukuCommandResult.Success) {
            Log.d(TAG, "freeform scale probe unavailable: $result")
            return null
        }
        val value = Regex("mFreeformScale=([0-9.]+)")
            .find(result.stdout)
            ?.groupValues
            ?.getOrNull(1)
            ?.toFloatOrNull()
        return value?.takeIf { it in 0.1f..1.0f }
    }

    fun lastProbeAgeMs(): Long =
        if (lastProbeAt == 0L) Long.MAX_VALUE else System.currentTimeMillis() - lastProbeAt
}
