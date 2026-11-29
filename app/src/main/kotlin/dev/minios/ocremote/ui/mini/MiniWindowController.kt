package dev.minios.ocremote.ui.mini

import android.content.Context
import android.content.Intent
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
import kotlinx.coroutines.launch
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

    private var activeServerId: String = ""
    private var activeSessionId: String = ""
    private var activeConfig: ServerConfig? = null
    private var freeformLaunched = false
    private var pendingSmallWindow = false

    init {
        runCatching {
            Shizuku.addRequestPermissionResultListener { _, grantResult ->
                if (pendingSmallWindow &&
                    grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    pendingSmallWindow = false
                    mainHandler.post { openInSystemSmallWindow() }
                } else if (grantResult != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    pendingSmallWindow = false
                }
            }
        }
    }

    fun attach(context: Context) {
        host.attach(context)
    }

    fun detach() {
        host.detach()
        activeConfig = null
        freeformLaunched = false
        pendingSmallWindow = false
    }

    /**
     * Called by MainActivity.onDestroy when the freeform window is closed, so
     * the compact status card can return without the user reopening the chat.
     */
    fun onFreeformActivityDestroyed() {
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
                SmallWindowLaunchResult.Success -> {
                    freeformLaunched = true
                    hide()
                }
                SmallWindowLaunchResult.NotRunning -> {
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.mini_shizuku_not_running),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                SmallWindowLaunchResult.NoPermission -> {
                    pendingSmallWindow = true
                    ShizukuShell.requestPermission()
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.mini_shizuku_no_permission),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                is SmallWindowLaunchResult.Failed -> {
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.mini_shizuku_failed, result.message),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }, 80L)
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
