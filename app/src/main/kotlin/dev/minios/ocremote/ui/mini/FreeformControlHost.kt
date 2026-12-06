package dev.minios.ocremote.ui.mini

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlin.math.roundToInt

/**
 * Small always-on-top toolbar shown while a Shizuku freeform window is active.
 * It reuses the same overlay/lifecycle machinery as the status card but its
 * content only controls the system window, and it docks next to the freeform
 * window so the controls stay near what they move.
 *
 * Dragging never resizes the freeform task directly: every resize triggers a
 * configuration change and a full relayout of the ChatScreen, which cannot
 * follow a finger. Instead a light outline follows the drag and a single
 * resize is issued on release.
 */
class FreeformControlHost(
    private val context: Context,
    private val onDragStart: () -> Unit,
    private val onDrag: (Float, Float) -> Unit,
    private val onDragEnd: () -> Unit,
    private val onResizeStart: () -> Unit,
    private val onResize: (Float, Float) -> Unit,
    private val onResizeEnd: () -> Unit,
    private val onPreset: (FreeformPreset) -> Unit,
    private val onMaximize: () -> Unit,
    private val onClose: () -> Unit,
) {
    private var windowManager: WindowManager? = null
    private var view: ComposeView? = null
    private var owner: MiniWindowLifecycleOwner? = null
    private var params: WindowManager.LayoutParams? = null
    private var visible = false
    private var anchoredBounds: Rect? = null
    private var previewView: View? = null
    private var previewParams: WindowManager.LayoutParams? = null
    private var resizeHandle: View? = null
    private var resizeHandleParams: WindowManager.LayoutParams? = null
    private val hostContext: Context by lazy {
        val display = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay
        context.createDisplayContext(display)
    }

    fun show(bounds: Rect) {
        anchoredBounds = Rect(bounds)
        if (visible) {
            positionBar()
            moveResizeHandle(bounds)
            return
        }
        val windowManager = hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        this.windowManager = windowManager
        val composeView = ComposeView(hostContext)
        val lifecycleOwner = MiniWindowLifecycleOwner()
        composeView.setViewTreeLifecycleOwner(lifecycleOwner)
        composeView.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
        composeView.setViewTreeViewModelStoreOwner(lifecycleOwner)
        lifecycleOwner.create()
        composeView.setContent {
            OpenCodeTheme {
                FreeformControlBar(
                    onDragStart = onDragStart,
                    onDrag = onDrag,
                    onDragEnd = onDragEnd,
                    onResizeStart = onResizeStart,
                    onResize = onResize,
                    onResizeEnd = onResizeEnd,
                    onPreset = onPreset,
                    onMaximize = onMaximize,
                    onClose = onClose,
                )
            }
        }
        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        try {
            windowManager.addView(composeView, layoutParams)
        } catch (error: Exception) {
            Log.w("MiniWindow", "Unable to add freeform control bar", error)
            lifecycleOwner.destroy()
            return
        }
        lifecycleOwner.resume()
        view = composeView
        owner = lifecycleOwner
        this.params = layoutParams
        visible = true
        composeView.post { positionBar() }
        showResizeHandle(bounds)
    }

    /** Re-docks the toolbar after the system window moved or resized. */
    fun anchorTo(bounds: Rect) {
        anchoredBounds = Rect(bounds)
        positionBar()
        moveResizeHandle(bounds)
    }

    /** Moves the translucent outline that previews the drag target. */
    fun showDragPreview(bounds: Rect) {
        val windowManager = windowManager ?: return
        val existing = previewView
        if (existing != null) {
            updateDragPreview(bounds)
            return
        }
        val preview = FreeformDragPreviewView(hostContext)
        val layoutParams = WindowManager.LayoutParams(
            bounds.width().coerceAtLeast(1),
            bounds.height().coerceAtLeast(1),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bounds.left
            y = bounds.top
        }
        try {
            windowManager.addView(preview, layoutParams)
        } catch (error: Exception) {
            Log.w("MiniWindow", "Unable to add freeform drag preview", error)
            return
        }
        previewView = preview
        previewParams = layoutParams
        preview.alpha = 0f
        preview.animate().alpha(1f).setDuration(80L).start()
    }

    fun updateDragPreview(bounds: Rect) {
        val windowManager = windowManager ?: return
        val preview = previewView ?: return
        val layoutParams = previewParams ?: return
        layoutParams.x = bounds.left
        layoutParams.y = bounds.top
        layoutParams.width = bounds.width().coerceAtLeast(1)
        layoutParams.height = bounds.height().coerceAtLeast(1)
        runCatching { windowManager.updateViewLayout(preview, layoutParams) }
    }

    fun hideDragPreview() {
        val preview = previewView ?: return
        runCatching { windowManager?.removeViewImmediate(preview) }
        previewView = null
        previewParams = null
    }

    /**
     * A grip centred on the visible window's bottom-right corner. Dragging it
     * uses the same preview-then-commit flow as the toolbar's ⤡ button, but the
     * gesture now starts where the resized edge actually is.
     */
    fun showResizeHandle(bounds: Rect) {
        val windowManager = windowManager ?: return
        if (resizeHandle != null) {
            moveResizeHandle(bounds)
            return
        }
        val size = (30 * context.resources.displayMetrics.density).toInt()
        val handle = ResizeHandleView(hostContext)
        val layoutParams = WindowManager.LayoutParams(
            size,
            size,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resizeHandleX(bounds, size)
            y = resizeHandleY(bounds, size)
        }
        try {
            windowManager.addView(handle, layoutParams)
        } catch (error: Exception) {
            Log.w("MiniWindow", "Unable to add resize handle", error)
            return
        }
        resizeHandle = handle
        resizeHandleParams = layoutParams
    }

    fun moveResizeHandle(bounds: Rect) {
        val windowManager = windowManager ?: return
        val handle = resizeHandle ?: return
        val layoutParams = resizeHandleParams ?: return
        val size = layoutParams.width
        layoutParams.x = resizeHandleX(bounds, size)
        layoutParams.y = resizeHandleY(bounds, size)
        runCatching { windowManager.updateViewLayout(handle, layoutParams) }
    }

    fun hideResizeHandle() {
        val handle = resizeHandle ?: return
        runCatching { windowManager?.removeViewImmediate(handle) }
        resizeHandle = null
        resizeHandleParams = null
    }

    private fun resizeHandleX(bounds: Rect, size: Int): Int {
        val workArea = realDisplayWorkArea(context)
        val offset = (10 * context.resources.displayMetrics.density).toInt()
        // Sit mostly outside the window so the grip does not cover the
        // composer's send button; clamp back on-screen at the display edge.
        return (bounds.right + offset - size / 2)
            .coerceIn(workArea.left, (workArea.right - size).coerceAtLeast(workArea.left))
    }

    private fun resizeHandleY(bounds: Rect, size: Int): Int {
        val workArea = realDisplayWorkArea(context)
        val offset = (10 * context.resources.displayMetrics.density).toInt()
        return (bounds.bottom + offset - size / 2)
            .coerceIn(workArea.top, (workArea.bottom - size).coerceAtLeast(workArea.top))
    }

    fun hide() {
        hideDragPreview()
        hideResizeHandle()
        val currentView = view
        if (currentView != null) {
            runCatching { windowManager?.removeViewImmediate(currentView) }
        }
        owner?.destroy()
        view = null
        owner = null
        params = null
        windowManager = null
        visible = false
        anchoredBounds = null
    }

    private fun positionBar() {
        val windowManager = windowManager ?: return
        val view = view ?: return
        val layoutParams = params ?: return
        val bounds = anchoredBounds ?: return
        if (view.width <= 0 || view.height <= 0) return
        val workArea = realDisplayWorkArea(context)
        val gap = (8 * context.resources.displayMetrics.density).roundToInt()
        var x = bounds.centerX() - view.width / 2
        // Prefer hovering just above the window; fall back to just below it,
        // then to the top of the screen if neither fits.
        var y = bounds.top - view.height - gap
        if (y < workArea.top) {
            y = bounds.bottom + gap
        }
        if (y + view.height > workArea.bottom) {
            y = workArea.top
        }
        x = x.coerceIn(workArea.left, (workArea.right - view.width).coerceAtLeast(workArea.left))
        y = y.coerceIn(workArea.top, (workArea.bottom - view.height).coerceAtLeast(workArea.top))
        layoutParams.gravity = Gravity.TOP or Gravity.START
        layoutParams.x = x
        layoutParams.y = y
        runCatching { windowManager.updateViewLayout(view, layoutParams) }
    }

    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private inner class ResizeHandleView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(215, 38, 38, 38)
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(230, 255, 255, 255)
            strokeWidth = 1.5f * density
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 17 * density
            textAlign = Paint.Align.CENTER
        }
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var dragging = false

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    dragging = true
                    onResizeStart()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging) {
                        val dx = event.rawX - lastRawX
                        val dy = event.rawY - lastRawY
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                        onResize(dx, dy)
                    }
                    return true
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        onResizeEnd()
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            val inset = strokePaint.strokeWidth / 2
            val rect = android.graphics.RectF(
                inset,
                inset,
                width - inset,
                height - inset,
            )
            val radius = 10 * density
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
            val baseline = height / 2f - (textPaint.ascent() + textPaint.descent()) / 2f
            canvas.drawText("⤡", width / 2f, baseline, textPaint)
        }
    }

    private class FreeformDragPreviewView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(36, 70, 120, 220)
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(190, 70, 120, 220)
            strokeWidth = 3 * density
        }
        private val radius = 14 * density

        override fun onDraw(canvas: Canvas) {
            val inset = strokePaint.strokeWidth / 2
            val rect = android.graphics.RectF(
                inset,
                inset,
                width - inset,
                height - inset,
            )
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
        }
    }
}
