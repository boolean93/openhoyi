package io.openhoyi.mobile

import io.openhoyi.mobile.ExtractionLibraryPreview.Trace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionLibraryPreviewTest {
    @Test fun libraryEntryHidesPreviousCupUntilANewTraceArrives() {
        val lastCup = Trace("last-cup")
        val preview = ExtractionLibraryPreview(lastCup)

        // Reusing or switching recipes must not affect the lifetime of a shot trace.
        assertTrue(preview.hidesRetainedCup(lastCup, liveOrUnresolved = false))
        assertFalse(preview.hidesRetainedCup(Trace("next-cup"), liveOrUnresolved = false))
    }

    @Test fun delayedBindingDoesNotMakeARetainedCupCurrent() {
        val preview = ExtractionLibraryPreview(null)
        val lastCup = Trace("last-cup")

        assertTrue(preview.hidesRetainedCup(null, liveOrUnresolved = false))
        assertTrue(preview.hidesRetainedCup(lastCup, liveOrUnresolved = false))
        assertEquals(lastCup, preview.baseline)
        assertFalse(preview.hidesRetainedCup(Trace("next-cup"), liveOrUnresolved = false))
    }

    @Test fun firstShotCanCompleteBeforeItIsRendered() {
        val preview = ExtractionLibraryPreview(Trace(null))
        assertTrue(preview.hidesRetainedCup(Trace(null), liveOrUnresolved = false))
        assertFalse(preview.hidesRetainedCup(Trace("first-cup"), liveOrUnresolved = false))
    }

    @Test fun activeOrUnresolvedCupTakesPriorityOverTheLibraryEntry() {
        val currentCup = Trace("current-cup")

        assertFalse(ExtractionLibraryPreview(currentCup).hidesRetainedCup(currentCup, liveOrUnresolved = true))
        assertFalse(ExtractionLibraryPreview(null).hidesRetainedCup(currentCup, liveOrUnresolved = true))
    }
}
