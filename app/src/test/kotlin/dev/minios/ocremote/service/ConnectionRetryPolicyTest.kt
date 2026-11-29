package dev.minios.ocremote.service

import dev.minios.ocremote.data.connection.ReconnectMode
import dev.minios.ocremote.data.connection.ReconnectPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRetryPolicyTest {
    private val policy = ReconnectPolicy()

    @Test
    fun `failed connection stops after fifteen minutes`() {
        val startedAt = 1_000L
        val budget = 15 * 60 * 1_000L

        assertFalse(policy.shouldGiveUp(startedAt, startedAt + budget - 1))
        assertTrue(policy.shouldGiveUp(startedAt, startedAt + budget))
    }

    @Test
    fun `normal mode backs off exponentially and caps at thirty seconds`() {
        assertEquals(1_000L, policy.nextDelayMs(1, ReconnectMode.NORMAL))
        assertEquals(2_000L, policy.nextDelayMs(2, ReconnectMode.NORMAL))
        assertEquals(4_000L, policy.nextDelayMs(3, ReconnectMode.NORMAL))
        assertEquals(8_000L, policy.nextDelayMs(4, ReconnectMode.NORMAL))
        assertEquals(16_000L, policy.nextDelayMs(5, ReconnectMode.NORMAL))
        assertEquals(30_000L, policy.nextDelayMs(6, ReconnectMode.NORMAL))
        assertEquals(30_000L, policy.nextDelayMs(20, ReconnectMode.NORMAL))
    }

    @Test
    fun `aggressive mode caps at five seconds`() {
        assertEquals(1_000L, policy.nextDelayMs(1, ReconnectMode.AGGRESSIVE))
        assertEquals(4_000L, policy.nextDelayMs(3, ReconnectMode.AGGRESSIVE))
        assertEquals(5_000L, policy.nextDelayMs(4, ReconnectMode.AGGRESSIVE))
    }

    @Test
    fun `conservative mode caps at sixty seconds`() {
        assertEquals(32_000L, policy.nextDelayMs(6, ReconnectMode.CONSERVATIVE))
        assertEquals(60_000L, policy.nextDelayMs(7, ReconnectMode.CONSERVATIVE))
        assertEquals(60_000L, policy.nextDelayMs(20, ReconnectMode.CONSERVATIVE))
    }

    @Test
    fun `settings strings map to expected modes`() {
        assertEquals(ReconnectMode.AGGRESSIVE, ReconnectMode.fromSetting("aggressive"))
        assertEquals(ReconnectMode.CONSERVATIVE, ReconnectMode.fromSetting("CONSERVATIVE"))
        assertEquals(ReconnectMode.NORMAL, ReconnectMode.fromSetting("normal"))
        assertEquals(ReconnectMode.NORMAL, ReconnectMode.fromSetting(null))
        assertEquals(ReconnectMode.NORMAL, ReconnectMode.fromSetting("unknown"))
    }

    @Test
    fun `remaining budget never returns zero`() {
        val startedAt = 1_000L
        val expired = startedAt + 15 * 60 * 1_000L

        assertEquals(1L, policy.remainingFailureBudgetMs(startedAt, expired))
        assertTrue(policy.remainingFailureBudgetMs(startedAt, expired + 10_000L) >= 1L)
    }

    @Test
    fun `connection endpoint comparison ignores whitespace and trailing slash`() {
        assertTrue(sameServerEndpoint("https://example.com/", " https://example.com "))
        assertFalse(sameServerEndpoint("https://example.com", "https://other.example"))
    }
}
