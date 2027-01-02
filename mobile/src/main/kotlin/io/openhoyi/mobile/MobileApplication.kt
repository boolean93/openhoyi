package io.openhoyi.mobile

import android.app.Application
import android.content.Context
import android.content.res.Resources
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import io.openhoyi.trace.CrashContext
import io.openhoyi.trace.CrashDeviceInfo
import io.openhoyi.trace.CrashReportStore
import io.openhoyi.trace.TraceAppInfo
import io.openhoyi.trace.TraceExportEntry
import io.openhoyi.trace.TraceStore
import io.openhoyi.trace.UncaughtExceptionRecorder
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** Process-owned writer, independent of Activity and service restarts. */
class MobileApplication : Application() {
    init { AiSdkLogging.install() }
    internal var offlinePreviewProcessReady = false
        private set
    internal val pageBackgrounds by lazy { AppBackgroundStore(this) }
    internal lateinit var appearancePreferences: AppAppearancePreference
        private set
    internal lateinit var languagePreferences: AppLanguagePreference
        private set
    internal lateinit var fontSizePreferences: AppFontSizePreference
        private set
    private lateinit var languageContext: AppLanguageContextProvider
    internal lateinit var releaseUpdates: ReleaseUpdateOwner
        private set
    internal val appBackup by lazy { AppBackupOwner(this) }
    internal val beanShelfSync by lazy { BeanShelfSyncOwner(this) }
    internal val openMcp by lazy { OpenMcpOwner(this) }
    internal val diagnosticStorage by lazy { DiagnosticStorageOwner(this) }
    internal val labelPrinters by lazy { LabelPrintManager(this) }
    internal val analytics by lazy { OpenHoyiAnalytics.createForApplication(this) }
    @Volatile internal var latestSnapshotProvider: () -> MobileSnapshot? = { null }
    @Volatile internal var activeExtractionUnsettledProvider: () -> Boolean = { false }
    @Volatile internal var activeSeriesShotIdProvider: () -> String? = { null }
    @Volatile internal var activeScanCoordinatorProvider: () -> io.openhoyi.bluetooth.ScanCoordinator? = { null }
    internal val visibility = AppVisibility()
    internal val serviceAvailability = ServiceAvailability()
    internal val manualShotPresentation = ManualShotPresentationGate()
    internal lateinit var autoConnect:DeviceAutoConnectOwner
        private set
    internal val autoConnectOrNull: DeviceAutoConnectOwner?
        get() = if (::autoConnect.isInitialized) autoConnect else null
    internal val feedbackPreferences by lazy {
        BrewFeedbackPreference(object : BrewFeedbackPreference.Storage {
            private fun prefs() = getSharedPreferences("brew_feedback", MODE_PRIVATE)
            private fun resolved(): BrewFeedbackPreferenceMigration.Resolved {
                val p = prefs()
                return BrewFeedbackPreferenceMigration.resolve(
                    hasLegacyKey = p.contains("enabled"),
                    legacyEnabled = p.getBoolean("enabled", false),
                    hasCardKey = p.contains("card_enabled"),
                    storedCardEnabled = p.getBoolean("card_enabled", true),
                    hasAudioKey = p.contains("audio_enabled"),
                    storedAudioEnabled = p.getBoolean("audio_enabled", false),
                )
            }
            override fun read(): Boolean = resolved().cardEnabled
            override fun write(enabled: Boolean): Boolean {
                val current = resolved()
                return prefs().edit()
                    .putBoolean("card_enabled", enabled)
                    .putBoolean("audio_enabled", current.audioEnabled)
                    .putBoolean("enabled", enabled)
                    .commit()
            }
            override fun readAudio(): Boolean = resolved().audioEnabled
            override fun writeAudio(enabled: Boolean): Boolean {
                val current = resolved()
                return prefs().edit()
                    .putBoolean("card_enabled", current.cardEnabled)
                    .putBoolean("audio_enabled", enabled)
                    .commit()
            }
        })
    }
    internal val defaultBeanPreferences by lazy { DefaultBeanPreference.fromContext(this) }

    override fun onCreate() {
        super.onCreate()
        if (ownProcessName()?.endsWith(":backup_restart") == true) return
        // The exported Mock fixture has its own process. It must not construct owners that
        // can inspect/update downloads or initialize device/session preferences.
        if (BuildConfig.MOCK_MODE) {
            val process = ownProcessName()
            offlinePreviewProcessReady = aiOfflinePreviewProcess(true, packageName, process)
            // Unknown names fail closed too: never initialize owners on an unverified Mock process.
            if (!aiMockOwnerInitializationAllowed(true, packageName, process)) return
            MockFirmwareVm.attachApplication(this)
        }
        installCrashHandler()
        analytics.initIfEnabled()
        visibility.observe("analytics-app-open") { visible ->
            if (visible) analytics.onAppForegrounded() else analytics.onAppBackgrounded()
        }
        if (BuildConfig.MOCK_MODE) visibility.observe("mock-lifecycle-diagnostics") {
            android.util.Log.i("OpenHoyiLifecycle", if (it) "visible" else "hidden")
        }
        autoConnect=DeviceAutoConnectOwner(this)
        registerActivityLifecycleCallbacks(AppVisibilityCallbacks(visibility))
        releaseUpdates = ReleaseUpdateOwner(this)
        visibility.observe("app-backup-scheduler") { visible ->
            if (!visible) {
                appBackup.maybeRunAutoBackup()
            } else {
                Handler(Looper.getMainLooper()).postDelayed({ appBackup.maybeRunAutoBackup() }, 10_000L)
            }
        }
        if (!BuildConfig.MOCK_MODE) Thread({
            // Load preferences before a terminal BLE event; a cold startup never waits on review.
            runCatching { shotReviews.warmup() }
        }, "automatic-shot-review-init").apply { isDaemon = true; start() }
        if (beanShelfSyncProcessAllowed(packageName, ownProcessName(), BuildConfig.MOCK_MODE)) {
            beanShelfSync.startIfEnabled()
            openMcp.startIfEnabled()
        }
    }

