package io.openhoyi.trace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UncaughtExceptionRecorderTest {
    @Test
    fun recordsThenDelegatesToPreviousHandler() {
        val order = mutableListOf<String>()
        var delegatedThread: Thread? = null
        var delegatedThrowable: Throwable? = null
        val previous = Thread.UncaughtExceptionHandler { t, e ->
            order += "previous"
            delegatedThread = t
            delegatedThrowable = e
        }
        val recorder = UncaughtExceptionRecorder(previous) { _, _ ->
            order += "record"
        }

        val thread = Thread("worker-1")
        val error = IllegalStateException("crash")
        recorder.uncaughtException(thread, error)

        assertEquals(listOf("record", "previous"), order)
        assertSame(thread, delegatedThread)
        assertSame(error, delegatedThrowable)
    }

    @Test
    fun stillDelegatesWhenPersistenceThrowsRuntimeExceptionOrError() {
        var delegatedCount = 0
        val previous = Thread.UncaughtExceptionHandler { _, _ -> delegatedCount++ }

        val throwingRuntime = UncaughtExceptionRecorder(previous) { _, _ ->
            throw IllegalStateException("disk full")
        }
        throwingRuntime.uncaughtException(Thread.currentThread(), RuntimeException("primary-1"))
        assertEquals(1, delegatedCount)

        val throwingError = UncaughtExceptionRecorder(previous) { _, _ ->
            throw OutOfMemoryError("simulated oom")
        }
        throwingError.uncaughtException(Thread.currentThread(), RuntimeException("primary-2"))
        assertEquals(2, delegatedCount)
    }

    @Test
    fun installOnceIsIdempotentAndPreservesOriginalHandler() {
        val calls = mutableListOf<String>()
        var current: Thread.UncaughtExceptionHandler? = Thread.UncaughtExceptionHandler { _, _ ->
            calls += "original"
        }

        val first = UncaughtExceptionRecorder.installOnce(
            getDefault = { current },
            setDefault = { current = it },
            onCrash = { _, _ -> calls += "first-recorder" },
        )
        val second = UncaughtExceptionRecorder.installOnce(
            getDefault = { current },
            setDefault = { current = it },
            onCrash = { _, _ -> calls += "second-recorder" },
        )

        assertTrue(first)
        assertFalse(second)
        assertTrue(current is UncaughtExceptionRecorder)

        current!!.uncaughtException(Thread.currentThread(), RuntimeException("test"))
        assertEquals(listOf("first-recorder", "original"), calls)
    }

    @Test
    fun preventsReEntrantRecursionAndHandlesNullPreviousHandler() {
        var recordAttempts = 0
        var delegated = 0
        lateinit var recorder: UncaughtExceptionRecorder
        recorder = UncaughtExceptionRecorder(Thread.UncaughtExceptionHandler { _, _ -> delegated++ }) { t, e ->
            recordAttempts++
            if (recordAttempts == 1) {
                // Simulate re-entrant call on the same thread.
                recorder.uncaughtException(t, RuntimeException("nested"))
            }
        }

        recorder.uncaughtException(Thread.currentThread(), RuntimeException("outer"))
        assertEquals(1, recordAttempts)
        assertEquals(2, delegated)

        // Also safe when previousHandler is null.
        var nullPrevRecorded = false
        val standalone = UncaughtExceptionRecorder(null) { _, _ -> nullPrevRecorded = true }
        standalone.uncaughtException(Thread.currentThread(), RuntimeException("no-prev"))
        assertTrue(nullPrevRecorded)
    }
}
