package dev.minios.ocremote.ui.mini

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
        onPreset = ::applyFreeformPreset,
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
    private var freeformDragBase: Rect? = null
    private var freeformDragPending: Rect? = null
    private var freeformDragDx: Float = 0f
    private var freeformDragDy: Float = 0f
    private var freeformActivityRef: WeakReference<Activity>? = null

    init {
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
    }

    fun attach(context: Context) {
        host.attach(context)
    }

    fun detach() {
        host.detach()
        freeformControlHost.hide()
        activeConfig = null
        freeformLaunched = false
        pendingSmallWindow = false
        pendingSmallWindowAfterShizuku = false
        freeformTaskId = null
        freeformBounds = null
        resetFreeformDragState()
        freeformActivityRef = null
    }

    fun registerFreeformActivity(activity: Activity) {
        freeformActivityRef = WeakReference(activity)
    }

    /**
     * Called by MainActivity.onDestroy when the freeform window is closed, so
     * the compact status card can return without the user reopening the chat.
     */
    fun onFreeformActivityDestroyed() {
        freeformControlHost.hide()
        freeformTaskId = null
        freeformBounds = null
        resetFreeformDragState()
        freeformActivityRef = null
        if (!freeformLaunched) return
        freeformLaunched = false
        mainHandler.postDelayed({
            if (activeSessionId.isNotBlank() && host.isAttached() && !host.isVisible()) {
                host.show()
            }
        }, 300L)
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun show(serverId: String, sessionId: String): MiniWindowShowResult {
        if (sessionId.isBlank()) return MiniWindowShowResult.NotAttached
        if (!canDrawOverlays()) {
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

        if (host.isVisible()) {
            host.setExpanded(true)
        } else {
            host.show()
        }
        return MiniWindowShowResult.Shown
    }

    fun hide() {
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
                    Log.i(
                        "MiniWindow",
                        "freeform launched task=${result.taskId} alloc=$bounds " +
                            "visible=${visibleBounds(bounds)}",
                    )
                    hide()
                    freeformControlHost.show(visibleBounds(bounds))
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

    private fun beginFreeformDrag() {
        val base = freeformBounds ?: defaultFreeformBounds(appContext)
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
        requestFreeformBounds(pending)
        freeformControlHost.anchorTo(visibleBounds(pending))
    }

    private fun applyFreeformPreset(preset: FreeformPreset) {
        val workArea = realDisplayWorkArea(appContext)
        val current = freeformBounds ?: defaultFreeformBounds(appContext)
        val density = appContext.resources.displayMetrics.density
        val margin = (12 * density).toInt()
        val scale = freeformContentScale()
        var width = current.width()
        var height = current.height()
        var left = current.left
        var top = current.top

        // Size presets operate on the task bounds; corner presets position the
        // window that is actually visible, which is scaled inside those bounds.
        val visibleWidth = (width * scale).toInt().coerceAtMost(workArea.width())
        val visibleHeight = (height * scale).toInt().coerceAtMost(workArea.height())

        when (preset) {
            FreeformPreset.Small -> {
                width = (workArea.width() * 0.60f).toInt()
                height = (workArea.height() * 0.45f).toInt()
            }
            FreeformPreset.Medium -> {
                width = (workArea.width() * 0.75f).toInt()
                height = (workArea.height() * 0.60f).toInt()
            }
            FreeformPreset.Large -> {
                width = (workArea.width() * 0.88f).toInt()
                height = (workArea.height() * 0.75f).toInt()
            }
            FreeformPreset.TopLeft -> {
                left = workArea.left + margin
                top = workArea.top + margin
            }
            FreeformPreset.TopRight -> {
                left = workArea.right - margin - visibleWidth
                top = workArea.top + margin
            }
            FreeformPreset.BottomLeft -> {
                left = workArea.left + margin
                top = workArea.bottom - margin - visibleHeight
            }
            FreeformPreset.BottomRight -> {
                left = workArea.right - margin - visibleWidth
                top = workArea.bottom - margin - visibleHeight
            }
        }

        val target = clampAllocationToVisible(
            Rect(left, top, left + width, top + height),
            workArea,
        )
        Log.i(
            "MiniWindow",
            "preset=$preset area=$workArea alloc=$target visible=${visibleBounds(target)} " +
                "scale=$scale task=$freeformTaskId",
        )
        requestFreeformBounds(target)
        freeformControlHost.anchorTo(visibleBounds(target))
    }

    private fun requestFreeformBounds(bounds: Rect) {
        freeformBounds = bounds
        if (freeformTaskId != null) resizeChannel.trySend(bounds)
    }

    private fun visibleBounds(allocation: Rect): Rect {
        val scale = freeformContentScale()
        return Rect(
            allocation.left,
            allocation.top,
            allocation.left + (allocation.width() * scale).toInt().coerceAtLeast(1),
            allocation.top + (allocation.height() * scale).toInt().coerceAtLeast(1),
        )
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
