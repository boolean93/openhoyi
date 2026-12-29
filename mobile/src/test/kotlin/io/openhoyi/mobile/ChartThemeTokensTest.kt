package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.pow
import kotlin.math.roundToInt

class ChartThemeTokensTest {
    private fun alpha(argb: Int): Int = (argb ushr 24) and 0xFF

    private fun blend(fgArgb: Int, bgArgb: Int, overrideAlpha: Int = alpha(fgArgb)): Int {
        val a = overrideAlpha / 255.0
        val r = (((fgArgb ushr 16) and 0xFF) * a + ((bgArgb ushr 16) and 0xFF) * (1.0 - a)).roundToInt()
        val g = (((fgArgb ushr 8) and 0xFF) * a + ((bgArgb ushr 8) and 0xFF) * (1.0 - a)).roundToInt()
        val b = ((fgArgb and 0xFF) * a + (bgArgb and 0xFF) * (1.0 - a)).roundToInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun luminance(rgb: Int): Double = listOf(16, 8, 0).map { shift ->
        val s = ((rgb ushr shift) and 0xFF) / 255.0
        if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }.let { 0.2126 * it[0] + 0.7152 * it[1] + 0.0722 * it[2] }

    private fun contrast(fg: Int, bg: Int): Double {
        val l1 = luminance(fg)
        val l2 = luminance(bg)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

    @Test fun liveAndStandaloneAxesAreFullyOpaqueAndMeetContrastAcrossAllThemes() {
        for (studio in listOf(false, true)) {
            for (dark in listOf(false, true)) {
                val tokens = ChartThemeTokens.resolve(studio = studio, dark = dark)
                val label = "studio=$studio dark=$dark"

                // Primary live/standalone axis stroke must always be 100% opaque, even when Studio hides outer frame.
                assertEquals("$label liveAxisStroke must be opaque", 255, alpha(tokens.liveAxisStroke))
                if (studio) {
                    assertEquals("$label Studio outer frame remains frameless", 0, alpha(tokens.livePlotFrame))
                } else {
                    assertEquals("$label Classic outer frame remains opaque", 255, alpha(tokens.livePlotFrame))
                }
                val axisContrast = contrast(tokens.liveAxisStroke, tokens.livePlotCanvas)
                assertTrue(
                    "$label liveAxisStroke contrast $axisContrast < 3.0",
                    axisContrast >= 3.0,
                )

                // Major grid lines must be opaque and legible against the plot canvas.
                assertEquals("$label liveGridMajor must be opaque", 255, alpha(tokens.liveGridMajor))
                val majorGridContrast = contrast(tokens.liveGridMajor, tokens.livePlotCanvas)
                assertTrue(
                    "$label liveGridMajor contrast $majorGridContrast < 1.30",
                    majorGridContrast >= 1.30,
                )

                // Studio horizontal major reference ticks (liveGridMinor) must also be clearly perceptible.
                assertEquals("$label liveGridMinor must be opaque", 255, alpha(tokens.liveGridMinor))
                if (studio) {
                    val studioHorizontalContrast = contrast(tokens.liveGridMinor, tokens.livePlotCanvas)
                    assertTrue(
                        "$label Studio horizontal grid contrast $studioHorizontalContrast < 1.30",
                        studioHorizontalContrast >= 1.30,
                    )
                }

                // Embedded history and two-cup chart axes and grids.
                assertEquals("$label embeddedAxisStroke must be opaque", 255, alpha(tokens.embeddedAxisStroke))
                assertTrue(
                    "$label embeddedAxisStroke contrast < 4.5",
                    contrast(tokens.embeddedAxisStroke, tokens.embeddedChartSurface) >= 4.5,
                )
                assertEquals("$label embeddedGridMajor must be opaque", 255, alpha(tokens.embeddedGridMajor))
                assertTrue(
                    "$label embeddedGridMajor contrast on embedded surface < 1.30",
                    contrast(tokens.embeddedGridMajor, tokens.embeddedChartSurface) >= 1.30,
                )
                assertTrue(
                    "$label embeddedGridMajor contrast on card surface < 1.35",
                    contrast(tokens.embeddedGridMajor, tokens.auxSurface) >= 1.35,
                )
            }
        }
    }

    @Test fun studioDarkSecondarySubAxisTicksMeetReadableContrastFloor() {
        val tokens = ChartThemeTokens.resolve(studio = true, dark = true)
        assertTrue("Studio dark secondaryTickAlpha should be raised", tokens.secondaryTickAlpha in 195..215)
        assertTrue("Studio dark secondaryCaptionAlpha should be raised", tokens.secondaryCaptionAlpha in 215..230)
        for (metric in listOf(
            ChartMetric.PRESSURE,
            ChartMetric.WATER,
            ChartMetric.YIELD,
            ChartMetric.FLOW,
            ChartMetric.WATER_FLOW,
            ChartMetric.TEMPERATURE,
        )) {
            val raw = ChartThemeTokens.liveMetricColor(metric, studio = true, dark = true)
            val compositedTick = blend(raw, tokens.livePlotCanvas, tokens.secondaryTickAlpha)
            val tickContrast = contrast(compositedTick, tokens.livePlotCanvas)
            assertTrue(
                "Studio dark secondary tick for $metric contrast $tickContrast < 4.5",
                tickContrast >= 4.5,
            )
            val compositedCaption = blend(raw, tokens.livePlotCanvas, tokens.secondaryCaptionAlpha)
            val captionContrast = contrast(compositedCaption, tokens.livePlotCanvas)
            assertTrue(
                "Studio dark secondary caption for $metric contrast $captionContrast < 5.0",
                captionContrast >= 5.0,
            )
        }
    }

    @Test fun auxiliaryChartAxesAndGridsMeetContrastFloorsAcrossAllThemes() {
        for (studio in listOf(false, true)) {
            for (dark in listOf(false, true)) {
                val tokens = ChartThemeTokens.resolve(studio = studio, dark = dark)
                val label = "studio=$studio dark=$dark"
                assertEquals("$label auxAxisStroke must be opaque", 255, alpha(tokens.auxAxisStroke))
                assertEquals("$label auxGridMajor must be opaque", 255, alpha(tokens.auxGridMajor))
                assertEquals("$label auxGridMinor must be opaque", 255, alpha(tokens.auxGridMinor))
                assertTrue(
                    "$label auxAxisStroke contrast < 3.0",
                    contrast(tokens.auxAxisStroke, tokens.auxSurface) >= 3.0,
                )
                assertTrue(
                    "$label auxGridMajor contrast < 1.35",
                    contrast(tokens.auxGridMajor, tokens.auxSurface) >= 1.35,
                )
                assertTrue(
                    "$label auxGridMinor contrast < 1.20",
                    contrast(tokens.auxGridMinor, tokens.auxSurface) >= 1.20,
                )
            }
        }
    }

    @Test fun rendererDecouplesAxisFromPlotFrameAndEmitsAxisColorEvidence() {
        val source = File("src/main/kotlin/io/openhoyi/mobile/ExtractionHistoryVisualStyle.kt").readText()
        assertFalse(
            "ProductHistoryChartRenderer.axis must not reuse livePlotFrame",
            Regex("private val axis = Paint\\([^)]*\\)\\.apply \\{[^}]*livePlotFrame").containsMatchIn(source),
        )
        assertTrue(
            "ProductHistoryChartRenderer.axis must use liveAxisStroke",
            Regex("private val axis = Paint\\([^)]*\\)\\.apply \\{[^}]*liveAxisStroke").containsMatchIn(source),
        )
        assertTrue(
            "Axis evidence must record colorArgb, alpha, and strokeWidthPx",
            Regex("\"role\",\\s*\"axis\"[\\s\\S]{0,220}\"colorArgb\"[\\s\\S]{0,120}\"alpha\"[\\s\\S]{0,120}\"strokeWidthPx\"")
                .containsMatchIn(source),
        )
        assertTrue(
            "Observed-through evidence must record colorArgb, alpha, and strokeWidthPx",
            Regex("\"role\",\\s*\"observed-through\"[\\s\\S]{0,260}\"colorArgb\"[\\s\\S]{0,120}\"alpha\"[\\s\\S]{0,120}\"strokeWidthPx\"")
                .containsMatchIn(source),
        )
    }
}
