package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test

class HomeDirectPresetSlotsTest {
    @Test fun extractionListsOnlyTheFourRecipeSlots() {
        assertEquals(listOf(1, 2, 3, 4), HomeDirectPresetSlots.visible(false, includeLever = false, includeLast = false))
        assertEquals(listOf(1, 2, 3, 4), HomeDirectPresetSlots.visible(true, includeLever = false, includeLast = false))
    }

    @Test fun homeOmitsLastSlotWhenNoRecentRecordExists() {
        assertEquals(listOf(1, 2, 3, 4), HomeDirectPresetSlots.visible(false, includeLever = true, includeLast = false))
        assertEquals(listOf(0, 1, 2, 3, 4), HomeDirectPresetSlots.visible(true, includeLever = true, includeLast = false))
    }

    @Test fun sameDeviceSentOrUnacknowledgedUnknownMakesLeverCardVisible() {
        val store = MachineLeverRecipeStore(object : MachineLeverRecipeStore.Storage {
            override fun read(): String? = null
            override fun write(value: String) = true
        })
        val snapshot = MachineLeverRecipeStore.Snapshot("aa:bb", "draft-one", "Recipe",
            "08825c0046031e5a0000009608019000000000d8", 1234L, "1.1.5")
        fun slots(address: String?) = HomeDirectPresetSlots.visible(
            HomeLeverShortcut.isVisible(store.recordFor(address), store.attemptFor(address)),
        )
        val shortcuts = listOf(1, 2, 3, 4, HomeDirectPresetSlots.LAST)
        assertEquals(shortcuts, slots(snapshot.address))
        val failedToken = requireNotNull(store.begin(snapshot))
        assertEquals(shortcuts, slots(snapshot.address)) // first pending stays hidden
        assertTrue(store.complete(failedToken, MachineLeverRecipeStore.State.FAILED))
        assertEquals(shortcuts, slots(snapshot.address))
        val unknownToken = requireNotNull(store.begin(snapshot))
        assertEquals(shortcuts, slots(snapshot.address)) // pending stays hidden
        assertTrue(store.complete(unknownToken, MachineLeverRecipeStore.State.UNKNOWN))
        // First unacknowledged UNKNOWN must stay visible on the same device so the user can acknowledge it.
        assertEquals(listOf(0) + shortcuts, slots(snapshot.address))
        assertEquals(shortcuts, slots("other-device"))
        assertEquals(shortcuts, slots(null))
        assertTrue(store.acknowledge(unknownToken))
        assertEquals(shortcuts, slots(snapshot.address)) // acknowledged without a SENT record hides again
        assertTrue(store.complete(requireNotNull(store.begin(snapshot)), MachineLeverRecipeStore.State.SENT))
        assertEquals(listOf(0) + shortcuts, slots(snapshot.address))
        assertEquals(shortcuts, slots("other-device"))
        assertEquals(shortcuts, slots(null))
        assertTrue(store.complete(requireNotNull(store.begin(snapshot)), MachineLeverRecipeStore.State.UNKNOWN))
        assertEquals(listOf(0) + shortcuts, slots(snapshot.address)) // unknown cannot erase previous SENT
        assertTrue(store.blocked)
    }
}
