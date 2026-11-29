package dev.minios.ocremote.ui.mini

/** One immutable snapshot for every mini-window surface (PiP or overlay). */
data class MiniSessionUiState(
    val serverId: String = "",
    val sessionId: String = "",
    val title: String = "",
    val phase: MiniSessionPhase = MiniSessionPhase.Idle,
    val waiting: Boolean = false,
    val error: String? = null,
    val toolName: String? = null,
    val toolTitle: String? = null,
    val text: String? = null,
    val startedAt: Long? = null,
    val flash: MiniFlash? = null,
    val flashNonce: Long = 0L,
) {
    val isBusy: Boolean
        get() = phase == MiniSessionPhase.Running || phase == MiniSessionPhase.Retrying
}

enum class MiniSessionPhase {
    Idle,
    Running,
    Retrying,
    Failed,
}

/** Transient one-shot event; surfaces animate it and do not persist it. */
sealed interface MiniFlash {
    data object Done : MiniFlash
    data object Error : MiniFlash
}
