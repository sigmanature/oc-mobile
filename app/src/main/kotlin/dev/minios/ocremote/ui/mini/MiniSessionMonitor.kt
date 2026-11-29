package dev.minios.ocremote.ui.mini

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.PendingInteraction
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.ToolState
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

private data class ActiveMiniSession(
    val serverId: String,
    val sessionId: String,
)

private data class FlashState(
    val kind: MiniFlash? = null,
    val nonce: Long = 0L,
)

/**
 * Single source of truth for every mini-window surface.
 *
 * PiP and the upcoming overlay both consume this, so status/tool/elapsed/flash
 * logic is never duplicated. It is UI-agnostic apart from the label-free state.
 */
@Singleton
class MiniSessionMonitor @Inject constructor(
    private val eventReducer: EventReducer,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val active = MutableStateFlow<ActiveMiniSession?>(null)
    private val flashState = MutableStateFlow(FlashState())

    private var lastKey: String? = null
    private var wasBusy = false
    private var busyStartedAt = 0L

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<MiniSessionUiState> = active
        .flatMapLatest { session ->
            if (session == null) {
                flowOf(MiniSessionUiState())
            } else {
                combine(
                    eventReducer.sessions,
                    eventReducer.sessionStatuses,
                    eventReducer.messages,
                    eventReducer.parts,
                    eventReducer.pendingInteractions,
                ) { sessions, statuses, messages, parts, pending ->
                    buildState(session, sessions, statuses, messages, parts, pending)
                }.distinctUntilChanged()
            }
        }
        .onEach(::trackTransition)
        .combine(flashState) { current, flash ->
            current.copy(flash = flash.kind, flashNonce = flash.nonce)
        }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), MiniSessionUiState())

    fun select(serverId: String, sessionId: String) {
        val next = ActiveMiniSession(serverId, sessionId)
        if (active.value == next) return
        active.value = next
        lastKey = null
        wasBusy = false
        busyStartedAt = 0L
        flashState.value = FlashState()
    }

    fun clear() {
        active.value = null
        lastKey = null
        wasBusy = false
        busyStartedAt = 0L
        flashState.value = FlashState()
    }

    private fun buildState(
        active: ActiveMiniSession,
        sessions: List<Session>,
        statuses: Map<String, SessionStatus>,
        messages: Map<String, List<Message>>,
        parts: Map<String, List<Part>>,
        pending: List<PendingInteraction>,
    ): MiniSessionUiState {
        val sessionId = active.sessionId
        val session = sessions.firstOrNull { it.id == sessionId }
        val status = statuses[sessionId]
        val isBusy = status is SessionStatus.Busy || status is SessionStatus.Retry
        val waiting = pending.any { it.sessionId == sessionId }

        val lastAssistant = messages[sessionId]
            .orEmpty()
            .asReversed()
            .firstOrNull { it is Message.Assistant } as? Message.Assistant
        val sessionParts = lastAssistant?.let { parts[it.id] }.orEmpty()
        val activeTool = sessionParts
            .filterIsInstance<Part.Tool>()
            .lastOrNull { it.state is ToolState.Running || it.state is ToolState.Pending }
        val lastText = sessionParts
            .filterIsInstance<Part.Text>()
            .lastOrNull()
            ?.text
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(300)
        val error = lastAssistant?.error?.message?.takeIf { it.isNotBlank() }

        val phase = when {
            status is SessionStatus.Retry -> MiniSessionPhase.Retrying
            isBusy -> MiniSessionPhase.Running
            error != null -> MiniSessionPhase.Failed
            else -> MiniSessionPhase.Idle
        }
        val toolStartedAt = (activeTool?.state as? ToolState.Running)?.time?.start
        val startedAt = if (isBusy) {
            toolStartedAt ?: busyStartedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        } else {
            null
        }
        val toolTitle = when (val toolState = activeTool?.state) {
            is ToolState.Running -> toolState.title
            else -> null
        }

        return MiniSessionUiState(
            serverId = active.serverId,
            sessionId = sessionId,
            title = session?.title?.takeIf { it.isNotBlank() }.orEmpty(),
            phase = phase,
            waiting = waiting,
            error = error,
            toolName = activeTool?.tool,
            toolTitle = toolTitle,
            text = lastText,
            startedAt = startedAt,
        )
    }

    private fun trackTransition(state: MiniSessionUiState) {
        val key = state.serverId + "\u0000" + state.sessionId
        if (key != lastKey) {
            lastKey = key
            wasBusy = false
            busyStartedAt = 0L
        }

        if (state.isBusy) {
            if (!wasBusy) {
                busyStartedAt = state.startedAt ?: System.currentTimeMillis()
                wasBusy = true
            }
            return
        }

        if (wasBusy && !state.waiting) {
            val kind = if (state.phase == MiniSessionPhase.Failed) MiniFlash.Error else MiniFlash.Done
            Log.d("MiniMonitor", "flash emitted: $kind session=${state.sessionId}")
            flashState.value = FlashState(
                kind = kind,
                nonce = flashState.value.nonce + 1L,
            )
        }
        wasBusy = false
        busyStartedAt = 0L
    }
}
