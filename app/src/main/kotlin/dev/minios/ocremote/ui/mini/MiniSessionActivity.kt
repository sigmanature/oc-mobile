package dev.minios.ocremote.ui.mini

import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.PendingInteraction
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.ToolState
import dev.minios.ocremote.service.OpenCodeConnectionService
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "MiniSession"
private val DoneGreen = Color(0xFF34C759)
private val ErrorRed = Color(0xFFFF3B30)
private val WaitingAmber = Color(0xFFFFB300)

private enum class FlashKind { Done, Error }

/**
 * A tiny PiP window that mirrors the live state of one chat session.
 *
 * It reads the same in-process EventReducer as the chat screen, so it does not
 * open another SSE connection or duplicate network work. The window shrinks to
 * PiP as soon as it is resumed and flashes when a running turn ends.
 */
@AndroidEntryPoint
class MiniSessionActivity : ComponentActivity() {

    @Inject lateinit var eventReducer: EventReducer
    @Inject lateinit var serverRepository: ServerRepository
    @Inject lateinit var api: OpenCodeApi

    private var serverId: String = ""
    private var sessionId: String = ""
    private var serverConfig: ServerConfig? = null
    private var pipEntered = false
    private var wasInPip = false
    private var stopping = false
    private var inPip by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        serverId = intent.getStringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID).orEmpty()
        sessionId = intent.getStringExtra(OpenCodeConnectionService.EXTRA_SESSION_ID).orEmpty()
        if (sessionId.isBlank()) {
            finish()
            return
        }

        setContent {
            val sessions by eventReducer.sessions.collectAsState()
            val statuses by eventReducer.sessionStatuses.collectAsState()
            val messages by eventReducer.messages.collectAsState()
            val parts by eventReducer.parts.collectAsState()
            val pending by eventReducer.pendingInteractions.collectAsState()

            OpenCodeTheme {
                MiniSessionContent(
                    sessionId = sessionId,
                    inPip = inPip,
                    sessions = sessions,
                    statuses = statuses,
                    messages = messages,
                    parts = parts,
                    pending = pending,
                    onStop = ::stopSession,
                    onOpen = ::openChat,
                )
            }
        }

        lifecycleScope.launch {
            serverConfig = serverRepository.getServer(serverId)
            updatePipParams()
        }
    }

    override fun onResume() {
        super.onResume()
        stopping = false
        if (!pipEntered && !isInPictureInPictureMode) {
            pipEntered = true
            updatePipParams()
            // Entering during onResume can be ignored while the activity is
            // still drawing (especially when the IME is open). Wait for the
            // first frame, then shrink.
            window.decorView.postDelayed({
                if (!isFinishing && !isInPictureInPictureMode) enterPip()
            }, 250L)
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)

        // PiP intercepts the first tap to show its system menu, so the app
        // cannot turn a single tap into "open chat". The best available
        // shortcut is to treat the system expand action (double tap / the
        // fullscreen button) as "go back to the conversation" instead of
        // showing the full-screen mini layout and requiring another tap.
        if (wasInPip && !isInPictureInPictureMode) {
            window.decorView.postDelayed({
                // Closing the PiP window also leaves PiP; only navigate when
                // the activity is still the resumed one.
                if (!isFinishing && !isDestroyed && !stopping &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                ) {
                    openChat()
                }
            }, 120L)
        }

        wasInPip = isInPictureInPictureMode
        inPip = isInPictureInPictureMode
    }

    override fun onStop() {
        stopping = true
        super.onStop()
    }

    private fun buildPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(listOf(stopRemoteAction()))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setSeamlessResizeEnabled(true)
            builder.setAutoEnterEnabled(true)
        }
        return builder.build()
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching { setPictureInPictureParams(buildPipParams()) }
            .onFailure { Log.w(TAG, "Unable to update PiP params", it) }
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || isInPictureInPictureMode) return
        runCatching { enterPictureInPictureMode(buildPipParams()) }
            .onFailure { Log.w(TAG, "Unable to enter PiP", it) }
    }

    private fun stopRemoteAction(): RemoteAction {
        val intent = Intent(this, MiniSessionStopReceiver::class.java).apply {
            action = MiniSessionStopReceiver.ACTION_STOP
            putExtra(OpenCodeConnectionService.EXTRA_SERVER_ID, serverId)
            putExtra(OpenCodeConnectionService.EXTRA_SESSION_ID, sessionId)
        }
        val pendingIntent = android.app.PendingIntent.getBroadcast(
            this,
            1001,
            intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        return RemoteAction(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause),
            getString(R.string.chat_stop),
            getString(R.string.chat_stop),
            pendingIntent,
        )
    }

    private fun stopSession() {
        lifecycleScope.launch {
            val config = serverConfig ?: serverRepository.getServer(serverId) ?: return@launch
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
            }.onFailure { Log.w(TAG, "Stop failed", it) }
        }
    }

    private fun openChat() {
        val config = serverConfig
        val intent = Intent(this, MainActivity::class.java).apply {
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
        startActivity(intent)
        finish()
    }
}

