package dev.minios.ocremote.data.connection

import dev.minios.ocremote.data.api.ScopedSseEvent
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.SseAuthException
import dev.minios.ocremote.data.api.SseConnectionException
import dev.minios.ocremote.data.api.SseEventSource
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerConnectionRunnerTest {

    private val server = ServerConfig(
        id = "server-1",
        url = "http://127.0.0.1:4096",
        name = "test",
    )
    private val initialConnection = ServerConnection.from("http://127.0.0.1:4096", "opencode", "secret")

    @Test
    fun `retryable failures back off and stop at the failure budget`() = runTest {
        val source = FakeSseSource { _, _ ->
            flow { throw SseConnectionException("HTTP 500", retryable = true) }
        }
        val callbacks = FakeCallbacks()
        val runner = runner(
            source = source,
            callbacks = callbacks,
            policy = ReconnectPolicy(ReconnectConfig(maxFailureDurationMs = 7_000L)),
        )

        val job = runner.start()
        job.start()
        advanceUntilIdle()

        assertEquals(listOf(1, 2, 3), callbacks.attempts)
        assertEquals(1, callbacks.preloadCount)
        assertEquals(3, callbacks.prepareCount)
        assertEquals(listOf(TerminalReason.TIMEOUT), callbacks.terminals)
        assertTrue(job.isCompleted)
    }

    @Test
    fun `non retryable failure terminates immediately`() = runTest {
        val source = FakeSseSource { _, _ ->
            flow { throw SseConnectionException("HTTP 400", retryable = false) }
        }
        val callbacks = FakeCallbacks()
        val runner = runner(source = source, callbacks = callbacks)

        val job = runner.start()
        job.start()
        advanceUntilIdle()

        assertEquals(listOf(1), callbacks.attempts)
        assertEquals(listOf(TerminalReason.NON_RETRYABLE), callbacks.terminals)
        assertTrue(job.isCompleted)
    }

    @Test
    fun `401 refreshes credentials and retries without terminating`() = runTest {
        var calls = 0
        val source = FakeSseSource { _, onOpen ->
            flow {
                if (calls++ == 0) throw SseAuthException("HTTP 401")
                onOpen()
                awaitCancellation()
            }
        }
        val callbacks = FakeCallbacks(
            refreshedConnection = ServerConnection.from(
                "http://127.0.0.1:4096",
                "opencode",
                "rotated",
            ),
        )
        val runner = runner(source = source, callbacks = callbacks)

        val job = runner.start()
        job.start()
        runCurrent()

        assertEquals(1, callbacks.refreshCount)
        assertEquals(listOf(1, 1), callbacks.attempts)
        assertEquals(1, callbacks.connectedCount)
        assertTrue(callbacks.terminals.isEmpty())
        assertFalse(job.isCompleted)

        job.cancel()
        runCurrent()
    }

    @Test
    fun `cancelling during backoff does not emit a terminal state`() = runTest {
        val source = FakeSseSource { _, _ ->
            flow { throw SseConnectionException("HTTP 500", retryable = true) }
        }
        val callbacks = FakeCallbacks()
        val runner = runner(source = source, callbacks = callbacks)

        val job = runner.start()
        job.start()
        runCurrent()
        assertEquals(listOf(1), callbacks.attempts)

        job.cancel()
        runCurrent()

        assertTrue(callbacks.terminals.isEmpty())
        assertTrue(job.isCancelled)
    }

    @Test
    fun `inactive connection stops before attempting`() = runTest {
        val source = FakeSseSource { _, _ -> flow { awaitCancellation() } }
        val callbacks = FakeCallbacks().apply { active = false }
        val runner = runner(source = source, callbacks = callbacks)

        val job = runner.start()
        job.start()
        runCurrent()

        assertTrue(callbacks.attempts.isEmpty())
        assertTrue(job.isCompleted)
    }

    private fun kotlinx.coroutines.test.TestScope.runner(
        source: SseEventSource,
        callbacks: FakeCallbacks,
        policy: ReconnectPolicy = ReconnectPolicy(),
    ): ServerConnectionRunner {
        return ServerConnectionRunner(
            connectionId = "connection-1",
            server = server,
            initialConnection = initialConnection,
            sseSource = source,
            policy = policy,
            callbacks = callbacks,
            scope = this,
            now = { testScheduler.currentTime },
            reconnectMode = { ReconnectMode.NORMAL },
            logger = NoopLogger,
        )
    }

    private object NoopLogger : ConnectionLogger

    private class FakeSseSource(
        private val factory: (Int, suspend () -> Unit) -> Flow<ScopedSseEvent>,
    ) : SseEventSource {
        private var calls = 0

        override fun connectToGlobalEvents(
            conn: ServerConnection,
            directory: String?,
            onOpen: suspend () -> Unit,
        ): Flow<ScopedSseEvent> = factory(calls++, onOpen)
    }

    private class FakeCallbacks(
        private val refreshedConnection: ServerConnection? = null,
    ) : ServerConnectionRunner.Callbacks {
        val attempts = mutableListOf<Int>()
        val terminals = mutableListOf<TerminalReason>()
        var preloadCount = 0
        var prepareCount = 0
        var refreshCount = 0
        var connectedCount = 0
        var disconnectedCount = 0
        var active = true

        override suspend fun preload(conn: ServerConnection) {
            preloadCount++
        }

        override suspend fun prepare(conn: ServerConnection): ServerConnection {
            prepareCount++
            return conn
        }

        override suspend fun refreshCredentials(current: ServerConnection): ServerConnection? {
            refreshCount++
            return refreshedConnection
        }

        override fun onConnecting(attempt: Int) {
            attempts += attempt
        }

        override fun onConnected() {
            connectedCount++
        }

        override fun onDisconnected() {
            disconnectedCount++
        }

        override fun onEvent(event: ScopedSseEvent, conn: ServerConnection) = Unit

        override fun onTerminal(reason: TerminalReason) {
            terminals += reason
        }

        override fun isActive(): Boolean = active
    }
}
