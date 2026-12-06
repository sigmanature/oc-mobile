package dev.minios.ocremote.ui.mini

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which mini-window surface is currently responsible for the session.
 *
 * The controller owns the overlay card and the Shizuku freeform window, while
 * PiP is an Activity with its own lifecycle. This state is the single source of
 * truth they share: a surface is only allowed to stay visible while it owns the
 * current token. When another surface takes over, the old surface finishes
 * itself instead of being finished by the controller.
 *
 * This is presentation state only. Session data still lives in
 * MiniSessionMonitor and freeform geometry still lives in MiniWindowController.
 */
enum class MiniSurface {
    None,
    Card,
    Pip,
    Freeform,
}

data class MiniPresentation(
    val surface: MiniSurface = MiniSurface.None,
    val serverId: String = "",
    val sessionId: String = "",
    val token: Long = 0L,
)

@Singleton
class MiniPresentationCoordinator @Inject constructor() {
    private val counter = AtomicLong(0L)
    private val _state = MutableStateFlow(MiniPresentation())
    val state: StateFlow<MiniPresentation> = _state.asStateFlow()

    @Synchronized
    fun request(
        surface: MiniSurface,
        serverId: String,
        sessionId: String,
    ): MiniPresentation {
        val next = MiniPresentation(
            surface = surface,
            serverId = serverId,
            sessionId = sessionId,
            token = counter.incrementAndGet(),
        )
        _state.value = next
        return next
    }

    /** Called by a surface when it goes away; only clears its own generation. */
    @Synchronized
    fun clearIf(token: Long, surface: MiniSurface) {
        val current = _state.value
        if (current.token == token && current.surface == surface) {
            _state.value = MiniPresentation()
        }
    }

    @Synchronized
    fun clear() {
        _state.value = MiniPresentation()
    }
}
