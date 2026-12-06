package dev.minios.ocremote.ui.mini

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Surface
import android.widget.Toast
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.service.OpenCodeConnectionService
import rikka.shizuku.Shizuku
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

enum class MiniWindowShowResult {
    Shown,
    NeedsPermission,
    NotAttached,
}

/**
 * Policy/lifecycle layer for the floating window. It is attached by
 * OpenCodeConnectionService (the process anchor) and delegates all WindowManager
 * and ComposeView details to MiniWindowHost.
 */
@Singleton
class MiniWindowController @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val presentation: MiniPresentationCoordinator,
    private val monitor: MiniSessionMonitor,
    private val serverRepository: ServerRepository,
    private val eventReducer: EventReducer,
    private val api: OpenCodeApi,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val host = MiniWindowHost(
        monitor = monitor,
        onStop = ::stopActiveSession,
        onOpen = ::openChat,
        onOpenSmallWindow = ::openInSystemSmallWindow,
        onClose = ::hide,
    )
    private val freeformControlHost = FreeformControlHost(
        context = appContext,
        onDragStart = ::beginFreeformDrag,
        onDrag = ::moveFreeformBy,
        onDragEnd = ::finishFreeformDrag,
        onResizeStart = ::beginFreeformResize,
        onResize = ::resizeFreeformBy,
        onResizeEnd = ::finishFreeformResize,
        onPreset = ::applyFreeformPreset,
        onMaximize = ::toggleFreeformMaximize,
        onClose = ::closeFreeformWindow,
    )
    private val resizeChannel = Channel<Rect>(Channel.CONFLATED)

    private var activeServerId: String = ""
    private var activeSessionId: String = ""
    private var activeConfig: ServerConfig? = null
    private var freeformLaunched = false
    private var pendingSmallWindow = false
    private var pendingSmallWindowAfterShizuku = false
    private var freeformTaskId: String? = null
    private var freeformBounds: Rect? = null
    private var freeformTargetVisible: Rect? = null
    private var freeformDragBase: Rect? = null
    private var freeformDragPending: Rect? = null
    private var freeformDragDx: Float = 0f
    private var freeformDragDy: Float = 0f
    private var freeformResizeBase: Rect? = null
    private var freeformResizePending: Rect? = null
    private var freeformResizeDx: Float = 0f
    private var freeformResizeDy: Float = 0f
    private var freeformMaximizedFrom: Rect? = null
    private var lastDisplayRotation: Int = Surface.ROTATION_0
    private var freeformActivityRef: WeakReference<Activity>? = null

    init {
        // The card is the only surface this controller draws itself. PiP and
        // the freeform Activity observe the same state and close themselves
        // when another surface takes over.
        scope.launch {
            presentation.state.collect { state ->
                mainHandler.post {
                    when (state.surface) {
                        MiniSurface.Card -> {
                            if (state.sessionId.isNotBlank() &&
                                host.isAttached() &&
                                !host.isVisible() &&
                                ensureOverlayPermission()
                            ) {
                                host.show()
                            }
                        }
                        MiniSurface.None,
                        MiniSurface.Pip,
                        MiniSurface.Freeform -> {
                            if (host.isVisible()) host.hide()
                        }
                    }
                }
            }
        }
        scope.launch {
            for (bounds in resizeChannel) {
                val taskId = freeformTaskId ?: continue
                val command = "cmd activity task resize $taskId " +
                    "${bounds.left} ${bounds.top} ${bounds.right} ${bounds.bottom}"
                val result = ShizukuShell.runCommand(command)
                if (result is ShizukuCommandResult.Failure) {
                    Log.w("MiniWindow", "freeform resize failed", result.error)
                } else if (result is ShizukuCommandResult.NotRunning ||
                    result is ShizukuCommandResult.NoPermission
                ) {
                    Log.w("MiniWindow", "freeform resize lost Shizuku access: $result")
                    mainHandler.post {
                        Toast.makeText(
                            appContext,
                            appContext.getString(R.string.mini_shizuku_resize_lost),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                delay(80L)
            }
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener { _, grantResult ->
                val granted =
                    grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (granted && (pendingSmallWindow || pendingSmallWindowAfterShizuku)) {
                    pendingSmallWindow = false
                    pendingSmallWindowAfterShizuku = false
                    mainHandler.post { openInSystemSmallWindow() }
                } else if (!granted) {
                    pendingSmallWindow = false
                    pendingSmallWindowAfterShizuku = false
                }
            }
        }
        // A stopped Shizuku server can only be restarted through ADB or root, so
        // open Shizuku for the user and finish the pending launch as soon as its
        // binder comes back instead of making them tap the card again.
        runCatching {
            Shizuku.addBinderReceivedListenerSticky {
                if (pendingSmallWindowAfterShizuku && ShizukuShell.hasPermission()) {
                    pendingSmallWindowAfterShizuku = false
                    mainHandler.post { openInSystemSmallWindow() }
                }
            }
            Shizuku.addBinderDeadListener {
                Log.i("MiniWindow", "Shizuku binder died")
            }
        }
        // Rotation is a display-space event. ComponentCallbacks also fire for
        // every freeform resize (window bounds are part of Configuration), which
        // made our own task resize trigger another resize. DisplayListener only
        // reports display changes.
        runCatching {
            val displayManager = appContext.getSystemService(DisplayManager::class.java)
            lastDisplayRotation = displayManager
                ?.getDisplay(Display.DEFAULT_DISPLAY)
                ?.rotation
                ?: Surface.ROTATION_0
            displayManager?.registerDisplayListener(
                object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) = Unit

                    override fun onDisplayRemoved(displayId: Int) = Unit

                    override fun onDisplayChanged(displayId: Int) {
                        if (displayId != Display.DEFAULT_DISPLAY) return
                        val rotation = displayManager.getDisplay(displayId)?.rotation ?: return
                        if (lastDisplayRotation == rotation) return
                        lastDisplayRotation = rotation
                        mainHandler.postDelayed({ onDisplayRotationChanged() }, 300L)
                    }
                },
                mainHandler,
            )
        }
    }

    fun attach(context: Context) {
        host.attach(context)
    }

    fun detach() {
        presentation.clear()
        host.detach()
        freeformControlHost.hide()
        activeConfig = null
        freeformLaunched = false
        pendingSmallWindow = false
        pendingSmallWindowAfterShizuku = false
        freeformTaskId = null
        freeformBounds = null
        freeformTargetVisible = null
        resetFreeformDragState()
        resetFreeformResizeState()
        freeformMaximizedFrom = null
        freeformActivityRef = null
    }

    fun registerFreeformActivity(activity: Activity) {
        freeformActivityRef = WeakReference(activity)
    }

    /**
     * The system can take a freeform task over (recents, MIUI's own window
     * manager) and change the visual scale without telling the app. Re-probe
     * whenever the freeform activity resumes so later presets use the current
     * value instead of a stale one. Best-effort: a failed probe keeps the
     * previous scale.
     */
    fun refreshFreeformScale() {
        val taskId = freeformTaskId ?: return
        if (FreeformScale.override(appContext) != null) return
        scope.launch {
            val before = FreeformScale.current(appContext)
            val value = FreeformScale.probe(appContext, taskId) ?: return@launch
            FreeformScale.updateProbe(value)
            if (kotlin.math.abs(value - before) < 0.005f) return@launch
            // The task bounds were computed with the old scale, so the visible
            // window no longer matches the intended size. Re-apply the last
            // visible target with the corrected scale.
            val target = freeformTargetVisible ?: return@launch
            val allocation = allocationForVisible(target)
            mainHandler.post {
                requestFreeformBounds(allocation)
                freeformControlHost.anchorTo(target)
            }
        }
    }

    /**
     * Called by MainActivity.onDestroy when the freeform window is closed, so
     * the compact status card can return without the user reopening the chat.
     */
    fun onFreeformActivityDestroyed() {
        freeformControlHost.hide()
        freeformTaskId = null
        freeformBounds = null
        freeformTargetVisible = null
        resetFreeformDragState()
        resetFreeformResizeState()
        freeformMaximizedFrom = null
        freeformActivityRef = null
        if (!freeformLaunched) return
        freeformLaunched = false
        mainHandler.postDelayed({
            if (activeSessionId.isNotBlank() && host.isAttached()) {
                presentation.request(MiniSurface.Card, activeServerId, activeSessionId)
            }
        }, 300L)
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    /**
     * MIUI resets SYSTEM_ALERT_WINDOW to ignore after installs and sometimes
     * after the app is stopped. When Shizuku is available, restore our own appop
     * instead of bouncing the user to the system settings every time. The user
     * can turn this off in Settings.
     */
    private fun ensureOverlayPermission(): Boolean {
        if (Settings.canDrawOverlays(appContext)) return true
        if (!MiniWindowPrefs.autoRestoreOverlay(appContext)) return false
        if (!ShizukuShell.isRunning() || !ShizukuShell.hasPermission()) return false
        val command = "appops set ${appContext.packageName} SYSTEM_ALERT_WINDOW allow"
        val result = ShizukuShell.runCommand(command)
        if (result is ShizukuCommandResult.Failure) {
            Log.w("MiniWindow", "Unable to restore overlay permission", result.error)
            return false
        }
        Log.i("MiniWindow", "restored overlay permission via Shizuku: $result")
        return Settings.canDrawOverlays(appContext)
    }

    fun show(serverId: String, sessionId: String): MiniWindowShowResult {
        if (sessionId.isBlank()) return MiniWindowShowResult.NotAttached
        if (!ensureOverlayPermission()) {
            presentation.clear()
            host.hide()
            return MiniWindowShowResult.NeedsPermission
        }
        if (!host.isAttached()) return MiniWindowShowResult.NotAttached

        activeServerId = serverId
        activeSessionId = sessionId
        activeConfig = null
        monitor.select(serverId, sessionId)
        scope.launch {
            activeConfig = serverRepository.getServer(serverId)
        }

        presentation.request(MiniSurface.Card, serverId, sessionId)
        if (host.isVisible()) host.setExpanded(true)
        return MiniWindowShowResult.Shown
    }

    fun hide() {
        presentation.clear()
        host.hide()
    }

    private fun openChat() {
        val serverId = activeServerId
        val sessionId = activeSessionId
        val config = activeConfig
        freeformLaunched = false
        freeformControlHost.hide()

        val intent = Intent(appContext, MainActivity::class.java).apply {
            action = OpenCodeConnectionService.ACTION_OPEN_SESSION
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(OpenCodeConnectionService.EXTRA_SERVER_ID, serverId)
            putExtra(OpenCodeConnectionService.EXTRA_SERVER_URL, config?.url.orEmpty())
            putExtra(OpenCodeConnectionService.EXTRA_SERVER_USERNAME, config?.username.orEmpty())
            putExtra(OpenCodeConnectionService.EXTRA_SERVER_PASSWORD, config?.password.orEmpty())
            putExtra(OpenCodeConnectionService.EXTRA_SERVER_NAME, config?.displayName.orEmpty())
            putExtra(OpenCodeConnectionService.EXTRA_SESSION_ID, sessionId)
        }
        // Removing the overlay during its own touch-up can leak the event to
        // the app underneath (launcher), which then steals the foreground back
        // after MainActivity starts. Let the gesture finish first.
        mainHandler.postDelayed({
            hide()
            runCatching { appContext.startActivity(intent) }
                .onFailure { Log.w("MiniWindow", "Unable to open chat", it) }
        }, 80L)
    }

    private fun openInSystemSmallWindow() {
        val serverId = activeServerId
        val sessionId = activeSessionId
        if (serverId.isBlank() || sessionId.isBlank()) return

        mainHandler.postDelayed({
            Log.i(
                "MiniWindow",
                "system small window: running=${ShizukuShell.isRunning()} permission=${ShizukuShell.hasPermission()}",
            )
            when (val result = SystemSmallWindowLauncher.launch(appContext, serverId, sessionId)) {
                is SmallWindowLaunchResult.Success -> {
                    freeformLaunched = true
                    pendingSmallWindowAfterShizuku = false
                    freeformTaskId = result.taskId
                    val bounds = defaultFreeformBounds(appContext)
                    freeformBounds = bounds
                    freeformTargetVisible = visibleBounds(bounds)
                    Log.i(
                        "MiniWindow",
                        "freeform launched task=${result.taskId} alloc=$bounds " +
                            "visible=${visibleBounds(bounds)}",
                    )
                    hide()
                    presentation.request(
                        MiniSurface.Freeform,
                        activeServerId,
                        activeSessionId,
                    )
                    freeformControlHost.show(visibleBounds(bounds))
                    mainHandler.postDelayed({ refreshFreeformScale() }, 1500L)
                }
                SmallWindowLaunchResult.NotRunning -> {
                    when (ShizukuShell.status(appContext)) {
                        ShizukuStatus.NotInstalled -> {
                            Toast.makeText(
                                appContext,
                                appContext.getString(R.string.mini_shizuku_install_hint),
                                Toast.LENGTH_LONG,
                            ).show()
                            ShizukuShell.openShizukuDownload(appContext)
                        }
                        else -> {
                            pendingSmallWindowAfterShizuku = true
                            Toast.makeText(
                                appContext,
                                appContext.getString(R.string.mini_shizuku_starting),
                                Toast.LENGTH_LONG,
                            ).show()
                            ShizukuShell.openShizukuApp(appContext)
                        }
                    }
                }
                SmallWindowLaunchResult.NoPermission -> {
                    pendingSmallWindow = true
                    pendingSmallWindowAfterShizuku = false
                    ShizukuShell.requestPermission()
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.mini_shizuku_no_permission),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                is SmallWindowLaunchResult.Failed -> {
                    pendingSmallWindowAfterShizuku = false
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.mini_shizuku_failed, result.message),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }, 80L)
    }

    private fun resetFreeformDragState() {
        freeformDragBase = null
        freeformDragPending = null
        freeformDragDx = 0f
        freeformDragDy = 0f
    }

    private fun resetFreeformResizeState() {
        freeformResizeBase = null
        freeformResizePending = null
        freeformResizeDx = 0f
        freeformResizeDy = 0f
    }

    private fun beginFreeformDrag() {
        val base = freeformBounds ?: defaultFreeformBounds(appContext)
        // A manual move makes a previously saved maximize rect obsolete.
        freeformMaximizedFrom = null
        freeformDragBase = base
        freeformDragPending = base
        freeformDragDx = 0f
        freeformDragDy = 0f
        freeformControlHost.showDragPreview(visibleBounds(base))
    }

    private fun moveFreeformBy(dx: Float, dy: Float) {
        val base = freeformDragBase ?: return
        freeformDragDx += dx
        freeformDragDy += dy
        val workArea = realDisplayWorkArea(appContext)
        val moved = Rect(base)
        moved.offset(freeformDragDx.toInt(), freeformDragDy.toInt())
        val pending = clampAllocationToVisible(moved, workArea)
        freeformDragPending = pending
        freeformControlHost.updateDragPreview(visibleBounds(pending))
    }

    private fun finishFreeformDrag() {
        freeformControlHost.hideDragPreview()
        val pending = freeformDragPending
        freeformDragBase = null
        freeformDragPending = null
        freeformDragDx = 0f
        freeformDragDy = 0f
        if (pending == null) {
            freeformBounds?.let { freeformControlHost.anchorTo(visibleBounds(it)) }
            return
        }
        freeformTargetVisible = visibleBounds(pending)
        requestFreeformBounds(pending)
        freeformControlHost.anchorTo(visibleBounds(pending))
    }

    /**
     * Resize follows the same preview-then-commit rule as moving: the outline
     * follows the finger and the ChatScreen is resized once on release. This is
     * deliberately kept separate from preset sizing so future window hosts can
     * reuse the same gesture model.
     */
    private fun beginFreeformResize() {
        val base = freeformBounds ?: defaultFreeformBounds(appContext)
        freeformMaximizedFrom = null
        freeformResizeBase = base
        freeformResizePending = base
        freeformResizeDx = 0f
        freeformResizeDy = 0f
        freeformControlHost.showDragPreview(visibleBounds(base))
    }

    private fun resizeFreeformBy(dx: Float, dy: Float) {
        val base = freeformResizeBase ?: return
        freeformResizeDx += dx
        freeformResizeDy += dy
        val workArea = realDisplayWorkArea(appContext)
        val baseVisible = visibleBounds(base)
        val density = appContext.resources.displayMetrics.density
        // Keep the floor low: MIUI itself clamps the task to its own minimum,
        // and a mini window should be allowed to become genuinely small.
        val minWidth = (120 * density).toInt().coerceAtMost(workArea.width())
        val minHeight = (100 * density).toInt().coerceAtMost(workArea.height())
        val width = (baseVisible.width() + freeformResizeDx.toInt())
            .coerceIn(minWidth, workArea.width())
        val height = (baseVisible.height() + freeformResizeDy.toInt())
            .coerceIn(minHeight, workArea.height())
        val left = baseVisible.left.coerceIn(
            workArea.left,
            (workArea.right - width).coerceAtLeast(workArea.left),
        )
        val top = baseVisible.top.coerceIn(
            workArea.top,
            (workArea.bottom - height).coerceAtLeast(workArea.top),
        )
        val visible = Rect(left, top, left + width, top + height)
        val pending = allocationForVisible(visible)
        freeformResizePending = pending
        freeformControlHost.updateDragPreview(visible)
        freeformControlHost.moveResizeHandle(visible)
    }

    private fun finishFreeformResize() {
        freeformControlHost.hideDragPreview()
        val pending = freeformResizePending
        resetFreeformResizeState()
        if (pending == null) {
            freeformBounds?.let { freeformControlHost.anchorTo(visibleBounds(it)) }
            return
        }
        freeformTargetVisible = visibleBounds(pending)
        requestFreeformBounds(pending)
        freeformControlHost.anchorTo(visibleBounds(pending))
    }

    private fun applyFreeformPreset(preset: FreeformPreset) {
        val workArea = realDisplayWorkArea(appContext)
        val current = freeformBounds ?: defaultFreeformBounds(appContext)
        val density = appContext.resources.displayMetrics.density
        val margin = (12 * density).toInt()
        val landscape = workArea.width() > workArea.height()
        val currentVisible = visibleBounds(current)
        var width = currentVisible.width().coerceAtMost(workArea.width())
        var height = currentVisible.height().coerceAtMost(workArea.height())
        var left = currentVisible.left
        var top = currentVisible.top

        // Presets are expressed in visible-window units, then converted to task
        // allocation with the current visual scale. This keeps S/M/L and corners
        // meaningful even when the system changes the freeform scale.
        when (preset) {
            FreeformPreset.Small,
            FreeformPreset.Medium,
            FreeformPreset.Large -> {
                val fractions = presetFractions(preset, landscape)
                width = (workArea.width() * fractions.first).toInt()
                height = (workArea.height() * fractions.second).toInt()
            }
            FreeformPreset.TopLeft -> {
                left = workArea.left + margin
                top = workArea.top + margin
            }
            FreeformPreset.TopRight -> {
                left = workArea.right - margin - width
                top = workArea.top + margin
            }
            FreeformPreset.BottomLeft -> {
                left = workArea.left + margin
                top = workArea.bottom - margin - height
            }
            FreeformPreset.BottomRight -> {
                left = workArea.right - margin - width
                top = workArea.bottom - margin - height
            }
        }

        val visible = clampVisible(Rect(left, top, left + width, top + height), workArea)
        freeformTargetVisible = visible
        val target = allocationForVisible(visible)
        freeformMaximizedFrom = null
        Log.i(
            "MiniWindow",
            "preset=$preset landscape=$landscape area=$workArea alloc=$target " +
                "visible=$visible scale=${FreeformScale.current(appContext)} task=$freeformTaskId",
        )
        requestFreeformBounds(target)
        freeformControlHost.anchorTo(visible)
    }

    /**
     * Portrait and landscape need different shapes, not the same aspect ratio.
     * In landscape the window should stay wide (the chat is a vertical list, but
     * the composer and toolbars need horizontal room) and the height should be
     * reduced so it does not run under the navigation bar.
     */
    private fun presetFractions(
        preset: FreeformPreset,
        landscape: Boolean,
    ): Pair<Float, Float> = if (landscape) {
        when (preset) {
            FreeformPreset.Small -> 0.62f to 0.48f
            FreeformPreset.Medium -> 0.80f to 0.62f
            else -> 0.94f to 0.78f
        }
    } else {
        when (preset) {
            FreeformPreset.Small -> 0.55f to 0.38f
            FreeformPreset.Medium -> 0.72f to 0.55f
            else -> 0.90f to 0.72f
        }
    }

    private fun toggleFreeformMaximize() {
        val workArea = realDisplayWorkArea(appContext)
        val saved = freeformMaximizedFrom
        if (saved == null) {
            freeformMaximizedFrom = freeformBounds ?: defaultFreeformBounds(appContext)
            val density = appContext.resources.displayMetrics.density
            // Leave room above the window for the control bar to dock.
            val reserve = (56 * density).toInt()
                .coerceAtMost(workArea.height() / 4)
            val visible = Rect(
                workArea.left,
                workArea.top + reserve,
                workArea.right,
                workArea.bottom,
            )
            freeformTargetVisible = visible
            val target = allocationForVisible(visible)
            requestFreeformBounds(target)
            freeformControlHost.anchorTo(visible)
        } else {
            freeformMaximizedFrom = null
            freeformTargetVisible = visibleBounds(saved)
            requestFreeformBounds(saved)
            freeformControlHost.anchorTo(visibleBounds(saved))
        }
    }

    /**
     * Freeform tasks keep their old bounds when the display rotates. Preserve
     * the visible width and trim the height in landscape so the window becomes
     * a wide strip instead of a letterboxed column; then clamp it back into the
     * new work area (status/navigation bars swap sides on rotation).
     */
    private fun onDisplayRotationChanged() {
        if (!freeformLaunched) return
        val current = freeformBounds ?: return
        val workArea = realDisplayWorkArea(appContext)
        val landscape = workArea.width() > workArea.height()
        val visible = visibleBounds(current)

        // A maximized window should stay maximized across rotation; applying the
        // "preserve width" rule would turn it into a half-width strip in
        // landscape because the portrait width is smaller than the new area.
        if (freeformMaximizedFrom != null) {
            val density = appContext.resources.displayMetrics.density
            val reserve = (56 * density).toInt().coerceAtMost(workArea.height() / 4)
            val maximized = Rect(
                workArea.left,
                workArea.top + reserve,
                workArea.right,
                workArea.bottom,
            )
            freeformTargetVisible = maximized
            val allocation = allocationForVisible(maximized)
            Log.i(
                "MiniWindow",
                "rotation maximized landscape=$landscape area=$workArea visible=$maximized",
            )
            requestFreeformBounds(allocation)
            freeformControlHost.anchorTo(maximized)
            if (FreeformScale.lastProbeAgeMs() > 2_000L) refreshFreeformScale()
            return
        }

        val width = visible.width().coerceAtMost(workArea.width())
        var height = visible.height().coerceAtMost(workArea.height())
        if (landscape) {
            height = height.coerceAtMost((workArea.height() * 0.85f).toInt())
        }
        val target = clampVisible(
            Rect(visible.left, visible.top, visible.left + width, visible.top + height),
            workArea,
        )
        freeformTargetVisible = target
        val allocation = allocationForVisible(target)
        Log.i(
            "MiniWindow",
            "rotation landscape=$landscape area=$workArea visible=$target alloc=$allocation",
        )
        requestFreeformBounds(allocation)
        freeformControlHost.anchorTo(target)
        // The resize above triggers another configuration change; avoid
        // dumping SurfaceFlinger again for the same orientation.
        if (FreeformScale.lastProbeAgeMs() > 2_000L) refreshFreeformScale()
    }

    private fun requestFreeformBounds(bounds: Rect) {
        freeformBounds = bounds
        if (freeformTaskId != null) resizeChannel.trySend(bounds)
    }

    private fun visibleBounds(allocation: Rect): Rect {
        val scale = FreeformScale.current(appContext)
        return Rect(
            allocation.left,
            allocation.top,
            allocation.left + (allocation.width() * scale).toInt().coerceAtLeast(1),
            allocation.top + (allocation.height() * scale).toInt().coerceAtLeast(1),
        )
    }

    /** Converts a visible-window rect into the task allocation MIUI expects. */
    private fun allocationForVisible(visible: Rect): Rect {
        val scale = FreeformScale.current(appContext).coerceIn(0.1f, 1f)
        return Rect(
            visible.left,
            visible.top,
            visible.left + (visible.width() / scale).toInt().coerceAtLeast(1),
            visible.top + (visible.height() / scale).toInt().coerceAtLeast(1),
        )
    }

    private fun clampVisible(visible: Rect, workArea: Rect): Rect {
        val width = visible.width().coerceIn(1, workArea.width())
        val height = visible.height().coerceIn(1, workArea.height())
        val left = visible.left.coerceIn(
            workArea.left,
            (workArea.right - width).coerceAtLeast(workArea.left),
        )
        val top = visible.top.coerceIn(
            workArea.top,
            (workArea.bottom - height).coerceAtLeast(workArea.top),
        )
        return Rect(left, top, left + width, top + height)
    }

    private fun clampAllocationToVisible(allocation: Rect, workArea: Rect): Rect {
        val visible = visibleBounds(allocation)
        val width = visible.width().coerceAtMost(workArea.width())
        val height = visible.height().coerceAtMost(workArea.height())
        val left = visible.left.coerceIn(
            workArea.left,
            (workArea.right - width).coerceAtLeast(workArea.left),
        )
        val top = visible.top.coerceIn(
            workArea.top,
            (workArea.bottom - height).coerceAtLeast(workArea.top),
        )
        val shifted = Rect(allocation)
        shifted.offset(left - visible.left, top - visible.top)
        return shifted
    }

    private fun closeFreeformWindow() {
        val activity = freeformActivityRef?.get()
        if (activity == null || activity.isFinishing) {
            Toast.makeText(
                appContext,
                appContext.getString(R.string.mini_control_close_failed),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        mainHandler.post { activity.finishAndRemoveTask() }
    }

    private fun stopActiveSession() {
        val serverId = activeServerId
        val sessionId = activeSessionId
        if (sessionId.isBlank()) return
        scope.launch {
            val config = activeConfig ?: serverRepository.getServer(serverId) ?: return@launch
            val directory = eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.directory
            runCatching {
                api.abortSession(
                    conn = ServerConnection.from(
                        url = config.url,
                        username = config.username,
                        password = config.password?.takeIf { it.isNotBlank() },
                    ),
                    sessionId = sessionId,
                    directory = directory,
                )
            }.onFailure { Log.w("MiniWindow", "Stop failed", it) }
        }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MiniWindowEntryPoint {
    fun miniWindowController(): MiniWindowController
}

fun Context.miniWindowController(): MiniWindowController {
    return EntryPointAccessors.fromApplication(
        applicationContext,
        MiniWindowEntryPoint::class.java,
    ).miniWindowController()
}
