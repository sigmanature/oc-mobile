package dev.minios.ocremote.data.connection

import dev.minios.ocremote.data.api.ScopedSseEvent
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.SseAuthException
import dev.minios.ocremote.data.api.SseConnectionException
import dev.minios.ocremote.data.api.SseEventSource
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "ConnectionRunner"

enum class TerminalReason {
    AUTH_FAILED,
    NON_RETRYABLE,
    TIMEOUT,
}

/** Keeps the runner free of Android/AppLogger and makes it unit-testable. */
interface ConnectionLogger {
    fun info(message: String) {}
    fun warn(message: String, error: Throwable? = null) {}
    fun error(message: String, error: Throwable? = null) {}
}

private object AppLoggerConnectionLogger : ConnectionLogger {
    override fun info(message: String) {
        AppLog.i(TAG, message)
    }

    override fun warn(message: String, error: Throwable?) {
        if (error != null) AppLog.w(TAG, message, error) else AppLog.w(TAG, message)
    }

    override fun error(message: String, error: Throwable?) {
        if (error != null) AppLog.e(TAG, message, error) else AppLog.e(TAG, message)
    }
}

/**
 * Owns one server's SSE connection loop: prepare, connect, classify errors,
 * refresh credentials once on 401, back off and retry.
 *
 * It deliberately does not know about EventReducer, notifications, WakeLocks,
 * the foreground service or Android lifecycle. Those stay in the service via
 * [Callbacks].
 */
class ServerConnectionRunner(
    val connectionId: String,
    private val server: ServerConfig,
    private val initialConnection: ServerConnection,
    private val sseSource: SseEventSource,
    private val policy: ReconnectPolicy,
    private val callbacks: Callbacks,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val reconnectMode: suspend () -> ReconnectMode,
    private val logger: ConnectionLogger = AppLoggerConnectionLogger,
) {

    interface Callbacks {
        suspend fun preload(conn: ServerConnection)
        suspend fun prepare(conn: ServerConnection): ServerConnection
        suspend fun refreshCredentials(current: ServerConnection): ServerConnection?
        fun onConnecting(attempt: Int)
        fun onConnected()
        fun onDisconnected()
        fun onEvent(event: ScopedSseEvent, conn: ServerConnection)
        fun onTerminal(reason: TerminalReason)
        fun isActive(): Boolean
    }

    private var job: Job? = null

    /** Returns a lazy job; the caller should store its connection state first, then start it. */
    fun start(preload: Boolean = true): Job {
        val newJob = scope.launch(start = CoroutineStart.LAZY) {
            runLoop(preload)
        }
        job = newJob
        return newJob
    }

    fun stop() {
        job?.cancel()
    }

    private suspend fun runLoop(preload: Boolean) {
        var conn = initialConnection
        var attempt = 0
        var failureStartedAt: Long? = now()
        var preloaded = !preload

        while (currentCoroutineContext().isActive) {
            failureStartedAt?.let { failedSince ->
                if (policy.shouldGiveUp(failedSince, now())) {
                    logger.warn("[${server.displayName}] Stopping reconnect after 15 minutes without a connection")
                    callbacks.onTerminal(TerminalReason.TIMEOUT)
                    return
                }
            }
            if (!callbacks.isActive()) return

            attempt++
            logger.info("[${server.displayName}] SSE connection attempt #$attempt")
            callbacks.onConnecting(attempt)

            if (!preloaded) {
                preloaded = true
                // Pre-load once. Reconciliation refreshes state after a successful reconnect.
                try {
                    callbacks.preload(conn)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("[${server.displayName}] Failed to pre-load sessions: ${e.message}")
                }
            }

            try {
                conn = callbacks.prepare(conn)
                var connected = false

                sseSource.connectToGlobalEvents(
                    conn = conn,
                    onOpen = {
                        if (callbacks.isActive()) {
                            attempt = 0
                            failureStartedAt = null
                            if (!connected) {
                                connected = true
                                callbacks.onConnected()
                            }
                        }
                    },
                )
                    .catch { error ->
                        logger.error("[${server.displayName}] SSE stream error", error)
                        if (callbacks.isActive()) callbacks.onDisconnected()
                        throw error
                    }
                    .collect { event ->
                        if (!callbacks.isActive()) return@collect
                        if (!connected) {
                            connected = true
                            attempt = 0
                            failureStartedAt = null
                            callbacks.onConnected()
                        }
                        callbacks.onEvent(event, conn)
                    }

                // Flow completed normally (server closed the connection).
                logger.warn("[${server.displayName}] SSE stream completed")
                if (callbacks.isActive()) callbacks.onDisconnected()
            } catch (e: CancellationException) {
                logger.info("[${server.displayName}] SSE job cancelled, not reconnecting")
                throw e
            } catch (e: SseAuthException) {
                logger.error("[${server.displayName}] Authentication failed; automatic reconnect stopped", e)
                if (callbacks.isActive()) callbacks.onDisconnected()

                val refreshed = try {
                    callbacks.refreshCredentials(conn)
                } catch (refreshError: CancellationException) {
                    throw refreshError
                } catch (refreshError: Exception) {
                    logger.warn("[${server.displayName}] Credential refresh failed: ${refreshError.message}")
                    null
                }
                if (refreshed != null) {
                    conn = refreshed
                    attempt = 0
                    failureStartedAt = now()
                    logger.info("[${server.displayName}] Credentials refreshed; retrying SSE")
                    continue
                }
                callbacks.onTerminal(TerminalReason.AUTH_FAILED)
                return
            } catch (e: SseConnectionException) {
                logger.error("[${server.displayName}] SSE connection failed: ${e.message}")
                if (callbacks.isActive()) callbacks.onDisconnected()
                if (!e.retryable) {
                    callbacks.onTerminal(TerminalReason.NON_RETRYABLE)
                    return
                }
            } catch (e: Exception) {
                logger.error("[${server.displayName}] SSE connection failed: ${e.message}")
                if (callbacks.isActive()) callbacks.onDisconnected()
            }

            if (!callbacks.isActive()) return

            val failedSince = failureStartedAt ?: now().also { failureStartedAt = it }
            val delayMs = policy.nextDelayMs(
                attempt = attempt,
                mode = reconnectMode(),
            )
            logger.info("[${server.displayName}] Reconnecting in ${delayMs}ms (attempt #$attempt)")
            delay(minOf(delayMs, policy.remainingFailureBudgetMs(failedSince, now())))
        }
    }
}
