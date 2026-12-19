package io.openhoyi.mobile

import android.content.Intent
import android.widget.LinearLayout

/** Non-mock builds never bundle or expose simulated scale battery QA controls. */
internal object MockScaleBatteryQa {
    @Suppress("UNUSED_PARAMETER")
    fun captureLaunchIntent(intent: Intent?, service: MobileService?) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun applyPending(service: MobileService?) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun attachSettingsRow(activity: MainActivity, card: LinearLayout, style: TaskProductVisualStyle) = Unit
}
