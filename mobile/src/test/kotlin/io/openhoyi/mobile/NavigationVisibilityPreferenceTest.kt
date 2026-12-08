package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationVisibilityPreferenceTest {
    @Test fun defaultVisibilityShowsBeansAndScale() {
        val state = NavigationVisibility()
        assertTrue(state.showBeans)
        assertTrue(state.showScale)
        assertEquals(TaskNavigationModel.primary, state.visiblePrimary())
        assertEquals(TaskNavigationModel.tools, state.visibleTools())
        assertEquals(TaskNavigationModel.primary + TaskNavigationModel.tools, state.visibleAll())
    }

    @Test fun hidingBeansRemovesOnlyBeansFromPrimary() {
        val state = NavigationVisibility(showBeans = false, showScale = true)
        assertFalse(state.isVisible(TaskDestination.BEANS))
        assertTrue(state.isVisible(TaskDestination.SCALE))
        assertEquals(listOf(TaskDestination.BREW, TaskDestination.CURVES, TaskDestination.HISTORY), state.visiblePrimary())
        assertEquals(listOf(TaskDestination.SCALE, TaskDestination.SETTINGS), state.visibleTools())
    }

    @Test fun hidingScaleRemovesOnlyScaleFromToolsAndKeepsSettingsAnchor() {
        val state = NavigationVisibility(showBeans = true, showScale = false)
        assertTrue(state.isVisible(TaskDestination.BEANS))
        assertFalse(state.isVisible(TaskDestination.SCALE))
        assertEquals(TaskNavigationModel.primary, state.visiblePrimary())
        assertEquals(listOf(TaskDestination.SETTINGS), state.visibleTools())
    }

    @Test fun hidingBothLeavesFourCoreDestinationsAlwaysReachable() {
        val state = NavigationVisibility(showBeans = false, showScale = false)
        assertEquals(
            listOf(TaskDestination.BREW, TaskDestination.CURVES, TaskDestination.HISTORY, TaskDestination.SETTINGS),
            state.visibleAll(),
        )
        assertEquals(
            listOf(TaskDestination.BREW, TaskDestination.CURVES, TaskDestination.HISTORY),
            state.visible(includeTools = false),
        )
        listOf(TaskDestination.BREW, TaskDestination.CURVES, TaskDestination.HISTORY, TaskDestination.SETTINGS)
            .forEach { assertTrue(state.isVisible(it)) }
    }
}
