package dev.minios.ocremote.ui.mini

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.service.OpenCodeConnectionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "MiniSessionStop"

/**
 * Stops a session from the PiP action menu. A PendingIntent must target a
 * component; the activity itself cannot be targeted without bringing it to the
 * foreground first, so this receiver performs the abort in the background.
 */
@AndroidEntryPoint
class MiniSessionStopReceiver : BroadcastReceiver() {

    @Inject lateinit var api: OpenCodeApi
    @Inject lateinit var serverRepository: ServerRepository
    @Inject lateinit var eventReducer: EventReducer

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP) return

        val serverId = intent.getStringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID).orEmpty()
        val sessionId = intent.getStringExtra(OpenCodeConnectionService.EXTRA_SESSION_ID).orEmpty()
        if (sessionId.isBlank()) return

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val config = serverRepository.getServer(serverId) ?: return@launch
                val directory = eventReducer.sessions.value
                    .firstOrNull { it.id == sessionId }
                    ?.directory
                api.abortSession(
                    conn = ServerConnection.from(
                        url = config.url,
                        username = config.username,
                        password = config.password?.takeIf { it.isNotBlank() },
                    ),
                    sessionId = sessionId,
                    directory = directory,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop session $sessionId", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_STOP = "dev.minios.ocremote.MINI_STOP"
    }
}
