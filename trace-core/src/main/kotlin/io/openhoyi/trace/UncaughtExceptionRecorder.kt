package io.openhoyi.trace

/**
 * Default UncaughtExceptionHandler wrapper that synchronously persists local crash diagnostics
 * and always delegates to the previously registered handler.
 */
class UncaughtExceptionRecorder(
    private val previousHandler: Thread.UncaughtExceptionHandler?,
    private val onCrash: (Thread, Throwable) -> Unit,
) : Thread.UncaughtExceptionHandler {
    private val handlingOnThread = ThreadLocal.withInitial { false }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        if (handlingOnThread.get() != true) {
            handlingOnThread.set(true)
            try {
                onCrash(thread, throwable)
            } catch (_: Throwable) {
                // Never crash or prevent delegation to the original handler.
            } finally {
                handlingOnThread.set(false)
            }
        }
        previousHandler?.uncaughtException(thread, throwable)
    }

    companion object {
        private val installLock = Any()

        /**
         * Installs a process-wide recorder at most once while preserving the prior default handler.
         * Returns true if newly installed, false if an UncaughtExceptionRecorder was already active.
         */
        fun installOnce(onCrash: (Thread, Throwable) -> Unit): Boolean = installOnce(
            getDefault = Thread::getDefaultUncaughtExceptionHandler,
            setDefault = Thread::setDefaultUncaughtExceptionHandler,
            onCrash = onCrash,
        )

        internal fun installOnce(
            getDefault: () -> Thread.UncaughtExceptionHandler?,
            setDefault: (Thread.UncaughtExceptionHandler?) -> Unit,
            onCrash: (Thread, Throwable) -> Unit,
        ): Boolean = synchronized(installLock) {
            val existing = getDefault()
            if (existing is UncaughtExceptionRecorder) return false
            setDefault(UncaughtExceptionRecorder(existing, onCrash))
            true
        }
    }
}
