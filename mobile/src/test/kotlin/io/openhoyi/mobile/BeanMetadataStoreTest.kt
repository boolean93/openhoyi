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
}
