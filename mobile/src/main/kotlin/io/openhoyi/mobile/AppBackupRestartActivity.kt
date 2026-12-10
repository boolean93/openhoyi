package io.openhoyi.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process

/**
 * Isolated helper process that terminates the main process after a restore commits to disk
 * and immediately launches a fresh MainActivity instance so every store reloads cleanly.
 */
internal class AppBackupRestartActivity : ThemedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mainPid = intent.getIntExtra(EXTRA_MAIN_PID, -1)
        if (mainPid > 0 && mainPid != Process.myPid()) {
            runCatching { Process.killProcess(mainPid) }
        }
        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(AppBackupOwner.EXTRA_BACKUP_RESTORED, true)
        }
        startActivity(launch)
        finish()
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        Runtime.getRuntime().exit(0)
    }

    companion object {
        private const val EXTRA_MAIN_PID = "io.openhoyi.mobile.BACKUP_RESTART_MAIN_PID"

        fun trigger(context: Context) {
            val intent = Intent(context, AppBackupRestartActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(EXTRA_MAIN_PID, Process.myPid())
            }
            context.startActivity(intent)
        }
    }
}
