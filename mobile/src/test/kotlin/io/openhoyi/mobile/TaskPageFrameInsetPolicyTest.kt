package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class TaskPageFrameInsetPolicyTest {
    private val bars = SystemBarInsets(left = 40, top = 72, right = 12, bottom = 48)

    @Test
    fun railModeLtrExtendsRailAndContentBehindSystemBars() {
        val layout = TaskPageFrameInsetPolicy.resolve(
            mode = TaskNavigationMode.RAIL,
            secondaryPage = false,
            hasShellStatus = true,
            bars = bars,
            imeBottom = 0,
            bottomNavHeight = 0,
            rtl = false,
        )
        assertEquals(SystemBarInsets(left = 40, top = 72, right = 0, bottom = 48), layout.rail)
        assertEquals(SystemBarInsets.ZERO, layout.topBar)
        assertEquals(SystemBarInsets.ZERO, layout.bottomNav)
        assertEquals(SystemBarInsets(left = 0, top = 72, right = 12, bottom = 48), layout.content)
    }

    @Test
    fun railModeRtlRoutesOppositeHorizontalCutouts() {
        val layout = TaskPageFrameInsetPolicy.resolve(
            mode = TaskNavigationMode.RAIL,
            secondaryPage = false,
            hasShellStatus = true,
            bars = bars,
            imeBottom = 600,
            bottomNavHeight = 0,
            rtl = true,
        )
        assertEquals(SystemBarInsets(left = 0, top = 72, right = 12, bottom = 48), layout.rail)
        assertEquals(SystemBarInsets(left = 40, top = 72, right = 0, bottom = 600), layout.content)
    }

    @Test
    fun bottomModeWithShellStatusAbsorbsTopAndBottomBarsInChrome() {
        val layout = TaskPageFrameInsetPolicy.resolve(
            mode = TaskNavigationMode.BOTTOM,
            secondaryPage = false,
            hasShellStatus = true,
            bars = bars,
            imeBottom = 0,
            bottomNavHeight = 160,
        )
        assertEquals(SystemBarInsets.ZERO, layout.rail)
        assertEquals(SystemBarInsets(left = 40, top = 72, right = 12, bottom = 0), layout.topBar)
        assertEquals(SystemBarInsets(left = 40, top = 0, right = 12, bottom = 48), layout.bottomNav)
        assertEquals(SystemBarInsets(left = 40, top = 0, right = 12, bottom = 0), layout.content)
    }

    @Test
    fun bottomModeSubtractsBottomNavHeightWhenImeIsVisible() {
        val layout = TaskPageFrameInsetPolicy.resolve(
            mode = TaskNavigationMode.BOTTOM,
            secondaryPage = false,
            hasShellStatus = true,
            bars = bars,
            imeBottom = 720,
            bottomNavHeight = 160,
        )
        assertEquals(SystemBarInsets(left = 40, top = 0, right = 12, bottom = 48), layout.bottomNav)
        assertEquals(SystemBarInsets(left = 40, top = 0, right = 12, bottom = 560), layout.content)
    }

    @Test
    fun bottomModeWithoutShellStatusRoutesTopInsetToContent() {
        val layout = TaskPageFrameInsetPolicy.resolve(
            mode = TaskNavigationMode.BOTTOM,
            secondaryPage = false,
            hasShellStatus = false,
            bars = bars,
            imeBottom = 0,
            bottomNavHeight = 140,
        )
        assertEquals(SystemBarInsets.ZERO, layout.topBar)
        assertEquals(SystemBarInsets(left = 40, top = 72, right = 12, bottom = 0), layout.content)
    }

    @Test
    fun secondaryPageRoutesAllBarsAndImeToContent() {
        val layout = TaskPageFrameInsetPolicy.resolve(
            mode = TaskNavigationMode.RAIL,
            secondaryPage = true,
            hasShellStatus = false,
            bars = bars,
            imeBottom = 500,
            bottomNavHeight = 0,
        )
        assertEquals(SystemBarInsets.ZERO, layout.rail)
        assertEquals(SystemBarInsets.ZERO, layout.topBar)
        assertEquals(SystemBarInsets.ZERO, layout.bottomNav)
        assertEquals(SystemBarInsets(left = 40, top = 72, right = 12, bottom = 500), layout.content)
    }
}
