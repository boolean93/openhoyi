package io.openhoyi.mobile

import android.os.Bundle

/**
 * Legacy Activity route retained solely to redirect into the single-host [MainActivity] CURVES tab.
 * All Curve Library browsing, filtering, custom grouping, and detail UI live in [CurveFragment].
 */
class CurveActivity : ThemedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        redirectRoot(TaskDestination.CURVES)
    }
}
