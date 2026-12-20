package io.openhoyi.mobile

import com.openhoyi.sync.engine.SyncClientEngine
import com.openhoyi.sync.engine.SyncServerHost
import com.openhoyi.sync.protocol.SyncDtos
import com.openhoyi.sync.protocol.SyncProtocol
import com.openhoyi.sync.transport.TinyHttpClient
import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong

class BeanShelfSyncBackendTest {

    private class MemBinStorage : InventoryStorage {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }

    private class MemTextStorage :
        BeanMetadataStore.Storage,
        BrewJournal.Storage,
        BeanSyncLinkStore.Storage,
        BeanSyncSecretsStore.Storage,
        BeanPreparation.Storage {
        var raw: String? = null
        override fun read(): String? = raw
        override fun write(value: String) { raw = value }
    }

    @Test
    fun processAndPackageIsolationRulesAreEnforced() {
        assertTrue(beanShelfSyncProcessAllowed("io.openhoyi.mobile", "io.openhoyi.mobile", mockMode = false))
        assertTrue(beanShelfSyncProcessAllowed("io.openhoyi.mobile", null, mockMode = false))
        assertFalse(beanShelfSyncProcessAllowed("io.openhoyi.mobile", "io.openhoyi.mobile:backup_restart", mockMode = false))
        assertFalse(beanShelfSyncProcessAllowed("io.openhoyi.mobile.mock", "io.openhoyi.mobile.mock:backup_restart", mockMode = true))
        assertFalse(beanShelfSyncProcessAllowed("io.openhoyi.mobile.mock", "io.openhoyi.mobile.mock:ai_offline_preview", mockMode = true))
        assertFalse(beanShelfSyncProcessAllowed("io.openhoyi.mobile.mock", null, mockMode = true))
        assertTrue(beanShelfSyncProcessAllowed("io.openhoyi.mobile.mock", "io.openhoyi.mobile.mock", mockMode = true))

        assertEquals(SyncProtocol.DEFAULT_PORT_RELEASE, beanShelfSyncDefaultPort("io.openhoyi.mobile", mockMode = false))
        assertEquals(SyncProtocol.DEFAULT_PORT_MOCK, beanShelfSyncDefaultPort("io.openhoyi.mobile.mock", mockMode = true))
        assertEquals(SyncProtocol.DEFAULT_PORT_MOCK, beanShelfSyncDefaultPort("io.openhoyi.mobile.mock", mockMode = false))
    }

    @Test
    fun linkAndSecretsStoresPersistVerifyChecksumsAndUnpair() {
        val linkDisk = MemTextStorage()
        val linkStore = BeanSyncLinkStore(linkDisk)
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink("bs:1001", "b1", "batch1", "1001", "cli-1", 1000L))
        linkStore.commitPeerCursor("cli-1", 5L, 2L, 2000L, "已同步 1 款豆")

        val reopenedLinks = BeanSyncLinkStore(linkDisk)
        assertEquals("batch1", reopenedLinks.findLink("bs:1001")?.localBatchId)
        assertEquals(5L, reopenedLinks.peerCursor("cli-1").lastEventSeq)
        assertEquals("已同步 1 款豆", reopenedLinks.peerCursor("cli-1").lastSyncSummary)

        linkDisk.raw = linkDisk.raw!!.replace("batch1", "batch9")
        assertThrows(IllegalStateException::class.java) { BeanSyncLinkStore(linkDisk) }

