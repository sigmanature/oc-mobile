package dev.minios.ocremote.ui.mini

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import dev.minios.ocremote.R

enum class FreeformPreset {
    Small,
    Medium,
    Large,
    TopLeft,
    TopRight,
    BottomLeft,
    BottomRight,
}

@Composable
internal fun FreeformControlBar(
    onDragStart: () -> Unit,
    onDrag: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onResizeStart: () -> Unit,
    onResize: (Float, Float) -> Unit,
    onResizeEnd: () -> Unit,
    onPreset: (FreeformPreset) -> Unit,
    onMaximize: () -> Unit,
    onClose: () -> Unit,
) {
    val resizeDescription = stringResource(R.string.mini_control_resize)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { onDragStart() },
                            onDragEnd = onDragEnd,
                            onDragCancel = onDragEnd,
                        ) { change, dragAmount ->
                            change.consume()
                            onDrag(dragAmount.x, dragAmount.y)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("⠿", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            CompactButton("S", stringResource(R.string.mini_control_small)) {
                onPreset(FreeformPreset.Small)
            }
            CompactButton("M", stringResource(R.string.mini_control_medium)) {
                onPreset(FreeformPreset.Medium)
            }
            CompactButton("L", stringResource(R.string.mini_control_large)) {
                onPreset(FreeformPreset.Large)
            }
            CompactButton("↖", stringResource(R.string.mini_control_top_left)) {
                onPreset(FreeformPreset.TopLeft)
            }
            CompactButton("↗", stringResource(R.string.mini_control_top_right)) {
                onPreset(FreeformPreset.TopRight)
            }
            CompactButton("↙", stringResource(R.string.mini_control_bottom_left)) {
                onPreset(FreeformPreset.BottomLeft)
            }
            CompactButton("↘", stringResource(R.string.mini_control_bottom_right)) {
                onPreset(FreeformPreset.BottomRight)
            }

            // Resize uses the same preview-then-commit flow as moving: dragging
            // only updates an outline, so the ChatScreen is not relaid out for
            // every pointer event.
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .semantics { contentDescription = resizeDescription }
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { onResizeStart() },
                            onDragEnd = onResizeEnd,
                            onDragCancel = onResizeEnd,
                        ) { change, dragAmount ->
                            change.consume()
                            onResize(dragAmount.x, dragAmount.y)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("⤡", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            CompactButton("⛶", stringResource(R.string.mini_control_maximize)) {
                onMaximize()
            }

            IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                Icon(
                    Lucide.X,
                    contentDescription = stringResource(R.string.mini_control_close),
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
private fun CompactButton(label: String, description: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier
            .size(30.dp)
            .semantics { contentDescription = description },
        contentPadding = PaddingValues(0.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
