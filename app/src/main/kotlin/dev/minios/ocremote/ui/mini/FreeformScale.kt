package dev.minios.ocremote.ui.mini

import android.content.Context
import android.os.Build
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.delay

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

    // MIUI's freeform visuals are ~0.6-0.7. Anything lower is a transition
    // animation or a bad match, not a usable geometry scale.
    private const val MIN_SCALE = 0.4f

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
        if (value != null && value in MIN_SCALE..1.0f) {
            probed = value
            lastProbeAt = System.currentTimeMillis()
            Log.i(TAG, "freeform scale probe=$value")
        }
    }

    /**
     * Reads the real composited scale from SurfaceFlinger's task layer. This is
     * the only authoritative source: `dumpsys window` only exposes the recents
     * TaskSnapshot scale, which can differ from the live window (0.7 vs 0.598
     * was observed after rotating).
     */
    suspend fun probe(context: Context, taskId: String?): Float? {
        if (!ShizukuShell.isRunning() || !ShizukuShell.hasPermission()) return null
        val live = taskId?.let { probeLive(it) }
        if (live != null) {
            Log.i(TAG, "freeform scale live=$live task=$taskId")
            return live
        }
        val snapshot = probeSnapshot(context)
        if (snapshot != null) {
            Log.i(TAG, "freeform scale snapshot=$snapshot task=$taskId")
        }
        return snapshot
    }

    private suspend fun probeLive(taskId: String): Float? {
        val command = "dumpsys SurfaceFlinger 2>/dev/null | " +
            "grep -A3 'Task=$taskId#' | " +
            "grep -o 'scale x=[0-9.]*' | head -1"
        val result = ShizukuShell.runCommand(command)
        if (result !is ShizukuCommandResult.Success) return null
        val first = parseScale(result.stdout) ?: return null
        // Window transitions animate the task layer (0.25 was observed during a
        // maximize). Require two matching samples and a sane lower bound so an
        // animation frame never becomes the geometry scale.
        delay(250L)
        val second = readLiveScale(taskId) ?: return null
        if (kotlin.math.abs(first - second) > 0.02f) {
            Log.i(TAG, "freeform scale unstable: $first -> $second")
            return null
        }
        return second.takeIf { it in MIN_SCALE..1.0f }
    }

    private suspend fun readLiveScale(taskId: String): Float? {
        val command = "dumpsys SurfaceFlinger 2>/dev/null | " +
            "grep -A3 'Task=$taskId#' | " +
            "grep -o 'scale x=[0-9.]*' | head -1"
        val result = ShizukuShell.runCommand(command)
        if (result !is ShizukuCommandResult.Success) return null
        return parseScale(result.stdout)
    }

    private fun parseScale(output: String): Float? =
        Regex("scale x=([0-9.]+)")
            .find(output)
            ?.groupValues
            ?.getOrNull(1)
            ?.toFloatOrNull()

    /**
     * Fallback for devices where the task layer is not exposed. The field is
     * primarily used for recents thumbnails, so it can be stale or absent.
     */
    private suspend fun probeSnapshot(context: Context): Float? {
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
        return value?.takeIf { it in MIN_SCALE..1.0f }
    }

    fun lastProbeAgeMs(): Long =
        if (lastProbeAt == 0L) Long.MAX_VALUE else System.currentTimeMillis() - lastProbeAt
}