@Composable
private fun MiniSessionContent(
    sessionId: String,
    inPip: Boolean,
    sessions: List<Session>,
    statuses: Map<String, SessionStatus>,
    messages: Map<String, List<Message>>,
    parts: Map<String, List<Part>>,
    pending: List<PendingInteraction>,
    onStop: () -> Unit,
    onOpen: () -> Unit,
) {
    val session = remember(sessions, sessionId) { sessions.firstOrNull { it.id == sessionId } }
    val status = statuses[sessionId]
    val isBusy = status is SessionStatus.Busy || status is SessionStatus.Retry
    val waiting = pending.any { it.sessionId == sessionId }
    val error = remember(messages, sessionId) {
        messages[sessionId]
            .orEmpty()
            .asReversed()
            .firstOrNull { it is Message.Assistant }
            ?.let { it as Message.Assistant }
            ?.error
    }
    val sessionParts = remember(messages, parts, sessionId) {
        val assistant = messages[sessionId]
            .orEmpty()
            .asReversed()
            .firstOrNull { it is Message.Assistant }
            ?: return@remember emptyList()
        parts[assistant.id].orEmpty()
    }
    val activeTool = remember(sessionParts) {
        sessionParts
            .filterIsInstance<Part.Tool>()
            .lastOrNull { it.state is ToolState.Running || it.state is ToolState.Pending }
    }
    val lastText = remember(sessionParts) {
        sessionParts
            .filterIsInstance<Part.Text>()
            .lastOrNull()
            ?.text
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    val statusLabel = when {
        waiting -> stringResource(R.string.mini_status_waiting)
        status is SessionStatus.Retry -> stringResource(R.string.mini_status_retrying)
        isBusy -> stringResource(R.string.mini_status_running)
        error != null -> stringResource(R.string.mini_status_failed)
        else -> stringResource(R.string.mini_status_idle)
    }
    val statusColor = when {
        waiting -> WaitingAmber
        status is SessionStatus.Retry || error != null -> ErrorRed
        isBusy -> DoneGreen
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    // Flash only on a running -> stopped transition, not on first composition.
    var flashKind by remember { mutableStateOf<FlashKind?>(null) }
    var flashNonce by remember { mutableIntStateOf(0) }
    var wasBusy by remember { mutableStateOf(isBusy) }
    LaunchedEffect(isBusy) {
        if (wasBusy && !isBusy && !waiting) {
            flashKind = if (error != null) FlashKind.Error else FlashKind.Done
            flashNonce++
        }
        wasBusy = isBusy
    }
    val glow = remember { Animatable(0f) }
    LaunchedEffect(flashNonce) {
        if (flashNonce == 0) return@LaunchedEffect
        repeat(3) {
            glow.animateTo(1f, tween(160))
            glow.animateTo(0f, tween(160))
        }
        flashKind = null
    }

    var busyStartedAt by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(isBusy) {
        if (isBusy) {
            if (busyStartedAt == 0L) busyStartedAt = System.currentTimeMillis()
            while (true) {
                now = System.currentTimeMillis()
                delay(1000)
            }
        } else {
            busyStartedAt = 0L
        }
    }

    val flashColor = when (flashKind) {
        FlashKind.Done -> DoneGreen
        FlashKind.Error -> ErrorRed
        null -> Color.Transparent
    }
    val shape = RoundedCornerShape(if (inPip) 18.dp else 0.dp)
    val runningToolStartedAt = (activeTool?.state as? ToolState.Running)?.time?.start
    val elapsedBase = runningToolStartedAt ?: busyStartedAt
    val elapsed = if (isBusy && elapsedBase > 0L) {
        formatElapsed((now - elapsedBase).coerceAtLeast(0L))
    } else null

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface, shape)
            .border(
                width = if (flashKind != null) 3.dp else 1.dp,
                color = if (flashKind != null) flashColor.copy(alpha = glow.value)
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                shape = shape,
            )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(flashColor.copy(alpha = 0.22f * glow.value), shape)
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(if (inPip) Modifier else Modifier.safeDrawingPadding())
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(statusColor, CircleShape)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = statusLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor,
                )
                Spacer(Modifier.weight(1f))
                if (elapsed != null) {
                    Text(
                        text = elapsed,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Text(
                text = session?.title?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.mini_untitled_session),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                text = when {
                    waiting -> stringResource(R.string.mini_waiting_hint)
                    activeTool != null -> toolLine(activeTool)
                    isBusy -> lastText?.take(140) ?: stringResource(R.string.mini_thinking)
                    error != null -> error.message
                    else -> stringResource(R.string.mini_idle_hint)
                },
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (inPip) 2 else 4,
                overflow = TextOverflow.Ellipsis,
            )

            if (inPip) {
                if (isBusy) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 1.dp),
                        color = DoneGreen,
                        trackColor = DoneGreen.copy(alpha = 0.18f),
                    )
                }
            } else {
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onStop,
                        enabled = isBusy || waiting,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.chat_stop))
                    }
                    OutlinedButton(
                        onClick = onOpen,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.mini_open_session))
                    }
                }
            }
        }
    }
}

private fun toolLine(tool: Part.Tool): String {
    val title = when (val state = tool.state) {
        is ToolState.Running -> state.title
        is ToolState.Completed -> state.title
        else -> null
    }
    return if (title.isNullOrBlank()) tool.tool else "${tool.tool} · $title"
}

private fun formatElapsed(millis: Long): String {
    val totalSeconds = millis / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return if (minutes >= 60) {
        val hours = minutes / 60
        "%d:%02d:%02d".format(hours, minutes % 60, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}
