package io.openhoyi.mobile

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.Button
import android.widget.LinearLayout
import io.openhoyi.bluetooth.DetachedNativeDrivers

/** Mock-only entry point connecting Unicorn STM32F103 firmware VM into NativeDeviceHub. */
internal object MockFirmwareVm {
    const val COFFEE_ADDRESS = "02:00:00:00:11:04"
    const val SCALE_ADDRESS = "02:00:00:00:B0:01"

    @Volatile private var appContext: Context? = null

    fun attachApplication(context: Context) {
        appContext = context.applicationContext
    }

    fun isActiveFromApp(): Boolean = appContext?.let(::isActive) == true

    fun isActive(context: Context): Boolean =
        FirmwareVmNative.available &&
            FirmwareVmStore.isEnabled(context) &&
            FirmwareVmStore.hasFirmware(context)

    fun createDrivers(context: Context): DetachedNativeDrivers? {
        if (!isActive(context)) return null
        val (coffee, scale) = FirmwareVmSessionHolder.create(context)
        return DetachedNativeDrivers(
            coffee = coffee,
            scale = scale,
            clock = { SystemClock.elapsedRealtime() },
            runTicker = true,
        )
    }

    fun releaseDrivers() {
        FirmwareVmSessionHolder.release()
    }

    fun attachSettingsRow(activity: MainActivity, card: LinearLayout, style: TaskProductVisualStyle) {
        val visual = SettingsVisualStyle(activity)
        val statusLabel = when {
            !FirmwareVmNative.available -> "固件虚拟机（本架构未内置 Unicorn）"
            isActive(activity) -> "固件虚拟机（运行中 · 真协议栈）"
            FirmwareVmStore.hasFirmware(activity) -> "固件虚拟机（已导入固件 · 未开启）"
            else -> "固件虚拟机（未导入 .bin）"
        }
        val openAction = visual.action(Button(activity).apply {
            text = "控制台"
            tag = "settings/mock/firmware-vm/open"
            setOnClickListener {
                activity.startActivity(Intent(activity, FirmwareVmActivity::class.java))
            }
        }, outline = true)
        style.add(card, visual.pair(style.text(statusLabel), openAction, "settings/mock/firmware-vm-row"), 4)
    }
}
