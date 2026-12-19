package io.openhoyi.mobile

import android.content.Intent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/** Mock-only QA helper to toggle simulated scale battery states (normal / low / none / disconnected). */
internal object MockScaleBatteryQa {
    const val EXTRA_MOCK_SCALE_BATTERY = "mock_scale_battery"

    data class Preset(val connected: Boolean, val batteryPercent: Int?)

    private data class Choice(
        val labelZh: String,
        val labelEn: String,
        val preset: Preset,
    )

    private val choices = listOf(
        Choice("无电量（退回绿点）", "No battery (green dot)", Preset(connected = true, batteryPercent = null)),
        Choice("正常电量 82%", "Normal 82%", Preset(connected = true, batteryPercent = 82)),
        Choice("低电预警 15%", "Low battery 15%", Preset(connected = true, batteryPercent = 15)),
        Choice("满电 100%", "Full 100%", Preset(connected = true, batteryPercent = 100)),
        Choice("边界 21%（正常绿）", "Boundary 21% (green)", Preset(connected = true, batteryPercent = 21)),
        Choice("边界 20%（低电红）", "Boundary 20% (low red)", Preset(connected = true, batteryPercent = 20)),
        Choice("极低 1%（低电红）", "Critical 1% (low red)", Preset(connected = true, batteryPercent = 1)),
        Choice("耗尽 0%（低电红）", "Empty 0% (low red)", Preset(connected = true, batteryPercent = 0)),
        Choice("未连接（断开模拟秤）", "Disconnected (mock scale)", Preset(connected = false, batteryPercent = null)),
    )

    @Volatile
    private var pendingPreset: Preset? = null

    fun parseExtra(raw: String?): Preset? {
        val value = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        return when (value) {
            "none", "null" -> Preset(connected = true, batteryPercent = null)
            "disconnected", "off" -> Preset(connected = false, batteryPercent = null)
            else -> value.toIntOrNull()?.takeIf { it in 0..100 }?.let { Preset(connected = true, batteryPercent = it) }
        }
    }

    fun captureLaunchIntent(intent: Intent?, service: MobileService?) {
        val raw = intent?.getStringExtra(EXTRA_MOCK_SCALE_BATTERY) ?: return
        intent.removeExtra(EXTRA_MOCK_SCALE_BATTERY)
        val preset = parseExtra(raw) ?: return
        if (service != null) {
            applyPreset(service, preset)
        } else {
            pendingPreset = preset
        }
    }

    fun applyPending(service: MobileService?) {
        val owner = service ?: return
        val preset = pendingPreset ?: return
        pendingPreset = null
        applyPreset(owner, preset)
    }

    private fun applyPreset(service: MobileService, preset: Preset) {
        service.setMockScaleBatteryState(preset.connected, preset.batteryPercent)
    }

    private fun statusLabel(chinese: Boolean, service: MobileService?): String {
        val connected = service?.isMockScaleConnected() ?: true
        val percent = service?.mockScaleBatteryPercent()
        val stateText = when {
            !connected -> if (chinese) "未连接" else "Disconnected"
            percent == null -> if (chinese) "无电量" else "None"
            else -> "$percent%"
        }
        return if (chinese) "模拟电子秤电量（当前：$stateText）" else "Mock scale battery ($stateText)"
    }

    fun attachSettingsRow(activity: MainActivity, card: LinearLayout, style: TaskProductVisualStyle) {
        val visual = SettingsVisualStyle(activity)
        val chinese = activity.resources.configuration.locales[0].language == "zh"
        val label = style.text(statusLabel(chinese, activity.currentService), id = "settings/mock/scale-battery/label")
        val action = visual.action(Button(activity).apply {
            text = if (chinese) "切换" else "Switch"
            tag = "settings/mock/scale-battery/switch"
            setOnClickListener {
                val options = choices.map { if (chinese) it.labelZh else it.labelEn }
                val title = if (chinese) "模拟电子秤电量" else "Mock scale battery"
                val dialog = AppDialog.choices(activity, title, options) { index ->
                    val picked = choices.getOrNull(index) ?: return@choices
                    val owner = activity.currentService ?: return@choices
                    applyPreset(owner, picked.preset)
                    label.text = statusLabel(chinese, owner)
                    activity.refreshShellStatusNow()
                }
                activity.trackDialog(dialog)
            }
        }, outline = true)
        style.add(card, visual.pair(label, action, "settings/mock/scale-battery-row"), 4)
    }
}
