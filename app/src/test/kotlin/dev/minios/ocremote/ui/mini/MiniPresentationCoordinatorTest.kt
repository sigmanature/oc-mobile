package dev.minios.ocremote.ui.mini

import org.junit.Assert.assertEquals
import org.junit.Test

class MiniPresentationCoordinatorTest {
    @Test
    fun newerSurfaceTakesOverAndOldTokenCannotClearIt() {
        val coordinator = MiniPresentationCoordinator()
        val card = coordinator.request(MiniSurface.Card, "server", "session")
        val pip = coordinator.request(MiniSurface.Pip, "server", "session")

        coordinator.clearIf(card.token, MiniSurface.Card)
        assertEquals(MiniSurface.Pip, coordinator.state.value.surface)
        assertEquals(pip.token, coordinator.state.value.token)

        coordinator.clearIf(pip.token, MiniSurface.Pip)
        assertEquals(MiniSurface.None, coordinator.state.value.surface)
    }

    @Test
    fun clearIfRequiresMatchingSurface() {
        val coordinator = MiniPresentationCoordinator()
        val freeform = coordinator.request(MiniSurface.Freeform, "server", "session")

        coordinator.clearIf(freeform.token, MiniSurface.Pip)
        assertEquals(MiniSurface.Freeform, coordinator.state.value.surface)

        coordinator.clearIf(freeform.token, MiniSurface.Freeform)
        assertEquals(MiniSurface.None, coordinator.state.value.surface)
    }
}
