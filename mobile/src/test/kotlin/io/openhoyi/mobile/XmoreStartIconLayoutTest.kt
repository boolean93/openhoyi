package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XmoreStartIconLayoutTest {
    @Test fun iconShowsOnlyForPureStartState() {
        assertTrue(
            XmoreStartIconLayout.showIcon(
                phase = AutoPreheatPresentation.Phase.HIDDEN,
                message = null,
                hasTwoLines = false,
                hasProgress = false,
            ),
        )
        assertTrue(
            XmoreStartIconLayout.showIcon(
                phase = AutoPreheatPresentation.Phase.HIDDEN,
                message = "   ",
                hasTwoLines = false,
                hasProgress = false,
            ),
        )
        assertFalse(
            XmoreStartIconLayout.showIcon(
                phase = AutoPreheatPresentation.Phase.HIDDEN,
                message = "启动中",
                hasTwoLines = false,
                hasProgress = false,
            ),
        )
        assertFalse(
            XmoreStartIconLayout.showIcon(
                phase = AutoPreheatPresentation.Phase.HIDDEN,
                message = null,
                hasTwoLines = true,
                hasProgress = false,
            ),
        )
        assertFalse(
            XmoreStartIconLayout.showIcon(
                phase = AutoPreheatPresentation.Phase.HIDDEN,
                message = null,
                hasTwoLines = false,
                hasProgress = true,
            ),
        )
        for (phase in AutoPreheatPresentation.Phase.entries) {
            if (phase == AutoPreheatPresentation.Phase.HIDDEN) continue
            assertFalse(
                "Expected icon hidden for $phase",
                XmoreStartIconLayout.showIcon(phase, null, hasTwoLines = false, hasProgress = false),
            )
        }
    }

    @Test fun metricsScaleWithConfiguredTextSize() {
        val compact = XmoreStartIconLayout.metrics(17f)
        val regular = XmoreStartIconLayout.metrics(21f)
        val large = XmoreStartIconLayout.metrics(27.3f)

        assertTrue(compact.heightPx < regular.heightPx && regular.heightPx < large.heightPx)
        assertTrue(compact.widthPx < regular.widthPx && regular.widthPx < large.widthPx)
        assertTrue(compact.gapPx <= regular.gapPx && regular.gapPx < large.gapPx)
        assertEquals(regular.widthPx.toFloat() / regular.heightPx.toFloat(), XmoreStartIconLayout.ASPECT_RATIO, 0.08f)
    }

    @Test fun inlineShiftCentersIconAndClampsOnOverflow() {
        assertEquals(25f, XmoreStartIconLayout.inlineShiftPx(134f, 84f, isRtl = false), 0.001f)
        assertEquals(-25f, XmoreStartIconLayout.inlineShiftPx(134f, 84f, isRtl = true), 0.001f)
        assertEquals(0f, XmoreStartIconLayout.inlineShiftPx(100f, 100f, isRtl = false), 0.001f)
        assertEquals(0f, XmoreStartIconLayout.inlineShiftPx(80f, 120f, isRtl = false), 0.001f)
        assertEquals(0f, XmoreStartIconLayout.inlineShiftPx(80f, 120f, isRtl = true), 0.001f)
    }

    @Test fun inlineShiftYAlignsIconCenterToRenderedGlyphBounds() {
        // Extra top line-height leading shifts baseline downward; icon shifts down to match glyph center.
        assertEquals(
            3.1f,
            XmoreStartIconLayout.inlineShiftYPx(
                layoutHeightPx = 67f,
                firstBaselinePx = 55.6f,
                lastBaselinePx = 55.6f,
                firstLineGlyphTopPx = -41f,
                lastLineGlyphBottomPx = 3f,
            ),
            0.05f,
        )
        // Symmetrical glyphs centered inside layout require zero vertical adjustment.
        assertEquals(
            0f,
            XmoreStartIconLayout.inlineShiftYPx(
                layoutHeightPx = 40f,
                firstBaselinePx = 30f,
                lastBaselinePx = 30f,
                firstLineGlyphTopPx = -20f,
                lastLineGlyphBottomPx = 0f,
            ),
            0.001f,
        )
    }
}
