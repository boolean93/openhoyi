package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultBeanPreferenceTest {
    private class MemoryStorage : DefaultBeanPreference.Storage {
        var beanId: String? = null
        var preferredBatchId: String? = null
        var doseMg: Long? = null

        override fun readBeanId(): String? = beanId
        override fun readPreferredBatchId(): String? = preferredBatchId
        override fun readDoseMg(): Long? = doseMg
        override fun write(beanId: String?, preferredBatchId: String?, doseMg: Long?) {
            this.beanId = beanId
            this.preferredBatchId = preferredBatchId
            this.doseMg = doseMg
        }
    }

    @Test
    fun setReplacesPreviousDefaultSilentlyAndNotifiesObservers() {
        val storage = MemoryStorage()
        val pref = DefaultBeanPreference(storage)
        var notifications = 0
        val unsub = pref.observe { notifications++ }

        assertNull(pref.current())
        assertEquals(0L, pref.revision)

        pref.set(beanId = "bean-a", preferredBatchId = "batch-a1", doseMg = 18_000L)
        assertEquals(DefaultBeanPreference.Config("bean-a", "batch-a1", 18_000L), pref.current())
        assertTrue(pref.isDefaultBean("bean-a"))
        assertFalse(pref.isDefaultBean("bean-b"))
        assertEquals(1L, pref.revision)
        assertEquals(1, notifications)

        // Setting identical config is a no-op.
        pref.set(beanId = "bean-a", preferredBatchId = "batch-a1", doseMg = 18_000L)
        assertEquals(1L, pref.revision)
        assertEquals(1, notifications)

        // Single-selection silent replacement.
        pref.set(beanId = "bean-b", preferredBatchId = "batch-b1", doseMg = 19_500L)
        assertEquals(DefaultBeanPreference.Config("bean-b", "batch-b1", 19_500L), pref.current())
        assertFalse(pref.isDefaultBean("bean-a"))
        assertTrue(pref.isDefaultBean("bean-b"))
        assertEquals(2L, pref.revision)
        assertEquals(2, notifications)

        unsub()
        pref.clear()
        assertNull(pref.current())
        assertEquals(3L, pref.revision)
        assertEquals(2, notifications)
    }

    @Test
    fun skipNextShotIsProcessMemoryOnlyAndResetsOnRestartOrChange() {
        val storage = MemoryStorage()
        val pref = DefaultBeanPreference(storage)

        // Cannot skip when no default bean is configured.
        assertFalse(pref.skipNextShot())
        assertFalse(pref.skipNextShot)

        pref.set(beanId = "bean-a", preferredBatchId = "batch-a1", doseMg = 18_000L)
        assertTrue(pref.skipNextShot())
        assertTrue(pref.skipNextShot)
        assertFalse(pref.skipNextShot()) // idempotent

        // Simulating app restart with the same backing storage resets skipNextShot automatically.
        val restarted = DefaultBeanPreference(storage)
        assertEquals("bean-a", restarted.current()?.beanId)
        assertFalse(restarted.skipNextShot)

        // Setting a new default bean also clears skipNextShot.
        pref.set(beanId = "bean-b", preferredBatchId = "batch-b1", doseMg = 18_000L)
        assertFalse(pref.skipNextShot)

        assertTrue(pref.skipNextShot())
        assertTrue(pref.restoreAfterSkip())
        assertFalse(pref.skipNextShot)
    }

    @Test
    fun updateDoseAndBatchOnlyApplyWhenBeanIdMatches() {
        val storage = MemoryStorage()
        val pref = DefaultBeanPreference(storage)
        pref.set(beanId = "bean-a", preferredBatchId = "batch-a1", doseMg = 18_000L)

        assertFalse(pref.updateDoseIfMatches("bean-other", 20_000L))
        assertEquals(18_000L, pref.current()?.doseMg)

        assertTrue(pref.updateDoseIfMatches("bean-a", 19_000L))
        assertEquals(19_000L, pref.current()?.doseMg)

        assertFalse(pref.updatePreferredBatchIfMatches("bean-other", "batch-x"))
        assertTrue(pref.updatePreferredBatchIfMatches("bean-a", "batch-a2"))
        assertEquals("batch-a2", pref.current()?.preferredBatchId)
    }
}
