package io.openhoyi.mobile

import android.content.Context

internal fun historyShotTitle(context: Context, app: MobileApplication, entry: ShotHistory.Entry): String = when {
    entry.curveId == ShotHistory.MANUAL_CURVE_ID -> context.getString(R.string.extraction_manual_label)
    entry.curveId == ShotHistory.LEVER_AUTO_CURVE_ID -> context.getString(R.string.lever_auto_label)
    entry.slot == ShotHistory.RIGHT_LEVER_SLOT -> {
        val base = runCatching { app.historicalCurveName(entry.curveId) }.getOrNull()
            ?: CurveCatalog.find(entry.curveId)?.name
        if (base != null) context.getString(R.string.lever_auto_named, base)
        else context.getString(R.string.lever_auto_label)
    }
    else -> runCatching { app.historicalCurveName(entry.curveId) }.getOrNull()
        ?: CurveCatalog.find(entry.curveId)?.name ?: entry.curveId
}