    override fun onTerminate(){
        runCatching { beanShelfSync.shutdown() }
        runCatching { openMcp.shutdown() }
        if (::autoConnect.isInitialized) autoConnect.close()
        super.onTerminate()
    }

    private fun ownProcessName(): String? = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else (getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.runningAppProcesses
            ?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName
    }.getOrNull()

    override fun attachBaseContext(base: Context) {
        appearancePreferences = AppAppearancePreference(SharedAppearanceStorage(base))
        val prefs = base.getSharedPreferences("app_language", MODE_PRIVATE)
        languagePreferences = AppLanguagePreference(object : AppLanguagePreference.Storage {
            override fun read(): String? = prefs.getString("tag", null)
            override fun write(tag: String): Boolean = prefs.edit().putString("tag", tag).commit()
        })
        val fontPrefs = base.getSharedPreferences("app_typography", MODE_PRIVATE)
        fontSizePreferences = AppFontSizePreference(object : AppFontSizePreference.Storage {
            override fun read(): String? = fontPrefs.getString("size", null)
            override fun write(key: String): Boolean = fontPrefs.edit().putString("size", key).commit()
        })
        languageContext = AppLanguageContextProvider(base, { fontSizePreferences.current }) { languagePreferences.current }
        super.attachBaseContext(base)
    }
    override fun getResources(): Resources =
        if (::languageContext.isInitialized) languageContext.context().resources else super.getResources()

    internal val leverRecipes by lazy {
        val prefs = getSharedPreferences("machine_lever_recipes", MODE_PRIVATE)
        MachineLeverRecipeStore(object : MachineLeverRecipeStore.Storage {
            override fun read(): String? = prefs.getString("journal", null)
            override fun write(value: String): Boolean = prefs.edit().putString("journal", value).commit()
        })
    }

