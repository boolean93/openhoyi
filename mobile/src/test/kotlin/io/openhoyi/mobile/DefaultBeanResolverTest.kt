package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultBeanResolverTest {
    private class MemInventoryStorage : InventoryStorage {
        private var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes.copyOf() }
    }

    private class MemTextStorage : BeanPreparation.Storage, BeanMetadataStore.Storage, BrewJournal.Storage {
        private var raw: String? = null
        override fun read(): String? = raw
        override fun write(value: String) { raw = value }
    }

    private class MemDefaultPrefStorage : DefaultBeanPreference.Storage {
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

    private fun brewingPoints(seconds: Int = 28): List<ShotPoint> =
        (0..seconds).map { sec ->
            ShotPoint(
                elapsedMs = sec * 1000L,
                pressureTenthsBar = 90,
                machineFlowTenthsMlPerSecond = 20,
                waterTenthsMl = sec * 25,
                temperatureHundredthsC = 9300,
                weightHundredthsGram = sec * 130,
                brewing = true,
            )
        }

    private fun rinsePoints(seconds: Int = 3): List<ShotPoint> =
        (0..seconds).map { sec ->
            ShotPoint(
                elapsedMs = sec * 1000L,
                pressureTenthsBar = 5,
                machineFlowTenthsMlPerSecond = 45,
                waterTenthsMl = sec * 45,
                temperatureHundredthsC = 9300,
                weightHundredthsGram = null,
                brewing = true,
            )
        }

    @Test
    fun enforcesStrictThreeTierPrecedenceAndDefaultFallbackDose() {
        val batches = listOf(
            DefaultBeanResolver.BatchSnapshot("b-a1", "bean-a", "耶加雪菲", 200_000L, archived = false),
            DefaultBeanResolver.BatchSnapshot("b-b1", "bean-b", "巴拿马瑰夏", 150_000L, archived = false),
        )
        val defaultCfg = DefaultBeanPreference.Config("bean-a", "b-a1", doseMg = null)

        // New bean without configured/last dose falls back seamlessly to 18g.
        val ready = DefaultBeanResolver.resolve(
            defaultConfig = defaultCfg,
            skipNextShot = false,
            explicitPendingDose = null,
            batches = batches,
        )
        assertEquals(
            DefaultBeanResolver.EffectiveBeanState.DefaultReady("b-a1", "bean-a", "耶加雪菲", 18_000L),
            ready,
        )

        // Tier 2: skipNextShot beats DefaultReady.
        val skipped = DefaultBeanResolver.resolve(
            defaultConfig = defaultCfg,
            skipNextShot = true,
            explicitPendingDose = null,
            batches = batches,
        )
        assertEquals(
            DefaultBeanResolver.EffectiveBeanState.SkippedForNextShot("bean-a", "耶加雪菲", 18_000L, "b-a1"),
            skipped,
        )

        // Tier 1: explicit single-cup BeanPreparation beats both skipNextShot and default bean.
        val explicitDose = BeanPreparation.Dose(
            eventId = "ev-1",
            batchId = "b-b1",
            beanId = "bean-b",
            beanName = "巴拿马瑰夏",
            amountMg = 19_000L,
            deductOnBrew = true,
        )
        val override = DefaultBeanResolver.resolve(
            defaultConfig = defaultCfg,
            skipNextShot = true,
            explicitPendingDose = explicitDose,
            batches = batches,
        )
        assertTrue(override is DefaultBeanResolver.EffectiveBeanState.ExplicitOverride)
        val resolvedOverride = override as DefaultBeanResolver.EffectiveBeanState.ExplicitOverride
        assertTrue(resolvedOverride.overridesDifferentDefault)
        assertEquals("bean-a", resolvedOverride.defaultBeanId)
        assertEquals("耶加雪菲", resolvedOverride.defaultBeanName)
    }

    @Test
    fun autoRollsOverToAnotherActiveBatchOfSameBeanWhenPreferredIsShortOrArchived() {
        val batches = listOf(
            DefaultBeanResolver.BatchSnapshot("b-old", "bean-a", "耶加雪菲", 5_000L, archived = false),
            DefaultBeanResolver.BatchSnapshot("b-arch", "bean-a", "耶加雪菲", 250_000L, archived = true),
            DefaultBeanResolver.BatchSnapshot("b-new", "bean-a", "耶加雪菲", 180_000L, archived = false),
        )
        val resolved = DefaultBeanResolver.resolve(
            defaultConfig = DefaultBeanPreference.Config("bean-a", "b-old", 18_000L),
            skipNextShot = false,
            explicitPendingDose = null,
            batches = batches,
        )
        assertEquals(
            DefaultBeanResolver.EffectiveBeanState.DefaultReady("b-new", "bean-a", "耶加雪菲", 18_000L),
            resolved,
        )
    }

    @Test
    fun surfacesInsufficientDepletedArchivedAndMissingFallbacksEvenWhenSkipped() {
        val cfg = DefaultBeanPreference.Config("bean-a", "b-1", 18_000L)

        val insufficient = DefaultBeanResolver.resolve(
            defaultConfig = cfg,
            skipNextShot = true,
            explicitPendingDose = null,
            batches = listOf(
                DefaultBeanResolver.BatchSnapshot("b-1", "bean-a", "耶加雪菲", 4_000L, archived = false),
                DefaultBeanResolver.BatchSnapshot("b-2", "bean-a", "耶加雪菲", 12_000L, archived = false),
            ),
        )
        assertEquals(
            DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient("b-2", "bean-a", "耶加雪菲", 12_000L, 18_000L),
            insufficient,
        )

        val depleted = DefaultBeanResolver.resolve(
            defaultConfig = cfg,
            skipNextShot = false,
            explicitPendingDose = null,
            batches = listOf(
                DefaultBeanResolver.BatchSnapshot("b-1", "bean-a", "耶加雪菲", 0L, archived = false),
            ),
        )
        assertEquals(DefaultBeanResolver.EffectiveBeanState.DefaultDepleted("bean-a", "耶加雪菲"), depleted)

        val archived = DefaultBeanResolver.resolve(
            defaultConfig = cfg,
            skipNextShot = false,
            explicitPendingDose = null,
            batches = listOf(
                DefaultBeanResolver.BatchSnapshot("b-1", "bean-a", "耶加雪菲", 100_000L, archived = true),
            ),
        )
        assertEquals(DefaultBeanResolver.EffectiveBeanState.DefaultArchived("bean-a", "耶加雪菲"), archived)

        val missing = DefaultBeanResolver.resolve(
            defaultConfig = cfg,
            skipNextShot = false,
            explicitPendingDose = null,
            batches = emptyList(),
            beanDisplayNameFor = { _, _ -> "绝版豆" },
        )
        assertEquals(DefaultBeanResolver.EffectiveBeanState.DefaultMissing("bean-a", "绝版豆"), missing)

        val none = DefaultBeanResolver.resolve(
            defaultConfig = null,
            skipNextShot = false,
            explicitPendingDose = null,
            batches = emptyList(),
        )
        assertEquals(DefaultBeanResolver.EffectiveBeanState.None, none)
    }

    @Test
    fun appShotsAutoClaimAcrossConsecutiveCupsAndTemporaryOverrideRevertsToDefault() {
        val inventory = BeanInventory(MemInventoryStorage())
        inventory.addBatch("add-a", BeanBatch("batch-a", Bean("bean-a", "日常SOE"), 100_000L))
        inventory.addBatch("add-b", BeanBatch("batch-b", Bean("bean-b", "周末瑰夏"), 100_000L))
        val metadata = BeanMetadataStore(MemTextStorage())
        val journal = BrewJournal(MemTextStorage())
        val prep = BeanPreparation(MemTextStorage())
        val pref = DefaultBeanPreference(MemDefaultPrefStorage())
        pref.set("bean-a", "batch-a", 18_000L)

        // Cup 1: App shot automatically claims default bean A.
        val claimed1 = DefaultBeanShotBinder.claimForAppShot("shot-1", prep, inventory, metadata, pref)
        assertNotNull(claimed1)
        assertEquals("bean-a", claimed1!!.beanId)
        assertEquals(18_000L, claimed1.amountMg)

        journal.observe(
            BrewJournal.Observation("shot-1", "factory-v3-001", 1_000L, 29_000L, 28_000L, "ENDED", null, 3600, 28, 1, null, false),
        )
        val ev1 = BeanPreparation.ShotEvidence(ShotHistory.Status.ENDED, "factory-v3-001", 7, true, 28, endedAtMs = 29_000L, points = brewingPoints())
        val report1 = prep.settlePending(journal, inventory) { ev1 }
        DefaultBeanShotBinder.onShotFinished(true, ev1, false, report1, prep, inventory, metadata, pref)
        assertEquals(BeanPreparation.SettlementOutcome.SETTLED_DEDUCTED, report1.outcome)
        assertEquals(82_000L, inventory.batches().first { it.batch.id == "batch-a" }.balanceMg)
        assertEquals("bean-a", journal.find("shot-1")?.notes?.beanId)

        // Cup 2: Explicit temporary switch to bean B overrides default A for one shot only.
        prep.prepare("manual-override-2", "batch-b", "bean-b", "周末瑰夏", 15_000L, inventory)
        val claimed2 = DefaultBeanShotBinder.claimForAppShot("shot-2", prep, inventory, metadata, pref)
        assertEquals("bean-b", claimed2?.beanId)
        assertEquals(15_000L, claimed2?.amountMg)

        journal.observe(
            BrewJournal.Observation("shot-2", "factory-v3-001", 40_000L, 68_000L, 28_000L, "ENDED", null, 3000, 28, 1, null, false),
        )
        val ev2 = BeanPreparation.ShotEvidence(ShotHistory.Status.ENDED, "factory-v3-001", 7, true, 28, endedAtMs = 68_000L, points = brewingPoints())
        val report2 = prep.settlePending(journal, inventory) { ev2 }
        DefaultBeanShotBinder.onShotFinished(true, ev2, false, report2, prep, inventory, metadata, pref)
        assertEquals(85_000L, inventory.batches().first { it.batch.id == "batch-b" }.balanceMg)
        // Default bean preference remains bean A at 18g.
        assertEquals("bean-a", pref.current()?.beanId)
        assertEquals(18_000L, pref.current()?.doseMg)

        // Cup 3: Automatically reverts back to default bean A without re-selecting.
        val claimed3 = DefaultBeanShotBinder.claimForAppShot("shot-3", prep, inventory, metadata, pref)
        assertEquals("bean-a", claimed3?.beanId)
        assertEquals(18_000L, claimed3?.amountMg)
    }

    @Test
    fun passiveLeverClaimsDefaultBeanBeyondTwoHoursWhileShortRinseReleasesCleanlyAndRevertWorks() {
        var now = 1_700_000_000_000L
        val inventory = BeanInventory(MemInventoryStorage(), clock = { now })
        inventory.addBatch("add-a", BeanBatch("batch-a", Bean("bean-a", "常驻意式"), 100_000L))
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { now })
        val journal = BrewJournal(MemTextStorage(), clock = { now })
        val prep = BeanPreparation(MemTextStorage(), clock = { now })
        val pref = DefaultBeanPreference(MemDefaultPrefStorage())
        pref.set("bean-a", "batch-a", 18_000L)

        // Advance 24 hours beyond the 2-hour passive claim window: persistent default bean still claims.
        now += 24L * 60L * 60L * 1000L
        val rinseClaim = DefaultBeanShotBinder.claimForPassiveShot(
            shotId = "lever-rinse",
            preparation = prep,
            inventory = inventory,
            metadata = metadata,
            preference = pref,
            nowMs = now,
        )
        assertNotNull(rinseClaim)
        assertTrue(prep.isPassiveClaimed("lever-rinse"))

        // Short rinse (3s) releases claim and cleans up auto-materialized dose so no stale override remains.
        journal.observe(
            BrewJournal.Observation("lever-rinse", ShotHistory.MANUAL_CURVE_ID, now, now + 3_000L, 3_000L, "ENDED", null, null, 3, 1, 3_000L, false),
        )
        val rinseEv = BeanPreparation.ShotEvidence(ShotHistory.Status.ENDED, ShotHistory.MANUAL_CURVE_ID, 6, true, 3, endedAtMs = now + 3_000L, points = rinsePoints())
        val rinseReport = prep.settlePending(journal, inventory) { rinseEv }
        assertEquals(BeanPreparation.SettlementOutcome.RELEASED_NON_EXTRACTION, rinseReport.outcome)
        DefaultBeanShotBinder.onShotFinished(true, rinseEv, true, rinseReport, prep, inventory, metadata, pref)
        assertNull(prep.current())
        assertEquals(100_000L, inventory.batches().single().balanceMg)

        // Real passive lever extraction 12 hours later claims, deducts, and supports one-tap revert.
        now += 12L * 60L * 60L * 1000L
        val realClaim = DefaultBeanShotBinder.claimForPassiveShot(
            shotId = "lever-real",
            preparation = prep,
            inventory = inventory,
            metadata = metadata,
            preference = pref,
            nowMs = now,
        )
        assertNotNull(realClaim)
        assertTrue(prep.isPassiveClaimed("lever-real"))

        journal.observe(
            BrewJournal.Observation("lever-real", ShotHistory.LEVER_AUTO_CURVE_ID, now, now + 28_000L, 28_000L, "ENDED", null, 3600, 28, 1, 28_000L, false),
        )
        val realEv = BeanPreparation.ShotEvidence(ShotHistory.Status.ENDED, ShotHistory.LEVER_AUTO_CURVE_ID, ShotHistory.RIGHT_LEVER_SLOT, true, 28, endedAtMs = now + 28_000L, points = brewingPoints())
        val realReport = prep.settlePending(journal, inventory) { realEv }
        assertEquals(BeanPreparation.SettlementOutcome.SETTLED_DEDUCTED, realReport.outcome)
        DefaultBeanShotBinder.onShotFinished(true, realEv, true, realReport, prep, inventory, metadata, pref)
        assertEquals(82_000L, inventory.batches().single().balanceMg)

        val revert = prep.revertSettledShot("lever-real", inventory, journal, "非萃取退回")
        assertEquals(BeanPreparation.RevertOutcome.REVERTED, revert)
        assertEquals(100_000L, inventory.batches().single().balanceMg)
        assertNull(journal.find("lever-real")?.notes?.beanId)
    }

    @Test
    fun skipNextShotSurvivesShortRinseAndResetsOnlyAfterRealExtraction() {
        val inventory = BeanInventory(MemInventoryStorage())
        inventory.addBatch("add-a", BeanBatch("batch-a", Bean("bean-a", "常驻豆"), 100_000L))
        val metadata = BeanMetadataStore(MemTextStorage())
        val prep = BeanPreparation(MemTextStorage())
        val pref = DefaultBeanPreference(MemDefaultPrefStorage())
        pref.set("bean-a", "batch-a", 18_000L)
        pref.skipNextShot()

        // Claim returns null while skipped (never blocks brewing).
        assertNull(DefaultBeanShotBinder.claimForAppShot("skip-rinse", prep, inventory, metadata, pref))
        val rinseEv = BeanPreparation.ShotEvidence(ShotHistory.Status.ENDED, ShotHistory.MANUAL_CURVE_ID, 6, true, 3, endedAtMs = 5_000L, points = rinsePoints())
        DefaultBeanShotBinder.onShotFinished(true, rinseEv, true, null, prep, inventory, metadata, pref)
        // Short rinse must NOT reset skipNextShot.
        assertTrue(pref.skipNextShot)

        // Real extraction completes without bean and resets skipNextShot back to false.
        assertNull(DefaultBeanShotBinder.claimForAppShot("skip-real", prep, inventory, metadata, pref))
        val realEv = BeanPreparation.ShotEvidence(ShotHistory.Status.ENDED, "factory-v3-001", 7, true, 28, endedAtMs = 35_000L, points = brewingPoints())
        DefaultBeanShotBinder.onShotFinished(true, realEv, false, null, prep, inventory, metadata, pref)
        assertFalse(pref.skipNextShot)
        assertEquals(100_000L, inventory.batches().single().balanceMg)

        // Subsequent shot automatically claims default bean again.
        val nextClaim = DefaultBeanShotBinder.claimForAppShot("after-skip", prep, inventory, metadata, pref)
        assertEquals("bean-a", nextClaim?.beanId)
    }

    @Test
    fun remembersUpdatedNormalDoseButPreservesStandardDoseOnTailClearance() {
        val inventory = BeanInventory(MemInventoryStorage())
        inventory.addBatch("add-a", BeanBatch("batch-a", Bean("bean-a", "常驻豆"), 31_000L))
        val metadata = BeanMetadataStore(MemTextStorage())
        val journal = BrewJournal(MemTextStorage())
        val prep = BeanPreparation(MemTextStorage())
        val pref = DefaultBeanPreference(MemDefaultPrefStorage())
        pref.set("bean-a", "batch-a", 18_000L)

        // Cup 1: User adjusts same bean dose to 19g while stock remains (31g -> 12g) -> remembers 19g.
        prep.prepare("adj-1", "batch-a", "bean-a", "常驻豆", 19_000L, inventory)
        DefaultBeanShotBinder.claimForAppShot("shot-normal", prep, inventory, metadata, pref)
        journal.observe(
            BrewJournal.Observation("shot-normal", "factory-v3-001", 1_000L, 29_000L, 28_000L, "ENDED", null, 3800, 28, 1, null, false),
        )
        val ev1 = BeanPreparation.ShotEvidence(ShotHistory.Status.ENDED, "factory-v3-001", 7, true, 28, endedAtMs = 29_000L, points = brewingPoints())
        val report1 = prep.settlePending(journal, inventory) { ev1 }
        DefaultBeanShotBinder.onShotFinished(true, ev1, false, report1, prep, inventory, metadata, pref)
        assertEquals(19_000L, pref.current()?.doseMg)
        assertEquals(19_000L, metadata.defaultDoseMgOf("bean-a"))

        // Cup 2: Remainder clearance uses last 12g (12g -> 0g) -> standard default dose stays 19g.
        prep.prepare("tail-2", "batch-a", "bean-a", "常驻豆", 12_000L, inventory)
        DefaultBeanShotBinder.claimForAppShot("shot-tail", prep, inventory, metadata, pref)
        journal.observe(
            BrewJournal.Observation("shot-tail", "factory-v3-001", 40_000L, 68_000L, 28_000L, "ENDED", null, 2400, 28, 1, null, false),
        )
        val ev2 = BeanPreparation.ShotEvidence(ShotHistory.Status.ENDED, "factory-v3-001", 7, true, 28, endedAtMs = 68_000L, points = brewingPoints())
        val report2 = prep.settlePending(journal, inventory) { ev2 }
        DefaultBeanShotBinder.onShotFinished(true, ev2, false, report2, prep, inventory, metadata, pref)
        assertEquals(0L, inventory.batches().single().balanceMg)
        assertEquals(19_000L, pref.current()?.doseMg)
    }
}
