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
    fun processAndPackageIsolationAndKeepaliveLifecycleRulesAreEnforced() {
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

        // P1: MobileService.onDestroy() must NEVER stop the LAN server while sync is enabled.
        assertFalse(BeanShelfSyncLifecyclePolicy.shouldStopOnServiceDestroy(enabled = true))
        assertTrue(BeanShelfSyncLifecyclePolicy.shouldStopOnServiceDestroy(enabled = false))
        assertTrue(BeanShelfSyncLifecyclePolicy.shouldRequestKeepalive(enabled = true, serverRunning = true, processAllowed = true))
        assertFalse(BeanShelfSyncLifecyclePolicy.shouldRequestKeepalive(enabled = false, serverRunning = true, processAllowed = true))
        assertFalse(BeanShelfSyncLifecyclePolicy.shouldRequestKeepalive(enabled = true, serverRunning = false, processAllowed = true))
        assertFalse(BeanShelfSyncLifecyclePolicy.shouldRequestKeepalive(enabled = true, serverRunning = true, processAllowed = false))
    }

    @Test
    fun initialSyncNeverReplaysPreLinkHistoricalLedgerOrBrewsAndNeverDoubleDeducts() {
        val clock = AtomicLong(1_766_300_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-p0" }

        // QA P0 fixture: initial 250g -> 12 historical shots (-18g each = -216g) + 14 historical adjustments (+36g net)
        // Total 26 non-ADD historical ledger events + 12 historical ENDED shots -> exact balance = 70g!
        val beanId = "bean-local-stock-250"
        val batchId = "batch-local-stock-250"
        inventory.addBatch(
            "add-250",
            BeanBatch(batchId, Bean(beanId, "MockDemo-NotRealStock-250g"), 250_000L, null, LocalDate.of(2026, 12, 1)),
            1_766_200_000_000L,
        )
        for (i in 1..12) {
            val sid = "hist-shot-$i"
            val ts = 1_766_200_000_000L + i * 60_000L
            inventory.consume("shot-dose:$sid", batchId, 18_000L, ts)
            journal.observe(
                BrewJournal.Observation(
                    id = sid,
                    curveId = "factory-v3-002",
                    startedAtMs = ts,
                    endedAtMs = ts + 28_000L,
                    elapsedMs = 28_000L,
                    status = "ENDED",
                    reason = "TARGET_WEIGHT",
                    weightHundredthsGram = 3600,
                    observedMachineElapsedSeconds = 28,
                    timingEvidenceVersion = 1,
                ),
            )
            journal.edit(sid, BrewJournal.Notes(beanId, "MockDemo-NotRealStock-250g", 18_000L, "12", "", "", ""))
        }
        // 14 extra historical manual adjust events (+36g net: 10x +5g = +50g, 4x -3.5g = -14g => +36g; 250 - 216 + 36 = 70g)
        for (i in 1..10) {
            inventory.adjust("hist-adj-plus-$i", batchId, 5_000L, "历史补录", 1_766_220_000_000L + i * 1000L)
        }
        for (i in 1..4) {
            inventory.adjust("hist-adj-minus-$i", batchId, -3_500L, "历史损耗", 1_766_230_000_000L + i * 1000L)
        }
        assertEquals(27, inventory.events().size) // 1 ADD + 26 historical events
        assertEquals(70_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI_MOCK,
            serverBuildType = "mock",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad 5 Pro",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )
        val serverHost = SyncServerHost(backend) { clock.get() }
        val port = serverHost.start(0, true)
        try {
            val client = SyncClientEngine(TinyHttpClient()) { clock.get() }
            fun pair(clientId: String): String {
                val pin = serverHost.rotatePin().pin
                val req = SyncDtos.PairRequest().apply {
                    this.clientId = clientId
                    clientAppId = SyncProtocol.APP_ID_BEANSHELF
                    clientVersionName = "5.64.27"
                    clientDeviceName = "BeanShelf QA"
                    this.pin = pin
                }
                return client.requestPairing("127.0.0.1", port, req).authToken!!
            }

            val token1 = pair("bs-qa-1")
            var eventSeq = 0L
            var brewSeq = 0L
            var lastSync = 0L
            val r1NewBeans = mutableListOf<SyncDtos.BeanSnapshotDto>()
            val r1ServerEvents = mutableListOf<SyncDtos.LedgerEventDto>()
            val r1Brews = mutableListOf<SyncDtos.BrewRecordDto>()

            // Round 1: Initial handshake (sinceServerEventSeq=0, sinceBrewSeq=0)
            client.runFullSync(
                "127.0.0.1", port, "bs-qa-1", token1,
                object : SyncClientEngine.SyncClientDelegate {
                    override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                    override fun getClientVersionName() = "5.64.27"
                    override fun getClientDeviceName() = "BeanShelf QA"
                    override fun getLastServerEventSeq(serverId: String) = eventSeq
                    override fun getLastServerBrewSeq(serverId: String) = brewSeq
                    override fun getLastSyncMs(serverId: String) = lastSync
                    override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                    override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                    override fun collectBeansToSync(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BeanSnapshotDto>()
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>, report: SyncClientEngine.SyncReport) {
                        r1NewBeans.addAll(newFromServer)
                        report.newBeansFromServer = newFromServer.size
                    }
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        r1ServerEvents.addAll(nonShotServerEvents)
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>, ackedShotIdsOut: MutableList<String>, ackedRevertShotIdsOut: MutableList<String>, report: SyncClientEngine.SyncReport) {
                        r1Brews.addAll(brews)
                        brews.forEach { ackedShotIdsOut.add(it.shotId) }
                        revertedShots.forEach { ackedRevertShotIdsOut.add(it.shotId) }
                        report.newBrewsApplied = brews.size
                    }
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {
                        eventSeq = eventSeqAck; brewSeq = brewSeqAck; lastSync = syncedAtMs
                    }
                },
            )

            assertEquals(1, r1NewBeans.size)
            val exportedLinkId = SyncProtocol.openHoyiLinkId(batchId)
            assertEquals(exportedLinkId, r1NewBeans[0].linkId)
            assertEquals(70_000L, r1NewBeans[0].balanceMg)
            // P0 critical assertions: ZERO pre-link historical ledger events, while 12 historical brews backfill with deductedDoseMg=0!
            assertTrue("Must not replay pre-link ledger events", r1ServerEvents.isEmpty())
            assertEquals(12, r1Brews.size)
            assertTrue(r1Brews.all { it.historicalBackfill && it.stockAlreadySettled && it.deductedDoseMg == 0L && it.doseMg == 18_000L })

            // Round 2: BeanShelf echoes back 70g STOCK -> OpenHOYI must stay 70g, not archived, and 0 brews re-pushed!
            clock.addAndGet(5_000L)
            client.runFullSync(
                "127.0.0.1", port, "bs-qa-1", token1,
                object : SyncClientEngine.SyncClientDelegate {
                    override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                    override fun getClientVersionName() = "5.64.27"
                    override fun getClientDeviceName() = "BeanShelf QA"
                    override fun getLastServerEventSeq(serverId: String) = eventSeq
                    override fun getLastServerBrewSeq(serverId: String) = brewSeq
                    override fun getLastSyncMs(serverId: String) = lastSync
                    override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                    override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                    override fun collectBeansToSync(serverId: String, sinceMs: Long) = listOf(
                        SyncDtos.BeanSnapshotDto().apply {
                            linkId = exportedLinkId
                            externalBeanId = "bs-created-99"
                            name = "MockDemo-NotRealStock-250g"
                            initialMg = 250_000L
                            balanceMg = 70_000L
                            storageStatus = SyncProtocol.STATUS_STOCK
                            archived = false
                        },
                    )
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>, report: SyncClientEngine.SyncReport) {}
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        assertTrue(nonShotServerEvents.isEmpty())
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>, ackedShotIdsOut: MutableList<String>, ackedRevertShotIdsOut: MutableList<String>, report: SyncClientEngine.SyncReport) {
                        assertTrue(brews.isEmpty())
                    }
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {
                        eventSeq = eventSeqAck; brewSeq = brewSeqAck; lastSync = syncedAtMs
                    }
                },
            )
            assertEquals(70_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)
            assertFalse(metadata.isArchived(batchId))
            assertEquals(SyncProtocol.STATUS_STOCK, metadata.effectiveStorageStatus(batchId))

            // Round 3: Pull 1 NEW shot (-18g) after linking -> ONLY this 1 new shot is exported with deductedDoseMg=18000 (70g - 18g = 52g)!
            clock.addAndGet(10_000L)
            val newShotId = "new-shot-after-link"
            inventory.consume("shot-dose:$newShotId", batchId, 18_000L, clock.get())
            journal.observe(
                BrewJournal.Observation(
                    id = newShotId,
                    curveId = "factory-v3-002",
                    startedAtMs = clock.get(),
                    endedAtMs = clock.get() + 29_000L,
                    elapsedMs = 29_000L,
                    status = "ENDED",
                    reason = "TARGET_WEIGHT",
                    weightHundredthsGram = 3650,
                    observedMachineElapsedSeconds = 29,
                    timingEvidenceVersion = 1,
                ),
            )
            journal.edit(newShotId, BrewJournal.Notes(beanId, "MockDemo-NotRealStock-250g", 18_000L, "12", "", "甜感好", ""))
            assertEquals(52_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)

            val r3Brews = mutableListOf<SyncDtos.BrewRecordDto>()
            client.runFullSync(
                "127.0.0.1", port, "bs-qa-1", token1,
                object : SyncClientEngine.SyncClientDelegate {
                    override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                    override fun getClientVersionName() = "5.64.27"
                    override fun getClientDeviceName() = "BeanShelf QA"
                    override fun getLastServerEventSeq(serverId: String) = eventSeq
                    override fun getLastServerBrewSeq(serverId: String) = brewSeq
                    override fun getLastSyncMs(serverId: String) = lastSync
                    override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                    override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                    override fun collectBeansToSync(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BeanSnapshotDto>()
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>, report: SyncClientEngine.SyncReport) {}
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {}
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>, ackedShotIdsOut: MutableList<String>, ackedRevertShotIdsOut: MutableList<String>, report: SyncClientEngine.SyncReport) {
                        r3Brews.addAll(brews)
                        brews.forEach { ackedShotIdsOut.add(it.shotId) }
                    }
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {
                        eventSeq = eventSeqAck; brewSeq = brewSeqAck; lastSync = syncedAtMs
                    }
                },
            )
            assertEquals(1, r3Brews.size)
            assertEquals(newShotId, r3Brews[0].shotId)
            assertEquals(18_000L, r3Brews[0].doseMg)
            assertEquals(18_000L, r3Brews[0].deductedDoseMg)
            assertFalse(r3Brews[0].historicalBackfill)
            assertFalse(r3Brews[0].stockAlreadySettled)

            // Round 4: Unpair + re-pair (cursor reset to 0) re-baselines at 52g with 0 ledger replay,
            // and marks all 13 pre-relink shots as historicalBackfill with deductedDoseMg=0 (never double-deducts!).
            linkStore.removeLinksForPeer("bs-qa-1")
            secretsStore.unpairDevice("bs-qa-1")
            val token2 = pair("bs-qa-1")
            val r4NewBeans = mutableListOf<SyncDtos.BeanSnapshotDto>()
            val r4Events = mutableListOf<SyncDtos.LedgerEventDto>()
            val r4Brews = mutableListOf<SyncDtos.BrewRecordDto>()
            client.runFullSync(
                "127.0.0.1", port, "bs-qa-1", token2,
                object : SyncClientEngine.SyncClientDelegate {
                    override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                    override fun getClientVersionName() = "5.64.27"
                    override fun getClientDeviceName() = "BeanShelf QA"
                    override fun getLastServerEventSeq(serverId: String) = 0L
                    override fun getLastServerBrewSeq(serverId: String) = 0L
                    override fun getLastSyncMs(serverId: String) = 0L
                    override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                    override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                    override fun collectBeansToSync(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BeanSnapshotDto>()
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>, report: SyncClientEngine.SyncReport) {
                        r4NewBeans.addAll(newFromServer)
                    }
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        r4Events.addAll(nonShotServerEvents)
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>, ackedShotIdsOut: MutableList<String>, ackedRevertShotIdsOut: MutableList<String>, report: SyncClientEngine.SyncReport) {
                        r4Brews.addAll(brews)
                        brews.forEach { ackedShotIdsOut.add(it.shotId) }
                    }
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {}
                },
            )
            assertEquals(1, r4NewBeans.size)
            assertEquals(52_000L, r4NewBeans[0].balanceMg)
            assertTrue(r4Events.isEmpty())
            assertEquals(13, r4Brews.size)
            assertTrue(r4Brews.all { it.historicalBackfill && it.stockAlreadySettled && it.deductedDoseMg == 0L })
        } finally {
            serverHost.stop()
        }
    }

    @Test
    fun symmetricP0ServerDefendsAgainstPreLinkCellarLedgerReplayAndAppliesPostLinkDeltas() {
        val clock = AtomicLong(1_766_400_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-sym-p0" }

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI_MOCK,
            serverBuildType = "mock",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad 5 Pro",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )
        val serverHost = SyncServerHost(backend) { clock.get() }
        val port = serverHost.start(0, true)
        try {
            val client = SyncClientEngine(TinyHttpClient()) { clock.get() }
            val pin = serverHost.rotatePin().pin
            val token = client.requestPairing(
                "127.0.0.1",
                port,
                SyncDtos.PairRequest().apply {
                    clientId = "bs-sym-cli"
                    clientAppId = SyncProtocol.APP_ID_BEANSHELF
                    clientVersionName = "5.64.27"
                    clientDeviceName = "BeanShelf Sym QA"
                    this.pin = pin
                },
            ).authToken!!

            var eventSeq = 0L
            var brewSeq = 0L
            var lastSync = 0L
            val r1Acked = mutableListOf<String>()

            // Round 1 (Initial link session):
            // - Bean A ("245"): snapshot 245g + erroneous same-session historical cellar-log:in (+250g) & adjust (-5g)
            // - Bean B ("160"): snapshot 160g + erroneous same-session historical cellar-log:brew (-90g)
            // Defense 1 MUST intercept all 3 so balances stay EXACTLY 245g & 160g (never 490g or 70g!).
            val linkTimeMs = clock.get()
            client.runFullSync(
                "127.0.0.1", port, "bs-sym-cli", token,
                object : SyncClientEngine.SyncClientDelegate {
                    override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                    override fun getClientVersionName() = "5.64.27"
                    override fun getClientDeviceName() = "BeanShelf Sym QA"
                    override fun getLastServerEventSeq(serverId: String) = eventSeq
                    override fun getLastServerBrewSeq(serverId: String) = brewSeq
                    override fun getLastSyncMs(serverId: String) = lastSync
                    override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                    override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                    override fun collectBeansToSync(serverId: String, sinceMs: Long) = listOf(
                        SyncDtos.BeanSnapshotDto().apply {
                            linkId = "bs:245"
                            externalBeanId = "245"
                            name = "巴拿马 红标瑰夏 245g"
                            initialMg = 250_000L
                            balanceMg = 245_000L
                            storageStatus = SyncProtocol.STATUS_STOCK
                        },
                        SyncDtos.BeanSnapshotDto().apply {
                            linkId = "bs:160"
                            externalBeanId = "160"
                            name = "埃塞 日晒老豆 160g"
                            initialMg = 250_000L
                            balanceMg = 160_000L
                            storageStatus = SyncProtocol.STATUS_STOCK
                        },
                    )
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>, report: SyncClientEngine.SyncReport) {}
                    override fun collectOutgoingLedgerEvents(serverId: String) = listOf(
                        SyncDtos.LedgerEventDto().apply {
                            eventId = "cellar-log:in-245"
                            linkId = "bs:245"
                            kind = SyncProtocol.LEDGER_KIND_ADJUST
                            deltaMg = 250_000L
                            occurredAtMs = linkTimeMs - 10_000L
                            reason = "建联前入库历史"
                        },
                        SyncDtos.LedgerEventDto().apply {
                            eventId = "cellar-log:adj-245"
                            linkId = "bs:245"
                            kind = SyncProtocol.LEDGER_KIND_ADJUST
                            deltaMg = -5_000L
                            occurredAtMs = linkTimeMs - 5_000L
                            reason = "建联前校正历史"
                        },
                        SyncDtos.LedgerEventDto().apply {
                            eventId = "cellar-log:brew-160"
                            linkId = "bs:160"
                            kind = SyncProtocol.LEDGER_KIND_BREW_MANUAL
                            deltaMg = -90_000L
                            occurredAtMs = linkTimeMs - 3_000L
                            reason = "建联前历史冲煮"
                        },
                    )
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        r1Acked.addAll(appliedClientEventIds)
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>, ackedShotIdsOut: MutableList<String>, ackedRevertShotIdsOut: MutableList<String>, report: SyncClientEngine.SyncReport) {}
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {
                        eventSeq = eventSeqAck; brewSeq = brewSeqAck; lastSync = syncedAtMs
                    }
                },
            )

            val batch245Id = linkStore.findLink("bs:245")!!.localBatchId
            val batch160Id = linkStore.findLink("bs:160")!!.localBatchId
            assertEquals(245_000L, inventory.batches().single { it.batch.id == batch245Id }.balanceMg)
            assertEquals(160_000L, inventory.batches().single { it.batch.id == batch160Id }.balanceMg)
            assertEquals(setOf("cellar-log:in-245", "cellar-log:adj-245", "cellar-log:brew-160"), r1Acked.toSet())

            // Round 2 (Subsequent session after linking):
            // - Stale pre-link event (10 minutes before linkedAtMs) -> intercepted by Defense 2!
            // - Fresh post-link manual brew (-15g) & restock (+100g) on bs:245 -> applied cleanly: 245 - 15 + 100 = 330g!
            clock.addAndGet(60_000L)
            val r2Acked = mutableListOf<String>()
            client.runFullSync(
                "127.0.0.1", port, "bs-sym-cli", token,
                object : SyncClientEngine.SyncClientDelegate {
                    override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                    override fun getClientVersionName() = "5.64.27"
                    override fun getClientDeviceName() = "BeanShelf Sym QA"
                    override fun getLastServerEventSeq(serverId: String) = eventSeq
                    override fun getLastServerBrewSeq(serverId: String) = brewSeq
                    override fun getLastSyncMs(serverId: String) = lastSync
                    override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                    override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                    override fun collectBeansToSync(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BeanSnapshotDto>()
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>, report: SyncClientEngine.SyncReport) {}
                    override fun collectOutgoingLedgerEvents(serverId: String) = listOf(
                        SyncDtos.LedgerEventDto().apply {
                            eventId = "cellar-log:stale-old-160"
                            linkId = "bs:160"
                            kind = SyncProtocol.LEDGER_KIND_BREW_MANUAL
                            deltaMg = -40_000L
                            occurredAtMs = linkTimeMs - 600_000L // 10 min before link -> Defense 2!
                            reason = "跨会话陈旧历史扣豆"
                        },
                        SyncDtos.LedgerEventDto().apply {
                            eventId = "cellar-log:post-brew-245"
                            linkId = "bs:245"
                            kind = SyncProtocol.LEDGER_KIND_BREW_MANUAL
                            deltaMg = -15_000L
                            occurredAtMs = clock.get() - 20_000L
                            reason = "手冲 V60 · 扣粉 15g"
                        },
                        SyncDtos.LedgerEventDto().apply {
                            eventId = "cellar-log:post-restock-245"
                            linkId = "bs:245"
                            kind = SyncProtocol.LEDGER_KIND_ADJUST
                            deltaMg = 100_000L
                            occurredAtMs = clock.get() - 10_000L
                            reason = "续购补货 +100g"
                        },
                    )
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        r2Acked.addAll(appliedClientEventIds)
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>, ackedShotIdsOut: MutableList<String>, ackedRevertShotIdsOut: MutableList<String>, report: SyncClientEngine.SyncReport) {}
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {
                        eventSeq = eventSeqAck; brewSeq = brewSeqAck; lastSync = syncedAtMs
                    }
                },
            )

            assertEquals(330_000L, inventory.batches().single { it.batch.id == batch245Id }.balanceMg)
            assertEquals(160_000L, inventory.batches().single { it.batch.id == batch160Id }.balanceMg)
            assertEquals(
                setOf("cellar-log:stale-old-160", "cellar-log:post-brew-245", "cellar-log:post-restock-245"),
                r2Acked.toSet(),
            )
        } finally {
            serverHost.stop()
        }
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

        // 4) Pre-link historical shot-0 (already reflected in local balance 162g; MUST NOT replay in Round 1!)
        inventory.consume("shot-dose:shot-0", "batch-local-1", 18_000L, 1_766_209_000_000L) // balance = 162g; cellar = 150g -> reconcile delta = -12g
        journal.observe(
            BrewJournal.Observation(
                id = "shot-0",
                curveId = "factory-v3-002",
                startedAtMs = 1_766_209_000_000L,
                endedAtMs = 1_766_209_027_000L,
                elapsedMs = 27_000L,
                status = "ENDED",
                reason = "TARGET_WEIGHT",
                weightHundredthsGram = 3600,
                observedMachineElapsedSeconds = 27,
                timingEvidenceVersion = 1,
            ),
        )
        journal.edit("shot-0", BrewJournal.Notes("bean-local-1", "埃塞 班莎 日晒", 18_000L, "DF64 12.5", "", "建联前历史出杯", ""))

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
                    report: SyncClientEngine.SyncReport,
                ) {
                    round1MergedBeans.addAll(mergedBeans)
                    round1NewServerBeans.addAll(newFromServer)
                    report.mergedBeansApplied = mergedBeans.size
                    report.newBeansFromServer = newFromServer.size
                }

                override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()

                override fun applyServerLedgerEvents(
                    serverId: String,
                    appliedClientEventIds: List<String>,
                    nonShotServerEvents: List<SyncDtos.LedgerEventDto>,
                    warnings: List<SyncDtos.SyncWarningDto>,
                ) {
                    round1NonShotServerEvents.addAll(nonShotServerEvents)
                    round1Warnings.addAll(warnings)
                }

                override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()

                override fun applyBrewsFromServer(
                    serverId: String,
                    brews: List<SyncDtos.BrewRecordDto>,
                    revertedShots: List<SyncDtos.RevertedShotDto>,
                    serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>,
                    ackedShotIdsOut: MutableList<String>,
                    ackedRevertShotIdsOut: MutableList<String>,
                    report: SyncClientEngine.SyncReport,
                ) {
                    round1Brews.addAll(brews)
                    round1Reverts.addAll(revertedShots)
                    brews.forEach { ackedShotIdsOut.add(it.shotId) }
                    revertedShots.forEach { ackedRevertShotIdsOut.add(it.shotId) }
                    report.newBrewsApplied = brews.size
                    report.revertedShotsApplied = revertedShots.size
                    report.serverNoteUpdatesApplied = serverNoteUpdates.size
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

            val batch2002Id = linkStore.findLink("bs:2002")!!.localBatchId
            assertEquals(10_000L, inventory.batches().first { it.batch.id == batch2002Id }.balanceMg)
            // Reconcile & sync-add & sync-floor-clamp events never echoed back in serverEvents!
            assertTrue(round1NonShotServerEvents.none { SyncProtocol.isInternalSyncEventId(it.eventId) })
            // Deferred bean_preparation intent never exported!
            assertTrue(round1NonShotServerEvents.none { it.eventId == "prep-deferred-1" })

            // Pre-link historical shot-0 backfills with historicalBackfill=true, stockAlreadySettled=true, deductedDoseMg=0!
            assertEquals(1, round1Brews.size)
            assertEquals("shot-0", round1Brews[0].shotId)
            assertTrue(round1Brews[0].historicalBackfill)
            assertTrue(round1Brews[0].stockAlreadySettled)
            assertEquals(0L, round1Brews[0].deductedDoseMg)
            assertEquals(18_000L, round1Brews[0].doseMg)
            assertTrue(round1Reverts.isEmpty())

            // ---- Post-link real extraction shot-1 (PR #327 compensated temp) + shot-2 reverted BEFORE sync ----
            clock.addAndGet(5_000L)
            inventory.consume("shot-dose:shot-1", "batch-local-1", 18_000L, clock.get())
            journal.observe(
                BrewJournal.Observation(
                    id = "shot-1",
                    curveId = "factory-v3-002",
                    startedAtMs = clock.get(),
                    endedAtMs = clock.get() + 29_000L,
                    elapsedMs = 29_000L,
                    status = "ENDED",
                    reason = "TARGET_WEIGHT",
                    weightHundredthsGram = 3820,
                    observedMachineElapsedSeconds = 29,
                    timingEvidenceVersion = 1,
                ),
            )
            journal.edit("shot-1", BrewJournal.Notes("bean-local-1", "埃塞 班莎 日晒", 18_000L, "DF64 12.5", "", "前段焦糖香", "", rating = 3, notesUpdatedAtMs = clock.get() + 100L))

            inventory.consume("shot-dose:shot-2", "batch-local-1", 18_000L, clock.get() + 1000L)
            inventory.adjust("shot-revert:shot-2", "batch-local-1", 18_000L, "误按冲洗", clock.get() + 1010L)
            journal.observe(
                BrewJournal.Observation(
                    id = "shot-2", curveId = "factory-v3-002", startedAtMs = clock.get() + 1000L,
                    endedAtMs = clock.get() + 21_000L, elapsedMs = 20_000L, status = "ENDED", reason = null, weightHundredthsGram = 3000,
                    observedMachineElapsedSeconds = 20, timingEvidenceVersion = 1,
                ),
            )

            // ---- Sync Round 2: Real brew push (PR #327 temp), skip unsynced revert shot-2, client note LWW ----
            clock.addAndGet(10_000L)
            val round2Brews = mutableListOf<SyncDtos.BrewRecordDto>()
            val round2RevertsPre = mutableListOf<SyncDtos.RevertedShotDto>()
            client.runFullSync(
                "127.0.0.1", port, "bs-cli-phone", token,
                object : SyncClientEngine.SyncClientDelegate {
                    override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                    override fun getClientVersionName() = "5.64.27"
                    override fun getClientDeviceName() = "Pixel 9"
                    override fun getLastServerEventSeq(serverId: String) = lastEventSeq
                    override fun getLastServerBrewSeq(serverId: String) = lastBrewSeq
                    override fun getLastSyncMs(serverId: String) = lastSyncMs
                    override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                    override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                    override fun collectBeansToSync(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BeanSnapshotDto>()
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>, report: SyncClientEngine.SyncReport) {}
                    override fun collectOutgoingLedgerEvents(serverId: String) = listOf(
                        // Post-link concurrent over-deduction on bs:2002 (has 10g, deduct -15g -> expect +5g floor clamp -> 0g!)
                        SyncDtos.LedgerEventDto().apply {
                            eventId = "cellar-log:9001"
                            linkId = "bs:2002"
                            kind = SyncProtocol.LEDGER_KIND_BREW_MANUAL
                            deltaMg = -15_000L
                            occurredAtMs = clock.get() - 1000L
                            reason = "手冲 V60 · 扣粉 15g"
                        },
                    )
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        round1Warnings.addAll(warnings)
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = listOf(
                        SyncDtos.BrewNoteUpdateDto().apply {
                            shotId = "shot-1"
                            rating = 5
                            taste = "冷却后莓果酸质更亮"
                            grind = "DF64 12.5"
                            notesUpdatedAtMs = clock.get() + 500L
                        },
                        SyncDtos.BrewNoteUpdateDto().apply {
                            shotId = "manual-v60-999"
                            rating = 5
                            taste = "豆仓手冲"
                            notesUpdatedAtMs = clock.get() + 500L
                        },
                    )
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>, ackedShotIdsOut: MutableList<String>, ackedRevertShotIdsOut: MutableList<String>, report: SyncClientEngine.SyncReport) {
                        round2Brews.addAll(brews)
                        round2RevertsPre.addAll(revertedShots)
                        brews.forEach { ackedShotIdsOut.add(it.shotId) }
                        revertedShots.forEach { ackedRevertShotIdsOut.add(it.shotId) }
                    }
                    override fun commitSyncCursors(serverId: String, eventSeq: Long, brewSeq: Long, syncedAtMs: Long) {
                        lastEventSeq = eventSeq
                        lastBrewSeq = brewSeq
                        lastSyncMs = syncedAtMs
                    }
                },
            )
            assertEquals(1, round1Warnings.size)
            assertEquals(SyncProtocol.WARN_BALANCE_FLOOR_CLAMPED, round1Warnings[0].code)
            assertEquals(0L, inventory.batches().first { it.batch.id == batch2002Id }.balanceMg)

            assertEquals(1, round2Brews.size)
            val pushedBrew = round2Brews[0]
            assertEquals("shot-1", pushedBrew.shotId)
            assertEquals("bs:1001", pushedBrew.linkId)
            assertEquals(9250, pushedBrew.measuredTempAvgHundredthsC)
            assertEquals(9230, pushedBrew.measuredTempEndHundredthsC)
            assertTrue(pushedBrew.tempCompensated)
            assertEquals(91, pushedBrew.peakPressureTenthsBar)
            assertEquals(5000L, pushedBrew.firstDropMs)
            assertTrue(round2RevertsPre.isEmpty())

            assertEquals(5, journal.find("shot-1")!!.notes.rating)
            assertEquals("冷却后莓果酸质更亮", journal.find("shot-1")!!.notes.taste)
            assertNull(journal.find("manual-v60-999"))

            // ---- Sync Round 3: Linked DONE->archived, Shot-1 reverted AFTER sync ----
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
                override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>, report: SyncClientEngine.SyncReport) {}
                override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {}
                override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>, ackedShotIdsOut: MutableList<String>, ackedRevertShotIdsOut: MutableList<String>, report: SyncClientEngine.SyncReport) {
                    assertTrue(brews.isEmpty())
                    round2Reverts.addAll(revertedShots)
                    revertedShots.forEach { ackedRevertShotIdsOut.add(it.shotId) }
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

    @Test
    fun legacyUpgradedPeerAutoBackfillsPersistedBaselineShotsOnceAndSkipsUnboundShots() {
        val clock = AtomicLong(1_766_500_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-legacy" }

        val beanId = "bean-legacy-1"
        val batchId = "batch-legacy-1"
        val linkId = SyncProtocol.openHoyiLinkId(batchId)
        inventory.addBatch("add-legacy", BeanBatch(batchId, Bean(beanId, "瑰夏老用户豆"), 250_000L), 1_766_400_000_000L)
        val baselineEventIds = linkedSetOf("add-legacy")
        val baselineShotIds = linkedSetOf<String>()
        for (i in 1..3) {
            val sid = "legacy-hist-$i"
            val ts = 1_766_410_000_000L + i * 60_000L
            inventory.consume("shot-dose:$sid", batchId, 18_000L, ts)
            baselineEventIds.add("shot-dose:$sid")
            baselineShotIds.add(sid)
            journal.observe(
                BrewJournal.Observation(
                    id = sid, curveId = "factory-v3-002", startedAtMs = ts, endedAtMs = ts + 28_000L,
                    elapsedMs = 28_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                    weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
                ),
            )
            journal.edit(sid, BrewJournal.Notes(beanId, "瑰夏老用户豆", 18_000L, "12", "", "历史第${i}杯", ""))
        }
        // Unbound shot (beanId == null) must NEVER be synced
        journal.observe(
            BrewJournal.Observation(
                id = "unbound-shot-1", curveId = "factory-v3-002", startedAtMs = 1_766_420_000_000L,
                endedAtMs = 1_766_420_028_000L, elapsedMs = 28_000L, status = "ENDED",
                reason = "TARGET_WEIGHT", weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
            ),
        )

        // Simulate existing peer that already completed initial handshake on older build (baselineShotIds persisted, syncedShots empty)
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink(linkId, beanId, batchId, "bs-ext-1", "bs-old-peer", 1_766_450_000_000L))
        linkStore.recordPeerLinkBaselineIfAbsent(
            "bs-old-peer",
            BeanSyncLinkStore.PeerLinkBaseline(
                linkId = linkId,
                baselineEventIndex = inventory.events().size,
                baselineEventIds = baselineEventIds,
                baselineShotIds = baselineShotIds,
                linkedAtMs = 1_766_450_000_000L,
            ),
        )
        linkStore.commitPeerCursor("bs-old-peer", inventory.events().size.toLong(), 1L, 1_766_450_000_000L, "旧版同步")

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        val begin = backend.beginSession("bs-old-peer", SyncDtos.SessionBeginRequest().apply { peerId = "bs-old-peer"; lastSyncMs = 1_766_450_000_000L })
        val ledgerResp = backend.syncLedger("bs-old-peer", SyncDtos.SyncLedgerRequest().apply { peerId = "bs-old-peer"; sessionId = begin.sessionId; sinceServerEventSeq = 0L })
        assertTrue("Pre-link ledger must remain strictly frozen", ledgerResp.serverEvents.isEmpty())

        val brewsResp = backend.syncBrews("bs-old-peer", SyncDtos.SyncBrewsRequest().apply { peerId = "bs-old-peer"; sessionId = begin.sessionId })
        assertEquals(3, brewsResp.brews.size)
        assertEquals(setOf("legacy-hist-1", "legacy-hist-2", "legacy-hist-3"), brewsResp.brews.map { it.shotId }.toSet())
        assertTrue(brewsResp.brews.all { it.historicalBackfill && it.stockAlreadySettled && it.deductedDoseMg == 0L && it.doseMg == 18_000L })

        backend.commitSession(
            "bs-old-peer",
            SyncDtos.SessionCommitRequest().apply {
                peerId = "bs-old-peer"
                sessionId = begin.sessionId
                ackedServerEventSeq = ledgerResp.serverEventSeq
                ackedServerBrewSeq = brewsResp.brewSeq
                ackedShotIds = brewsResp.brews.map { it.shotId }
            },
        )
        assertEquals(3, linkStore.peerCursor("bs-old-peer").syncedShots.size)

        // Second sync must NOT re-push any backfilled shots
        val begin2 = backend.beginSession("bs-old-peer", SyncDtos.SessionBeginRequest().apply { peerId = "bs-old-peer"; lastSyncMs = clock.get() })
        val brewsResp2 = backend.syncBrews("bs-old-peer", SyncDtos.SyncBrewsRequest().apply { peerId = "bs-old-peer"; sessionId = begin2.sessionId })
        assertTrue(brewsResp2.brews.isEmpty())
    }

    @Test
    fun syncBrewsDefersPersistenceUntilExplicitSessionCommitAck() {
        val clock = AtomicLong(1_766_510_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-ack" }

        val beanId = "bean-ack"
        val batchId = "batch-ack"
        val linkId = SyncProtocol.openHoyiLinkId(batchId)
        inventory.addBatch("add-ack", BeanBatch(batchId, Bean(beanId, "ACK 豆"), 250_000L), clock.get())
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink(linkId, beanId, batchId, "bs-ack", "cli-ack", clock.get()))
        linkStore.recordPeerLinkBaselineIfAbsent(
            "cli-ack",
            BeanSyncLinkStore.PeerLinkBaseline(linkId, inventory.events().size, setOf("add-ack"), emptySet(), clock.get()),
        )

        clock.addAndGet(5_000L)
        for (sid in listOf("shot-a", "shot-b")) {
            inventory.consume("shot-dose:$sid", batchId, 18_000L, clock.get())
            journal.observe(
                BrewJournal.Observation(
                    id = sid, curveId = "factory-v3-002", startedAtMs = clock.get(), endedAtMs = clock.get() + 28_000L,
                    elapsedMs = 28_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                    weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
                ),
            )
            journal.edit(sid, BrewJournal.Notes(beanId, "ACK 豆", 18_000L))
            clock.addAndGet(1_000L)
        }

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        // Session 1: Client calls syncBrews then drops WITHOUT calling commitSession!
        val s1 = backend.beginSession("cli-ack", SyncDtos.SessionBeginRequest().apply { peerId = "cli-ack" })
        val b1 = backend.syncBrews("cli-ack", SyncDtos.SyncBrewsRequest().apply { peerId = "cli-ack"; sessionId = s1.sessionId })
        assertEquals(setOf("shot-a", "shot-b"), b1.brews.map { it.shotId }.toSet())
        assertTrue("Must NOT persist syncedShots before session/commit", linkStore.peerCursor("cli-ack").syncedShots.isEmpty())

        // Session 2: Both shots are re-sent; client ACKs ONLY shot-a (simulating shot-b skipped locally)
        val s2 = backend.beginSession("cli-ack", SyncDtos.SessionBeginRequest().apply { peerId = "cli-ack" })
        val b2 = backend.syncBrews("cli-ack", SyncDtos.SyncBrewsRequest().apply { peerId = "cli-ack"; sessionId = s2.sessionId })
        assertEquals(setOf("shot-a", "shot-b"), b2.brews.map { it.shotId }.toSet())
        backend.commitSession(
            "cli-ack",
            SyncDtos.SessionCommitRequest().apply {
                peerId = "cli-ack"
                sessionId = s2.sessionId
                ackedServerBrewSeq = b2.brewSeq
                ackedShotIds = listOf("shot-a")
            },
        )
        assertEquals(setOf("shot-a"), linkStore.peerCursor("cli-ack").syncedShots.keys)

        // Session 3: Only un-acked shot-b is retried; after ACK, both are persisted
        val s3 = backend.beginSession("cli-ack", SyncDtos.SessionBeginRequest().apply { peerId = "cli-ack" })
        val b3 = backend.syncBrews("cli-ack", SyncDtos.SyncBrewsRequest().apply { peerId = "cli-ack"; sessionId = s3.sessionId })
        assertEquals(listOf("shot-b"), b3.brews.map { it.shotId })
        backend.commitSession(
            "cli-ack",
            SyncDtos.SessionCommitRequest().apply {
                peerId = "cli-ack"
                sessionId = s3.sessionId
                ackedServerBrewSeq = b3.brewSeq
                ackedShotIds = listOf("shot-b")
            },
        )
        assertEquals(setOf("shot-a", "shot-b"), linkStore.peerCursor("cli-ack").syncedShots.keys)

        // Revert shot-a: without ACK, revertedPushed stays false and re-sends; with ACK, persists true!
        inventory.adjust("shot-revert:shot-a", batchId, 18_000L, "退豆", clock.get())
        val s4 = backend.beginSession("cli-ack", SyncDtos.SessionBeginRequest().apply { peerId = "cli-ack" })
        val b4 = backend.syncBrews("cli-ack", SyncDtos.SyncBrewsRequest().apply { peerId = "cli-ack"; sessionId = s4.sessionId })
        assertEquals(listOf("shot-a"), b4.revertedShots.map { it.shotId })
        assertFalse(linkStore.peerCursor("cli-ack").syncedShots["shot-a"]!!.revertedPushed)

        val s5 = backend.beginSession("cli-ack", SyncDtos.SessionBeginRequest().apply { peerId = "cli-ack" })
        val b5 = backend.syncBrews("cli-ack", SyncDtos.SyncBrewsRequest().apply { peerId = "cli-ack"; sessionId = s5.sessionId })
        assertEquals(listOf("shot-a"), b5.revertedShots.map { it.shotId })
        backend.commitSession(
            "cli-ack",
            SyncDtos.SessionCommitRequest().apply {
                peerId = "cli-ack"
                sessionId = s5.sessionId
                ackedServerBrewSeq = b5.brewSeq
                ackedRevertShotIds = listOf("shot-a")
            },
        )
        assertTrue(linkStore.peerCursor("cli-ack").syncedShots["shot-a"]!!.revertedPushed)
    }

    @Test
    fun postLinkEmptiedOrArchivedBatchExportsAsDoneWhilePreLinkArchivedStaysFrozen() {
        val clock = AtomicLong(1_766_520_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-done" }

        // Pre-link archived batch (created & finished BEFORE pairing) -> MUST stay frozen!
        val preTime = clock.get() - 86_400_000L
        inventory.addBatch("add-old-done", BeanBatch("batch-old-done", Bean("bean-old-done", "建联前已喝空"), 36_000L), preTime)
        inventory.consume("shot-dose:old-shot", "batch-old-done", 36_000L, preTime + 60_000L)
        metadata.setArchived("batch-old-done", true)
        journal.observe(
            BrewJournal.Observation(
                id = "old-shot", curveId = "factory-v3-002", startedAtMs = preTime + 60_000L,
                endedAtMs = preTime + 88_000L, elapsedMs = 28_000L, status = "ENDED",
                reason = "TARGET_WEIGHT", weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
            ),
        )
        journal.edit("old-shot", BrewJournal.Notes("bean-old-done", "建联前已喝空", 36_000L))

        // Pair client at T0 = clock.get()
        secretsStore.savePairedDevice(
            BeanSyncSecretsStore.PairedDevice("cli-done", SyncProtocol.APP_ID_BEANSHELF, "5.64.27", "Phone", "tok-done", clock.get()),
        )

        // Post-link: user adds a 36g sample bag, drinks 2x18g emptying it to 0g & archiving BEFORE next sync!
        clock.addAndGet(60_000L)
        val postAddTime = clock.get()
        inventory.addBatch("add-post-sample", BeanBatch("batch-post-sample", Bean("bean-post-sample", "建联后小样豆"), 36_000L), postAddTime)
        inventory.consume("shot-dose:post-s1", "batch-post-sample", 18_000L, postAddTime + 10_000L)
        inventory.consume("shot-dose:post-s2", "batch-post-sample", 18_000L, postAddTime + 20_000L)
        metadata.setArchived("batch-post-sample", true)
        for ((idx, sid) in listOf("post-s1", "post-s2").withIndex()) {
            val t = postAddTime + (idx + 1) * 10_000L
            journal.observe(
                BrewJournal.Observation(
                    id = sid, curveId = "factory-v3-002", startedAtMs = t, endedAtMs = t + 28_000L,
                    elapsedMs = 28_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                    weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
                ),
            )
            journal.edit(sid, BrewJournal.Notes("bean-post-sample", "建联后小样豆", 18_000L))
        }

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        val begin = backend.beginSession("cli-done", SyncDtos.SessionBeginRequest().apply { peerId = "cli-done" })
        val beansResp = backend.syncBeans("cli-done", SyncDtos.SyncBeansRequest().apply { peerId = "cli-done"; sessionId = begin.sessionId })
        assertEquals(1, beansResp.newFromServer.size)
        val exported = beansResp.newFromServer[0]
        assertEquals(SyncProtocol.openHoyiLinkId("batch-post-sample"), exported.linkId)
        assertEquals(SyncProtocol.STATUS_DONE, exported.storageStatus)
        assertTrue(exported.archived)
        assertEquals(0L, exported.balanceMg)
        assertNull(linkStore.findLinkByBatch("batch-old-done"))

        val brewsResp = backend.syncBrews("cli-done", SyncDtos.SyncBrewsRequest().apply { peerId = "cli-done"; sessionId = begin.sessionId })
        assertEquals(setOf("post-s1", "post-s2"), brewsResp.brews.map { it.shotId }.toSet())
        assertTrue(brewsResp.brews.all { it.deductedDoseMg == 0L && it.stockAlreadySettled })
    }

    @Test
    fun syncBrewsDistinguishesDisplayDoseFromDeductedDoseAndSupportsReviewRebindWithoutDose() {
        val clock = AtomicLong(1_766_530_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-dose" }

        val beanId = "bean-dose"
        val batchId = "batch-dose"
        val linkId = SyncProtocol.openHoyiLinkId(batchId)
        inventory.addBatch("add-dose", BeanBatch(batchId, Bean(beanId, "分叉测试豆"), 100_000L), clock.get())
        metadata.setDefaultDoseMg(beanId, 19_000L, updatedAtMs = clock.get())
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink(linkId, beanId, batchId, "bs-dose", "cli-dose", clock.get()))
        linkStore.recordPeerLinkBaselineIfAbsent(
            "cli-dose",
            BeanSyncLinkStore.PeerLinkBaseline(linkId, inventory.events().size, setOf("add-dose"), emptySet(), clock.get()),
        )

        clock.addAndGet(10_000L)
        // 1) Normal deducted shot: doseMg=18000, deductedDoseMg=18000, stockAlreadySettled=false
        inventory.consume("shot-dose:shot-normal", batchId, 18_000L, clock.get())
        journal.observe(
            BrewJournal.Observation(
                id = "shot-normal", curveId = "factory-v3-002", startedAtMs = clock.get(), endedAtMs = clock.get() + 28_000L,
                elapsedMs = 28_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
            ),
        )
        journal.edit("shot-normal", BrewJournal.Notes(beanId, "分叉测试豆", 18_000L))

        // 2) SETTLED_INSUFFICIENT_STOCK shot: journal has beanId + doseMg=18000, NO shot-dose event -> deductedDoseMg=0!
        clock.addAndGet(5_000L)
        journal.observe(
            BrewJournal.Observation(
                id = "shot-insufficient", curveId = "factory-v3-002", startedAtMs = clock.get(), endedAtMs = clock.get() + 28_000L,
                elapsedMs = 28_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
            ),
        )
        journal.edit("shot-insufficient", BrewJournal.Notes(beanId, "分叉测试豆", 18_000L))

        // 3) Review-page post-hoc bean rebind with doseMg=null -> NOT skipped! Uses defaultDoseMg=19000, deductedDoseMg=0!
        clock.addAndGet(5_000L)
        journal.observe(
            BrewJournal.Observation(
                id = "shot-rebind-nodose", curveId = "factory-v3-002", startedAtMs = clock.get(), endedAtMs = clock.get() + 29_000L,
                elapsedMs = 29_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                weightHundredthsGram = 3800, observedMachineElapsedSeconds = 29, timingEvidenceVersion = 1,
            ),
        )
        journal.edit("shot-rebind-nodose", BrewJournal.Notes(beanId, "分叉测试豆", doseMg = null, taste = "复盘补绑"))

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        val s = backend.beginSession("cli-dose", SyncDtos.SessionBeginRequest().apply { peerId = "cli-dose" })
        val resp = backend.syncBrews("cli-dose", SyncDtos.SyncBrewsRequest().apply { peerId = "cli-dose"; sessionId = s.sessionId })
        val byId = resp.brews.associateBy { it.shotId }
        assertEquals(3, byId.size)

        val normal = byId.getValue("shot-normal")
        assertEquals(18_000L, normal.doseMg)
        assertEquals(18_000L, normal.deductedDoseMg)
        assertFalse(normal.stockAlreadySettled)
        assertFalse(normal.historicalBackfill)

        val insuff = byId.getValue("shot-insufficient")
        assertEquals(18_000L, insuff.doseMg)
        assertEquals(0L, insuff.deductedDoseMg)
        assertTrue(insuff.stockAlreadySettled)
        assertFalse(insuff.historicalBackfill)

        val rebind = byId.getValue("shot-rebind-nodose")
        assertEquals(19_000L, rebind.doseMg)
        assertEquals(0L, rebind.deductedDoseMg)
        assertTrue(rebind.stockAlreadySettled)
        assertFalse(rebind.historicalBackfill)
    }

    @Test
    fun beansMergedCountCountsOnlyRealChangesAndZeroChangeReportsUpToDate() {
        val clock = AtomicLong(1_766_540_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-cnt" }

        for (i in 1..2) {
            val bid = "bean-c$i"
            val batId = "batch-c$i"
            val lid = "bs:c$i"
            inventory.addBatch("add-c$i", BeanBatch(batId, Bean(bid, "常量豆$i"), 200_000L), clock.get())
            metadata.setDefaultCurveId(bid, "factory-v3-002")
            metadata.setLastGrind(bid, "DF64 12")
            metadata.putBeanMetadata(bid, metadata.metadataOf(bid).copy(brewStyle = BeanMetadataStore.STYLE_ESP))
            linkStore.upsertLink(BeanSyncLinkStore.BeanLink(lid, bid, batId, "c$i", "cli-cnt", clock.get()))
            linkStore.recordPeerLinkBaselineIfAbsent(
                "cli-cnt",
                BeanSyncLinkStore.PeerLinkBaseline(lid, inventory.events().size, setOf("add-c$i"), emptySet(), clock.get()),
            )
        }

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        fun snapshot(i: Int, roaster: String = "", roasterTs: Long = 0L) = SyncDtos.BeanSnapshotDto().apply {
            linkId = "bs:c$i"
            externalBeanId = "c$i"
            name = "常量豆$i"
            this.roaster = roaster
            initialMg = 200_000L
            balanceMg = 200_000L
            currency = "CNY"
            storageStatus = SyncProtocol.STATUS_STOCK
            archived = false
            brewStyle = SyncProtocol.STYLE_ESP
            if (roasterTs > 0L) fieldUpdatedAtMs["roaster"] = roasterTs
        }

        // Round 1: Zero field changes on both beans -> mergedBeans empty & summary says "已是最新，无需更新"
        val s1 = backend.beginSession("cli-cnt", SyncDtos.SessionBeginRequest().apply { peerId = "cli-cnt" })
        val bResp1 = backend.syncBeans(
            "cli-cnt",
            SyncDtos.SyncBeansRequest().apply {
                peerId = "cli-cnt"
                sessionId = s1.sessionId
                beans = listOf(snapshot(1), snapshot(2))
            },
        )
        assertTrue("Unchanged beans must not be echoed in mergedBeans", bResp1.mergedBeans.isEmpty())
        backend.commitSession("cli-cnt", SyncDtos.SessionCommitRequest().apply { peerId = "cli-cnt"; sessionId = s1.sessionId })
        assertEquals("已是最新，无需更新", linkStore.peerCursor("cli-cnt").lastSyncSummary)

        // Round 2: Change roaster on ONLY bean 1 -> summary says "已同步 1 款豆" (NOT 2!)
        val s2 = backend.beginSession("cli-cnt", SyncDtos.SessionBeginRequest().apply { peerId = "cli-cnt" })
        backend.syncBeans(
            "cli-cnt",
            SyncDtos.SyncBeansRequest().apply {
                peerId = "cli-cnt"
                sessionId = s2.sessionId
                beans = listOf(snapshot(1, roaster = "治光师", roasterTs = clock.get() + 1000L), snapshot(2))
            },
        )
        backend.commitSession("cli-cnt", SyncDtos.SessionCommitRequest().apply { peerId = "cli-cnt"; sessionId = s2.sessionId })
        assertEquals("已同步 1 款豆", linkStore.peerCursor("cli-cnt").lastSyncSummary)
    }

    @Test
    fun localFlavorAndNameEditsWithLwwTimestampAreNotOverwrittenByOlderBeanShelfSnapshot() {
        val clock = AtomicLong(1_766_500_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-lww" }

        inventory.addBatch(
            "add-lww",
            BeanBatch("bat-lww", Bean("bean-lww", "原名耶加"), 250_000L, null, LocalDate.of(2026, 12, 1)),
            clock.get(),
        )
        linkStore.upsertLink(
            BeanSyncLinkStore.BeanLink(
                linkId = "bs:lww1",
                localBeanId = "bean-lww",
                localBatchId = "bat-lww",
                externalBeanId = "lww1",
                peerId = "cli-lww",
                linkedAtMs = clock.get(),
            ),
        )

        // Simulate BeanScreenUi dialog edits passing updatedAtMs
        val localEditTs = clock.get() + 10_000L
        metadata.setFlavor("bean-lww", "白桃 · 茉莉花", updatedAtMs = localEditTs)
        metadata.setDisplayName("bean-lww", "耶加雪菲 果丁丁", updatedAtMs = localEditTs)
        assertEquals(localEditTs, metadata.metadataOf("bean-lww").updatedAt["flavorNotes"])
        assertEquals(localEditTs, metadata.metadataOf("bean-lww").updatedAt["name"])

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI_MOCK,
            serverBuildType = "mock",
            serverVersionName = "0.2.0",
            deviceName = "OpenHOYI",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        // BeanShelf sends older timestamps for flavorNotes and name
        val olderTs = localEditTs - 5_000L
        val incoming = SyncDtos.BeanSnapshotDto().apply {
            linkId = "bs:lww1"
            externalBeanId = "lww1"
            name = "旧豆名"
            flavorNotes = listOf("旧风味")
            initialMg = 250_000L
            balanceMg = 250_000L
            currency = "CNY"
            storageStatus = SyncProtocol.STATUS_STOCK
            archived = false
            fieldUpdatedAtMs["name"] = olderTs
            fieldUpdatedAtMs["flavorNotes"] = olderTs
        }
        val session = backend.beginSession("cli-lww", SyncDtos.SessionBeginRequest().apply { peerId = "cli-lww" })
        val resp = backend.syncBeans(
            "cli-lww",
            SyncDtos.SyncBeansRequest().apply {
                peerId = "cli-lww"
                sessionId = session.sessionId
                beans = listOf(incoming)
            },
        )

        // Local newer flavor & displayName must win and be sent back in mergedBeans!
        assertEquals("白桃 · 茉莉花", metadata.flavorOf("bean-lww"))
        assertEquals("耶加雪菲 果丁丁", metadata.displayNameOf("bean-lww"))
        assertEquals(1, resp.mergedBeans.size)
        assertEquals("耶加雪菲 果丁丁", resp.mergedBeans[0].name)
        assertEquals(listOf("白桃", "茉莉花"), resp.mergedBeans[0].flavorNotes)
    }

    @Test
    fun clientRevertedShotsRefundsStockUnbindsJournalPreventsSelfEchoAndPropagatesToSecondPeer() {
        val clock = AtomicLong(1_766_700_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val prep = BeanPreparation(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-cli-rev" }

        val beanId = "bean-a"
        val batchId = "batch-a"
        val linkId = "bs:bean-a"
        inventory.addBatch("add-a", BeanBatch(batchId, Bean(beanId, "豆子 A"), 250_000L), clock.get())
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink(linkId, beanId, batchId, "bean-a", "phone-1", clock.get()))
        linkStore.recordPeerLinkBaselineIfAbsent(
            "phone-1",
            BeanSyncLinkStore.PeerLinkBaseline(linkId, inventory.events().size, setOf("add-a"), emptySet(), clock.get()),
        )
        linkStore.recordPeerLinkBaselineIfAbsent(
            "phone-2",
            BeanSyncLinkStore.PeerLinkBaseline(linkId, inventory.events().size, setOf("add-a"), emptySet(), clock.get()),
        )

        // Post-link shot deducts 18g (250g -> 232g).
        clock.addAndGet(10_000L)
        inventory.consume("shot-dose:shot-1", batchId, 18_000L, clock.get())
        journal.observe(
            BrewJournal.Observation(
                id = "shot-1", curveId = "factory-v3-002", startedAtMs = clock.get(), endedAtMs = clock.get() + 28_000L,
                elapsedMs = 28_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
            ),
        )
        journal.edit("shot-1", BrewJournal.Notes(beanId, "豆子 A", 18_000L, "12", "", "花香", ""))
        assertEquals(232_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)
        assertTrue(prep.canRevertShot("shot-1", inventory))

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        // Both phone-1 and phone-2 sync and receive shot-1.
        for (peer in listOf("phone-1", "phone-2")) {
            val s = backend.beginSession(peer, SyncDtos.SessionBeginRequest().apply { peerId = peer })
            val b = backend.syncBrews(peer, SyncDtos.SyncBrewsRequest().apply { peerId = peer; sessionId = s.sessionId })
            assertEquals(listOf("shot-1"), b.brews.map { it.shotId })
            backend.commitSession(peer, SyncDtos.SessionCommitRequest().apply {
                peerId = peer; sessionId = s.sessionId; ackedServerBrewSeq = b.brewSeq; ackedShotIds = listOf("shot-1")
            })
        }

        // phone-1 deletes shot-1 in BeanShelf and reports it via clientRevertedShots.
        clock.addAndGet(30_000L)
        val s1 = backend.beginSession("phone-1", SyncDtos.SessionBeginRequest().apply { peerId = "phone-1" })
        val b1 = backend.syncBrews(
            "phone-1",
            SyncDtos.SyncBrewsRequest().apply {
                peerId = "phone-1"
                sessionId = s1.sessionId
                clientRevertedShots = listOf(SyncDtos.RevertedShotDto("shot-1", "cellar-revert:shot-1", clock.get()))
            },
        )
        assertEquals(listOf("shot-1"), b1.appliedClientRevertShotIds)
        assertTrue("Initiating peer must NOT receive revertedShots echo", b1.revertedShots.isEmpty())
        assertEquals(250_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)
        assertFalse("Shot must no longer be revertible on OpenHOYI", prep.canRevertShot("shot-1", inventory))
        val journalEntry = journal.find("shot-1")!!
        assertNull(journalEntry.notes.beanId)
        assertNull(journalEntry.notes.beanName)
        assertNull(journalEntry.notes.doseMg)
        assertEquals("花香", journalEntry.notes.taste)
        backend.commitSession("phone-1", SyncDtos.SessionCommitRequest().apply { peerId = "phone-1"; sessionId = s1.sessionId })
        assertEquals("已同步 1 条退豆", linkStore.peerCursor("phone-1").lastSyncSummary)

        // phone-1 syncs again (duplicate retry & clean follow-up) -> strictly idempotent, still 250g, zero echo
        // in both syncLedger (no shot-revert:shot-1 serverEvent echo) and syncBrews (no revertedShots echo).
        clock.addAndGet(5_000L)
        val s1Retry = backend.beginSession("phone-1", SyncDtos.SessionBeginRequest().apply { peerId = "phone-1" })
        val l1Retry = backend.syncLedger(
            "phone-1",
            SyncDtos.SyncLedgerRequest().apply {
                peerId = "phone-1"
                sessionId = s1Retry.sessionId
                sinceServerEventSeq = 0L
            },
        )
        assertTrue(
            "Initiating peer must NOT receive shot-revert:shot-1 ledger echo",
            l1Retry.serverEvents.none { it.eventId == "shot-revert:shot-1" },
        )
        val b1Retry = backend.syncBrews(
            "phone-1",
            SyncDtos.SyncBrewsRequest().apply {
                peerId = "phone-1"
                sessionId = s1Retry.sessionId
                clientRevertedShots = listOf(SyncDtos.RevertedShotDto("shot-1", "cellar-revert:shot-1", clock.get()))
            },
        )
        assertEquals(listOf("shot-1"), b1Retry.appliedClientRevertShotIds)
        assertTrue(b1Retry.revertedShots.isEmpty())
        assertEquals(250_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)

        // phone-2 syncs next -> MUST receive revertedShots for shot-1 so all devices converge!
        val s2 = backend.beginSession("phone-2", SyncDtos.SessionBeginRequest().apply { peerId = "phone-2" })
        val b2 = backend.syncBrews("phone-2", SyncDtos.SyncBrewsRequest().apply { peerId = "phone-2"; sessionId = s2.sessionId })
        assertEquals(listOf("shot-1"), b2.revertedShots.map { it.shotId })
        assertEquals("shot-revert:shot-1", b2.revertedShots[0].revertEventId)
    }

    @Test
    fun clientRevertIsIdempotentWithConcurrentServerRevertAndNeverAddsStockForUndeductedShot() {
        val clock = AtomicLong(1_766_710_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val prep = BeanPreparation(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-idem" }

        val beanId = "bean-b"
        val batchId = "batch-b"
        val linkId = "bs:bean-b"
        inventory.addBatch("add-b", BeanBatch(batchId, Bean(beanId, "豆子 B"), 100_000L), clock.get())
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink(linkId, beanId, batchId, "bean-b", "cli-1", clock.get()))
        linkStore.recordPeerLinkBaselineIfAbsent(
            "cli-1",
            BeanSyncLinkStore.PeerLinkBaseline(linkId, inventory.events().size, setOf("add-b"), emptySet(), clock.get()),
        )

        // Shot 1: deducted 18g (100g -> 82g), reverted on OpenHOYI FIRST, then ALSO deleted on BeanShelf concurrently!
        clock.addAndGet(10_000L)
        inventory.consume("shot-dose:shot-both", batchId, 18_000L, clock.get())
        journal.observe(
            BrewJournal.Observation(
                id = "shot-both", curveId = "factory-v3-002", startedAtMs = clock.get(), endedAtMs = clock.get() + 28_000L,
                elapsedMs = 28_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
            ),
        )
        journal.edit("shot-both", BrewJournal.Notes(beanId, "豆子 B", 18_000L))

        // Shot 2: NO shot-dose event (e.g. insufficient stock / review rebind without deduction).
        clock.addAndGet(5_000L)
        journal.observe(
            BrewJournal.Observation(
                id = "shot-nodeduct", curveId = "factory-v3-002", startedAtMs = clock.get(), endedAtMs = clock.get() + 28_000L,
                elapsedMs = 28_000L, status = "ENDED", reason = "TARGET_WEIGHT",
                weightHundredthsGram = 3600, observedMachineElapsedSeconds = 28, timingEvidenceVersion = 1,
            ),
        )
        journal.edit("shot-nodeduct", BrewJournal.Notes(beanId, "豆子 B", 18_000L))

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        // Sync both shots to cli-1.
        val s1 = backend.beginSession("cli-1", SyncDtos.SessionBeginRequest().apply { peerId = "cli-1" })
        val b1 = backend.syncBrews("cli-1", SyncDtos.SyncBrewsRequest().apply { peerId = "cli-1"; sessionId = s1.sessionId })
        assertEquals(setOf("shot-both", "shot-nodeduct"), b1.brews.map { it.shotId }.toSet())
        backend.commitSession("cli-1", SyncDtos.SessionCommitRequest().apply {
            peerId = "cli-1"; sessionId = s1.sessionId; ackedServerBrewSeq = b1.brewSeq; ackedShotIds = listOf("shot-both", "shot-nodeduct")
        })

        // OpenHOYI reverts shot-both locally (82g -> 100g).
        assertEquals(
            BeanPreparation.RevertOutcome.REVERTED,
            prep.revertSettledShot("shot-both", inventory, journal, "本地退豆"),
        )
        assertEquals(100_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)

        // Concurrently, BeanShelf deleted BOTH shot-both and shot-nodeduct!
        clock.addAndGet(15_000L)
        val s2 = backend.beginSession("cli-1", SyncDtos.SessionBeginRequest().apply { peerId = "cli-1" })
        val b2 = backend.syncBrews(
            "cli-1",
            SyncDtos.SyncBrewsRequest().apply {
                peerId = "cli-1"
                sessionId = s2.sessionId
                clientRevertedShots = listOf(
                    SyncDtos.RevertedShotDto("shot-both", "cellar-revert:shot-both", clock.get()),
                    SyncDtos.RevertedShotDto("shot-nodeduct", "cellar-revert:shot-nodeduct", clock.get()),
                )
            },
        )
        assertEquals(listOf("shot-both", "shot-nodeduct"), b2.appliedClientRevertShotIds)
        assertTrue(b2.revertedShots.isEmpty())
        // Must remain EXACTLY 100g (never double-refunded shot-both and never invented stock for shot-nodeduct!).
        assertEquals(100_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)
        assertNull(journal.find("shot-nodeduct")!!.notes.beanId)
        assertNull(journal.find("shot-nodeduct")!!.notes.doseMg)
    }

    @Test
    fun syncLedgerRefundHandlesPreLinkTimestampNonCellarPrefixBlankReasonAndExternalLinkFallbackWithoutEcho() {
        val clock = AtomicLong(1_766_720_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-ledger-ref" }

        // OpenHOYI-created bean exported as hy:batch-hoyi-1 with externalBeanId initially empty.
        val preLinkTime = clock.get() - 600_000L
        val beanId = "bean-hoyi-1"
        val batchId = "batch-hoyi-1"
        inventory.addBatch("add-h1", BeanBatch(batchId, Bean(beanId, "豆子 H"), 250_000L), preLinkTime - 60_000L)
        inventory.consume("shot-dose:hist-h1", batchId, 50_000L, preLinkTime) // balance = 200g

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        // Round 1: Export hy:batch-hoyi-1 to BeanShelf.
        val s1 = backend.beginSession("cli-h", SyncDtos.SessionBeginRequest().apply { peerId = "cli-h" })
        val beans1 = backend.syncBeans("cli-h", SyncDtos.SyncBeansRequest().apply { peerId = "cli-h"; sessionId = s1.sessionId })
        val hyLinkId = SyncProtocol.openHoyiLinkId(batchId)
        assertEquals(listOf(hyLinkId), beans1.newFromServer.map { it.linkId })
        backend.commitSession("cli-h", SyncDtos.SessionCommitRequest().apply { peerId = "cli-h"; sessionId = s1.sessionId })

        // Round 2: BeanShelf sends snapshot carrying externalBeanId = "ext-777" -> OpenHOYI backfills externalBeanId!
        clock.addAndGet(30_000L)
        val s2 = backend.beginSession("cli-h", SyncDtos.SessionBeginRequest().apply { peerId = "cli-h" })
        backend.syncBeans(
            "cli-h",
            SyncDtos.SyncBeansRequest().apply {
                peerId = "cli-h"
                sessionId = s2.sessionId
                beans = listOf(
                    SyncDtos.BeanSnapshotDto().apply {
                        linkId = hyLinkId
                        externalBeanId = "ext-777"
                        name = "豆子 H"
                        initialMg = 250_000L
                        balanceMg = 200_000L
                        storageStatus = SyncProtocol.STATUS_STOCK
                    },
                )
            },
        )
        assertEquals("ext-777", linkStore.findLink(hyLinkId)!!.externalBeanId)

        // Now send 4 tricky refund events in syncLedger:
        // 1) Pre-link timestamp explicit refund (cellar-revert:) -> MUST NOT be swallowed by Defense 2 (+15g)
        // 2) Custom non-cellar-log prefix refund with REFUND kind & whitespace reason -> applied (+10g), NOT echoed back!
        // 3) External bs:ext-777 linkId fallback (instead of hy:batch-hoyi-1) -> resolved and applied (+5g)!
        // 4) Non-refund pre-link historical consume (-20g) -> STILL blocked by Defense 2!
        val seqBefore = inventory.events().size.toLong()
        val ledgerResp = backend.syncLedger(
            "cli-h",
            SyncDtos.SyncLedgerRequest().apply {
                peerId = "cli-h"
                sessionId = s2.sessionId
                sinceServerEventSeq = seqBefore
                clientEvents = listOf(
                    SyncDtos.LedgerEventDto().apply {
                        eventId = "cellar-revert:old-brew-1"
                        linkId = hyLinkId
                        kind = SyncProtocol.LEDGER_KIND_ADJUST
                        deltaMg = 15_000L
                        occurredAtMs = preLinkTime // > 5 min before linkedAtMs!
                        reason = "删除历史手冲退豆"
                    },
                    SyncDtos.LedgerEventDto().apply {
                        eventId = "custom-refund:2"
                        linkId = hyLinkId
                        kind = SyncProtocol.LEDGER_KIND_REFUND
                        deltaMg = 10_000L
                        occurredAtMs = clock.get()
                        reason = "   " // whitespace only -> must fallback cleanly without HTTP 400!
                    },
                    SyncDtos.LedgerEventDto().apply {
                        eventId = "brew-delete:3"
                        linkId = "bs:ext-777" // fallback via backfilled externalBeanId!
                        kind = SyncProtocol.LEDGER_KIND_ADJUST
                        deltaMg = 5_000L
                        occurredAtMs = clock.get()
                        reason = "删除豆仓冲煮"
                    },
                    SyncDtos.LedgerEventDto().apply {
                        eventId = "cellar-log:stale-prelink-consume"
                        linkId = hyLinkId
                        kind = SyncProtocol.LEDGER_KIND_BREW_MANUAL
                        deltaMg = -20_000L
                        occurredAtMs = preLinkTime
                        reason = "陈旧历史扣豆"
                    },
                )
            },
        )
        // 200g + 15g + 10g + 5g = 230g (stale -20g ignored by Defense 2)
        assertEquals(230_000L, inventory.batches().single { it.batch.id == batchId }.balanceMg)
        assertEquals(
            setOf("cellar-revert:old-brew-1", "custom-refund:2", "brew-delete:3", "cellar-log:stale-prelink-consume"),
            ledgerResp.appliedClientEventIds.toSet(),
        )
        assertTrue("Client-submitted events must NEVER echo back in serverEvents", ledgerResp.serverEvents.isEmpty())

        // Simulate crash before commitSession: cli-h retries syncLedger with old sinceServerEventSeq -> STILL no echo!
        val retryResp = backend.syncLedger(
            "cli-h",
            SyncDtos.SyncLedgerRequest().apply {
                peerId = "cli-h"
                sessionId = s2.sessionId
                sinceServerEventSeq = seqBefore
                clientEvents = emptyList()
            },
        )
        assertTrue("Persisted clientSubmittedEventIds must prevent echo across retries", retryResp.serverEvents.isEmpty())
    }

    @Test
    fun refundRestoresEmptyDoneBatchToStockButNeverResurrectsSoftDeletedBatch() {
        val clock = AtomicLong(1_766_730_000_000L)
        val inventory = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val metadata = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-restore" }

        // Batch 1: Emptied to 0g & marked DONE/archived (via shot-empty-1) -> clientRevertedShots restores STOCK!
        inventory.addBatch("add-done-1", BeanBatch("batch-done-1", Bean("bean-done-1", "空袋豆1"), 18_000L), clock.get())
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink("bs:done-1", "bean-done-1", "batch-done-1", "done-1", "cli-r", clock.get()))
        linkStore.recordPeerLinkBaselineIfAbsent("cli-r", BeanSyncLinkStore.PeerLinkBaseline("bs:done-1", inventory.events().size, setOf("add-done-1"), emptySet(), clock.get()))

        // Batch 2: Emptied to 0g & marked DONE/archived -> syncLedger positive refund restores STOCK!
        inventory.addBatch("add-done-2", BeanBatch("batch-done-2", Bean("bean-done-2", "空袋豆2"), 15_000L), clock.get())
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink("bs:done-2", "bean-done-2", "batch-done-2", "done-2", "cli-r", clock.get()))
        linkStore.recordPeerLinkBaselineIfAbsent("cli-r", BeanSyncLinkStore.PeerLinkBaseline("bs:done-2", inventory.events().size, setOf("add-done-2"), emptySet(), clock.get()))

        // Batch 3: Emptied to 0g & SOFT-DELETED on OpenHOYI -> refund MUST NEVER resurrect soft-deleted batch!
        inventory.addBatch("add-del-3", BeanBatch("batch-del-3", Bean("bean-del-3", "软删豆3"), 18_000L), clock.get())
        linkStore.upsertLink(BeanSyncLinkStore.BeanLink("bs:del-3", "bean-del-3", "batch-del-3", "del-3", "cli-r", clock.get()))
        linkStore.recordPeerLinkBaselineIfAbsent("cli-r", BeanSyncLinkStore.PeerLinkBaseline("bs:del-3", inventory.events().size, setOf("add-del-3"), emptySet(), clock.get()))

        clock.addAndGet(10_000L)
        inventory.consume("shot-dose:shot-empty-1", "batch-done-1", 18_000L, clock.get())
        metadata.markDoneAndArchive("batch-done-1", updatedAtMs = clock.get())
        inventory.adjust("cellar-log:empty-2", "batch-done-2", -15_000L, "最后一冲", clock.get())
        metadata.markDoneAndArchive("batch-done-2", updatedAtMs = clock.get())
        inventory.consume("shot-dose:shot-del-3", "batch-del-3", 18_000L, clock.get())
        metadata.setDeleted("batch-del-3", deleted = true, deletedAtMs = clock.get(), updatedAtMs = clock.get())

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI,
            serverBuildType = "release",
            serverVersionName = "0.2.0",
            deviceName = "Xiaomi Pad",
            inventoryProvider = { inventory },
            metadataProvider = { metadata },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("经典 9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )

        clock.addAndGet(20_000L)
        val s = backend.beginSession("cli-r", SyncDtos.SessionBeginRequest().apply { peerId = "cli-r" })
        // Refund Batch 2 via syncLedger
        backend.syncLedger(
            "cli-r",
            SyncDtos.SyncLedgerRequest().apply {
                peerId = "cli-r"
                sessionId = s.sessionId
                clientEvents = listOf(
                    SyncDtos.LedgerEventDto().apply {
                        eventId = "cellar-revert:empty-2"
                        linkId = "bs:done-2"
                        kind = SyncProtocol.LEDGER_KIND_REFUND
                        deltaMg = 15_000L
                        occurredAtMs = clock.get()
                        reason = "删除手冲记录退豆"
                    },
                )
            },
        )
        // Refund Batch 1 and Batch 3 via clientRevertedShots
        backend.syncBrews(
            "cli-r",
            SyncDtos.SyncBrewsRequest().apply {
                peerId = "cli-r"
                sessionId = s.sessionId
                clientRevertedShots = listOf(
                    SyncDtos.RevertedShotDto("shot-empty-1", "cellar-revert:shot-empty-1", clock.get()),
                    SyncDtos.RevertedShotDto("shot-del-3", "cellar-revert:shot-del-3", clock.get()),
                )
            },
        )

        // Batch 1 & Batch 2: refilled > 0 and auto-restored to active STOCK!
        assertEquals(18_000L, inventory.batches().single { it.batch.id == "batch-done-1" }.balanceMg)
        assertFalse(metadata.isArchived("batch-done-1"))
        assertEquals(BeanMetadataStore.STATUS_STOCK, metadata.effectiveStorageStatus("batch-done-1"))

        assertEquals(15_000L, inventory.batches().single { it.batch.id == "batch-done-2" }.balanceMg)
        assertFalse(metadata.isArchived("batch-done-2"))
        assertEquals(BeanMetadataStore.STATUS_STOCK, metadata.effectiveStorageStatus("batch-done-2"))

        // Batch 3: soft-deleted batch MUST remain deleted + archived + DONE!
        assertTrue(metadata.isDeleted("batch-del-3"))
        assertTrue(metadata.isArchived("batch-del-3"))
        assertEquals(BeanMetadataStore.STATUS_DONE, metadata.effectiveStorageStatus("batch-del-3"))
    }
}