    private val traceSessionId: String = UUID.randomUUID().toString()
    private val traceAppInfo: TraceAppInfo = TraceAppInfo(
        BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), BuildConfig.BUILD_TYPE,
    )

    val logs: TraceStore by lazy {
        TraceStore(File(filesDir, "traces"), appInfo = traceAppInfo, sessionId = traceSessionId)
    }

    internal val crashReports: CrashReportStore by lazy {
        CrashReportStore(File(filesDir, "crashes"))
    }

    private fun installCrashHandler() {
        runCatching {
            val store = crashReports
            val context = CrashContext(
                appInfo = traceAppInfo,
                sessionId = traceSessionId,
                processName = ownProcessName(),
                deviceInfo = CrashDeviceInfo(
                    apiLevel = android.os.Build.VERSION.SDK_INT,
                    release = android.os.Build.VERSION.RELEASE.orEmpty(),
                    brand = android.os.Build.BRAND.orEmpty(),
                    manufacturer = android.os.Build.MANUFACTURER.orEmpty(),
                    model = android.os.Build.MODEL.orEmpty(),
                ),
                isMainThread = { thread -> thread === Looper.getMainLooper().thread },
            )
            UncaughtExceptionRecorder.installOnce { thread, throwable ->
                store.recordCrash(thread, throwable, context)
            }
        }
    }

    private fun collectDiagnosticAttachments(): List<TraceExportEntry> {
        val entries = mutableListOf<TraceExportEntry>()
        runCatching { entries.addAll(crashReports.exportEntries()) }
        runCatching { ProcessExitReasonCollector.collectExportEntry(this) }
            .getOrNull()
            ?.let { entries.add(it) }
        return entries
    }
    val curves: CurveLibrary by lazy {
        val factory = FactoryCurveCatalog.load(assets.open("factory_curves_v3.tsv"))
        val proof = runCatching {
            FactoryWireProof.load(assets.open("factory_wire_v1.tsv"), factory,
                assets.open("factory_slot_wire_v1.tsv"))
        }
            .onFailure { logs.record("factory.wire_proof_failed", mapOf("type" to it.javaClass.simpleName)) }
            .getOrNull()
        CurveLibrary(factory, proof, draftsProvider = { customCurvesResult.getOrNull()?.items().orEmpty() }, enableCustomPressureExecution = true,
            presetBinding = { slot, stored ->
                val afterDraft = customCurvesResult.getOrNull()?.presetBinding(slot, stored) ?: stored
                curveSequencesResult.getOrNull()?.presetBinding(slot, afterDraft) ?: afterDraft
            },
            sequencesProvider = {
                CurveSequenceCatalog.builtInItems(this) + curveSequencesResult.getOrNull()?.items().orEmpty()
            },
            advancedPresetsProvider = {
                AdvancedCurveCatalog.builtInItems(this)
            })
    }
    internal val curveDeletionGuards = mutableMapOf<String, (String) -> Boolean>()
    internal val pendingCurveDeletionState = PendingCurveDeletionState()
    internal fun pendingDeletionRemainingMs(): Long? = pendingCurveDeletionState.remainingMs()
    internal fun clearPendingDeletion() = pendingCurveDeletionState.clear()
    internal fun deleteCurve(item: CurveLibraryItem): CustomCurveStore.Deletion {
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        val prefs = getSharedPreferences("presets", MODE_PRIVATE)
        val bindings = (1..5).mapNotNull { slot -> prefs.getString(PresetSlots.key(slot), null)?.let { slot to it } }.toMap()
        return customCurvesResult.getOrThrow().delete(item.id, bindings, item.customDocument) {
            curveDeletionGuards.values.none { it(item.id) }
        }.also { pendingCurveDeletionState.recordCurve(it) }
    }
    internal fun deleteSequence(item: CurveLibraryItem): CurveSequenceStore.Deletion {
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        val prefs = getSharedPreferences("presets", MODE_PRIVATE)
        val bindings = (1..5).mapNotNull { slot -> prefs.getString(PresetSlots.key(slot), null)?.let { slot to it } }.toMap()
        return curveSequencesResult.getOrThrow().delete(item.id, bindings, item.sequenceDocument) {
            curveDeletionGuards.values.none { it(item.id) }
        }.also { pendingCurveDeletionState.recordSequence(it) }
    }
    internal fun historicalCurveName(id: String): String? =
        runCatching { curves.find(id)?.name }.getOrNull()
            ?: customCurvesResult.getOrNull()?.historicalName(id)
            ?: curveSequencesResult.getOrNull()?.historicalName(id)

    internal val completionShotReview = CompletionShotReview()
    internal val completionShotReviewAccess by lazy { CompletionShotReviewAccess(this, completionShotReview) }

    private val shotReviewOwner = lazy { AppShotReview(this) }
    internal val shotReviews get() = shotReviewOwner.value
    internal fun updateShotReviewRetention(ids: Set<String>) {
        if (shotReviewOwner.isInitialized() && !BuildConfig.MOCK_MODE) shotReviews.updateRetained(ids)
    }
    internal fun shotReviewConfig(): ShotReviewConfig? =
        if (shotReviewOwner.isInitialized()) shotReviews.config(languagePreferences.current) else null

    val samples: ShotSamplesRepository by lazy {
        ShotSamplesRepository(File(filesDir, "shot_samples")) { error ->
            logs.record("shot.samples_error", mapOf("type" to error.javaClass.simpleName))
        }
    }
    internal val shotHistoryStorage by lazy {
        val prefs = getSharedPreferences("shot_history", MODE_PRIVATE)
        CommittedShotHistoryStorage(
            readMain = { prefs.getString("entries_v1", "") ?: "" },
            readSidecar = { prefs.getString(ShotTimingSidecar.KEY, null) },
            commitBoth = { value, timing ->
                prefs.edit().putString("entries_v1", value)
                    .putString(ShotTimingSidecar.KEY, timing).commit()
            },
        )
    }
    val history: ShotHistory by lazy {
        ShotHistory(shotHistoryStorage, onTimingEvidenceError = { error ->
            runCatching { logs.record("shot.timing_evidence_unavailable", mapOf("type" to error.javaClass.simpleName)) }
        }, onObservedUse = { entry ->
            runCatching { curveUsageResult.getOrThrow().record(entry.id, entry.curveId, entry.startedAtMs) }
                .onFailure { logs.record("curve.usage_unavailable", mapOf("type" to it.javaClass.simpleName)) }
        }, onEntryChanged = { entry ->
            val result = runCatching {
                val journal = journalStoreResult.getOrThrow()
                journal.observe(entry.journalObservation())
            }
            if (result.isSuccess) {
                runCatching {
                    val journal = journalStoreResult.getOrThrow()
                    val preparation = beanPreparationResult.getOrThrow()
                    val current = preparation.current()
                    if (current?.shotId == entry.id) {
                        if (!current.deductOnBrew) {
                            val passiveShortRinse = preparation.isPassiveClaimed(entry.id) && isShortManualRinse(
                                entry.curveId,
                                ended = entry.status == ShotHistory.Status.ENDED,
                                seconds = entry.observedMachineElapsedSeconds,
                                interrupted = entry.machineTimingInterrupted,
                            )
                            if (passiveShortRinse) {
                                preparation.releasePassiveClaim(entry.id)
                            } else {
                                preparation.associatePending(journal, beanInventoryResult.getOrThrow())
                            }
                        } else if (entry.status == ShotHistory.Status.NOT_STARTED || entry.status == ShotHistory.Status.UNKNOWN) {
                            preparation.releaseClaim(entry.id)
                            DefaultBeanShotBinder.cleanupReleasedDefaultDose(preparation)
                        } else if (entry.status == ShotHistory.Status.ENDED && activeSeriesShotIdProvider() != entry.id) {
                            val report = settlePendingBeans(
                                journal = journal,
                                liveEntry = entry,
                                livePoints = runCatching { samples.load(entry.id) }.getOrDefault(emptyList()),
                            )
                            if (report.outcome == BeanPreparation.SettlementOutcome.RELEASED_NON_EXTRACTION) {
                                DefaultBeanShotBinder.cleanupReleasedDefaultDose(preparation)
                            }
                        }
                    }
                }.onFailure { error ->
                    runCatching { logs.record("bean.journal_association_pending", mapOf("type" to error.javaClass.simpleName)) }
                }
            }
            journalObservationFailure = result.exceptionOrNull()
            result.onFailure { error ->
                runCatching { logs.record("journal.observation_unavailable", mapOf("type" to error.javaClass.simpleName)) }
            }
            result.getOrThrow()
            if (entry.status == ShotHistory.Status.ENDED) {
                runCatching { openMcp.onShotCompleted(entry) }
                Handler(Looper.getMainLooper()).postDelayed({ appBackup.maybeRunAutoBackup() }, 3_000L)
            }
        }).also { recent ->
            runCatching { recent.reconcileJournal(journalStoreResult.getOrThrow()) }
                .onSuccess {
                    journalObservationFailure = null
                    recoverBeanAssociation(journalStoreResult.getOrThrow(), recent)
                }
                .onFailure { error ->
                    journalObservationFailure = error
                    runCatching { logs.record("journal.reconcile_pending", mapOf("type" to error.javaClass.simpleName)) }
                }
            samples.prune(recent.retainedSampleIds())
        }
    }
    /** Called only by an attached history view on the main thread after its existing async read. */
    internal fun recoverViewedSampleCoverage(entry: ShotHistory.Entry, points: List<ShotPoint>): ShotHistory.Entry {
        if (entry.observedMachineElapsedSeconds != null || entry.observedSampleCoverageMs != null) return entry
        val coverage = observedSampleCoverage(points) ?: return entry
        return runCatching {
            val recent = history.entries.firstOrNull { it.id == entry.id }
            if (recent != null) {
                require(recent.curveId == entry.curveId && recent.startedAtMs == entry.startedAtMs)
                history.recoverSampleCoverage(entry.id, points)
                history.entries.first { it.id == entry.id }
            } else {
                val journal = journalResult.getOrThrow()
                val stored = journal.find(entry.id) ?: return@runCatching entry
                require(stored.observation.curveId == entry.curveId && stored.observation.startedAtMs == entry.startedAtMs)
                if (stored.observation.observedMachineElapsedSeconds != null || stored.observation.observedSampleCoverageMs != null)
                    return@runCatching stored.observation.historySummary()
                val updated = stored.observation.copy(observedSampleCoverageMs = coverage)
                journal.observe(updated)
                updated.historySummary()
            }
        }.getOrElse { error ->
            runCatching { logs.record("shot.coverage_recovery_pending", mapOf("type" to error.javaClass.simpleName)) }
            entry
        }
    }
    val legacyHistory: LegacyHistoryStore by lazy { LegacyHistoryStore(File(filesDir, "legacy_history.json")) }
    internal val customCurvesResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, "custom_curves_v1.json").toPath())
            CustomCurveStore(object : CustomCurveStore.Storage {
                override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
            })
        }
    }
    internal val curveSequencesResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, "curve_sequences_v1.json").toPath())
            CurveSequenceStore(object : CurveSequenceStore.Storage {
                override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
            })
        }
    }
    internal val libraryRevision: Long?
        get() {
            val custom = customCurvesResult.getOrNull()?.revision
            val sequences = curveSequencesResult.getOrNull()?.revision
            if (custom == null && sequences == null) return null
            return (custom ?: 0L) * 1_000_003L + (sequences ?: 0L)
        }
    internal val curveUsageResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, "curve_usage_v1.tsv").toPath())
            CurveUsageLedger(object : CurveUsageLedger.Storage {
                override fun read(): String = atomic.read()?.toString(Charsets.UTF_8) ?: ""
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
            })
        }
    }
    internal val beanInventoryResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, "bean_inventory_v1.bin").toPath())
            io.openhoyi.bean.BeanInventory(object : io.openhoyi.bean.InventoryStorage {
                override fun read(): ByteArray? = atomic.read()
                override fun write(bytes: ByteArray) = atomic.write(bytes)
            })
        }
    }
    internal val beanMetadataResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, "bean_metadata_v1.json").toPath())
            BeanMetadataStore(object : BeanMetadataStore.Storage {
                override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
            })
        }
    }
    internal val beanSyncLinksResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, BeanSyncLinkStore.FILE_NAME).toPath())
            BeanSyncLinkStore(object : BeanSyncLinkStore.Storage {
                override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
            })
        }
    }
    internal val beanSyncSecretsResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, BeanSyncSecretsStore.FILE_NAME).toPath())
            BeanSyncSecretsStore(object : BeanSyncSecretsStore.Storage {
                override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
            })
        }
    }
    internal fun beanFlavorFor(beanId: String?): String? =
        beanMetadataResult.getOrNull()?.flavorOf(beanId)

    internal fun beanMetadataFor(beanId: String?): BeanMetadataStore.Metadata =
        beanMetadataResult.getOrNull()?.metadataOf(beanId) ?: BeanMetadataStore.Metadata()

    internal fun beanBatchMetadataFor(batchId: String?): BeanMetadataStore.BatchMetadata =
        beanMetadataResult.getOrNull()?.batchMetadataOf(batchId) ?: BeanMetadataStore.BatchMetadata()

    internal fun beanDisplayNameFor(beanId: String?, fallback: String): String =
        beanMetadataResult.getOrNull()?.displayNameOf(beanId) ?: fallback

    internal fun beanEffectiveOpenedOn(batch: io.openhoyi.bean.BeanBatch): java.time.LocalDate? {
        val meta = beanMetadataResult.getOrNull()
        if (meta?.isOpenedOnCleared(batch.id) == true) return null
        return meta?.openedOnOf(batch.id) ?: batch.openedOn
    }

    internal fun beanEffectiveRoastedOn(batch: io.openhoyi.bean.BeanBatch): java.time.LocalDate? =
        beanMetadataResult.getOrNull()?.effectiveRoastedOn(batch) ?: batch.roastedOn

    internal fun beanPhaseFor(
        batch: io.openhoyi.bean.BeanBatch,
        today: java.time.LocalDate = java.time.LocalDate.now(),
    ): BeanMetadataStore.BeanPhaseInfo? =
        beanMetadataResult.getOrNull()?.beanPhase(batch, today)

    internal fun beanCostFor(
        batch: io.openhoyi.bean.BeanBatch,
        doseMg: Long? = null,
    ): BeanMetadataStore.BeanCostInfo? =
        beanMetadataResult.getOrNull()?.beanCost(batch, doseMg)

    internal fun beanCupDoseLookup(
        journalEntries: List<BrewJournal.Entry>? = null,
        inventory: io.openhoyi.bean.BeanInventory? = null,
    ): BeanCupEstimate.DoseLookup {
        val inv = inventory ?: beanInventoryResult.getOrNull()
        return BeanCupEstimate.DoseLookup(
            journalEntries = journalEntries ?: journalResult.getOrNull()?.entries().orEmpty(),
            inventoryBatches = inv?.batches().orEmpty(),
            inventoryEvents = inv?.events().orEmpty(),
        )
    }

    internal fun beanCupEstimateFor(
        batch: io.openhoyi.bean.BatchBalance,
        lookup: BeanCupEstimate.DoseLookup? = null,
    ): BeanCupEstimate.Estimate? = BeanCupEstimate.estimateForBatch(
        batch = batch,
        beanMeta = beanMetadataFor(batch.batch.bean.id),
        lookup = lookup ?: beanCupDoseLookup(),
    )

    internal fun totalRemainingCupsFor(
        batches: List<io.openhoyi.bean.BatchBalance>,
        lookup: BeanCupEstimate.DoseLookup? = null,
    ): Int? = BeanCupEstimate.totalRemainingCups(
        batches = batches,
        metadataForBean = ::beanMetadataFor,
        lookup = lookup ?: beanCupDoseLookup(),
    )

    internal fun inventoryCupSummaryFor(
        batches: List<io.openhoyi.bean.BatchBalance>,
        lookup: BeanCupEstimate.DoseLookup? = null,
    ): BeanCupEstimate.InventoryCupSummary? = BeanCupEstimate.summarizeInventoryCups(
        batches = batches,
        metadataForBean = ::beanMetadataFor,
        lookup = lookup ?: beanCupDoseLookup(),
    )

    internal fun isBatchArchived(batchId: String?): Boolean =
        beanMetadataResult.getOrNull()?.isArchived(batchId) == true

    internal fun isBatchDeleted(batchId: String?): Boolean =
        beanMetadataResult.getOrNull()?.isDeleted(batchId) == true

    internal enum class BeanLifecycleUndoKind { DELETED, MARKED_DONE }

    @Volatile internal var pendingBeanDeletionUndo: BeanLifecycleOps.LifecycleUndo? = null
        private set
    @Volatile internal var pendingBeanUndoKind: BeanLifecycleUndoKind = BeanLifecycleUndoKind.DELETED
        private set
    @Volatile private var pendingBeanDeletionExpiresAtMs: Long = 0L

    internal fun recordPendingBeanDeletion(
        undo: BeanLifecycleOps.LifecycleUndo,
        timeoutMs: Long = 10_000L,
        kind: BeanLifecycleUndoKind = BeanLifecycleUndoKind.DELETED,
    ) {
        pendingBeanDeletionUndo = undo
        pendingBeanUndoKind = kind
        pendingBeanDeletionExpiresAtMs = android.os.SystemClock.elapsedRealtime() + timeoutMs
    }

    internal fun recordPendingBeanMarkDone(undo: BeanLifecycleOps.LifecycleUndo, timeoutMs: Long = 10_000L) =
        recordPendingBeanDeletion(undo, timeoutMs, BeanLifecycleUndoKind.MARKED_DONE)

    internal fun pendingBeanDeletionRemainingMs(): Long? {
        if (pendingBeanDeletionUndo == null) return null
        val remaining = pendingBeanDeletionExpiresAtMs - android.os.SystemClock.elapsedRealtime()
        if (remaining <= 0L) {
            clearPendingBeanDeletion()
            return null
        }
        return remaining
    }

    internal fun clearPendingBeanDeletion() {
        pendingBeanDeletionUndo = null
        pendingBeanUndoKind = BeanLifecycleUndoKind.DELETED
        pendingBeanDeletionExpiresAtMs = 0L
    }

    internal fun effectiveBeanState(includeExplicitPending: Boolean = true): DefaultBeanResolver.EffectiveBeanState {
        val explicit = if (includeExplicitPending) {
            beanPreparationResult.getOrNull()?.current()?.takeIf { it.shotId == null }
        } else {
            null
        }
        val inventory = beanInventoryResult.getOrNull()
        val metadata = beanMetadataResult.getOrNull()
        val batches = if (inventory != null) DefaultBeanResolver.snapshotsFrom(inventory, metadata) else emptyList()
        return DefaultBeanResolver.resolve(
            defaultConfig = defaultBeanPreferences.current(),
            skipNextShot = defaultBeanPreferences.skipNextShot,
            explicitPendingDose = explicit,
            batches = batches,
            lastDoseMgForBean = ::lastDoseMgForBean,
            beanDisplayNameFor = { id, fallback ->
                val resolved = metadata?.displayNameOf(id)
                if (!resolved.isNullOrBlank()) resolved else fallback
            },
        )
    }

    internal fun defaultBeanDoseMgFor(beanId: String): Long {
        val cfg = defaultBeanPreferences.current()
        val configured = cfg?.takeIf { it.beanId == beanId }?.doseMg
        return DefaultBeanResolver.resolveDoseMg(configured, lastDoseMgForBean(beanId))
    }

    internal fun setDefaultExtractionBean(
        beanId: String,
        preferredBatchId: String? = null,
        explicitDoseMg: Long? = null,
        clearDeferredPreparation: Boolean = false,
    ): Long {
        val doseMg = DefaultBeanResolver.resolveDoseMg(explicitDoseMg, lastDoseMgForBean(beanId))
        defaultBeanPreferences.set(beanId = beanId, preferredBatchId = preferredBatchId, doseMg = doseMg)
        runCatching {
            beanMetadataResult.getOrThrow().setDefaultDoseMg(beanId, doseMg, updatedAtMs = System.currentTimeMillis())
        }
        if (clearDeferredPreparation) {
            cancelDeferredPreparation()
        } else {
            beanPreparationResult.getOrNull()?.let { prep ->
                val cur = prep.current()
                if (cur != null && cur.shotId == null && cur.deductOnBrew &&
                    (cur.beanId == beanId || DefaultBeanResolver.isAutoDefaultEventId(cur.eventId))
                ) {
                    runCatching { prep.cancel() }
                }
            }
        }
        return doseMg
    }

    internal fun updateDefaultBeanDose(beanId: String, doseMg: Long) {
        defaultBeanPreferences.updateDoseIfMatches(beanId, doseMg)
        runCatching {
            beanMetadataResult.getOrThrow().setDefaultDoseMg(beanId, doseMg, updatedAtMs = System.currentTimeMillis())
        }
    }

    internal fun clearDefaultExtractionBean() {
        defaultBeanPreferences.clear()
        beanPreparationResult.getOrNull()?.let(DefaultBeanShotBinder::cleanupReleasedDefaultDose)
    }

    internal fun skipNextShotDefaultBean() {
        val defaultId = defaultBeanPreferences.current()?.beanId
        beanPreparationResult.getOrNull()?.let { prep ->
            val cur = prep.current()
            if (cur != null && cur.shotId == null && cur.deductOnBrew &&
                (cur.beanId == defaultId || DefaultBeanResolver.isAutoDefaultEventId(cur.eventId))
            ) {
                runCatching { prep.cancel() }
            }
        }
        defaultBeanPreferences.skipNextShot()
    }

    internal fun cancelDeferredPreparation(): Boolean {
        val prep = beanPreparationResult.getOrNull() ?: return false
        return runCatching {
            synchronized(prep) {
                val cur = prep.current() ?: return@synchronized false
                if (cur.shotId == null && cur.deductOnBrew) {
                    prep.cancel()
                    true
                } else {
                    false
                }
            }
        }.getOrDefault(false)
    }

    internal fun beanShotsFor(
        beanId: String,
        journalEntries: List<BrewJournal.Entry>? = null,
    ): List<BrewJournal.Entry> =
        (journalEntries ?: journalResult.getOrNull()?.entries().orEmpty()).filter { it.notes.beanId == beanId }

    internal fun lastDoseMgForBean(
        beanId: String,
        journalEntries: List<BrewJournal.Entry>? = null,
    ): Long? {
        beanMetadataResult.getOrNull()?.defaultDoseMgOf(beanId)?.let { return it }
        (journalEntries ?: journalResult.getOrNull()?.entries().orEmpty())
            .firstOrNull { it.notes.beanId == beanId && (it.notes.doseMg ?: 0L) > 0L }
            ?.notes?.doseMg?.let { return it }
        val inv = beanInventoryResult.getOrNull() ?: return null
        val batchIds = inv.batches().filter { it.batch.bean.id == beanId }.mapTo(mutableSetOf()) { it.batch.id }
        return inv.events().asReversed()
            .firstOrNull { it.batchId in batchIds && it.kind == io.openhoyi.bean.InventoryEventKind.CONSUME && it.deltaMg < 0L }
            ?.let { -it.deltaMg }
    }

    internal fun lastGrindForBean(
        beanId: String,
        journalEntries: List<BrewJournal.Entry>? = null,
    ): String? {
        beanMetadataResult.getOrNull()?.lastGrindOf(beanId)?.let { return it }
        return (journalEntries ?: journalResult.getOrNull()?.entries().orEmpty())
            .firstOrNull { it.notes.beanId == beanId && it.notes.grind.isNotBlank() }
            ?.notes?.grind
    }

    internal fun latestDialInNoteForBean(
        beanId: String?,
        journalEntries: List<BrewJournal.Entry>? = null,
    ): BeanDialInNote.Snapshot? {
        val id = beanId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return BeanDialInNote.resolve(
            beanId = id,
            entries = journalEntries ?: journalResult.getOrNull()?.entries().orEmpty(),
            metadataLastGrind = beanMetadataResult.getOrNull()?.lastGrindOf(id),
        )
    }

    internal fun resolvedDefaultCurveIdForBean(
        beanId: String,
        journalEntries: List<BrewJournal.Entry>? = null,
    ): String? {
        val explicit = beanMetadataResult.getOrNull()?.defaultCurveIdOf(beanId)
        if (!explicit.isNullOrBlank() && runCatching { curves.find(explicit) }.getOrNull() != null) return explicit
        return (journalEntries ?: journalResult.getOrNull()?.entries().orEmpty())
            .firstOrNull { entry ->
                entry.notes.beanId == beanId &&
                    !ShotHistory.isPassiveCurveId(entry.observation.curveId) &&
                    runCatching { curves.find(entry.observation.curveId) }.getOrNull() != null
            }?.observation?.curveId
    }

    internal fun deleteShot(shotId: String): Boolean {
        val hist = runCatching { history }.getOrNull()
        if (hist?.isActive(shotId) == true) return false
        val pendingDose = beanPreparationResult.getOrNull()?.current()
        if (pendingDose != null && pendingDose.shotId == shotId && !pendingDose.associated) return false

        var deleted = false
        if (hist != null && hist.contains(shotId)) {
            val histDeleted = runCatching { hist.delete(shotId) }.getOrElse { return false }
            if (histDeleted) deleted = true
        }
        val journal = journalResult.getOrNull()
        if (journal != null && journal.find(shotId) != null) {
            val journalDeleted = runCatching { journal.delete(shotId) }.getOrElse { return false }
            if (journalDeleted) deleted = true
        }
        val stillReferenced = (hist?.contains(shotId) == true) || (journal?.find(shotId) != null)
        if (deleted && !stillReferenced) {
            samples.delete(shotId)
            runCatching { openMcp.onShotReverted(shotId) }
        }
        return deleted && !stillReferenced
    }
    internal val beanPreparationResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, "bean_preparation_v1.json").toPath())
            BeanPreparation(object : BeanPreparation.Storage {
                override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
            })
        }
    }
    @Volatile private var journalObservationFailure: Throwable? = null
    private val journalStoreResult by lazy {
        runCatching {
            val atomic = AtomicDocumentStorage(File(filesDir, "brew_journal_v1.json").toPath())
            BrewJournal(object : BrewJournal.Storage {
                override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
            }, timingEvidence = { readPersistedShotTimingEvidence(this) }, onUserNotesUpdated = { shotId, notes ->
                runCatching { openMcp.onShotNotesUpdated(shotId, notes) }
            })
        }
    }
    internal val journalResult: Result<BrewJournal>
        get() = journalObservationFailure?.let { Result.failure(it) } ?: journalStoreResult
    internal fun reconcileJournal(recoverBeans: Boolean = true): Result<BrewJournal> = runCatching {
        val journal = journalStoreResult.getOrThrow()
        history.reconcileJournal(journal)
        journalObservationFailure = null
        if (recoverBeans) recoverBeanAssociation(journal, history)
        journal
    }.onFailure { journalObservationFailure = it }

    internal fun isLowPressureProfileId(curveId: String): Boolean {
        if (CurveSequenceDocument.isSequenceId(curveId)) return true
        if (ShotHistory.isPassiveCurveId(curveId)) return false
        val item = runCatching { curves.find(curveId) }.getOrNull() ?: return false
        if (item.sequenceDocument != null) return true
        val preview = CurveStageParameters.preview(item)
        if (!preview.renderable || preview.stages.isEmpty()) return false
        return preview.stages.all { stage ->
            stage.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND ||
                (stage.unit == CurveStageParameters.Unit.PRESSURE_BAR && stage.target <= 20)
        }
    }

    internal fun buildShotEvidence(
        entry: ShotHistory.Entry,
        points: List<ShotPoint>,
        completionWeight: ExtractionScaleReadout.CompletionWeight? = null,
    ): BeanPreparation.ShotEvidence = BeanPreparation.ShotEvidence(
        status = entry.status,
        curveId = entry.curveId,
        slot = entry.slot,
        observedRunning = entry.observedRunning,
        observedMachineElapsedSeconds = entry.observedMachineElapsedSeconds,
        observedSampleCoverageMs = entry.observedSampleCoverageMs,
        machineTimingInterrupted = entry.machineTimingInterrupted,
        stopReason = entry.reason,
        endedAtMs = entry.endedAtMs,
        isLowPressureProfile = isLowPressureProfileId(entry.curveId),
        points = points,
        completionWeight = completionWeight,
    )

    internal fun settlePendingBeans(
        journal: BrewJournal,
        liveEntry: ShotHistory.Entry? = null,
        livePoints: List<ShotPoint>? = null,
        completionWeight: ExtractionScaleReadout.CompletionWeight? = null,
        recentHistory: ShotHistory? = null,
    ): BeanPreparation.SettlementReport {
        val preparation = beanPreparationResult.getOrThrow()
        val inventory = beanInventoryResult.getOrThrow()
        return preparation.settlePending(journal, inventory) { shotId ->
            if (liveEntry != null && liveEntry.id == shotId) {
                buildShotEvidence(liveEntry, livePoints.orEmpty(), completionWeight)
            } else {
                val entry = recentHistory?.entries?.firstOrNull { it.id == shotId }
                val pts = runCatching { samples.load(shotId) }.getOrDefault(emptyList())
                entry?.let { buildShotEvidence(it, pts, completionWeight = null) }
            }
        }
    }

    private fun recoverBeanAssociation(journal: BrewJournal, recentHistory: ShotHistory? = null) {
        runCatching {
            val preparation = beanPreparationResult.getOrThrow()
            val current = preparation.current() ?: return@runCatching
            if (current.shotId == null || current.associated) return@runCatching
            if (current.deductOnBrew && activeSeriesShotIdProvider() == current.shotId) return@runCatching
            val report = settlePendingBeans(journal, recentHistory = recentHistory)
            if (report.outcome == BeanPreparation.SettlementOutcome.RELEASED_NON_EXTRACTION) {
                DefaultBeanShotBinder.cleanupReleasedDefaultDose(preparation)
            }
        }.onFailure { error ->
            runCatching { logs.record("bean.journal_association_pending", mapOf("type" to error.javaClass.simpleName)) }
        }
    }

    val legacyCurves: LegacyCurveStore by lazy { LegacyCurveStore(File(filesDir, "legacy_curves.json")) }
    fun importLegacyHistory(uri: Uri) {
        Thread({
            val result = runCatching {
                val input = contentResolver.openInputStream(uri) ?: error("No input stream")
                legacyHistory.import(input)
            }
            logs.record(if (result.isSuccess) "legacy.import_finished" else "legacy.import_failed",
                mapOf("result" to result.fold({ "${it.added} added, ${it.total} total" },
                    { it.javaClass.simpleName })))
            Handler(Looper.getMainLooper()).post {
                val toast = Toast.makeText(this, result.fold(
                    { getString(R.string.legacy_history_import_result, it.added.toString(), it.total.toString()) },
                    { getString(R.string.legacy_import_error, it.message ?: it.javaClass.simpleName) }),
                    Toast.LENGTH_LONG)
                LegacyImportToastObservation.beforeShow(toast, "legacy-history-import")
                toast.show()
            }
        }, "legacy-history-import").start()
    }
    fun export(uri: Uri, onResult: ((String, Boolean) -> Unit)? = null) {
        logs.record("ui.export")
        try {
            logs.export(
                open = { contentResolver.openOutputStream(uri, "wt") ?: error("No output stream") },
                extraEntries = ::collectDiagnosticAttachments,
            ) { error ->
                val message = if (error == null) "操作记录已导出" else "导出失败：${error.javaClass.simpleName}"
                logs.record("export.finished", mapOf("message" to message))
                Handler(Looper.getMainLooper()).post {
                    // Keep diagnostic log text stable; resolve the UI text using current resources.
                    val displayMessage = if (error == null) getString(R.string.export_trace_success)
                        else getString(R.string.export_trace_failed, error.javaClass.simpleName)
                    if(onResult==null)Toast.makeText(this, displayMessage, Toast.LENGTH_LONG).show()
                    else onResult(displayMessage,error!=null)
                }
            }
        } catch (error: RuntimeException) {
            val displayMessage=getString(R.string.export_trace_not_started, error.javaClass.simpleName)
            if(onResult==null)Toast.makeText(this, displayMessage, Toast.LENGTH_LONG).show()
            else Handler(Looper.getMainLooper()).post {onResult(displayMessage,true)}
        }
    }
    internal fun exportForShare(
        fileName: String = DiagnosticLogShare.fileName(),
        onResult: (Result<DiagnosticLogShare.Prepared>) -> Unit,
    ) {
        logs.record("ui.export_share")
        val dir = DiagnosticLogShare.directory(this)
        val tmpFile = File(dir, "$fileName.tmp")
        val finalFile = File(dir, fileName)
        try {
            logs.export(
                open = {
                    check(dir.mkdirs() || dir.isDirectory) { "Cannot create diagnostic share directory" }
                    FileOutputStream(tmpFile)
                },
                extraEntries = ::collectDiagnosticAttachments,
            ) { error ->
                val result = if (error != null) {
                    runCatching { tmpFile.delete() }
                    Result.failure(error)
                } else {
                    runCatching {
                        val archived = DiagnosticLogShare.finalizeTarget(tmpFile, finalFile)
                        DiagnosticLogShare.Prepared(
                            file = archived,
                            uri = DiagnosticLogShare.uriFor(this, archived),
                            fileName = archived.name,
                        )
                    }.onFailure { runCatching { tmpFile.delete() } }
                }
                val message = result.fold(
                    onSuccess = { "操作记录已准备分享" },
                    onFailure = { "分享打包失败：${it.javaClass.simpleName}" },
                )
                logs.record("export.share_prepared", mapOf("message" to message))
                Handler(Looper.getMainLooper()).post { onResult(result) }
            }
        } catch (error: RuntimeException) {
            Handler(Looper.getMainLooper()).post { onResult(Result.failure(error)) }
        }
    }
    fun exportHistory(uri: Uri) {
        val entries = history.entries
        Thread({
            val result = runCatching {
                val stream = contentResolver.openOutputStream(uri, "wt") ?: error("No output stream")
                ShotHistoryArchive.write(entries, samples::load, stream)
            }
            logs.record(if (result.isSuccess) "history.export_finished" else "history.export_failed",
                mapOf("result" to result.fold({ "${it.records} records, ${it.sampleFiles} sample files, ${it.unavailable} unavailable" },
                    { it.javaClass.simpleName })))
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(this, result.fold(
                    { if (it.unavailable > 0) getString(R.string.export_history_partial,
                        it.records.toString(), it.sampleFiles.toString(), it.unavailable.toString())
                    else getString(R.string.export_history_success, it.records.toString(), it.sampleFiles.toString()) },
                    { getString(R.string.export_history_failed, it.javaClass.simpleName) }), Toast.LENGTH_LONG).show()
            }
        }, "history-export").start()
    }
}

/** Exact Mock identity only; formal and ordinary Mock processes keep their existing lifecycle. */
internal fun aiOfflinePreviewProcess(mock: Boolean, packageName: String, processName: String?): Boolean =
    mock && packageName == "io.openhoyi.mobile.mock" && processName == "$packageName:ai_offline_preview"

internal fun aiMockOwnerInitializationAllowed(mock: Boolean, packageName: String, processName: String?): Boolean =
    !mock || packageName.isNotBlank() && processName == packageName
