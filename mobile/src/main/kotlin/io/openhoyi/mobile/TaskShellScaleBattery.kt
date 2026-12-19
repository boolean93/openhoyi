package io.openhoyi.mobile

import io.openhoyi.session.DeviceState

/** Pure Scheme A state mapping and micro-battery geometry for the navigation bar scale status card. */
internal object TaskShellScaleBattery {
    const val LOW_BATTERY_THRESHOLD = 20

    enum class Indicator {
        DOT_MUTED,
        DOT_CONNECTED,
        BATTERY_NORMAL,
        BATTERY_LOW,
    }

    data class State(
        val indicator: Indicator,
        val batteryPercent: Int?,
        val lowBattery: Boolean,
    ) {
        val showsBattery: Boolean
            get() = indicator == Indicator.BATTERY_NORMAL || indicator == Indicator.BATTERY_LOW
    }

    data class Geometry(
        val totalWidthDp: Float,
        val totalHeightDp: Float,
        val gapAfterDp: Float,
        val bodyWidthDp: Float,
        val strokeWidthDp: Float,
        val bodyCornerRadiusDp: Float,
        val innerPaddingDp: Float,
        val innerCornerRadiusDp: Float,
        val capCenterXDp: Float,
        val capTopDp: Float,
        val capBottomDp: Float,
        val capStrokeWidthDp: Float,
        val fillWidthDp: Float,
    ) {
        val innerLeftDp: Float get() = innerPaddingDp
        val innerTopDp: Float get() = innerPaddingDp
        val innerBottomDp: Float get() = totalHeightDp - innerPaddingDp
        val innerMaxWidthDp: Float get() = (bodyWidthDp - innerPaddingDp * 2f).coerceAtLeast(0f)
    }

    fun sanitize(percent: Int?): Int? = percent?.takeIf { it in 0..100 }

    fun resolve(
        deviceState: DeviceState,
        batteryPercent: Int?,
        studio: Boolean,
    ): State {
        if (deviceState != DeviceState.READY) {
            return State(Indicator.DOT_MUTED, batteryPercent = null, lowBattery = false)
        }
        val valid = if (studio) sanitize(batteryPercent) else null
        return when {
            valid == null -> State(Indicator.DOT_CONNECTED, batteryPercent = null, lowBattery = false)
            valid <= LOW_BATTERY_THRESHOLD -> State(Indicator.BATTERY_LOW, batteryPercent = valid, lowBattery = true)
            else -> State(Indicator.BATTERY_NORMAL, batteryPercent = valid, lowBattery = false)
        }
    }

    fun geometry(percent: Int, compact: Boolean): Geometry {
        val clamped = percent.coerceIn(0, 100)
        val totalW = if (compact) 15f else 16f
        val totalH = if (compact) 8.5f else 9f
        val gapAfter = if (compact) 3f else 4f
        val bodyW = totalW - 2.5f
        val strokeW = if (compact) 1.1f else 1.15f
        val bodyRadius = if (compact) 2.0f else 2.1f
        val pad = if (compact) 1.7f else 1.8f
        val innerRadius = if (compact) 0.85f else 0.9f
        val capStroke = if (compact) 1.3f else 1.35f
        val capCenterX = bodyW + if (compact) 0.85f else 0.9f
        val capTop = totalH * 0.28f
        val capBottom = totalH * 0.72f
        val innerMaxW = (bodyW - pad * 2f).coerceAtLeast(0f)
        val minVisibleFill = if (compact) 1.1f else 1.2f
        val fillW = when {
            clamped <= 0 -> 0f
            else -> (innerMaxW * clamped / 100f).coerceIn(minVisibleFill, innerMaxW)
        }
        return Geometry(
            totalWidthDp = totalW,
            totalHeightDp = totalH,
            gapAfterDp = gapAfter,
            bodyWidthDp = bodyW,
            strokeWidthDp = strokeW,
            bodyCornerRadiusDp = bodyRadius,
            innerPaddingDp = pad,
            innerCornerRadiusDp = innerRadius,
            capCenterXDp = capCenterX,
            capTopDp = capTop,
            capBottomDp = capBottom,
            capStrokeWidthDp = capStroke,
            fillWidthDp = fillW,
        )
    }
}
