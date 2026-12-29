package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration

/** A semantic palette: stage index never determines whether a target is pressure or flow. */
internal class CurveEditorColors(private val dark: Boolean) {
    constructor(context: Context) : this(context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    val pressureFill = if (dark) 0xFF245C9D.toInt() else 0xFF176BD1.toInt()
    val flowFill = if (dark) 0xFF006A82.toInt() else 0xFF00758F.toInt()
    val pressureInk = if (dark) 0xFFA9CDFF.toInt() else 0xFF125FB8.toInt()
    val flowInk = if (dark) 0xFF4AC3D4.toInt() else 0xFF006880.toInt()
    val pressureTint = if (dark) 0xFF1B314C.toInt() else 0xFFEAF2FF.toInt()
    val flowTint = if (dark) 0xFF143139.toInt() else 0xFFE4F4F8.toInt()
    fun fill(flow: Boolean) = if (flow) flowFill else pressureFill
    fun ink(flow: Boolean) = if (flow) flowInk else pressureInk
    fun tint(flow: Boolean) = if (flow) flowTint else pressureTint
}
