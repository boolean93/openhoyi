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

    @Test
    fun v3ArchiveFieldsPhaseCostAndStrictWhitelistWork() {
        val storage = MemoryStorage()
        var now = 1_766_210_000_000L
        val store = BeanMetadataStore(storage, clock = { now })

        store.editBeanProfile("bean-1") {
            it.copy(
                displayName = "埃塞\u0007 班莎 日晒",
                flavorNotes = "草莓\n柑橘",
                roaster = "治光师",
                country = "埃塞俄比亚",
                region = "西达摩 班莎",
                farm = "Bombe 处理站",
                process = "日晒",
                variety = "原生种",
                altitude = "2100m",
                roastLevel = "中浅",
                agtron = 72,
                restDays = 7,
                peakDays = 30,
                brewStyle = "esp",
                rating = 5,
                brewNotes = "92度1:2.2\n甜感最好",
                pinned = true,
                defaultDoseMg = 18_000L,
            )
        }
        store.editBatchProfile("batch-1") {
            it.copy(
                lotCode = "2026-B04",
                roastedOnOverride = "2026-12-01",
                priceCents = 12_800L,
                currency = "CNY",
                storageStatus = "stock",
                remark = "双十二活动价",
            )
        }
        assertEquals(true, storage.raw!!.contains("\"schema\":3"))

        val reopened = BeanMetadataStore(storage)
        val m = reopened.metadataOf("bean-1")
        assertEquals("埃塞 班莎 日晒", m.displayName)
        assertEquals("草莓 · 柑橘", m.flavorNotes)
        assertEquals("治光师", m.roaster)
        assertEquals("埃塞俄比亚", m.country)
        assertEquals("西达摩 班莎", m.region)
        assertEquals("Bombe 处理站", m.farm)
        assertEquals("日晒", m.process)
        assertEquals("原生种", m.variety)
        assertEquals("2100m", m.altitude)
        assertEquals("中浅", m.roastLevel)
        assertEquals(72, m.agtron)
        assertEquals(7, m.restDays)
        assertEquals(30, m.peakDays)
        assertEquals("ESP", m.brewStyle)
        assertEquals(5, m.rating)
        assertEquals("92度1:2.2\n甜感最好", m.brewNotes)
        assertEquals(true, m.pinned)
        assertEquals(now, m.updatedAt["roaster"])

        val bm = reopened.batchMetadataOf("batch-1")
        assertEquals("2026-B04", bm.lotCode)
        assertEquals("2026-12-01", bm.roastedOnOverride)
        assertEquals(12_800L, bm.priceCents)
        assertEquals("CNY", bm.currency)
        assertEquals("STOCK", bm.storageStatus)
        assertEquals("双十二活动价", bm.remark)

        // Effective roastedOn & Bean.phase() strict semantics (days < restDays = RESTING, restDays..peakDays = PEAK, > peakDays = DECLINE)
        val batch = io.openhoyi.bean.BeanBatch(
            id = "batch-1",
            bean = io.openhoyi.bean.Bean("bean-1", "Original"),
            initialMg = 250_000L,
            roastedOn = java.time.LocalDate.of(2026, 11, 20),
        )
        assertEquals(java.time.LocalDate.of(2026, 12, 1), reopened.effectiveRoastedOn(batch))

        val resting = reopened.beanPhase(batch, today = java.time.LocalDate.of(2026, 12, 6))
        assertEquals(BeanMetadataStore.BeanPhase.RESTING, resting.phase)
        assertEquals(5, resting.daysSinceRoast)
        assertEquals(2, resting.daysRemainingInPhase)

        val peakStart = reopened.beanPhase(batch, today = java.time.LocalDate.of(2026, 12, 8))
        assertEquals(BeanMetadataStore.BeanPhase.PEAK, peakStart.phase)
        assertEquals(7, peakStart.daysSinceRoast)
        assertEquals(23, peakStart.daysRemainingInPhase)

        val peakEnd = reopened.beanPhase(batch, today = java.time.LocalDate.of(2026, 12, 31))
        assertEquals(BeanMetadataStore.BeanPhase.PEAK, peakEnd.phase)
        assertEquals(30, peakEnd.daysSinceRoast)
        assertEquals(0, peakEnd.daysRemainingInPhase)

        val decline = reopened.beanPhase(batch, today = java.time.LocalDate.of(2027, 1, 1))
        assertEquals(BeanMetadataStore.BeanPhase.DECLINE, decline.phase)
        assertEquals(31, decline.daysSinceRoast)
        assertEquals(1, decline.daysPastPeak)

        // Cost calculation: ¥128 / 250g = ¥0.512/g; 18g cup = ¥9.216
        val cost = reopened.beanCost(batch)!!
        assertEquals(51.2, cost.pricePerGramCents, 0.01)
        assertEquals(921.6, cost.costPerCupCents!!, 0.05)

        // Clearing roastedOnOverride explicitly hides immutable ledger roastedOn
        reopened.setRoastedOnOverride("batch-1", null)
        assertNull(reopened.effectiveRoastedOn(batch))

        // Unknown key in v3 must fail closed
        val badKey = storage.raw!!.replace("\"pinned\":true", "\"pinned\":true,\"unknownField\":1")
        assertThrows(IllegalStateException::class.java) {
            BeanMetadataStore(MemoryStorage(badKey))
        }
    }

    @Test
    fun editBeanProfilePersistsPreservesAndClearsDefaultCurveWithoutPollutingSyncTimestamps() {
        val storage = MemoryStorage()
        val store = BeanMetadataStore(storage, clock = { 1_766_300_000_000L })

        store.editBeanProfile("bean-1", updatedAtMs = 1_766_300_000_000L) {
            it.copy(roaster = "治光师", defaultCurveId = "factory-v3-035")
        }
        assertEquals("factory-v3-035", BeanMetadataStore(storage).defaultCurveIdOf("bean-1"))
        val tsAfterCreate = BeanMetadataStore(storage).metadataOf("bean-1").updatedAt
        assertEquals(1_766_300_000_000L, tsAfterCreate["roaster"])
        assertNull(tsAfterCreate["defaultCurveId"])

        // Editing defaultCurveId alone persists & does not bump unrelated BeanShelf LWW field timestamps
        store.editBeanProfile("bean-1", updatedAtMs = 1_766_400_000_000L) {
            it.copy(defaultCurveId = "draft-11111111-1111-1111-1111-111111111111")
        }
        val afterRebind = BeanMetadataStore(storage).metadataOf("bean-1")
        assertEquals("draft-11111111-1111-1111-1111-111111111111", afterRebind.defaultCurveId)
        assertEquals(tsAfterCreate, afterRebind.updatedAt)

        // Clearing defaultCurveId to "" removes it from serialized JSON while preserving other fields
        store.editBeanProfile("bean-1", updatedAtMs = 1_766_500_000_000L) {
            it.copy(defaultCurveId = "")
        }
        assertNull(BeanMetadataStore(storage).defaultCurveIdOf("bean-1"))
        assertEquals("治光师", BeanMetadataStore(storage).metadataOf("bean-1").roaster)
        assertEquals(false, storage.raw!!.contains("defaultCurveId"))
    }
}
