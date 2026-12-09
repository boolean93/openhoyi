package io.openhoyi.mobile

import android.content.Context
import android.widget.LinearLayout
import io.openhoyi.bluetooth.DetachedNativeDrivers

/** Non-mock builds never bundle or execute the native firmware VM. */
internal object MockFirmwareVm {
    const val COFFEE_ADDRESS = "02:00:00:00:11:04"
    const val SCALE_ADDRESS = "02:00:00:00:B0:01"

    @Suppress("UNUSED_PARAMETER")
    fun attachApplication(context: Context) = Unit

    fun isActiveFromApp(): Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun isActive(context: Context): Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun createDrivers(context: Context): DetachedNativeDrivers? = null

    fun releaseDrivers() = Unit

    @Suppress("UNUSED_PARAMETER")
    fun attachSettingsRow(activity: MainActivity, card: LinearLayout, style: TaskProductVisualStyle) = Unit
}
