package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.session.LumicurveScaleProtocolAdapter
import io.openhoyi.session.ScaleSelectionPolicy
import io.openhoyi.session.observationEvidence

internal data class ScaleCapabilityTag(
    val labelRes: Int,
    val supported: Boolean,
    val caution: Boolean = false,
)

internal data class ScaleChipStyle(
    val textColor: Int,
    val fillColor: Int,
    val strokeBorder: Boolean,
)

internal enum class ScaleQuickReconnectAction {
    DIRECT_CONNECT,
    OPEN_SCAN,
}

internal enum class ScaleCandidateTapAction {
    CONNECT,
    PROMPT_BASIC_MODE,
    RESCAN,
}

internal object ScaleQuickReconnectPolicy {
    fun actionFor(
        protocolId: String,
        serviceRunning: Boolean,
        mockMode: Boolean,
        scaleModeReady: Boolean,
    ): ScaleQuickReconnectAction {
        if (mockMode) return ScaleQuickReconnectAction.DIRECT_CONNECT
        if (protocolId != LumicurveScaleProtocolAdapter.id) return ScaleQuickReconnectAction.DIRECT_CONNECT
        return if (serviceRunning && scaleModeReady) {
            ScaleQuickReconnectAction.DIRECT_CONNECT
        } else {
            ScaleQuickReconnectAction.OPEN_SCAN
        }
    }

    fun candidateActionFor(
        protocolId: String,
        mockMode: Boolean,
        advertisedModeReady: Boolean,
        liveModeReady: Boolean,
    ): ScaleCandidateTapAction {
        if (mockMode || protocolId != LumicurveScaleProtocolAdapter.id) return ScaleCandidateTapAction.CONNECT
        if (liveModeReady) return ScaleCandidateTapAction.CONNECT
        return if (!advertisedModeReady) ScaleCandidateTapAction.PROMPT_BASIC_MODE else ScaleCandidateTapAction.RESCAN
    }
}

/**
 * Pure capability presentation derived exclusively from [ScaleCapabilities] and [ScaleEvidence].
 * Never fabricates brand promises or elevates protocol evidence to hardware acceptance.
 */
internal object ScaleCapabilityPresentation {
    fun tagsFor(capabilities: ScaleCapabilities, evidence: ScaleEvidence?): List<ScaleCapabilityTag> {
        val tags = mutableListOf<ScaleCapabilityTag>()
        val readOnly = evidence == ScaleEvidence.LIVE_READ_ONLY
        if (capabilities.weight) {
            tags += ScaleCapabilityTag(
                labelRes = if (readOnly && !capabilities.softwareTare) R.string.scale_tag_read_only_weight else R.string.scale_tag_live_weight,
                supported = true,
            )
        }
        tags += when {
            capabilities.tare && capabilities.automaticTare ->
                ScaleCapabilityTag(R.string.scale_tag_remote_tare, supported = true)
            capabilities.tare ->
                ScaleCapabilityTag(R.string.scale_tag_manual_tare, supported = true)
            capabilities.softwareTare ->
                ScaleCapabilityTag(R.string.scale_tag_software_tare, supported = true)
            else ->
                ScaleCapabilityTag(R.string.scale_tag_tare_on_scale, supported = false, caution = true)
        }
        tags += if (capabilities.supportsTargetWeight) {
            ScaleCapabilityTag(R.string.scale_tag_target_stop, supported = true)
        } else {
            ScaleCapabilityTag(R.string.scale_tag_no_target_stop, supported = false)
        }
        if (capabilities.battery) {
            tags += ScaleCapabilityTag(R.string.scale_tag_battery, supported = true)
        }
        if (readOnly && capabilities.softwareTare && !capabilities.unitVerified) {
            tags += ScaleCapabilityTag(R.string.scale_tag_confirm_grams, supported = false, caution = true)
        }
        if (evidence == ScaleEvidence.DOCUMENTED_TRANSPORT) {
            tags += ScaleCapabilityTag(R.string.scale_tag_community_protocol, supported = false)
        }
        return tags
    }

    fun tagsForProtocol(protocolId: String?): List<ScaleCapabilityTag> {
        val adapter = protocolId?.let(ScaleSelectionPolicy::adapter) ?: return emptyList()
        val tags = tagsFor(adapter.capabilities, adapter.observationEvidence).toMutableList()
        if (protocolId == LumicurveScaleProtocolAdapter.id) {
            tags += ScaleCapabilityTag(R.string.scale_tag_basic_mode, supported = false, caution = true)
        }
        return tags
    }

    fun summaryLine(context: Context, tags: List<ScaleCapabilityTag>): String =
        tags.joinToString(" · ") { context.getString(it.labelRes) }

    fun candidateSummary(context: Context, protocolId: String?): String? {
        val tags = tagsForProtocol(protocolId)
        if (tags.isEmpty()) return null
        return summaryLine(context, tags)
    }

