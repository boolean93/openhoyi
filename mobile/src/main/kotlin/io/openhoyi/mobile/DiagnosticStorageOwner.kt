package io.openhoyi.mobile

import android.os.Handler
import android.os.Looper

/** Only the diagnostic journal is exposed here; no recipes, history, exports or APKs. */
internal class DiagnosticStorageOwner(app: MobileApplication) {
    private val handler = Handler(Looper.getMainLooper())
    val controller = DiagnosticStorageController { clear, done ->
        val callback: (io.openhoyi.trace.TraceStore.StorageInfo?, Throwable?) -> Unit = { info, failure ->
            var clearCrashFailed = false
            if (clear && failure == null) {
                clearCrashFailed = !app.crashReports.clear()
                DiagnosticLogShare.clearCache(app)
            }
            val crashBytes = app.crashReports.storageBytes()
            val effectiveFailure = failure ?: if (clearCrashFailed) {
                java.io.IOException("Failed to clear crash reports")
            } else {
                null
            }
            handler.post {
                done(if (effectiveFailure != null) Result.failure(effectiveFailure)
                    else if (info != null) Result.success(info.bytes + crashBytes)
                    else Result.failure(IllegalStateException("Missing diagnostic storage result")))
            }
        }
        if (clear) app.logs.clear(callback) else app.logs.storageInfo(callback)
    }
}
