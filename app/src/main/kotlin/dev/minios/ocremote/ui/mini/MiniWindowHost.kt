package dev.minios.ocremote.ui.mini

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlin.math.roundToInt

/**
 * Owns the WindowManager mechanics and the ComposeView lifecycle. All policy
 * (which session, stop/open, permission) lives in MiniWindowController.
 */
class MiniWindowHost(
    private val monitor: MiniSessionMonitor,
    private val onStop: () -> Unit,
    private val onOpen: () -> Unit,
    private val onOpenSmallWindow: () -> Unit,
    private val onClose: () -> Unit,
) {
    private var context: Context? = null
    private var windowManager: WindowManager? = null
    private var view: ComposeView? = null
    private var owner: MiniWindowLifecycleOwner? = null
    private var params: WindowManager.LayoutParams? = null
    private val expandedState = mutableStateOf(false)
    private var visible = false

    private val configurationCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            updateWindowSize()
        }

        override fun onLowMemory() = Unit
    }

    fun attach(context: Context) {
        if (this.context != null) return
        this.context = context
        windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        context.registerComponentCallbacks(configurationCallbacks)
    }

    fun detach() {
        hide()
        context?.unregisterComponentCallbacks(configurationCallbacks)
        context = null
        windowManager = null
    }

    fun isAttached(): Boolean = context != null

    fun isVisible(): Boolean = visible

    fun show() {
        val context = context ?: return
        if (visible) return

        val hostContext = overlayWindowContext(context, overlayType())
        val hostWindowManager = hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = hostWindowManager
        val composeView = ComposeView(hostContext)
        val lifecycleOwner = MiniWindowLifecycleOwner()
        composeView.setViewTreeLifecycleOwner(lifecycleOwner)
        composeView.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
        composeView.setViewTreeViewModelStoreOwner(lifecycleOwner)
        lifecycleOwner.create()

        composeView.setContent {
            val state by monitor.state.collectAsState()
            OpenCodeTheme {
                MiniWindowContent(
                    state = state,
                    expanded = expandedState.value,
                    onExpand = { setExpanded(true) },
                    onCollapse = { setExpanded(false) },
                    onStop = onStop,
                    onOpen = onOpen,
                    onOpenSmallWindow = onOpenSmallWindow,
                    onClose = onClose,
                    onDrag = ::moveBy,
                )
            }
        }

        val layoutParams = createLayoutParams(hostContext)
        try {
            hostWindowManager.addView(composeView, layoutParams)
        } catch (error: Exception) {
            lifecycleOwner.destroy()
            return
        }
        lifecycleOwner.resume()

        view = composeView
        owner = lifecycleOwner
        params = layoutParams
        visible = true
    }

    fun hide() {
        val currentView = view
        if (currentView != null) {
            runCatching { windowManager?.removeViewImmediate(currentView) }
        }
        owner?.destroy()
        view = null
        owner = null
        params = null
        visible = false
        expandedState.value = false
    }

    fun setExpanded(expanded: Boolean) {
        if (expandedState.value == expanded) return
        expandedState.value = expanded
        updateWindowSize()
    }

    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun createLayoutParams(context: Context): WindowManager.LayoutParams {
        val width = dp(context, if (expandedState.value) EXPANDED_WIDTH_DP else COMPACT_WIDTH_DP)
        val screenWidth = realDisplayBounds(context).width()
        return WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth - width - dp(context, 12)).coerceAtLeast(0)
            y = dp(context, 120)
        }
    }

    private fun updateWindowSize() {
        val context = context ?: return
        val windowManager = windowManager ?: return
        val view = view ?: return
        val params = params ?: return
        params.width = dp(context, if (expandedState.value) EXPANDED_WIDTH_DP else COMPACT_WIDTH_DP)
        clampPosition(context, params, view.height)
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun moveBy(dx: Float, dy: Float) {
        val context = context ?: return
        val windowManager = windowManager ?: return
        val view = view ?: return
        val params = params ?: return
        params.x += dx.roundToInt()
        params.y += dy.roundToInt()
        clampPosition(context, params, view.height)
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun clampPosition(
        context: Context,
        params: WindowManager.LayoutParams,
        viewHeight: Int,
    ) {
        val bounds = realDisplayBounds(context)
        val height = if (viewHeight > 0) viewHeight else dp(context, 160)
        val maxX = (bounds.width() - params.width).coerceAtLeast(0)
        val maxY = (bounds.height() - height).coerceAtLeast(0)
        params.x = params.x.coerceIn(0, maxX)
        params.y = params.y.coerceIn(0, maxY)
    }

    private fun dp(context: Context, value: Int): Int {
        return (value * context.resources.displayMetrics.density).roundToInt()
    }

    private companion object {
        const val COMPACT_WIDTH_DP = 260
        const val EXPANDED_WIDTH_DP = 360
    }
}
