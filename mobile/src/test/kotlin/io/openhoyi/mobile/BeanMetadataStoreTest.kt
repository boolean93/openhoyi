package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class BeanMetadataStoreTest {
    private class MemoryStorage(var raw: String? = null, var failWrites: Boolean = false) : BeanMetadataStore.Storage {
        override fun read(): String? = raw
        override fun write(value: String) {
            if (failWrites) error("Disk full")
            raw = value
        }
    }

    @Test
    fun roundTripNormalizesUpdatesAndClearsFlavorNotes() {
        val storage = MemoryStorage()
        val store = BeanMetadataStore(storage)
        assertNull(store.flavorOf("bean-1"))

        store.setFlavor("bean-1", "  茉莉花、白桃 \n 柑橘蜂蜜  ")
        assertEquals("茉莉花、白桃 · 柑橘蜂蜜", store.flavorOf("bean-1"))

        val reopened = BeanMetadataStore(storage)
        assertEquals("茉莉花、白桃 · 柑橘蜂蜜", reopened.flavorOf("bean-1"))

        reopened.setFlavor("bean-1", "佛手柑、焦糖")
        assertEquals("佛手柑、焦糖", BeanMetadataStore(storage).flavorOf("bean-1"))

        reopened.setFlavor("bean-1", "   \n  ")
        assertNull(BeanMetadataStore(storage).flavorOf("bean-1"))
    }

    @Test
    fun rejectsTooLongFlavorAndKeepsInMemoryStateOnWriteFailure() {
        val storage = MemoryStorage()
        val store = BeanMetadataStore(storage)
        store.setFlavor("bean-1", "柑橘")

        assertThrows(IllegalArgumentException::class.java) {
            store.setFlavor("bean-1", "a".repeat(BeanMetadataStore.MAX_FLAVOR_CHARS + 1))
        }
        assertEquals("柑橘", store.flavorOf("bean-1"))

        storage.failWrites = true
        assertThrows(IllegalStateException::class.java) {
            store.setFlavor("bean-1", "蓝莓")
        }
        assertEquals("柑橘", store.flavorOf("bean-1"))
    }

    @Test
    fun detectsChecksumTamperingWithoutSilentlyResetting() {
        val storage = MemoryStorage()
        val store = BeanMetadataStore(storage)
        store.setFlavor("bean-1", "花香")
        storage.raw = storage.raw!!.replace("花香", "焦苦")

        assertThrows(IllegalStateException::class.java) {
            BeanMetadataStore(storage)
        }
    }

    @Test
    fun v2MetadataAndBatchOverridesRoundTripAndUpgradeCleanlyFromV1() {
        val storage = MemoryStorage()
        val v1Store = BeanMetadataStore(storage)
        v1Store.setFlavor("bean-1", "白桃、茉莉")
        // Pure flavor-only record stays v1-compatible.
        assertEquals(true, storage.raw!!.contains("\"schema\":1"))

        val upgraded = BeanMetadataStore(storage)
        upgraded.setDisplayName("bean-1", "  瑰夏村  水洗  ")
        upgraded.setDefaultCurveId("bean-1", "factory-v3-001")
        upgraded.setDefaultDoseMg("bean-1", 18_500L)
        upgraded.setLastGrind("bean-1", "2.4")
        val opened = java.time.LocalDate.of(2026, 12, 14)
        upgraded.setOpenedOn("batch-1", opened)
        upgraded.setArchived("batch-2", true)
        assertEquals(true, storage.raw!!.contains("\"schema\":2"))

        val reopened = BeanMetadataStore(storage)
        assertEquals("白桃、茉莉", reopened.flavorOf("bean-1"))
        assertEquals("瑰夏村 水洗", reopened.displayNameOf("bean-1"))
        assertEquals("factory-v3-001", reopened.defaultCurveIdOf("bean-1"))
        assertEquals(18_500L, reopened.defaultDoseMgOf("bean-1"))
        assertEquals("2.4", reopened.lastGrindOf("bean-1"))
        assertEquals(opened, reopened.openedOnOf("batch-1"))
        assertEquals(true, reopened.isArchived("batch-2"))
        assertEquals(false, reopened.isArchived("batch-1"))

        // Tampering v2 checksum must still fail closed.
        val tampered = MemoryStorage(storage.raw!!.replace("factory-v3-001", "factory-v3-002"))
        assertThrows(IllegalStateException::class.java) {
            BeanMetadataStore(tampered)
        }
    }
}
