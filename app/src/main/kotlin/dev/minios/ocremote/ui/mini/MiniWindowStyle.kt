package dev.minios.ocremote.ui.mini

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import dev.minios.ocremote.R

internal val MiniDoneGreen = Color(0xFF34C759)
internal val MiniErrorRed = Color(0xFFFF3B30)
internal val MiniWaitingAmber = Color(0xFFFFB300)

@Composable
internal fun miniStatusLabel(state: MiniSessionUiState): String = when {
    state.waiting -> stringResource(R.string.mini_status_waiting)
    state.phase == MiniSessionPhase.Retrying -> stringResource(R.string.mini_status_retrying)
    state.isBusy -> stringResource(R.string.mini_status_running)
    state.phase == MiniSessionPhase.Failed -> stringResource(R.string.mini_status_failed)
    else -> stringResource(R.string.mini_status_idle)
}

@Composable
internal fun miniStatusColor(state: MiniSessionUiState): Color = when {
    state.waiting -> MiniWaitingAmber
    state.phase == MiniSessionPhase.Retrying || state.phase == MiniSessionPhase.Failed -> MiniErrorRed
    state.isBusy -> MiniDoneGreen
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun miniDetailText(state: MiniSessionUiState): String = when {
    state.waiting -> stringResource(R.string.mini_waiting_hint)
    state.toolName != null -> miniToolLine(state.toolName, state.toolTitle)
    state.isBusy -> state.text?.take(140) ?: stringResource(R.string.mini_thinking)
    state.error != null -> state.error
    else -> stringResource(R.string.mini_idle_hint)
}

internal fun miniToolLine(name: String, title: String?): String {
    return if (title.isNullOrBlank()) name else "$name · $title"
}

internal fun formatMiniElapsed(millis: Long): String {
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
