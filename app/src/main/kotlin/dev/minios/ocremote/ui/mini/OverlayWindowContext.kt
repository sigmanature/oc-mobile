package dev.minios.ocremote.ui.mini

import android.content.Context
import android.os.Build
import android.view.WindowManager

/**
 * Context used to create and add an overlay window.
 *
 * The Service/Application context follows the app's current configuration. In
 * freeform that means [Context.getResources] can describe the small window, and
 * a view measured with it is constrained to the window width (the toolbar was
 * clipped to 575px after shrinking). A window context for the overlay type has
 * the display configuration and the matching WindowManager.
 */
internal fun overlayWindowContext(context: Context, type: Int): Context {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return context.createWindowContext(type, null)
    }
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    @Suppress("DEPRECATION")
    val display = windowManager.defaultDisplay
    return context.createDisplayContext(display)
}