    fun detailLines(
        context: Context,
        capabilities: ScaleCapabilities?,
        evidence: ScaleEvidence?,
        disconnectedAsNoDevice: Boolean,
        nonGramUnit: String? = null,
    ): String {
        if (capabilities == null) {
            if (nonGramUnit != null) {
                return context.getString(R.string.device_state_scale_non_gram)
            }
            if (disconnectedAsNoDevice) return context.getString(R.string.scale_capability_no_device)
            return listOf(
                R.string.scale_capability_weight,
                R.string.scale_capability_tare,
                R.string.scale_capability_target_stop,
                R.string.scale_capability_auto_tare,
                R.string.scale_capability_flow,
                R.string.scale_capability_battery,
                R.string.scale_capability_timer,
            ).joinToString("\n") { label ->
                context.getString(
                    R.string.scale_capability_format,
                    context.getString(label),
                    context.getString(R.string.settings_unknown),
                )
            }
        }
        fun availability(available: Boolean, hardwareValidated: Boolean = evidence == ScaleEvidence.VERIFIED_TRANSPORT): Int = when {
            !available -> R.string.scale_capability_no
            evidence == ScaleEvidence.LIVE_READ_ONLY -> R.string.scale_capability_read_only
            !hardwareValidated -> R.string.scale_capability_documented
            else -> R.string.scale_capability_yes
        }
        val tareStatus = when {
            capabilities.tare && !capabilities.automaticTare -> R.string.scale_capability_manual_only
            capabilities.tare -> availability(true)
            capabilities.softwareTare -> R.string.scale_capability_software_tare
            else -> R.string.scale_capability_no
        }
        val autoTareStatus = when {
            capabilities.automaticTare -> availability(true)
            capabilities.softwareTare -> R.string.scale_capability_software_tare
            else -> R.string.scale_capability_no
        }
        val targetStopStatus = when {
            !capabilities.supportsTargetWeight -> R.string.scale_capability_no
            evidence == ScaleEvidence.LIVE_READ_ONLY && capabilities.softwareTare ->
                R.string.scale_capability_software_target_stop
            else -> availability(
                true,
                hardwareValidated = capabilities.validatedWeightControl && evidence == ScaleEvidence.VERIFIED_TRANSPORT,
            )
        }
        val rows = listOf(
            R.string.scale_capability_weight to availability(capabilities.weight),
            R.string.scale_capability_tare to tareStatus,
            R.string.scale_capability_target_stop to targetStopStatus,
            R.string.scale_capability_auto_tare to autoTareStatus,
            R.string.scale_capability_flow to availability(capabilities.deviceFlow),
            R.string.scale_capability_battery to availability(capabilities.battery),
            R.string.scale_capability_timer to availability(capabilities.deviceTimer),
        )
        return rows.joinToString("\n") { (label, value) ->
            context.getString(R.string.scale_capability_format, context.getString(label), context.getString(value))
        }
    }

    internal fun chipStyle(
        studio: Boolean,
        dark: Boolean,
        tone: ScaleStatusTone,
        ink: Int,
        muted: Int,
        selected: Int,
        liveToneColor: Int,
        cautionToneColor: Int,
    ): ScaleChipStyle {
        val textColor = when (tone) {
            ScaleStatusTone.LIVE -> if (studio) ink else liveToneColor
            ScaleStatusTone.CAUTION -> cautionToneColor
            ScaleStatusTone.INACTIVE -> muted
        }
        val fillColor = when (tone) {
            ScaleStatusTone.LIVE -> if (studio) {
                if (dark) 0xFF26262A.toInt() else 0xFFEAEAE6.toInt()
            } else {
                wallpaperTint(liveToneColor, if (dark) 40 else 22)
            }
            ScaleStatusTone.CAUTION -> wallpaperTint(cautionToneColor, if (dark) 46 else 24)
            ScaleStatusTone.INACTIVE -> if (studio) Color.TRANSPARENT else selected
        }
        return ScaleChipStyle(
            textColor = textColor,
            fillColor = fillColor,
            strokeBorder = tone == ScaleStatusTone.INACTIVE && studio,
        )
    }

    fun buildChipStrip(
        context: Context,
        style: TaskProductVisualStyle,
        tags: List<ScaleCapabilityTag>,
        viewTag: String? = null,
    ): View {
        val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val container = SettingsWrappingActions(context, style.dp(6)).apply {
            if (viewTag != null) tag = viewTag
        }
        val chipType = TaskProductVisualStyle.Type(12, 500, 16)
        tags.forEach { item ->
            val tone = when {
                item.caution -> ScaleStatusTone.CAUTION
                item.supported -> ScaleStatusTone.LIVE
                else -> ScaleStatusTone.INACTIVE
            }
            val chipStyle = chipStyle(
                studio = style.studio,
                dark = dark,
                tone = tone,
                ink = style.ink,
                muted = style.muted,
                selected = style.selected,
                liveToneColor = ScaleStudioChrome.toneColor(style, ScaleStatusTone.LIVE),
                cautionToneColor = ScaleStudioChrome.toneColor(style, ScaleStatusTone.CAUTION),
            )
            val chip = style.text(context.getString(item.labelRes), chipType).apply {
                setTextColor(chipStyle.textColor)
                includeFontPadding = false
                gravity = Gravity.CENTER
                maxLines = 1
                minHeight = style.dp(22)
                setPadding(style.dp(8), style.dp(2), style.dp(8), style.dp(2))
                background = GradientDrawable().apply {
                    cornerRadius = style.dp(8).toFloat()
                    setColor(chipStyle.fillColor)
                    if (chipStyle.strokeBorder) {
                        setStroke(style.dp(1), style.border)
                    }
                }
            }
            container.addView(chip, ViewGroup.LayoutParams(-2, -2))
        }
        return container
    }

    fun buildModeHintRow(
        context: Context,
        style: TaskProductVisualStyle,
        labelRes: Int,
        viewTag: String? = null,
    ): View {
        val cautionColor = ScaleStudioChrome.toneColor(style, ScaleStatusTone.CAUTION)
        val dotSize = style.dp(6)
        val dot = View(context).apply {
            background = ScaleStudioChrome.statusDotDrawable(style, ScaleStatusTone.CAUTION, 6)
        }
        val label = style.text(context.getString(labelRes), TaskProductVisualStyle.Type(12, 500, 17)).apply {
            setTextColor(cautionColor)
            includeFontPadding = false
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            if (viewTag != null) tag = viewTag
            addView(dot, LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = style.dp(6) })
            addView(label, LinearLayout.LayoutParams(-2, -2))
        }
    }
}
