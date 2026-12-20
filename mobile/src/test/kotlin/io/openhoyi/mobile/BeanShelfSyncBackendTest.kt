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
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>) {
                        r1NewBeans.addAll(newFromServer)
                    }
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        r1ServerEvents.addAll(nonShotServerEvents)
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>) {
                        r1Brews.addAll(brews)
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
            // P0 critical assertions: ZERO pre-link historical ledger events & ZERO pre-link historical brews!
            assertTrue("Must not replay pre-link ledger events", r1ServerEvents.isEmpty())
            assertTrue("Must not replay pre-link historical brews", r1Brews.isEmpty())

            // Round 2: BeanShelf echoes back 70g STOCK -> OpenHOYI must stay 70g, not archived!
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
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>) {}
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        assertTrue(nonShotServerEvents.isEmpty())
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>) {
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

            // Round 3: Pull 1 NEW shot (-18g) after linking -> ONLY this 1 new shot is exported (70g - 18g = 52g)!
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
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>) {}
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {}
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>) {
                        r3Brews.addAll(brews)
                    }
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {
                        eventSeq = eventSeqAck; brewSeq = brewSeqAck; lastSync = syncedAtMs
                    }
                },
            )
            assertEquals(1, r3Brews.size)
            assertEquals(newShotId, r3Brews[0].shotId)
            assertEquals(18_000L, r3Brews[0].doseMg)

            // Round 4: Unpair + re-pair (cursor reset to 0) must re-baseline at 52g and NEVER replay history!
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
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>) {
                        r4NewBeans.addAll(newFromServer)
                    }
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(serverId: String, appliedClientEventIds: List<String>, nonShotServerEvents: List<SyncDtos.LedgerEventDto>, warnings: List<SyncDtos.SyncWarningDto>) {
                        r4Events.addAll(nonShotServerEvents)
                    }
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>) {
                        r4Brews.addAll(brews)
                    }
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {}
                },
            )
            assertEquals(1, r4NewBeans.size)
            assertEquals(52_000L, r4NewBeans[0].balanceMg)
            assertTrue(r4Events.isEmpty())
            assertTrue(r4Brews.isEmpty())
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
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>) {}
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
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>) {}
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
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>) {}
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
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>) {}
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
                ) {
                    round1MergedBeans.addAll(mergedBeans)
                    round1NewServerBeans.addAll(newFromServer)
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

            val batch2002Id = linkStore.findLink("bs:2002")!!.localBatchId
            assertEquals(10_000L, inventory.batches().first { it.batch.id == batch2002Id }.balanceMg)
            // Reconcile & sync-add & sync-floor-clamp events never echoed back in serverEvents!
            assertTrue(round1NonShotServerEvents.none { SyncProtocol.isInternalSyncEventId(it.eventId) })
            // Deferred bean_preparation intent never exported!
            assertTrue(round1NonShotServerEvents.none { it.eventId == "prep-deferred-1" })

            // Pre-link historical shot-0 MUST NOT be replayed in Round 1!
            assertTrue(round1Brews.isEmpty())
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
                    override fun applyBeansFromServer(serverId: String, mergedBeans: List<SyncDtos.BeanSnapshotDto>, newFromServer: List<SyncDtos.BeanSnapshotDto>) {}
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
                    override fun applyBrewsFromServer(serverId: String, brews: List<SyncDtos.BrewRecordDto>, revertedShots: List<SyncDtos.RevertedShotDto>, serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>) {
                        round2Brews.addAll(brews)
                        round2RevertsPre.addAll(revertedShots)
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
