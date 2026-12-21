package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.session.DeviceState
import io.openhoyi.session.DiFluidScaleProtocolAdapter
import io.openhoyi.session.DiFluidTiScaleProtocolAdapter
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskShellScaleBatteryTest {
    @Test fun nonReadyStatesAlwaysRenderMutedDotWithoutBattery() {
        for (state in DeviceState.entries.filter { it != DeviceState.READY }) {
            for (studio in listOf(true, false)) {
                for (battery in listOf(null, 0, 15, 20, 21, 82, 100)) {
                    val resolved = TaskShellScaleBattery.resolve(state, battery, studio)
                    assertEquals(TaskShellScaleBattery.Indicator.DOT_MUTED, resolved.indicator)
                    assertNull(resolved.batteryPercent)
                    assertFalse(resolved.lowBattery)
                    assertFalse(resolved.showsBattery)
                }
            }
        }
    }

    @Test fun classicStyleAlwaysKeepsConnectedGreenDotIsolation() {
        for (battery in listOf(null, 0, 15, 20, 21, 82, 100)) {
            val resolved = TaskShellScaleBattery.resolve(DeviceState.READY, battery, studio = false)
            assertEquals(TaskShellScaleBattery.Indicator.DOT_CONNECTED, resolved.indicator)
            assertNull(resolved.batteryPercent)
            assertFalse(resolved.lowBattery)
            assertFalse(resolved.showsBattery)
        }
    }

    @Test fun studioReadyMapsMissingInvalidLowAndNormalBatteryBoundaries() {
        for (invalid in listOf(null, Int.MIN_VALUE, -1, 101, 255, Int.MAX_VALUE)) {
            val resolved = TaskShellScaleBattery.resolve(DeviceState.READY, invalid, studio = true)
            assertEquals(TaskShellScaleBattery.Indicator.DOT_CONNECTED, resolved.indicator)
            assertNull(resolved.batteryPercent)
            assertFalse(resolved.lowBattery)
            assertFalse(resolved.showsBattery)
        }

        for (low in listOf(0, 1, 15, 20)) {
            val resolved = TaskShellScaleBattery.resolve(DeviceState.READY, low, studio = true)
            assertEquals(TaskShellScaleBattery.Indicator.BATTERY_LOW, resolved.indicator)
            assertEquals(low, resolved.batteryPercent)
            assertTrue(resolved.lowBattery)
            assertTrue(resolved.showsBattery)
        }

        for (normal in listOf(21, 50, 82, 100)) {
            val resolved = TaskShellScaleBattery.resolve(DeviceState.READY, normal, studio = true)
            assertEquals(TaskShellScaleBattery.Indicator.BATTERY_NORMAL, resolved.indicator)
            assertEquals(normal, resolved.batteryPercent)
            assertFalse(resolved.lowBattery)
            assertTrue(resolved.showsBattery)
        }
    }

    @Test fun geometryNeverOverflowsOrGoesNegativeAcrossAllBoundaries() {
        for (compact in listOf(false, true)) {
            val expectedW = if (compact) 15f else 16f
            val expectedH = if (compact) 8.5f else 9f
            var previousFill = -1f
            for (pct in listOf(0, 1, 15, 20, 21, 50, 82, 100)) {
                val g = TaskShellScaleBattery.geometry(pct, compact)
                assertEquals(expectedW, g.totalWidthDp, 0.001f)
                assertEquals(expectedH, g.totalHeightDp, 0.001f)
                assertTrue("cap fits within total width", g.capCenterXDp + g.capStrokeWidthDp / 2f <= g.totalWidthDp)
                assertTrue("inner margin clears outer stroke", g.innerLeftDp > g.strokeWidthDp)
                assertTrue("non-negative fill for $pct%", g.fillWidthDp >= 0f)
                assertTrue("fill stays inside inner cavity for $pct%", g.fillWidthDp <= g.innerMaxWidthDp + 0.0001f)
                assertTrue("monotonic fill for $pct%", g.fillWidthDp >= previousFill)
                previousFill = g.fillWidthDp
            }
            assertEquals(0f, TaskShellScaleBattery.geometry(0, compact).fillWidthDp, 0.0001f)
            assertTrue(TaskShellScaleBattery.geometry(1, compact).fillWidthDp > 0f)
            val full = TaskShellScaleBattery.geometry(100, compact)
            assertEquals(full.innerMaxWidthDp, full.fillWidthDp, 0.0001f)
            // Defensive clamping for unexpected out-of-range inputs.
            assertEquals(0f, TaskShellScaleBattery.geometry(-5, compact).fillWidthDp, 0.0001f)
            assertEquals(full.innerMaxWidthDp, TaskShellScaleBattery.geometry(140, compact).fillWidthDp, 0.0001f)
        }
    }

    @Test fun zhAndEnBatteryStringsProvideConciseLabelsAndAccessibilityDescriptions() {
        val zh = File("src/main/res/values/scale_battery_strings.xml").readText()
        val en = File("src/main/res/values-en/scale_battery_strings.xml").readText()
        val pctPlaceholder = "%1" + "$" + "d%%"
        assertTrue(zh.contains("""<string name="task_shell_scale_battery_low">电量低</string>"""))
        assertTrue(zh.contains("""<string name="task_shell_scale_connected_battery_desc">已连接，电量 $pctPlaceholder</string>"""))
        assertTrue(zh.contains("""<string name="task_shell_scale_low_battery_desc">电量低，$pctPlaceholder</string>"""))
        assertTrue(en.contains("""<string name="task_shell_scale_battery_low">Low</string>"""))
        assertTrue(en.contains("""<string name="task_shell_scale_connected_battery_desc">Connected, battery $pctPlaceholder</string>"""))
        assertTrue(en.contains("""<string name="task_shell_scale_low_battery_desc">Low battery, $pctPlaceholder</string>"""))
    }

    @Test fun diFluidProtocolsResolveNormalLowFallbackAndClassicIsolationInNavShell() {
        for (adapter in listOf(DiFluidScaleProtocolAdapter, DiFluidTiScaleProtocolAdapter)) {
            fun sample(battery: Int?) = ScaleObservation(
                hundredthsGram = 7600,
                receivedAtMs = 1000L,
                capabilities = adapter.capabilities,
                evidence = ScaleEvidence.DOCUMENTED_TRANSPORT,
                batteryPercent = battery,
                raw = ByteFrame(byteArrayOf()),
            )
            val normalPct = LiveTelemetry.scaleBattery(adapter.id, sample(64), DeviceState.READY, 1200L)
            assertEquals(64, normalPct)
            val normal = TaskShellScaleBattery.resolve(DeviceState.READY, normalPct, studio = true)
            assertEquals(TaskShellScaleBattery.Indicator.BATTERY_NORMAL, normal.indicator)
            assertEquals(64, normal.batteryPercent)
            assertFalse(normal.lowBattery)

            for (lowValue in listOf(0, 15, 20)) {
                val lowPct = LiveTelemetry.scaleBattery(adapter.id, sample(lowValue), DeviceState.READY, 1200L)
                assertEquals(lowValue, lowPct)
                val low = TaskShellScaleBattery.resolve(DeviceState.READY, lowPct, studio = true)
                assertEquals(TaskShellScaleBattery.Indicator.BATTERY_LOW, low.indicator)
                assertEquals(lowValue, low.batteryPercent)
                assertTrue(low.lowBattery)
            }

            val missingPct = LiveTelemetry.scaleBattery(adapter.id, sample(null), DeviceState.READY, 1200L)
            assertNull(missingPct)
            val fallback = TaskShellScaleBattery.resolve(DeviceState.READY, missingPct, studio = true)
            assertEquals(TaskShellScaleBattery.Indicator.DOT_CONNECTED, fallback.indicator)
            assertFalse(fallback.showsBattery)

            val classic = TaskShellScaleBattery.resolve(DeviceState.READY, normalPct, studio = false)
            assertEquals(TaskShellScaleBattery.Indicator.DOT_CONNECTED, classic.indicator)
            assertFalse(classic.showsBattery)
        }
    }
}
