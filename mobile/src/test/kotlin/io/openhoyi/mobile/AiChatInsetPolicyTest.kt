package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiChatInsetPolicyTest {
    @Test
    fun portraitGestureNavRoutesTopToHeaderAndBottomToComposerDock() {
        val layout = AiChatInsetPolicy.resolve(
            bars = SystemBarInsets(left = 0, top = 84, right = 0, bottom = 48),
            imeBottom = 0,
            imeVisible = false,
        )
        assertEquals(SystemBarInsets(left = 0, top = 84, right = 0, bottom = 0), layout.header)
        assertEquals(SystemBarInsets.ZERO, layout.transcript)
        assertEquals(SystemBarInsets(left = 0, top = 0, right = 0, bottom = 48), layout.composerDock)
        assertEquals(SystemBarInsets(left = 0, top = 84, right = 0, bottom = 48), layout.safeWindow)
        assertFalse(layout.imeVisible)
    }

    @Test
    fun imeOpenUsesMaxWithoutDoublingNavigationBarPaddingAndRestoresCleanly() {
        val bars = SystemBarInsets(left = 0, top = 84, right = 0, bottom = 126)
        val open = AiChatInsetPolicy.resolve(bars = bars, imeBottom = 780, imeVisible = true)
        assertEquals(SystemBarInsets(left = 0, top = 84, right = 0, bottom = 0), open.header)
        assertEquals(SystemBarInsets(left = 0, top = 0, right = 0, bottom = 780), open.composerDock)
        assertEquals(SystemBarInsets(left = 0, top = 84, right = 0, bottom = 780), open.safeWindow)
        assertTrue(open.imeVisible)

        val closed = AiChatInsetPolicy.resolve(bars = bars, imeBottom = 0, imeVisible = false)
        assertEquals(SystemBarInsets(left = 0, top = 0, right = 0, bottom = 126), closed.composerDock)
        assertEquals(SystemBarInsets(left = 0, top = 84, right = 0, bottom = 126), closed.safeWindow)
        assertFalse(closed.imeVisible)
    }

    @Test
    fun landscapeCutoutAndSideNavigationRouteHorizontallyAcrossHeaderTranscriptAndDock() {
        val layout = AiChatInsetPolicy.resolve(
            bars = SystemBarInsets(left = 96, top = 48, right = 120, bottom = 36),
            imeBottom = 0,
            imeVisible = false,
        )
        assertEquals(SystemBarInsets(left = 96, top = 48, right = 120, bottom = 0), layout.header)
        assertEquals(SystemBarInsets(left = 96, top = 0, right = 120, bottom = 0), layout.transcript)
        assertEquals(SystemBarInsets(left = 96, top = 0, right = 120, bottom = 36), layout.composerDock)
        assertEquals(SystemBarInsets(left = 96, top = 48, right = 120, bottom = 36), layout.safeWindow)
    }

    @Test
    fun negativeInsetsAreClampedToZero() {
        val layout = AiChatInsetPolicy.resolve(
            bars = SystemBarInsets(left = -4, top = -8, right = -2, bottom = -10),
            imeBottom = -20,
            imeVisible = false,
        )
        assertEquals(SystemBarInsets.ZERO, layout.header)
        assertEquals(SystemBarInsets.ZERO, layout.transcript)
        assertEquals(SystemBarInsets.ZERO, layout.composerDock)
        assertEquals(SystemBarInsets.ZERO, layout.safeWindow)
    }
}
