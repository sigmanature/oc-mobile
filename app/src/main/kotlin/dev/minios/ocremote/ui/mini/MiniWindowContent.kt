package dev.minios.ocremote.ui.mini

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import dev.minios.ocremote.R
import kotlinx.coroutines.delay

/**
 * Floating-window content. Compact is the default; tapping it expands in place
 * without leaving the app underneath. PiP has its own full-screen layout.
 */
@Composable
internal fun MiniWindowContent(
    state: MiniSessionUiState,
    expanded: Boolean,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onStop: () -> Unit,
    onOpen: () -> Unit,
    onOpenSmallWindow: () -> Unit,
    onClose: () -> Unit,
    onDrag: (Float, Float) -> Unit,
) {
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
        MiniFlash.Done -> MiniDoneGreen
        MiniFlash.Error -> MiniErrorRed
        null -> Color.Transparent
    }
    val shape = RoundedCornerShape(18.dp)
    val elapsed = if (state.isBusy) {
        state.startedAt?.let { formatMiniElapsed((now - it).coerceAtLeast(0L)) }
    } else {
        null
    }

    val dragModifier = Modifier.pointerInput(Unit) {
        detectDragGestures { change, dragAmount ->
            change.consume()
            onDrag(dragAmount.x, dragAmount.y)
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (activeFlash != null) 3.dp else 1.dp,
                color = if (activeFlash != null) flashColor.copy(alpha = glow.value)
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                shape = shape,
            )
            .then(if (expanded) Modifier else Modifier.clickable(onClick = onOpenSmallWindow))
            .then(dragModifier),
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 8.dp,
        tonalElevation = 3.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(flashColor.copy(alpha = 0.22f * glow.value), shape)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(miniStatusColor(state), CircleShape)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = miniStatusLabel(state),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = miniStatusColor(state),
                    )
                    Spacer(Modifier.weight(1f))
                    if (elapsed != null) {
                        Text(
                            text = elapsed,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    if (!expanded) {
                        IconButton(onClick = onExpand, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Lucide.ChevronDown,
                                contentDescription = stringResource(R.string.mini_expand),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                        Icon(
                            Lucide.X,
                            contentDescription = stringResource(R.string.mini_close),
                            modifier = Modifier.size(16.dp),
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
                    text = miniDetailText(state),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                )

                if (state.isBusy) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 1.dp),
                        color = MiniDoneGreen,
                        trackColor = MiniDoneGreen.copy(alpha = 0.18f),
                    )
                }

                if (expanded) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = onStop,
                            enabled = state.isBusy || state.waiting,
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = onOpenSmallWindow) {
                            Text(stringResource(R.string.mini_system_window))
                        }
                        TextButton(onClick = onCollapse) {
                            Text(stringResource(R.string.mini_collapse))
                        }
                    }
                }
            }
        }
    }
}