        val secretDisk = MemTextStorage()
        val secrets = BeanSyncSecretsStore(secretDisk) { "hoyi-srv-fixed" }
        assertEquals("hoyi-srv-fixed", secrets.serverId())
        secrets.savePairedDevice(
            BeanSyncSecretsStore.PairedDevice("cli-1", SyncProtocol.APP_ID_BEANSHELF, "5.64.27", "Pixel 9", "tok-123", 1000L),
        )
        val reopenedSecrets = BeanSyncSecretsStore(secretDisk)
        assertEquals("tok-123", reopenedSecrets.authTokenOf("cli-1"))
        assertTrue(reopenedSecrets.unpairDevice("cli-1"))
        assertNull(BeanSyncSecretsStore(secretDisk).authTokenOf("cli-1"))
    }

    @Test
    fun endToEndHandshakeHandlesReconcileLwwFloorClampBrewsRevertsAndNotes() {
        val clock = AtomicLong(1_766_218_000_000L)
        val invStorage = MemBinStorage()
        val metaStorage = MemTextStorage()
        val journalStorage = MemTextStorage()
        val prepStorage = MemTextStorage()
        val linkStorage = MemTextStorage()
        val secretStorage = MemTextStorage()

        val inventory = BeanInventory(invStorage, clock = { clock.get() })
        val metadata = BeanMetadataStore(metaStorage, clock = { clock.get() })
        val journal = BrewJournal(journalStorage, clock = { clock.get() })
        val preparation = BeanPreparation(prepStorage, clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(linkStorage)
        val secretsStore = BeanSyncSecretsStore(secretStorage) { "hoyi-srv-e2e" }

        // Seed OpenHOYI local beans:
        // 1) Existing bean that matches BeanShelf bean "1001" (same name + roastDate, 180g local vs 162g cellar -> -18g reconcile)
        inventory.addBatch(
            "local-add-1",
            BeanBatch("batch-local-1", Bean("bean-local-1", "埃塞 班莎 日晒"), 250_000L, LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 1)),
            1_766_200_000_000L,
        )
        inventory.adjust("local-adj-1", "batch-local-1", -70_000L, "本地初始消耗", 1_766_201_000_000L) // balance = 180g
        metadata.setDefaultDoseMg("bean-local-1", 19_000L, updatedAtMs = 5000L)
        metadata.setDefaultCurveId("bean-local-1", "factory-v3-002")
        metadata.setLastGrind("bean-local-1", "DF64 12.5")

        // 2) OpenHOYI-only active bean -> should export as newFromServer (linkId = hy:batch-hoyi-only)
        inventory.addBatch(
            "local-add-2",
            BeanBatch("batch-hoyi-only", Bean("bean-hoyi-only", "巴拿马 瑰夏"), 100_000L, null, LocalDate.of(2026, 12, 10)),
            1_766_202_000_000L,
        )
        metadata.setDefaultCurveId("bean-hoyi-only", "seq-preset-pour")

        // 3) Unsettled deferred preparation intent (MUST NEVER leak into sync ledger!)
        preparation.prepare("prep-deferred-1", "batch-local-1", "bean-local-1", "埃塞 班莎 日晒", 18_000L, inventory)

        // 4) Committed real extraction shot-1 (with PR #327 compensated temperature!) + shot-2 reverted BEFORE sync
        inventory.consume("shot-dose:shot-1", "batch-local-1", 18_000L, 1_766_210_000_000L)
        // Restore 18g so balance before reconcile is still 180g? Let's keep balance = 162g after consume or adjust;
        // Wait: 180g - 18g = 162g! Let's make cellar balance = 150g so reconcile delta = -12g.
        journal.observe(
            BrewJournal.Observation(
                id = "shot-1",
                curveId = "factory-v3-002",
                startedAtMs = 1_766_210_000_000L,
                endedAtMs = 1_766_210_029_000L,
                elapsedMs = 29_000L,
                status = "ENDED",
                reason = "TARGET_WEIGHT",
                weightHundredthsGram = 3820,
                observedMachineElapsedSeconds = 29,
                timingEvidenceVersion = 1,
            ),
        )
        journal.edit("shot-1", BrewJournal.Notes("bean-local-1", "埃塞 班莎 日晒", 18_000L, "DF64 12.5", "", "前段焦糖香", "", rating = 3, notesUpdatedAtMs = 1_766_210_100_000L))

        // Shot-2: deducted and reverted BEFORE first sync -> must be completely skipped (zero pollution)
        inventory.consume("shot-dose:shot-2", "batch-local-1", 18_000L, 1_766_211_000_000L)
        inventory.adjust("shot-revert:shot-2", "batch-local-1", 18_000L, "误按冲洗", 1_766_211_010_000L)
        journal.observe(
            BrewJournal.Observation(
                id = "shot-2", curveId = "factory-v3-002", startedAtMs = 1_766_211_000_000L,
                endedAtMs = 1_766_211_020_000L, elapsedMs = 20_000L, status = "ENDED", reason = null, weightHundredthsGram = 3000,
                observedMachineElapsedSeconds = 20, timingEvidenceVersion = 1,
            ),
        )

        val shotSamples = mapOf(
            "shot-1" to listOf(
                // PR #327: display = raw - comp * 10 => raw 9400 with comp=+15 (1.5C offset) => 9250 (92.50C)
                ShotPoint(5000L, 85, 22, 200, 9400, 100, 120, brewing = true, beverageHundredthsGram = 100, brewCompensationTenthsC = 15),
                ShotPoint(15000L, 91, 18, 420, 9420, 2100, 160, brewing = true, beverageHundredthsGram = 2100, brewCompensationTenthsC = 15),
                ShotPoint(29000L, 65, 16, 560, 9380, 3820, 150, brewing = true, beverageHundredthsGram = 3820, brewCompensationTenthsC = 15),
            ),
        )

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0-dev.299",
            deviceName = "Xiaomi Pad 6",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { id -> shotSamples[id].orEmpty() },
            curveMetaProvider = { id ->
                if (id == "seq-preset-pour") {
                    BeanShelfCurveMeta("V60 三段自动手冲", SyncProtocol.BREW_MODE_AUTO_POUR, 92, "")
                } else {
                    BeanShelfCurveMeta("经典 9 bar 变压", SyncProtocol.BREW_MODE_ESPRESSO, 93, "https://openhoyi/curve/1")
                }
            },
            clock = { clock.get() },
        )

        val serverHost = SyncServerHost(backend) { clock.get() }
        val port = serverHost.start(0, true)
        try {
            val client = SyncClientEngine(TinyHttpClient()) { clock.get() }
            val pin = serverHost.rotatePin().pin
            val pairReq = SyncDtos.PairRequest().apply {
                clientId = "bs-cli-phone"
                clientAppId = SyncProtocol.APP_ID_BEANSHELF
                clientVersionName = "5.64.27"
                clientDeviceName = "Pixel 9"
                this.pin = pin
            }
            val token = client.requestPairing("127.0.0.1", port, pairReq).authToken!!

            // ---- Sync Round 1: Reconcile, LWW merge, Inbound filter, Ledger floor clamp, Real brew push ----
            val round1Brews = mutableListOf<SyncDtos.BrewRecordDto>()
            val round1Reverts = mutableListOf<SyncDtos.RevertedShotDto>()
            val round1NewServerBeans = mutableListOf<SyncDtos.BeanSnapshotDto>()
            val round1MergedBeans = mutableListOf<SyncDtos.BeanSnapshotDto>()
            val round1Warnings = mutableListOf<SyncDtos.SyncWarningDto>()
            val round1NonShotServerEvents = mutableListOf<SyncDtos.LedgerEventDto>()
            var lastEventSeq = 0L
            var lastBrewSeq = 0L
            var lastSyncMs = 0L

            val delegate1 = object : SyncClientEngine.SyncClientDelegate {
                override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                override fun getClientVersionName() = "5.64.27"
                override fun getClientDeviceName() = "Pixel 9"
                override fun getLastServerEventSeq(serverId: String) = lastEventSeq
                override fun getLastServerBrewSeq(serverId: String) = lastBrewSeq
                override fun getLastSyncMs(serverId: String) = lastSyncMs

                override fun collectUnlinkedCellarBeans(serverId: String) = listOf(
                    SyncDtos.UnlinkedCellarBean().apply {
                        externalBeanId = "1001"
                        name = "埃塞-班莎 日晒"
                        roastDateIso = "2026-12-01"
                        initialMg = 250_000L
                        balanceMg = 150_000L // Local has 162g -> expect reconcile delta -12g
                        status = SyncProtocol.STATUS_STOCK
                    },
                )

                override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {
                    assertEquals(1, matchedLinks.size)
                    assertEquals("bs:1001", matchedLinks[0].linkId)
                    assertEquals(-12_000L, matchedLinks[0].reconcileDeltaMg)
                    assertEquals(150_000L, matchedLinks[0].alignedBalanceMg)
                }

                override fun collectBeansToSync(serverId: String, sinceMs: Long) = listOf(
                    // Matched bean 1001: richer archive + older defaultDoseMg (18g @ ts=1000 < local 19g @ ts=5000)
                    SyncDtos.BeanSnapshotDto().apply {
                        linkId = "bs:1001"
                        externalBeanId = "1001"
                        name = "埃塞 班莎 日晒"
                        roaster = "治光师"
                        roastLevel = "" // explicitly unset, must NOT turn into "浅烘"
                        defaultDoseMg = 18_000L
                        flavorNotes = listOf("草莓", "柑橘", "红茶")
                        storageStatus = SyncProtocol.STATUS_STOCK
                        fieldUpdatedAtMs["roaster"] = 6000L
                        fieldUpdatedAtMs["flavorNotes"] = 6000L
                        fieldUpdatedAtMs["defaultDoseMg"] = 1000L
                    },
                    // New CHILLED bean -> allowed to create locally
                    SyncDtos.BeanSnapshotDto().apply {
                        linkId = "bs:2002"
                        externalBeanId = "2002"
                        name = "哥伦比亚 粉红波旁"
                        initialMg = 200_000L
                        balanceMg = 10_000L // only 10g left -> will test floor clamp below!
                        storageStatus = SyncProtocol.STATUS_CHILLED
                    },
                    // New TRANSIT bean -> MUST BE IGNORED
                    SyncDtos.BeanSnapshotDto().apply {
                        linkId = "bs:3003"
                        externalBeanId = "3003"
                        name = "在途蓝山"
                        initialMg = 250_000L
                        balanceMg = 250_000L
                        storageStatus = SyncProtocol.STATUS_TRANSIT
                    },
                    // Unlinked DONE bean -> MUST BE IGNORED
                    SyncDtos.BeanSnapshotDto().apply {
                        linkId = "bs:4004"
                        externalBeanId = "4004"
                        name = "去年空袋"
                        initialMg = 250_000L
                        balanceMg = 0L
                        storageStatus = SyncProtocol.STATUS_DONE
                        archived = true
                    },
                )

                override fun applyBeansFromServer(
                    serverId: String,
                    mergedBeans: List<SyncDtos.BeanSnapshotDto>,
                    newFromServer: List<SyncDtos.BeanSnapshotDto>,
                ) {
                    round1MergedBeans.addAll(mergedBeans)
                    round1NewServerBeans.addAll(newFromServer)
                }

                override fun collectOutgoingLedgerEvents(serverId: String) = listOf(
                    // Concurrent over-deduction on bs:2002 (has 10g, deduct -15g -> expect +5g floor clamp -> 0g!)
                    SyncDtos.LedgerEventDto().apply {
                        eventId = "cellar-log:9001"
                        linkId = "bs:2002"
                        kind = SyncProtocol.LEDGER_KIND_BREW_MANUAL
                        deltaMg = -15_000L
                        occurredAtMs = 1_766_215_000_000L
                        reason = "手冲 V60 · 扣粉 15g"
                    },
                )

                override fun applyServerLedgerEvents(
                    serverId: String,
                    appliedClientEventIds: List<String>,
                    nonShotServerEvents: List<SyncDtos.LedgerEventDto>,
                    warnings: List<SyncDtos.SyncWarningDto>,
                ) {
                    round1NonShotServerEvents.addAll(nonShotServerEvents)
                    round1Warnings.addAll(warnings)
                }

                override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = listOf(
                    // Newer note/rating for shot-1 -> should update OpenHOYI BrewJournal
                    SyncDtos.BrewNoteUpdateDto().apply {
                        shotId = "shot-1"
                        rating = 5
                        taste = "冷却后莓果酸质更亮"
                        grind = "DF64 12.5"
                        notesUpdatedAtMs = 1_766_217_500_000L
                    },
                    // Manual non-HOYI brew ID -> MUST NEVER be inserted into OpenHOYI BrewJournal!
                    SyncDtos.BrewNoteUpdateDto().apply {
                        shotId = "manual-v60-999"
                        rating = 5
                        taste = "豆仓手冲"
                        notesUpdatedAtMs = 1_766_217_500_000L
                    },
                )

                override fun applyBrewsFromServer(
                    serverId: String,
                    brews: List<SyncDtos.BrewRecordDto>,
                    revertedShots: List<SyncDtos.RevertedShotDto>,
                    serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>,
                ) {
                    round1Brews.addAll(brews)
                    round1Reverts.addAll(revertedShots)
                }

                override fun commitSyncCursors(serverId: String, eventSeq: Long, brewSeq: Long, syncedAtMs: Long) {
                    lastEventSeq = eventSeq
                    lastBrewSeq = brewSeq
                    lastSyncMs = syncedAtMs
                }
            }

            val report1 = client.runFullSync("127.0.0.1", port, "bs-cli-phone", token, delegate1)
            assertEquals(1, report1.reconciledLinks)
            // Inbound filter verified: only bean-local-1, bean-hoyi-only, and bs:2002 exist (TRANSIT & unlinked DONE skipped!)
            assertEquals(3, inventory.batches().size)
            assertEquals("治光师", metadata.metadataOf("bean-local-1").roaster)
            assertEquals("草莓 · 柑橘 · 红茶", metadata.flavorOf("bean-local-1"))
            assertEquals("", metadata.metadataOf("bean-local-1").roastLevel) // unset preserved!
            assertEquals(19_000L, metadata.defaultDoseMgOf("bean-local-1")) // local newer LWW won!

            // Outbound OpenHOYI-only bean exported with AUTO_POUR -> HAND style inferred
            assertEquals(1, round1NewServerBeans.size)
            assertEquals("hy:batch-hoyi-only", round1NewServerBeans[0].linkId)
            assertEquals("HAND", round1NewServerBeans[0].brewStyle)

            // Floor clamp verified on bs:2002 (10g + 5g clamp - 15g manual brew = 0g)
            assertEquals(1, round1Warnings.size)
            assertEquals(SyncProtocol.WARN_BALANCE_FLOOR_CLAMPED, round1Warnings[0].code)
            val batch2002Id = linkStore.findLink("bs:2002")!!.localBatchId
            assertEquals(0L, inventory.batches().first { it.batch.id == batch2002Id }.balanceMg)
            // Reconcile & sync-add & sync-floor-clamp events never echoed back in serverEvents!
            assertTrue(round1NonShotServerEvents.none { SyncProtocol.isInternalSyncEventId(it.eventId) })
            // Deferred bean_preparation intent never exported!
            assertTrue(round1NonShotServerEvents.none { it.eventId == "prep-deferred-1" })

            // Real extraction shot-1 pushed with PR #327 compensated temp (avg of 9250, 9270, 9230 = 9250)
            assertEquals(1, round1Brews.size)
            val pushedBrew = round1Brews[0]
            assertEquals("shot-1", pushedBrew.shotId)
            assertEquals("bs:1001", pushedBrew.linkId)
            assertEquals(9250, pushedBrew.measuredTempAvgHundredthsC)
            assertEquals(9230, pushedBrew.measuredTempEndHundredthsC)
            assertTrue(pushedBrew.tempCompensated)
            assertEquals(91, pushedBrew.peakPressureTenthsBar)
            assertEquals(5000L, pushedBrew.firstDropMs)
            // Shot-2 was reverted before syncing -> neither in brews nor revertedShots!
            assertTrue(round1Reverts.isEmpty())

            // Client note update applied to shot-1, and manual-v60-999 was NOT inserted into BrewJournal!
            assertEquals(5, journal.find("shot-1")!!.notes.rating)
            assertEquals("冷却后莓果酸质更亮", journal.find("shot-1")!!.notes.taste)
            assertNull(journal.find("manual-v60-999"))

            // ---- Sync Round 2: Linked DONE->archived, Shot-1 reverted AFTER sync, OpenHOYI newer note ----
            clock.addAndGet(10_000L)
            // User reverts shot-1 after it was already synced to BeanShelf!
            inventory.adjust("shot-revert:shot-1", "batch-local-1", 18_000L, "撤销误关联萃取", clock.get())

            val round2Reverts = mutableListOf<SyncDtos.RevertedShotDto>()
            val delegate2 = object : SyncClientEngine.SyncClientDelegate {
                override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                override fun getClientVersionName() = "5.64.27"
                override fun getClientDeviceName() = "Pixel 9"
                override fun getLastServerEventSeq(serverId: String) = lastEventSeq
                override fun getLastServerBrewSeq(serverId: String) = lastBrewSeq
                override fun getLastSyncMs(serverId: String) = lastSyncMs
                override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                override fun collectBeansToSync(serverId: String, sinceMs: Long) = listOf(
                    // Linked bean 1001 marked DONE on BeanShelf -> OpenHOYI MUST archive it!
                    SyncDtos.BeanSnapshotDto().apply {
                        linkId = "bs:1001"
                        externalBeanId = "1001"
                        name = "埃塞 班莎 日晒"
                        storageStatus = SyncProtocol.STATUS_DONE
                        archived = true
                        fieldUpdatedAtMs["storageStatus"] = clock.get()
                    },
                )
                override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>) {}
                override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {}
                override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>) {
                    assertTrue(brews.isEmpty())
                    round2Reverts.addAll(revertedShots)
                }
                override fun commitSyncCursors(serverId: String, eventSeq: Long, brewSeq: Long, syncedAtMs: Long) {
                    lastEventSeq = eventSeq
                    lastBrewSeq = brewSeq
                    lastSyncMs = syncedAtMs
                }
            }

            client.runFullSync("127.0.0.1", port, "bs-cli-phone", token, delegate2)
            assertTrue(metadata.isArchived("batch-local-1"))
            assertEquals("DONE", metadata.effectiveStorageStatus("batch-local-1"))
            assertEquals(1, round2Reverts.size)
            assertEquals("shot-1", round2Reverts[0].shotId)
            assertEquals("shot-revert:shot-1", round2Reverts[0].revertEventId)
        } finally {
            serverHost.stop()
        }
    }
}
