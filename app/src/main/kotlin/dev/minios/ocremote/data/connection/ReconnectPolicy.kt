package dev.minios.ocremote.data.connection

/**
 * Reconnect timing is a policy concern, deliberately kept out of the Android
 * service and out of the SSE transport. Changing backoff behaviour should not
 * require touching connection, notification or tunnel code.
 */
enum class ReconnectMode {
    AGGRESSIVE,
    NORMAL,
    CONSERVATIVE;

    companion object {
        /** Maps the persisted settings string to a mode. Unknown values use NORMAL. */
        fun fromSetting(value: String?): ReconnectMode = when (value?.lowercase()) {
            "aggressive" -> AGGRESSIVE
            "conservative" -> CONSERVATIVE
            else -> NORMAL
        }
    }
}

data class ReconnectConfig(
    val baseDelayMs: Long = 1_000L,
    val backoffFactor: Double = 2.0,
    val maxDelayMsByMode: Map<ReconnectMode, Long> = mapOf(
        ReconnectMode.AGGRESSIVE to 5_000L,
        ReconnectMode.NORMAL to 30_000L,
        ReconnectMode.CONSERVATIVE to 60_000L,
    ),
    val maxFailureDurationMs: Long = 15 * 60 * 1_000L,
) {
    init {
        require(baseDelayMs > 0) { "baseDelayMs must be positive" }
        require(backoffFactor >= 1.0) { "backoffFactor must be >= 1.0" }
        require(maxFailureDurationMs > 0) { "maxFailureDurationMs must be positive" }
    }
}

class ReconnectPolicy(
    private val config: ReconnectConfig = ReconnectConfig(),
) {
    /**
     * Delay before the next attempt. [attempt] starts at 1 for the first retry,
     * matching the existing service behaviour: 1s, 2s, 4s, ...
     */
    fun nextDelayMs(attempt: Int, mode: ReconnectMode): Long {
        val exponent = (attempt - 1).coerceAtLeast(0)
        val raw = config.baseDelayMs * Math.pow(config.backoffFactor, exponent.toDouble())
        val maxDelay = config.maxDelayMsByMode[mode] ?: config.maxDelayMsByMode.getValue(ReconnectMode.NORMAL)
        return raw.coerceAtMost(maxDelay.toDouble()).toLong().coerceAtLeast(1L)
    }

    /** Gives up after the fixed failure budget; this is intentionally not user-tunable yet. */
    fun shouldGiveUp(failedSinceMs: Long, nowMs: Long): Boolean {
        return nowMs - failedSinceMs >= config.maxFailureDurationMs
    }

    /** Never returns 0 so callers can safely use it as a delay bound. */
    fun remainingFailureBudgetMs(failedSinceMs: Long, nowMs: Long): Long {
        return (config.maxFailureDurationMs - (nowMs - failedSinceMs)).coerceAtLeast(1L)
    }
}
