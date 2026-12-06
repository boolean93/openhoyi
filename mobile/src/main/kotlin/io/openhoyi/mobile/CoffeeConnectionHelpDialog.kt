package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.widget.TextView

/** Concise troubleshooting guide for first-time coffee machine pairing. */
internal object CoffeeConnectionHelpDialog {
    fun show(context: Context): AlertDialog {
        val style = TaskProductVisualStyle(context)
        val body = TextView(context).apply {
            text = context.getString(R.string.coffee_guide_help_body)
            style.apply(this, TaskProductVisualStyle.body)
            setPadding(0, style.dp(4), 0, style.dp(8))
        }
        return AppDialog.show(
            context = context,
            title = context.getString(R.string.coffee_guide_help_title),
            body = body,
            positive = AppDialog.Action(context.getString(android.R.string.ok)) {},
        )
    }
}
