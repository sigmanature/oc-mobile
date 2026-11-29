package dev.minios.ocremote.ui.mini

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowInsets
import android.view.WindowManager

/**
 * The app can be running in a freeform window, in which case
 * Context.resources.displayMetrics describes that small window, not the phone
 * screen. Overlay coordinates and freeform bounds must use the real display.
 */
internal fun realDisplayBounds(context: Context): Rect {
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return windowManager.maximumWindowMetrics.bounds
    }
    val metrics = DisplayMetrics()
    @Suppress("DEPRECATION")
    windowManager.defaultDisplay.getRealMetrics(metrics)
    return Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
}

/**
 * Screen area that is actually usable by a freeform window: the display minus
 * the status and navigation bars. This is resolved on every call because both
 * the configuration and the bar insets change while the app moves between
 * fullscreen and freeform; caching them would pin the window to a stale size.
 */
internal fun realDisplayWorkArea(context: Context): Rect {
    val bounds = Rect(realDisplayBounds(context))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val insets = windowManager.maximumWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
        bounds.inset(insets.left, insets.top, insets.right, insets.bottom)
    }
    if (bounds.width() <= 0 || bounds.height() <= 0) {
        return realDisplayBounds(context)
    }
    return bounds
}

/**
 * MIUI renders the app surface at 70% inside a freeform task, anchored at the
 * task's top-left. The task bounds are therefore larger than the window the
 * user sees, and corner placement has to compensate or the visible window
 * stops short of the screen edges. Verified on MIUI 15 / Android 15; other
 * implementations draw 1:1.
 */
internal fun freeformContentScale(): Float =
    if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) 0.7f else 1f
