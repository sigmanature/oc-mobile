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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.service.OpenCodeConnectionService
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "MiniSession"
private val DoneGreen = Color(0xFF34C759)
private val ErrorRed = Color(0xFFFF3B30)
private val WaitingAmber = Color(0xFFFFB300)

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
    @Inject lateinit var monitor: MiniSessionMonitor
    @Inject lateinit var serverRepository: ServerRepository
    @Inject lateinit var api: OpenCodeApi

    private var serverId: String = ""
    private var sessionId: String = ""
    private var serverConfig: ServerConfig? = null
    private var pipEntered = false
    private var inPip by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        serverId = intent.getStringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID).orEmpty()
        sessionId = intent.getStringExtra(OpenCodeConnectionService.EXTRA_SESSION_ID).orEmpty()
        if (sessionId.isBlank()) {
            finish()
            return
        }
        monitor.select(serverId, sessionId)

        setContent {
            val state by monitor.state.collectAsState()

            OpenCodeTheme {
                MiniSessionContent(
                    state = state,
                    inPip = inPip,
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

        if (!pipEntered && !isInPictureInPictureMode) {
            pipEntered = true
            updatePipParams()
            // Entering during onResume can be ignored while the activity is
            // still drawing (especially when the IME is open). Hide the IME,
            // wait for the first frame, then retry if the system says no.
            hideIme()
            window.decorView.postDelayed({
                tryEnterPip(attempt = 0)
            }, 250L)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val nextServerId = intent.getStringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID).orEmpty()
        val nextSessionId = intent.getStringExtra(OpenCodeConnectionService.EXTRA_SESSION_ID).orEmpty()
        if (nextSessionId.isBlank()) {
            finish()
            return
        }

        // singleTask reuses this Activity after PiP is closed; reset the
        // one-shot entry guard and point the shared monitor at the new session.
        serverId = nextServerId
        sessionId = nextSessionId
        monitor.select(serverId, sessionId)
        pipEntered = false
        updatePipParams()
        lifecycleScope.launch {
            serverConfig = serverRepository.getServer(serverId)
            updatePipParams()
        }

        if (!isInPictureInPictureMode) {
            hideIme()
            window.decorView.postDelayed({ tryEnterPip(attempt = 0) }, 150L)
        }
    }

    private fun hideIme() {
        runCatching {
            WindowCompat.getInsetsController(window, window.decorView)
                .hide(WindowInsetsCompat.Type.ime())
        }
    }

    private fun tryEnterPip(attempt: Int) {
        if (isFinishing || isDestroyed || isInPictureInPictureMode) return
        hideIme()
        if (enterPip()) {
            Log.d(TAG, "PiP entry accepted (attempt ${attempt + 1})")
            return
        }
        if (attempt < 3) {
            window.decorView.postDelayed({ tryEnterPip(attempt + 1) }, 300L)
        } else {
            Log.w(TAG, "Unable to enter PiP after retries")
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        Log.d(TAG, "PiP mode changed: inPip=$isInPictureInPictureMode")
        inPip = isInPictureInPictureMode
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

    private fun enterPip(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || isInPictureInPictureMode) return false
        return runCatching { enterPictureInPictureMode(buildPipParams()) }
            .onFailure { Log.w(TAG, "Unable to enter PiP", it) }
            .getOrDefault(false)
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
    state: MiniSessionUiState,
    inPip: Boolean,
    onStop: () -> Unit,
    onOpen: () -> Unit,
) {
    val isBusy = state.isBusy
    val statusLabel = when {
        state.waiting -> stringResource(R.string.mini_status_waiting)
        state.phase == MiniSessionPhase.Retrying -> stringResource(R.string.mini_status_retrying)
        isBusy -> stringResource(R.string.mini_status_running)
        state.phase == MiniSessionPhase.Failed -> stringResource(R.string.mini_status_failed)
        else -> stringResource(R.string.mini_status_idle)
    }
    val statusColor = when {
        state.waiting -> WaitingAmber
        state.phase == MiniSessionPhase.Retrying || state.phase == MiniSessionPhase.Failed -> ErrorRed
        isBusy -> DoneGreen
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    var activeFlash by remember { mutableStateOf<MiniFlash?>(null) }
    val glow = remember { Animatable(0f) }
    LaunchedEffect(state.flashNonce) {
        if (state.flashNonce == 0L) return@LaunchedEffect
        activeFlash = state.flash
        repeat(3) {
            glow.animateTo(1f, tween(160))
            glow.animateTo(0f, tween(160))
        }
        activeFlash = null
    }

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.isBusy, state.startedAt) {
        if (state.isBusy && state.startedAt != null) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1000)
            }
        }
    }

    val flashColor = when (activeFlash) {
        MiniFlash.Done -> DoneGreen
        MiniFlash.Error -> ErrorRed
        null -> Color.Transparent
    }
    val shape = RoundedCornerShape(if (inPip) 18.dp else 0.dp)
    val elapsed = if (isBusy) {
        state.startedAt?.let { formatElapsed((now - it).coerceAtLeast(0L)) }
    } else {
        null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface, shape)
            .border(
                width = if (activeFlash != null) 3.dp else 1.dp,
                color = if (activeFlash != null) flashColor.copy(alpha = glow.value)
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
                text = state.title.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.mini_untitled_session),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                text = when {
                    state.waiting -> stringResource(R.string.mini_waiting_hint)
                    state.toolName != null -> toolLine(state.toolName, state.toolTitle)
                    isBusy -> state.text?.take(140) ?: stringResource(R.string.mini_thinking)
                    state.error != null -> state.error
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
                        enabled = isBusy || state.waiting,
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

private fun toolLine(name: String, title: String?): String {
    return if (title.isNullOrBlank()) name else "$name · $title"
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
