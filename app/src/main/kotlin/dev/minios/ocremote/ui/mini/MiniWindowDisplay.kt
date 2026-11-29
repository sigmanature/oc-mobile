package dev.minios.ocremote.ui.mini

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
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
