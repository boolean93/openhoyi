package io.openhoyi.mobile

import android.content.Context
import io.openhoyi.bean.BatchBalance
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.Settings
import io.openhoyi.protocol.WeeklySleepSchedule
import io.openhoyi.session.BrewSettingsEvidence
import io.openhoyi.session.DeviceState
import io.openhoyi.session.SettingsFreshness
import io.openhoyi.session.SleepScheduleFreshness
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToLong

/** This is the entire capability surface given to the model: no controller or mutable store. */
internal interface AiReadOnlyData {
    fun currentStatus(): String
    fun curves(query: String = "", offset: Int = 0, limit: Int = 10): String
    fun curvesFiltered(query: String = "", mode: String? = null, offset: Int = 0, limit: Int = 10): String =
        curves(query, offset, limit)
    fun history(curveId: String? = null, offset: Int = 0, limit: Int = 10): String
    fun historyFiltered(
        curveId: String? = null,
        beanId: String? = null,
        beanQuery: String? = null,
        offset: Int = 0,
        limit: Int = 10,
        sinceMs: Long? = null,
        updatedSinceMs: Long? = null,
        untilMs: Long? = null,
    ): String = history(curveId, offset, limit)
    fun samples(shotId: String, offset: Int = 0, limit: Int = AiExtractionSamples.MAX_LIMIT): String = "{\"status\":\"unavailable\"}"
    fun beans(query: String = "", includeEmpty: Boolean = false, offset: Int = 0, limit: Int = 10): String = "{\"status\":\"unavailable\"}"
    fun beansFiltered(
        query: String = "",
        includeEmpty: Boolean = false,
        storageStatus: String? = null,
        offset: Int = 0,
        limit: Int = 10,
    ): String = beans(query, includeEmpty, offset, limit)
    fun beanDetail(batchId: String): String = "{\"status\":\"unavailable\"}"
    fun beanLedger(batchId: String? = null, offset: Int = 0, limit: Int = 25): String = "{\"status\":\"unavailable\"}"
    fun sequences(query: String = "", mode: String? = null, offset: Int = 0, limit: Int = 10): String = "{\"status\":\"unavailable\"}"
    fun sequenceDocument(id: String): String = "{\"status\":\"unavailable\"}"
    fun machineContext(): String = "{\"status\":\"unavailable\"}"
    suspend fun machineContextAsync(statusDispatcher: CoroutineDispatcher): String =
        withContext(statusDispatcher) { machineContext() }
}

/** Read only on demand. The caller supplies a main-thread-safe snapshot supplier, not a service. */
internal class LocalAiReadOnlyData(
    context: Context,
    private val selectedHistoryId: String? = null,
    private val authorizedShotId: String? = null,
    private val normalizedViewProvider: ((MobileSnapshot, Long, Long) -> OpenMcpDeviceStateNormalizer.NormalizedView)? = null,
    private val snapshot: () -> MobileSnapshot?,
) : AiReadOnlyData {
    private val context = context.applicationContext

    override fun currentStatus(): String = safe {
        val state = snapshot() ?: return@safe unavailable()
        val now = MobileMonotonicClock.elapsedRealtime()
        val epoch = System.currentTimeMillis()
        val normalized = normalizedViewProvider?.invoke(state, now, epoch)
        AiReadOnlyQuery.currentStatus(state, now, epoch, normalized)
    }

    override fun curves(query: String, offset: Int, limit: Int): String =
        curvesFiltered(query = query, mode = null, offset = offset, limit = limit)

    override fun curvesFiltered(query: String, mode: String?, offset: Int, limit: Int): String {
        if (!AiReadOnlyQuery.validQuery(query) || !AiReadOnlyQuery.validCurveMode(mode)) {
            return AiReadOnlyQuery.invalidArguments()
        }
        return safe {
            // No application lazy stores: querying must not initialize a recovering writer.
            val factory = context.assets.open("factory_curves_v3.tsv").use(FactoryCurveCatalog::load)
            val advancedPresets = AdvancedCurveCatalog.builtInDocuments(context)
            val customText = readBounded(File(context.filesDir, "custom_curves_v1.json"))
            val custom = CustomCurveStore(object : CustomCurveStore.Storage {
                override fun read() = customText
                override fun write(value: String) { error("Read-only capability") }
            }).list()
            val rows = custom.map(AiReadOnlyQuery::fromDocument) +
                advancedPresets.map(AiReadOnlyQuery::fromDocument) +
                factory.map(AiReadOnlyQuery::fromFactory)
            AiReadOnlyQuery.curves(rows, query, offset, limit, mode = mode)
        }
    }

    override fun history(curveId: String?, offset: Int, limit: Int): String =
        historyFiltered(curveId = curveId, beanId = null, beanQuery = null, offset = offset, limit = limit)

    override fun historyFiltered(
        curveId: String?,
        beanId: String?,
        beanQuery: String?,
        offset: Int,
        limit: Int,
        sinceMs: Long?,
        updatedSinceMs: Long?,
        untilMs: Long?,
    ): String {
        if (!AiReadOnlyQuery.validCurveId(curveId) ||
            !AiReadOnlyQuery.validBeanId(beanId) ||
            !AiReadOnlyQuery.validQuery(beanQuery ?: "") ||
            (sinceMs != null && sinceMs < 0L) ||
            (updatedSinceMs != null && updatedSinceMs < 0L) ||
            (untilMs != null && untilMs < 0L) ||
            (sinceMs != null && untilMs != null && untilMs < sinceMs)) {
            return AiReadOnlyQuery.invalidArguments()
        }
        return safe(maxChars = if (limit > 10) MAX_HISTORY_LARGE_CHARS else MAX_OUTPUT_CHARS) {
            val entries = historyEntries()
            val selected = if (selectedHistoryId == null) entries else entries.filter { it.observation.id == selectedHistoryId }
            val displayNames = readOnlyBeanMetadata().first?.all()
                ?.mapValues { it.value.displayName }
                ?.filterValues { it.isNotBlank() }
                .orEmpty()
            AiReadOnlyQuery.historyEntries(
                selected,
                curveId,
                beanId,
                beanQuery,
                offset,
                limit,
                displayNames,
                sinceMs = sinceMs,
                updatedSinceMs = updatedSinceMs,
                untilMs = untilMs,
            )
        }
    }

    override fun samples(shotId: String, offset: Int, limit: Int): String {
        val store = ShotSamplesStore(File(context.filesDir, "shot_samples"))
        return AiExtractionSamples.read(
            shotId = shotId,
            offset = offset,
            limit = limit,
            observations = ::historyObservations,
            load = store::load,
            selectedHistoryId = selectedHistoryId,
            authorizedShotId = authorizedShotId,
            loadStageMarkers = store::loadStageMarkers,
        ).toString()
    }

    override fun beans(query: String, includeEmpty: Boolean, offset: Int, limit: Int): String =
        beansFiltered(query = query, includeEmpty = includeEmpty, storageStatus = null, offset = offset, limit = limit)

    override fun beansFiltered(
        query: String,
        includeEmpty: Boolean,
        storageStatus: String?,
        offset: Int,
        limit: Int,
    ): String {
        if (!AiReadOnlyQuery.validQuery(query) || !AiReadOnlyQuery.validStorageStatus(storageStatus)) {
            return AiReadOnlyQuery.invalidArguments()
        }
        return safe {
            val inventoryBytes = readBoundedBytes(File(context.filesDir, "bean_inventory_v1.bin"))
            val batches = if (inventoryBytes == null) emptyList() else BeanInventory(object : InventoryStorage {
                override fun read(): ByteArray? = inventoryBytes
                override fun write(bytes: ByteArray) { error("Read-only capability") }
            }).batches()
            val (metadataStore, metadataAvailable) = readOnlyBeanMetadata()
            val flavors = metadataStore?.all().orEmpty()
            val batchMeta = metadataStore?.allBatches().orEmpty()
            val prepResult = runCatching {
                readBounded(File(context.filesDir, "bean_preparation_v1.json"))?.let { prepText ->
                    BeanPreparation(object : BeanPreparation.Storage {
                        override fun read(): String? = prepText
                        override fun write(value: String) { error("Read-only capability") }
                    }).current()
                }
            }
            val preparation = prepResult.getOrNull()
            val neededCurveIds = batches.mapNotNullTo(linkedSetOf()) {
                flavors[it.batch.bean.id]?.defaultCurveId?.takeIf(String::isNotBlank)
            }
            val curveNames = readOnlyCurveNames(neededCurveIds)
            val defaultBean = runCatching { DefaultBeanPreference.fromContext(context).current() }.getOrNull()
            AiReadOnlyQuery.beans(
                batches = batches,
                flavors = flavors,
                preparation = preparation,
                query = query,
                includeEmpty = includeEmpty,
                offset = offset,
                limit = limit,
                batchMetadata = batchMeta,
                metadataAvailable = metadataAvailable,
                preparationAvailable = prepResult.isSuccess,
                storageStatus = storageStatus,
                curveNames = curveNames,
                defaultBean = defaultBean,
            )
        }
    }

    override fun beanDetail(batchId: String): String {
        if (batchId.isBlank() || !AiReadOnlyQuery.validBeanId(batchId)) return AiReadOnlyQuery.invalidArguments()
        return safe(maxChars = MAX_BEAN_DETAIL_CHARS) {
            val inventoryBytes = readBoundedBytes(File(context.filesDir, "bean_inventory_v1.bin"))
            val batches = if (inventoryBytes == null) emptyList() else BeanInventory(object : InventoryStorage {
                override fun read(): ByteArray? = inventoryBytes
                override fun write(bytes: ByteArray) { error("Read-only capability") }
            }).batches()
            val (metadataStore, metadataAvailable) = readOnlyBeanMetadata()
            val flavors = metadataStore?.all().orEmpty()
            val batchMeta = metadataStore?.allBatches().orEmpty()
            val prepResult = runCatching {
                readBounded(File(context.filesDir, "bean_preparation_v1.json"))?.let { prepText ->
                    BeanPreparation(object : BeanPreparation.Storage {
                        override fun read(): String? = prepText
                        override fun write(value: String) { error("Read-only capability") }
                    }).current()
                }
            }
            val targetBeanId = batches.firstOrNull { it.batch.id == batchId }?.batch?.bean?.id
            val neededCurveIds = flavors[targetBeanId]?.defaultCurveId?.takeIf(String::isNotBlank)?.let(::setOf).orEmpty()
            val curveNames = readOnlyCurveNames(neededCurveIds)
            val defaultBean = runCatching { DefaultBeanPreference.fromContext(context).current() }.getOrNull()
            AiReadOnlyQuery.beanDetail(
                batchId = batchId,
                batches = batches,
                flavors = flavors,
                batchMetadata = batchMeta,
                preparation = prepResult.getOrNull(),
                metadataAvailable = metadataAvailable,
                preparationAvailable = prepResult.isSuccess,
                curveNames = curveNames,
                defaultBean = defaultBean,
            )
        }
    }

    override fun beanLedger(batchId: String?, offset: Int, limit: Int): String {
        if (!AiReadOnlyQuery.validBeanId(batchId)) return AiReadOnlyQuery.invalidArguments()
        return safe(maxChars = MAX_BEAN_DETAIL_CHARS) {
            val inventoryBytes = readBoundedBytes(File(context.filesDir, "bean_inventory_v1.bin"))
            val inventory = if (inventoryBytes == null) null else BeanInventory(object : InventoryStorage {
                override fun read(): ByteArray? = inventoryBytes
                override fun write(bytes: ByteArray) { error("Read-only capability") }
            })
            val (metadataStore, _) = readOnlyBeanMetadata()
            val flavors = metadataStore?.all().orEmpty()
            val batchMeta = metadataStore?.allBatches().orEmpty()
            AiReadOnlyQuery.beanLedger(
                batches = inventory?.batches().orEmpty(),
                events = inventory?.events().orEmpty(),
                flavors = flavors,
                batchMetadata = batchMeta,
                batchId = batchId,
                offset = offset,
                limit = limit,
            )
        }
    }

    override fun sequences(query: String, mode: String?, offset: Int, limit: Int): String {
        if (!AiReadOnlyQuery.validQuery(query) || !AiReadOnlyQuery.validSequenceMode(mode)) {
            return AiReadOnlyQuery.invalidArguments()
        }
        return safe {
            val (all, localAvailable) = readOnlySequencesWithStatus()
            AiReadOnlyQuery.sequences(all, query, mode, offset, limit, localSequencesAvailable = localAvailable)
        }
    }

    override fun sequenceDocument(id: String): String {
        if (!CurveSequenceDocument.isSequenceId(id)) return AiReadOnlyQuery.invalidArguments()
        return safe(maxChars = MAX_SEQUENCE_DOCUMENT_CHARS) {
            val (all, localAvailable) = readOnlySequencesWithStatus()
            if (CurveSequenceDocument.isUserId(id) && !localAvailable) return@safe unavailable()
            val doc = all.firstOrNull { it.id == id }
            AiReadOnlyQuery.sequenceDocument(id, doc)
        }
    }

    override fun machineContext(): String = buildMachineContext(snapshot())

    override suspend fun machineContextAsync(statusDispatcher: CoroutineDispatcher): String {
        val state = withContext(statusDispatcher) { snapshot() }
        return withContext(Dispatchers.IO) { buildMachineContext(state) }
    }

    private fun buildMachineContext(state: MobileSnapshot?): String = safe {
        val now = MobileMonotonicClock.elapsedRealtime()
        val epoch = System.currentTimeMillis()
        val normalized = state?.let {
            normalizedViewProvider?.invoke(it, now, epoch)
                ?: OpenMcpDeviceStateNormalizer.normalizeStateless(it, now)
        }
        val connected = state != null && state.coffeeState == DeviceState.READY
        val settings = state?.settings?.takeIf { connected && SettingsFreshness.isFresh(state.settingsAt, now) }
        val sleepFresh = connected && state != null &&
            SleepScheduleFreshness.isFresh(state.sleepFirst, state.sleepFirstAt, state.sleepSecond, state.sleepSecondAt, now)
        val sleepUnconfigured = connected && state != null &&
            SleepScheduleFreshness.hasFreshPair(state.sleepFirst, state.sleepFirstAt, state.sleepSecond, state.sleepSecondAt, now) &&
            SleepScheduleFreshness.isUnconfigured(state.sleepFirst, state.sleepSecond)
        val weeklySleep = if (sleepFresh && state?.sleepFirst != null && state.sleepSecond != null) {
            WeeklySleepSchedule.fromReadback(state.sleepFirst, state.sleepSecond)
        } else null
        val alarmBits = state?.let { LiveTelemetry.alarmBits(it.alarmBits, it.coffeeState, it.alarmAt, now) }
        val presetSlots = readOnlyPresetSlots()
        AiReadOnlyQuery.machineContext(
            connectionState = normalized?.coffee?.connectionState ?: "UNKNOWN",
            settings = settings,
            settingsAgeMs = state?.settingsAt?.let { if (it >= 0 && now >= it) now - it else null },
            weeklySleep = weeklySleep,
            sleepUnconfigured = sleepUnconfigured,
            alarmBits = alarmBits,
            presetSlots = presetSlots,
            serviceBound = state != null,
            connectionStatus = normalized?.coffee?.status?.wire ?: "unknown",
            alarmSnapshot = normalized?.coffee?.alarms,
        )
    }

    private fun readOnlyCurveNames(neededIds: Set<String>): Map<String, String> {
        if (neededIds.isEmpty()) return emptyMap()
        val names = linkedMapOf<String, String>()
        if (neededIds.any(AiCurveDetail::validFactoryId)) {
            runCatching {
                context.assets.open("factory_curves_v3.tsv").use(FactoryCurveCatalog::load)
            }.getOrDefault(emptyList()).forEach { curve ->
                if (curve.id in neededIds) names[curve.id] = curve.name
            }
        }
        if (neededIds.any(AiCurveDetail::validAdvancedPresetId)) {
            runCatching { AdvancedCurveCatalog.builtInDocuments(context) }
                .getOrDefault(emptyList())
                .forEach { doc ->
                    if (doc.id in neededIds) names[doc.id] = doc.name
                }
        }
        if (neededIds.any(AiCurveDetail::validId)) {
            runCatching {
                readBounded(File(context.filesDir, "custom_curves_v1.json"))?.let { text ->
                    CustomCurveStore(object : CustomCurveStore.Storage {
                        override fun read() = text
                        override fun write(value: String) { error("Read-only capability") }
                    }).list()
                }.orEmpty()
            }.getOrDefault(emptyList()).forEach { doc ->
                if (doc.id in neededIds) names[doc.id] = doc.name
            }
        }
        if (neededIds.any(CurveSequenceDocument::isSequenceId)) {
            val (sequences, _) = readOnlySequencesWithStatus()
            sequences.forEach { seq ->
                if (seq.id in neededIds) names[seq.id] = seq.name
            }
        }
        return names
    }

    private fun readOnlyBeanMetadata(): Pair<BeanMetadataStore?, Boolean> {
        val result = runCatching {
            readBounded(File(context.filesDir, "bean_metadata_v1.json"))?.let { metadataText ->
                BeanMetadataStore(object : BeanMetadataStore.Storage {
                    override fun read(): String? = metadataText
                    override fun write(value: String) { error("Read-only capability") }
                })
            }
        }
        return result.getOrNull() to result.isSuccess
    }

    private fun readOnlySequencesWithStatus(): Pair<List<CurveSequenceDocument>, Boolean> {
        val localResult = runCatching {
            readBounded(File(context.filesDir, "curve_sequences_v1.json"))?.let { localText ->
                CurveSequenceStore(object : CurveSequenceStore.Storage {
                    override fun read(): String? = localText
                    override fun write(value: String) { error("Read-only capability") }
                }).list()
            }.orEmpty()
        }
        val local = localResult.getOrDefault(emptyList())
        val presets = CurveSequenceCatalog.builtInItems(context).mapNotNull { it.sequenceDocument }
        return (local + presets) to localResult.isSuccess
    }

    private fun readOnlyPresetSlots(): List<AiReadOnlyQuery.PresetSlotSummary> {
        val prefs = context.getSharedPreferences("presets", Context.MODE_PRIVATE)
        val factory = runCatching { context.assets.open("factory_curves_v3.tsv").use(FactoryCurveCatalog::load) }.getOrDefault(emptyList())
        val customStore = runCatching {
            readBounded(File(context.filesDir, "custom_curves_v1.json"))?.let { text ->
                CustomCurveStore(object : CustomCurveStore.Storage {
                    override fun read() = text
                    override fun write(value: String) { error("Read-only capability") }
                })
            }
        }.getOrNull()
        val sequenceStore = runCatching {
            readBounded(File(context.filesDir, "curve_sequences_v1.json"))?.let { text ->
                CurveSequenceStore(object : CurveSequenceStore.Storage {
                    override fun read() = text
                    override fun write(value: String) { error("Read-only capability") }
                })
            }
        }.getOrNull()
        val presetSequences = runCatching {
            CurveSequenceCatalog.builtInItems(context).mapNotNull { it.sequenceDocument }
        }.getOrDefault(emptyList())
        val advancedPresetById = runCatching {
            AdvancedCurveCatalog.builtInDocuments(context)
        }.getOrDefault(emptyList()).associateBy { it.id }
        val factoryById = factory.associateBy { it.id }
        val customById = customStore?.list()?.associateBy { it.id }.orEmpty()
        val seqById = (sequenceStore?.list().orEmpty() + presetSequences).associateBy { it.id }
        return PresetSlots.userFacing.map { slot ->
            val raw = prefs.getString(PresetSlots.key(slot), null)
            val afterCustom = customStore?.presetBinding(slot, raw) ?: raw
            val effective = sequenceStore?.presetBinding(slot, afterCustom) ?: afterCustom
            val id = PresetSlots.curveId(slot, effective)
            when {
                id == PresetSlots.EMPTY -> AiReadOnlyQuery.PresetSlotSummary(slot, PresetSlots.label(slot), null, null, "empty")
                id in factoryById -> AiReadOnlyQuery.PresetSlotSummary(slot, PresetSlots.label(slot), id, factoryById.getValue(id).name, "factory")
                id in advancedPresetById -> AiReadOnlyQuery.PresetSlotSummary(slot, PresetSlots.label(slot), id, advancedPresetById.getValue(id).name, "advanced_preset")
                id in customById -> AiReadOnlyQuery.PresetSlotSummary(slot, PresetSlots.label(slot), id, customById.getValue(id).name, "custom")
                id in seqById -> AiReadOnlyQuery.PresetSlotSummary(slot, PresetSlots.label(slot), id, seqById.getValue(id).name, "sequence")
                else -> AiReadOnlyQuery.PresetSlotSummary(slot, PresetSlots.label(slot), id, null, "missing")
            }
        }
    }

    private fun historyEntries(): List<BrewJournal.Entry> =
        readBounded(File(context.filesDir, "brew_journal_v1.json"))?.let { document ->
            BrewJournal.readOnlyEntries(document, runCatching { readPersistedShotTimingEvidence(context) }.getOrNull())
        }.orEmpty()

    private fun historyObservations(): List<BrewJournal.Observation> =
        historyEntries().map { it.observation }

    /** Read from one open descriptor and bound bytes even if an atomic replacement races this read. */
    private fun readBounded(file: File): String? = readBoundedBytes(file)?.toString(Charsets.UTF_8)

    private fun readBoundedBytes(file: File): ByteArray? {
        if (!file.exists()) return null
        require(file.length() <= MAX_DOCUMENT_BYTES)
        return file.inputStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_DOCUMENT_BYTES)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun safe(maxChars: Int = MAX_OUTPUT_CHARS, read: () -> JSONObject): String = try {
        val value = read().toString()
        if (value.length <= maxChars) value else unavailable().toString()
    } catch (_: Exception) { unavailable().toString() }

    private fun unavailable() = JSONObject().put("status", "unavailable")

    private companion object {
        const val MAX_OUTPUT_CHARS = 6000
        const val MAX_HISTORY_LARGE_CHARS = 16000
        const val MAX_BEAN_DETAIL_CHARS = 12000
        const val MAX_SEQUENCE_DOCUMENT_CHARS = 24000
        const val MAX_DOCUMENT_BYTES = 2 * 1024 * 1024
    }
}

/** Pure projections, independently testable without Android, storage writers or a model. */
internal object AiReadOnlyQuery {
    data class Curve(val id: String, val name: String, val origin: String,
        val temperatureC: Int, val targetWeightGrams: Double?, val stageCount: Int,
        val recipe: Recipe? = null, val isAdvanced: Boolean = false,
        val advancedRecipe: AdvancedRecipe? = null)
    data class RecipeStage(val controlMode: String, val target: Double?, val waterMl: Double)
    data class Recipe(val stages: List<RecipeStage>, val totalWaterLimitMl: Double,
        val waterLimitSource: String, val pressureLogic: Boolean?, val variableFlowLogic: Boolean?,
        val firstSegmentFlowMode: Boolean?, val preinfusionSeconds: Int?,
        val firstDurationSeconds: Int?, val weightCompensationGrams: Double?)
    data class AdvancedRecipeStage(
        val index: Int,
        val name: String,
        val action: String,
        val targetBar: Double?,
        val targetMlPerSecond: Double?,
        val exitType: String,
        val exitWeightGrams: Double?,
        val exitTimeSeconds: Int?,
        val exitWaterMl: Double?,
        val exitPressureBar: Double? = null,
        val exitFlowMlPerSecond: Double? = null,
        val secondaryExitType: String? = null,
        val secondaryExitValue: Int? = null,
        val safetyTimeoutSeconds: Int?,
        val effectiveSafetyTimeoutSeconds: Int,
        val safetyWaterMl: Int?,
        val effectiveSafetyWaterMl: Int,
    )
    data class AdvancedRecipe(
        val controlMode: String,
        val requiresScale: Boolean,
        val weightCompensationGrams: Double,
        val totalSafetyWaterBudgetMl: Int,
        val stages: List<AdvancedRecipeStage>,
    )

    fun fromDocument(document: CustomCurveDocument): Curve {
        val advanced = document.advancedProfile
        if (advanced != null) {
            val origin = if (document.isBuiltInPreset) "advanced_preset" else "local"
            val advControlMode = when {
                advanced.isMixedMode -> "mixed"
                advanced.hasFlow -> "flow"
                advanced.hasPressure -> "pressure"
                else -> "bloom"
            }
            val advStages = advanced.stages.mapIndexed { index, st ->
                AdvancedRecipeStage(
                    index = index + 1,
                    name = st.name,
                    action = st.action.wireKey,
                    targetBar = if (st.action.isPressure) st.targetTenths / 10.0 else null,
                    targetMlPerSecond = if (st.action.isFlow) st.targetTenths / 10.0 else null,
                    exitType = st.exitType.wireKey,
                    exitWeightGrams = if (st.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT) st.exitValue / 100.0 else null,
                    exitTimeSeconds = if (st.exitType == AdvancedCurveProfile.ExitConditionType.TIME) st.exitValue else null,
                    exitWaterMl = if (st.exitType == AdvancedCurveProfile.ExitConditionType.WATER) st.exitValue / 10.0 else null,
                    exitPressureBar = if (st.exitType.isPressureTrigger) st.exitValue / 10.0 else null,
                    exitFlowMlPerSecond = if (st.exitType.isFlowTrigger) st.exitValue / 10.0 else null,
                    secondaryExitType = st.secondaryExitCondition?.type?.wireKey,
                    secondaryExitValue = st.secondaryExitCondition?.value,
                    safetyTimeoutSeconds = st.safetyTimeoutSeconds,
                    effectiveSafetyTimeoutSeconds = advanced.effectiveSafetyTimeoutSeconds(index),
                    safetyWaterMl = st.safetyWaterMl,
                    effectiveSafetyWaterMl = advanced.effectiveSafetyWaterMl(index),
                )
            }
            return Curve(
                id = document.id,
                name = document.name,
                origin = origin,
                temperatureC = document.temperatureC,
                targetWeightGrams = advanced.finalTargetWeightHundredthsGram.takeIf { it > 0 }?.div(100.0),
                stageCount = advStages.size,
                recipe = null,
                isAdvanced = true,
                advancedRecipe = AdvancedRecipe(
                    controlMode = advControlMode,
                    requiresScale = advanced.requiresScale,
                    weightCompensationGrams = advanced.compensationHundredthsGram / 100.0,
                    totalSafetyWaterBudgetMl = advanced.totalSafetyWaterBudgetMl,
                    stages = advStages,
                ),
            )
        }
        val configuration = document.configuration
        val unknown = document.controlMode == CustomCurveDocument.ControlMode.FLOW_RAW
        val preview = CurveStageParameters.preview(document)
        val stages = document.stages.take(4).mapIndexed { index, stage ->
            val mode = when (preview.stages[index].unit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> "pressure"
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> "flow"
                CurveStageParameters.Unit.RAW_UNKNOWN -> "unknown"
            }
            RecipeStage(mode, if (mode == "unknown") null else stage.target / 10.0, stage.waterTenthsMl / 10.0)
        }
        return Curve(document.id, document.name, "local", document.temperatureC,
            document.targetHundredthsGram.takeIf { it > 0 }?.div(100.0), stages.size,
            Recipe(stages, document.totalWaterLimitMl?.toDouble() ?: stages.sumOf { it.waterMl },
                if (document.totalWaterLimitMl == null) "stage_sum" else "configured",
                if (unknown) null else configuration?.pressureLogic ?: false,
                if (unknown) null else configuration?.variableFlowLogic ?: false,
                if (unknown) null else configuration?.firstSegmentFlowMode ?: false,
                if (unknown) null else configuration?.preinfusionSeconds ?: 0,
                if (unknown) null else configuration?.firstDurationSeconds ?: 0,
                if (unknown) null else (configuration?.compensationHundredthsGram ?: 0) / 100.0))
    }

    fun fromFactory(curve: FactoryCurve): Curve {
        val stages = (0 until curve.segmentCount.coerceIn(0, 4)).map { index ->
            RecipeStage(if (curve.variableFlowLogic && index > 0) "flow" else "pressure",
                curve.targets[index] / 10.0, curve.segmentFlowMl[index].toDouble())
        }
        return Curve(curve.id, curve.name, "factory", curve.temperatureC,
            curve.weightTenthsGram.takeIf { it > 0 }?.div(10.0), stages.size,
            Recipe(stages, curve.flowMl.toDouble(), "configured", curve.pressureLogic,
                curve.variableFlowLogic, false, curve.preinfusionSeconds, curve.firstDurationSeconds,
                curve.weightCompensationTenthsGram / 10.0))
    }

    private fun recipeJson(recipe: Recipe): JSONObject {
        val stages = recipe.stages.take(4)
        val modes = stages.map { it.controlMode }.distinct()
        return JSONObject().put("valueKind", "recipe_settings_not_live_readings")
            .put("controlMode", when {
                modes.isEmpty() || "unknown" in modes -> "unknown"
                modes.size > 1 -> "mixed"
                else -> modes.single()
            }).put("totalWaterLimitMl", recipe.totalWaterLimitMl).put("waterLimitSource", recipe.waterLimitSource)
            .put("configuration", JSONObject()
                .put("pressureLogic", recipe.pressureLogic ?: JSONObject.NULL)
                .put("variableFlowLogic", recipe.variableFlowLogic ?: JSONObject.NULL)
                .put("firstSegmentFlowMode", recipe.firstSegmentFlowMode ?: JSONObject.NULL)
                .put("preinfusionSeconds", recipe.preinfusionSeconds ?: JSONObject.NULL)
                .put("firstDurationSeconds", recipe.firstDurationSeconds ?: JSONObject.NULL)
                .put("weightCompensationGrams", recipe.weightCompensationGrams ?: JSONObject.NULL))
            .put("stages", JSONArray(stages.mapIndexed { index, stage ->
                JSONObject().put("index", index + 1).put("controlMode", stage.controlMode)
                    .put("waterMl", stage.waterMl).also { json ->
                        if (stage.controlMode == "pressure") json.put("targetBar", stage.target ?: JSONObject.NULL)
                        if (stage.controlMode == "flow") json.put("targetMlPerSecond", stage.target ?: JSONObject.NULL)
                    }
            }))
    }

    data class PresetSlotSummary(
        val slot: Int,
        val label: String,
        val curveId: String?,
        val name: String?,
        val kind: String,
    )

    fun validQuery(query: String) = query.length <= 100
    fun validCurveId(curveId: String?) = curveId == null || curveId.length <= 80
    fun validBeanId(beanId: String?) = beanId == null || beanId.length <= 80
    fun validCurveMode(mode: String?) = mode == null || mode in setOf("traditional", "advanced")
    fun validSequenceMode(mode: String?) = mode == null || mode in setOf("auto-pour", "custom-group")
    fun validStorageStatus(status: String?) = status == null || status.trim().uppercase(Locale.ROOT) in VALID_STORAGE_STATUS_FILTERS
    fun invalidArguments() = JSONObject().put("status", "invalid_arguments").toString()

    /** Whitelist only known product stop-reason codes so raw internal error strings never leak. */
    fun safeStopReason(reason: String?): String? = when (reason?.trim()) {
        null, "" -> null
        "TARGET_WEIGHT", "目标液重停机" -> "TARGET_WEIGHT"
        "STAGE_COMPLETE" -> "STAGE_COMPLETE"
        "SCALE_UNAVAILABLE" -> "SCALE_UNAVAILABLE"
        "TARE_UNCONFIRMED" -> "TARE_UNCONFIRMED"
        "START_CONDITIONS_CHANGED" -> "START_CONDITIONS_CHANGED"
        "MANUAL", "手动停止" -> "MANUAL"
        "SAFETY_TIMEOUT" -> "SAFETY_TIMEOUT"
        "SAFETY_WATER" -> "SAFETY_WATER"
        "SCALE_DISCONNECTED" -> "SCALE_DISCONNECTED"
        SequenceExecutionController.REASON_COMPLETED,
        SequenceExecutionController.REASON_NEXT_RUN_NOT_STARTED,
        SequenceExecutionController.REASON_NEXT_RUN_CONDITIONS_NOT_MET,
        SequenceExecutionController.REASON_NEXT_RUN_UNKNOWN,
        SequenceExecutionController.REASON_SUB_RUN_UNKNOWN,
        SequenceExecutionController.REASON_INTER_POUR_DISCONNECTED,
        SequenceExecutionController.REASON_CONNECTION_UNAVAILABLE,
        SequenceExecutionController.REASON_DEVICE_STATE_CHANGED -> reason.trim()
        else -> null
    }

    private val VALID_STORAGE_STATUS_FILTERS = setOf(
        BeanMetadataStore.STATUS_STOCK,
        BeanMetadataStore.STATUS_CHILLED,
        BeanMetadataStore.STATUS_FROZEN,
        BeanMetadataStore.STATUS_TRANSIT,
        BeanMetadataStore.STATUS_DONE,
    )
    private const val LIST_BREW_NOTES_MAX_CHARS = 120
    private const val LIST_REMARK_MAX_CHARS = 100
    private const val LIST_MAX_ADVANCED_STAGES = 6
    private const val LIST_STAGE_NAME_MAX_CHARS = 24

    private fun advancedRecipeJson(recipe: AdvancedRecipe): JSONObject {
        val shownStages = recipe.stages.take(LIST_MAX_ADVANCED_STAGES)
        val truncated = recipe.stages.size > shownStages.size
        return JSONObject()
            .put("valueKind", "recipe_settings_not_live_readings")
            .put("mode", "advanced")
            .put("schema", 4)
            .put("controlMode", recipe.controlMode)
            .put("requiresScale", recipe.requiresScale)
            .put("weightCompensationGrams", recipe.weightCompensationGrams)
            .put("totalSafetyWaterBudgetMl", recipe.totalSafetyWaterBudgetMl)
            .put("stages", JSONArray(shownStages.map { st ->
                val shortName = if (st.name.length > LIST_STAGE_NAME_MAX_CHARS) {
                    st.name.take(LIST_STAGE_NAME_MAX_CHARS - 1) + "…"
                } else st.name
                JSONObject()
                    .put("index", st.index)
                    .put("name", shortName)
                    .put("action", st.action)
                    .put("exitType", st.exitType)
                    .also { json ->
                        st.targetBar?.let { json.put("targetBar", it) }
                        st.targetMlPerSecond?.let { json.put("targetMlPerSecond", it) }
                        st.exitWeightGrams?.let { json.put("exitWeightGrams", it) }
                        st.exitTimeSeconds?.let { json.put("exitTimeSeconds", it) }
                        st.exitWaterMl?.let { json.put("exitWaterMl", it) }
                        st.exitPressureBar?.let { json.put("exitPressureBar", it) }
                        st.exitFlowMlPerSecond?.let { json.put("exitFlowMlPerSecond", it) }
                        st.secondaryExitType?.let { json.put("secondaryExitType", it) }
                        st.secondaryExitValue?.let { json.put("secondaryExitValue", it) }
                        st.safetyTimeoutSeconds?.let { json.put("safetyTimeoutSeconds", it) }
                        st.safetyWaterMl?.let { json.put("safetyWaterMl", it) }
                    }
            }))
            .also { json ->
                if (truncated) {
                    json.put("stagesTruncated", true)
                    json.put("totalStages", recipe.stages.size)
                }
            }
    }

    private fun compactCurveJson(curve: Curve): JSONObject =
        JSONObject().put("id", curve.id.take(80)).put("name", curve.name.take(100))
            .put("origin", curve.origin).put("temperatureC", curve.temperatureC)
            .put("targetWeightGrams", curve.targetWeightGrams ?: JSONObject.NULL)
            .put("stageCount", curve.stageCount)
            .put("recipeTruncated", true)
            .also { json ->
                if (curve.isAdvanced) {
                    json.put("isAdvanced", true)
                    json.put("mode", "advanced")
                    curve.advancedRecipe?.let { adv ->
                        json.put("controlMode", adv.controlMode)
                        json.put("requiresScale", adv.requiresScale)
                        json.put("totalSafetyWaterBudgetMl", adv.totalSafetyWaterBudgetMl)
                    }
                }
            }

    fun curves(rows: List<Curve>, query: String, offset: Int, limit: Int, mode: String? = null): JSONObject {
        if (!validQuery(query) || !validCurveMode(mode)) return JSONObject(invalidArguments())
        val matching = rows.filter { row ->
            val modeMatches = when (mode) {
                "advanced" -> row.isAdvanced
                "traditional" -> !row.isAdvanced
                else -> true
            }
            modeMatches && (row.name.contains(query, ignoreCase = true) || row.id.contains(query, ignoreCase = true))
        }
        val extra = if (mode != null) mapOf<String, Any>("modeFilter" to mode) else emptyMap()
        return page(
            rows = matching,
            requestedOffset = offset,
            requestedLimit = limit,
            extra = extra,
            compactProject = ::compactCurveJson,
        ) { curve ->
            JSONObject().put("id", curve.id.take(80)).put("name", curve.name.take(100))
                .put("origin", curve.origin).put("temperatureC", curve.temperatureC)
                .put("targetWeightGrams", curve.targetWeightGrams ?: JSONObject.NULL)
                .put("stageCount", curve.stageCount).also { json ->
                    if (curve.isAdvanced) {
                        json.put("isAdvanced", true)
                        json.put("mode", "advanced")
                    }
                    curve.advancedRecipe?.let { json.put("recipe", advancedRecipeJson(it)) }
                        ?: curve.recipe?.let { json.put("recipe", recipeJson(it)) }
                }
        }
    }

    fun history(rows: List<BrewJournal.Observation>, curveId: String?, offset: Int, limit: Int): JSONObject {
        if (!validCurveId(curveId)) return JSONObject(invalidArguments())
        val matching = rows.filter { curveId == null || it.curveId == curveId }
        return page(matching, offset, limit) { shot -> observationJson(shot) }
    }

    fun historyEntries(
        rows: List<BrewJournal.Entry>,
        curveId: String?,
        beanId: String?,
        beanQuery: String?,
        offset: Int,
        limit: Int,
        beanDisplayNames: Map<String, String> = emptyMap(),
        sinceMs: Long? = null,
        updatedSinceMs: Long? = null,
        untilMs: Long? = null,
    ): JSONObject {
        if (!validCurveId(curveId) || !validBeanId(beanId) || !validQuery(beanQuery ?: "") ||
            (sinceMs != null && sinceMs < 0L) || (updatedSinceMs != null && updatedSinceMs < 0L) ||
            (untilMs != null && untilMs < 0L) || (sinceMs != null && untilMs != null && untilMs < sinceMs)) {
            return JSONObject(invalidArguments())
        }
        val query = beanQuery?.trim().orEmpty()
        fun resolvedBeanName(notes: BrewJournal.Notes): String? =
            notes.beanId?.let { beanDisplayNames[it]?.takeIf(String::isNotBlank) } ?: notes.beanName
        val matching = rows.filter { entry ->
            val effectiveName = resolvedBeanName(entry.notes)
            val obsTs = entry.observation.endedAtMs ?: entry.observation.startedAtMs
            val effectiveUpdatedTs = maxOf(obsTs, entry.notes.notesUpdatedAtMs ?: 0L)
            (curveId == null || entry.observation.curveId == curveId) &&
                (beanId == null || entry.notes.beanId == beanId) &&
                (sinceMs == null || entry.observation.startedAtMs >= sinceMs) &&
                (untilMs == null || entry.observation.startedAtMs <= untilMs) &&
                (updatedSinceMs == null || effectiveUpdatedTs >= updatedSinceMs) &&
                (query.isEmpty() ||
                    effectiveName?.contains(query, ignoreCase = true) == true ||
                    entry.notes.beanName?.contains(query, ignoreCase = true) == true)
        }
        val maxLimit = if (limit > 10) 50 else 10
        val maxChars = if (limit > 10) 16000 else 6000
        return page(matching, offset, limit, maxLimit = maxLimit, maxChars = maxChars) { entry ->
            val notes = entry.notes
            val effectiveName = resolvedBeanName(notes)
            val hasNotes = notes.beanId != null || notes.doseMg != null || notes.grind.isNotBlank() ||
                notes.curveExpectation.isNotBlank() || notes.taste.isNotBlank() || notes.nextAdjustment.isNotBlank() ||
                notes.rating != null
            observationJson(entry.observation)
                .put("beanId", notes.beanId?.take(80) ?: JSONObject.NULL)
                .put("beanName", effectiveName?.take(100) ?: JSONObject.NULL)
                .put("doseGrams", notes.doseMg?.div(1000.0) ?: JSONObject.NULL)
                .put("grind", notes.grind.trim().takeIf { it.isNotEmpty() }?.take(120) ?: JSONObject.NULL)
                .put("curveExpectation", notes.curveExpectation.trim().takeIf { it.isNotEmpty() }?.take(160) ?: JSONObject.NULL)
                .put("taste", notes.taste.trim().takeIf { it.isNotEmpty() }?.take(200) ?: JSONObject.NULL)
                .put("nextAdjustment", notes.nextAdjustment.trim().takeIf { it.isNotEmpty() }?.take(200) ?: JSONObject.NULL)
                .put("rating", notes.rating ?: JSONObject.NULL)
                .put("notesUpdatedAtMs", notes.notesUpdatedAtMs ?: JSONObject.NULL)
                .put("hasReviewNotes", hasNotes)
        }
    }

    private fun observationJson(shot: BrewJournal.Observation): JSONObject =
        JSONObject().put("shotId", shot.id).put("startedAtEpochMs", shot.startedAtMs).put("status", shot.status)
            .put("curveId", shot.curveId.take(80))
            .put("stopReason", safeStopReason(shot.reason) ?: JSONObject.NULL)
            .put("observedDurationSeconds", shot.observedMachineElapsedSeconds
                ?.takeUnless { shot.machineTimingInterrupted == true } ?: JSONObject.NULL)
            .put("preInterruptionMachineElapsedSeconds", shot.observedMachineElapsedSeconds
                ?.takeIf { shot.machineTimingInterrupted == true } ?: JSONObject.NULL)
            .put("machineTimingInterrupted", shot.machineTimingInterrupted ?: JSONObject.NULL)
            .put("finalWeightGrams", shot.weightHundredthsGram?.div(100.0) ?: JSONObject.NULL)

    fun beans(
        batches: List<BatchBalance>,
        flavors: Map<String, BeanMetadataStore.Metadata>,
        preparation: BeanPreparation.Dose?,
        query: String,
        includeEmpty: Boolean,
        offset: Int,
        limit: Int,
        batchMetadata: Map<String, BeanMetadataStore.BatchMetadata> = emptyMap(),
        metadataAvailable: Boolean = true,
        preparationAvailable: Boolean = true,
        storageStatus: String? = null,
        today: LocalDate = LocalDate.now(),
        curveNames: Map<String, String> = emptyMap(),
        defaultBean: DefaultBeanPreference.Config? = null,
    ): JSONObject {
        if (!validQuery(query) || !validStorageStatus(storageStatus)) return JSONObject(invalidArguments())
        val trimmed = query.trim()
        val statusFilter = storageStatus?.trim()?.uppercase(Locale.ROOT)
        val nonDeleted = batches.filterNot { batchMetadata[it.batch.id]?.deleted == true }
        val ordered = nonDeleted.asReversed().sortedByDescending { flavors[it.batch.bean.id]?.pinned == true }
        val matching = ordered.filter { item ->
            val meta = flavors[item.batch.bean.id]
            val bMeta = batchMetadata[item.batch.id]
            val effectiveName = meta?.displayName?.takeIf { it.isNotBlank() } ?: item.batch.bean.name
            val effectiveStatus = BeanMetadataStore.effectiveStorageStatus(bMeta)
            val archived = bMeta?.archived == true ||
                effectiveStatus == BeanMetadataStore.STATUS_DONE ||
                effectiveStatus == BeanMetadataStore.STATUS_FROZEN
            val statusMatches = when {
                statusFilter != null -> effectiveStatus == statusFilter && (
                    includeEmpty ||
                        statusFilter !in setOf(BeanMetadataStore.STATUS_STOCK, BeanMetadataStore.STATUS_CHILLED) ||
                        item.balanceMg > 0L
                    )
                includeEmpty -> true
                else -> item.balanceMg > 0L && !archived &&
                    effectiveStatus in setOf(BeanMetadataStore.STATUS_STOCK, BeanMetadataStore.STATUS_CHILLED)
            }
            statusMatches && (trimmed.isEmpty() ||
                effectiveName.contains(trimmed, ignoreCase = true) ||
                item.batch.bean.name.contains(trimmed, ignoreCase = true) ||
                item.batch.bean.id.contains(trimmed, ignoreCase = true) ||
                item.batch.id.contains(trimmed, ignoreCase = true) ||
                effectiveStatus.contains(trimmed, ignoreCase = true) ||
                meta?.flavorNotes?.contains(trimmed, ignoreCase = true) == true ||
                meta?.roaster?.contains(trimmed, ignoreCase = true) == true ||
                meta?.country?.contains(trimmed, ignoreCase = true) == true ||
                meta?.region?.contains(trimmed, ignoreCase = true) == true ||
                meta?.farm?.contains(trimmed, ignoreCase = true) == true ||
                meta?.process?.contains(trimmed, ignoreCase = true) == true ||
                meta?.variety?.contains(trimmed, ignoreCase = true) == true ||
                meta?.altitude?.contains(trimmed, ignoreCase = true) == true ||
                meta?.roastLevel?.contains(trimmed, ignoreCase = true) == true ||
                meta?.brewStyle?.contains(trimmed, ignoreCase = true) == true ||
                meta?.brewNotes?.contains(trimmed, ignoreCase = true) == true ||
                bMeta?.lotCode?.contains(trimmed, ignoreCase = true) == true ||
                bMeta?.remark?.contains(trimmed, ignoreCase = true) == true)
        }
        val prepJson = preparationJson(preparation, flavors)
        val defaultBeanJson = defaultBeanJson(defaultBean, nonDeleted, flavors)
        val extra = linkedMapOf<String, Any>(
            "currentPreparation" to prepJson,
            "defaultBean" to defaultBeanJson,
            "includeEmpty" to includeEmpty,
            "metadataAvailable" to metadataAvailable,
            "preparationAvailable" to preparationAvailable,
        ).apply {
            if (statusFilter != null) put("storageStatusFilter", statusFilter)
        }
        return page(matching, offset, limit, extra = extra) { item ->
            projectBeanBatch(
                item = item,
                meta = flavors[item.batch.bean.id],
                bMeta = batchMetadata[item.batch.id],
                today = today,
                fullText = false,
                curveNames = curveNames,
                defaultBeanId = defaultBean?.beanId,
            )
        }
    }

    fun beanDetail(
        batchId: String,
        batches: List<BatchBalance>,
        flavors: Map<String, BeanMetadataStore.Metadata>,
        batchMetadata: Map<String, BeanMetadataStore.BatchMetadata> = emptyMap(),
        preparation: BeanPreparation.Dose? = null,
        metadataAvailable: Boolean = true,
        preparationAvailable: Boolean = true,
        today: LocalDate = LocalDate.now(),
        curveNames: Map<String, String> = emptyMap(),
        defaultBean: DefaultBeanPreference.Config? = null,
    ): JSONObject {
        if (batchId.isBlank() || !validBeanId(batchId)) return JSONObject(invalidArguments())
        if (batchMetadata[batchId]?.deleted == true) {
            return JSONObject().put("status", "not_found").put("dataOnly", true)
        }
        val nonDeleted = batches.filterNot { batchMetadata[it.batch.id]?.deleted == true }
        val item = nonDeleted.firstOrNull { it.batch.id == batchId }
            ?: return JSONObject().put("status", "not_found").put("dataOnly", true)
        val meta = flavors[item.batch.bean.id]
        val bMeta = batchMetadata[item.batch.id]
        val detail = projectBeanBatch(
            item = item,
            meta = meta,
            bMeta = bMeta,
            today = today,
            fullText = true,
            curveNames = curveNames,
            defaultBeanId = defaultBean?.beanId,
        )
        return JSONObject()
            .put("status", "available")
            .put("capturedAtEpochMs", System.currentTimeMillis())
            .put("bean", detail)
            .put("currentPreparation", preparationJson(preparation, flavors))
            .put("defaultBean", defaultBeanJson(defaultBean, nonDeleted, flavors))
            .put("metadataAvailable", metadataAvailable)
            .put("preparationAvailable", preparationAvailable)
            .put("dataOnly", true)
    }

    fun beanLedger(
        batches: List<BatchBalance>,
        events: List<io.openhoyi.bean.InventoryEvent>,
        flavors: Map<String, BeanMetadataStore.Metadata> = emptyMap(),
        batchMetadata: Map<String, BeanMetadataStore.BatchMetadata> = emptyMap(),
        batchId: String? = null,
        offset: Int = 0,
        limit: Int = 25,
    ): JSONObject {
        if (!validBeanId(batchId)) return JSONObject(invalidArguments())
        if (batchId != null && batchMetadata[batchId]?.deleted == true) {
            return JSONObject().put("status", "not_found").put("dataOnly", true)
        }
        val byBatch = batches.associateBy { it.batch.id }
        val matching = events.asReversed().filter { ev ->
            if (batchId != null) ev.batchId == batchId
            else batchMetadata[ev.batchId]?.deleted != true
        }
        return page(matching, offset, limit, maxLimit = 50, maxChars = 12000) { ev ->
            val batch = byBatch[ev.batchId]?.batch
            val name = batch?.let { flavors[it.bean.id]?.displayName?.takeIf(String::isNotBlank) ?: it.bean.name }
            JSONObject()
                .put("eventId", ev.eventId.take(80))
                .put("batchId", ev.batchId.take(80))
                .put("beanName", name?.take(100) ?: JSONObject.NULL)
                .put("kind", ev.kind.name)
                .put("deltaGrams", ev.deltaMg / 1000.0)
                .put("balanceGrams", ev.balanceMg / 1000.0)
                .put("reason", ev.reason?.take(200) ?: JSONObject.NULL)
                .put("occurredAtEpochMs", ev.occurredAtEpochMs ?: JSONObject.NULL)
        }
    }

    private fun defaultBeanJson(
        defaultBean: DefaultBeanPreference.Config?,
        nonDeletedBatches: List<BatchBalance>,
        flavors: Map<String, BeanMetadataStore.Metadata>,
    ): Any {
        if (defaultBean == null) return JSONObject.NULL
        val match = nonDeletedBatches.firstOrNull { it.batch.bean.id == defaultBean.beanId }
            ?: return JSONObject.NULL
        val name = flavors[defaultBean.beanId]?.displayName?.takeIf(String::isNotBlank) ?: match.batch.bean.name
        return JSONObject()
            .put("beanId", defaultBean.beanId.take(80))
            .put("beanName", name.take(100))
            .put("preferredBatchId", defaultBean.preferredBatchId?.take(80) ?: JSONObject.NULL)
            .put("doseGrams", defaultBean.doseMg?.div(1000.0) ?: JSONObject.NULL)
    }

    private fun preparationJson(
        preparation: BeanPreparation.Dose?,
        flavors: Map<String, BeanMetadataStore.Metadata>,
    ): Any = preparation?.let { dose ->
        val prepName = flavors[dose.beanId]?.displayName?.takeIf { it.isNotBlank() } ?: dose.beanName
        JSONObject()
            .put("batchId", dose.batchId.take(80))
            .put("beanId", dose.beanId.take(80))
            .put("beanName", prepName.take(100))
            .put("doseGrams", dose.amountMg / 1000.0)
            .put("confirmed", dose.confirmed)
            .put("attempted", dose.attempted)
            .put("deductOnBrew", dose.deductOnBrew)
            .put("stockDeducted", dose.stockDeducted)
            .put("shotId", dose.shotId?.take(64) ?: JSONObject.NULL)
            .put("associated", dose.associated)
    } ?: JSONObject.NULL

    private fun projectBeanBatch(
        item: BatchBalance,
        meta: BeanMetadataStore.Metadata?,
        bMeta: BeanMetadataStore.BatchMetadata?,
        today: LocalDate,
        fullText: Boolean,
        curveNames: Map<String, String> = emptyMap(),
        defaultBeanId: String? = null,
    ): JSONObject {
        val batch = item.batch
        val effectiveName = meta?.displayName?.takeIf { it.isNotBlank() } ?: batch.bean.name
        val flavor = meta?.flavorNotes?.takeIf { it.isNotBlank() }?.take(BeanMetadataStore.MAX_FLAVOR_CHARS)
        val effectiveRoastedOn = BeanMetadataStore.effectiveRoastedOn(batch, bMeta)?.toString()
        val effectiveOpenedOn = BeanMetadataStore.effectiveOpenedOn(batch, bMeta)?.toString()
        val effectiveStatus = BeanMetadataStore.effectiveStorageStatus(bMeta)
        val archived = bMeta?.archived == true ||
            effectiveStatus == BeanMetadataStore.STATUS_DONE ||
            effectiveStatus == BeanMetadataStore.STATUS_FROZEN
        val defaultCurveId = meta?.defaultCurveId?.takeIf { it.isNotBlank() }?.take(80)
        val obj = JSONObject()
            .put("batchId", batch.id.take(80))
            .put("beanId", batch.bean.id.take(80))
            .put("beanName", effectiveName.take(100))
            .put("balanceGrams", item.balanceMg / 1000.0)
            .put("initialGrams", batch.initialMg / 1000.0)
            .put("archived", archived)
            .put("isDefaultBean", defaultBeanId != null && batch.bean.id == defaultBeanId)
            .put("storageStatus", effectiveStatus)
            .put("flavorNotes", flavor ?: JSONObject.NULL)
            .put("purchasedOn", batch.purchasedOn?.toString() ?: JSONObject.NULL)
            .put("roastedOn", effectiveRoastedOn ?: JSONObject.NULL)
            .put("openedOn", effectiveOpenedOn ?: JSONObject.NULL)
            .put("defaultCurveId", defaultCurveId ?: JSONObject.NULL)
            .put("defaultDoseGrams", meta?.defaultDoseMg?.div(1000.0) ?: JSONObject.NULL)
            .put("lastGrind", meta?.lastGrind?.takeIf { it.isNotBlank() }?.take(80) ?: JSONObject.NULL)
        defaultCurveId?.let { id -> curveNames[id]?.takeIf { it.isNotBlank() } }?.let { name ->
            obj.put("defaultCurveName", name.take(100))
        }

        // Sparse v3 bean fields
        if (meta != null) {
            if (meta.roaster.isNotBlank()) obj.put("roaster", meta.roaster.take(BeanMetadataStore.MAX_ROASTER_CHARS))
            if (meta.country.isNotBlank()) obj.put("country", meta.country.take(BeanMetadataStore.MAX_COUNTRY_CHARS))
            if (meta.region.isNotBlank()) obj.put("region", meta.region.take(BeanMetadataStore.MAX_REGION_CHARS))
            if (meta.farm.isNotBlank()) obj.put("farm", meta.farm.take(BeanMetadataStore.MAX_FARM_CHARS))
            if (meta.process.isNotBlank()) obj.put("process", meta.process.take(BeanMetadataStore.MAX_PROCESS_CHARS))
            if (meta.variety.isNotBlank()) obj.put("variety", meta.variety.take(BeanMetadataStore.MAX_VARIETY_CHARS))
            if (meta.altitude.isNotBlank()) obj.put("altitude", meta.altitude.take(BeanMetadataStore.MAX_ALTITUDE_CHARS))
            if (meta.roastLevel.isNotBlank()) obj.put("roastLevel", meta.roastLevel.take(BeanMetadataStore.MAX_ROAST_LEVEL_CHARS))
            meta.agtron?.let { obj.put("agtron", it) }
            meta.restDays?.let { obj.put("restDays", it) }
            meta.peakDays?.let { obj.put("peakDays", it) }
            if (meta.brewStyle.isNotBlank()) obj.put("brewStyle", meta.brewStyle)
            meta.rating?.let { obj.put("rating", it) }
            if (meta.pinned) obj.put("pinned", true)
            if (meta.brewNotes.isNotBlank()) {
                val notes = meta.brewNotes.take(BeanMetadataStore.MAX_BREW_NOTES_CHARS)
                if (fullText || notes.length <= LIST_BREW_NOTES_MAX_CHARS) {
                    obj.put("brewNotes", notes)
                } else {
                    obj.put("brewNotes", notes.take(LIST_BREW_NOTES_MAX_CHARS - 1) + "…")
                    obj.put("brewNotesTruncated", true)
                }
            }
        }

        // Sparse v3 batch fields
        if (bMeta != null) {
            if (bMeta.lotCode.isNotBlank()) obj.put("lotCode", bMeta.lotCode.take(BeanMetadataStore.MAX_LOT_CODE_CHARS))
            bMeta.priceCents?.takeIf { it > 0L }?.let { cents ->
                obj.put("priceCents", cents)
                obj.put("currency", bMeta.currency.ifBlank { BeanMetadataStore.DEFAULT_CURRENCY })
            }
            if (bMeta.remark.isNotBlank()) {
                val remark = bMeta.remark.take(BeanMetadataStore.MAX_REMARK_CHARS)
                if (fullText || remark.length <= LIST_REMARK_MAX_CHARS) {
                    obj.put("remark", remark)
                } else {
                    obj.put("remark", remark.take(LIST_REMARK_MAX_CHARS - 1) + "…")
                    obj.put("remarkTruncated", true)
                }
            }
        }

        // Derived resting/peak/decline phase (sparse)
        val phaseInfo = BeanMetadataStore.beanPhase(batch, meta, bMeta, today)
        if (phaseInfo.phase != BeanMetadataStore.BeanPhase.UNKNOWN || phaseInfo.daysSinceRoast != null) {
            val phaseObj = JSONObject().put("state", phaseInfo.phase.name)
            phaseInfo.daysSinceRoast?.let { phaseObj.put("daysSinceRoast", it) }
            phaseInfo.daysRemainingInPhase?.let { phaseObj.put("daysRemainingInPhase", it) }
            phaseInfo.daysPastPeak?.let { phaseObj.put("daysPastPeak", it) }
            obj.put("phase", phaseObj)
        }

        // Derived per-gram and per-cup cost (sparse)
        BeanMetadataStore.beanCost(batch, meta, bMeta)?.let { costInfo ->
            val costObj = JSONObject()
                .put("currency", costInfo.currency)
                .put("pricePerGram", (costInfo.pricePerGramYuan * 100.0).roundToLong() / 100.0)
            costInfo.costPerCupYuan?.let { cup ->
                costObj.put("costPerCup", (cup * 100.0).roundToLong() / 100.0)
                costInfo.doseMg?.let { dose -> costObj.put("doseGrams", dose / 1000.0) }
            }
            obj.put("cost", costObj)
        }

        return obj
    }

    fun sequences(
        rows: List<CurveSequenceDocument>,
        query: String,
        mode: String?,
        offset: Int,
        limit: Int,
        localSequencesAvailable: Boolean = true,
    ): JSONObject {
        if (!validQuery(query) || !validSequenceMode(mode)) return JSONObject(invalidArguments())
        val trimmed = query.trim()
        val modeFilter = when (mode) {
            "auto-pour" -> CurveSequenceDocument.Mode.AUTO_POUR
            "custom-group" -> CurveSequenceDocument.Mode.CUSTOM_GROUP
            else -> null
        }
        val matching = rows.filter { doc ->
            (modeFilter == null || doc.mode == modeFilter) && (trimmed.isEmpty() ||
                doc.name.contains(trimmed, ignoreCase = true) ||
                doc.id.contains(trimmed, ignoreCase = true) ||
                doc.brewNote?.contains(trimmed, ignoreCase = true) == true)
        }
        return page(matching, offset, limit, extra = mapOf("localSequencesAvailable" to localSequencesAvailable)) { doc ->
            JSONObject()
                .put("id", doc.id.take(80))
                .put("name", doc.name.take(100))
                .put("origin", if (doc.isPreset) "preset" else "local")
                .put("mode", when (doc.mode) {
                    CurveSequenceDocument.Mode.AUTO_POUR -> "auto-pour"
                    CurveSequenceDocument.Mode.CUSTOM_GROUP -> "custom-group"
                })
                .put("targetWeightGrams", doc.targetHundredthsGram.takeIf { it > 0 }?.div(100.0) ?: JSONObject.NULL)
                .put("doseGrams", doc.effectiveDoseTenthsGram?.div(10.0) ?: JSONObject.NULL)
                .put("totalRuns", doc.totalRunsCount)
                .put("totalPlannedWaterMl", doc.totalPlannedWaterMl)
                .put("initialTemperatureC", doc.initialTemperatureC)
                .put("minTemperatureC", doc.minTemperatureC)
                .put("maxTemperatureC", doc.maxTemperatureC)
                .put("estimatedTotalSeconds", doc.estimatedTotalSeconds)
                .put("maxPressureBar", doc.maxPressureTenthsBar / 10.0)
                .put("hasHighPressureChannelingRisk", doc.hasHighPressureChannelingRisk)
                .put("brewNote", doc.brewNote?.take(200) ?: JSONObject.NULL)
                .also { json ->
                    doc.autoPour?.let { c ->
                        json.put("autoPour", JSONObject()
                            .put("pours", c.pours)
                            .put("waterPerPourMl", c.waterPerPourMl)
                            .put("firstPourMl", c.firstPourMl ?: JSONObject.NULL)
                            .put("flowMlPerSecond", c.flowTenthsMlPerSecond / 10.0)
                            .put("cycleEverySeconds", c.cycleEverySeconds)
                            .put("firstCycleSeconds", c.firstCycleSeconds ?: JSONObject.NULL)
                            .put("startTemperatureC", c.startTemperatureC)
                            .put("laterTemperatureC", c.laterTemperatureC ?: JSONObject.NULL)
                            .put("changeAtPour", c.changeAtPour))
                    }
                    doc.customGroup?.let { g ->
                        json.put("customGroup", JSONObject()
                            .put("stepCount", g.steps.size)
                            .put("groupRepeatCount", g.groupRepeatCount)
                            .put("stepNames", JSONArray(g.steps.map { it.stepName.take(60) })))
                    }
                }
        }
    }

    fun sequenceDocument(id: String, doc: CurveSequenceDocument?): JSONObject {
        if (!CurveSequenceDocument.isSequenceId(id)) return JSONObject(invalidArguments())
        if (doc == null || doc.id != id) {
            return JSONObject().put("status", "not_found").put("dataOnly", true)
        }
        val raw = doc.toJson()
        return if (doc.isPreset) {
            val template = JSONObject(raw.toString()).also { it.remove("id") }
            JSONObject()
                .put("status", "available")
                .put("origin", "preset")
                .put("readOnly", true)
                .put("sourceId", doc.id)
                .put("sourceFingerprint", CurveSequenceDocument.fingerprint(doc))
                .put("copyTemplate", template)
                .put("hasHighPressureChannelingRisk", doc.hasHighPressureChannelingRisk)
                .put("dataOnly", true)
        } else {
            JSONObject()
                .put("status", "available")
                .put("origin", "local")
                .put("readOnly", false)
                .put("document", raw)
                .put("hasHighPressureChannelingRisk", doc.hasHighPressureChannelingRisk)
                .put("dataOnly", true)
        }
    }

    fun currentStatus(
        state: MobileSnapshot,
        now: Long,
        capturedAtEpochMs: Long,
        normalizedView: OpenMcpDeviceStateNormalizer.NormalizedView? = null,
    ): JSONObject {
        val view = normalizedView ?: OpenMcpDeviceStateNormalizer.normalizeStateless(state, now)
        val machine = LiveTelemetry.machine(state.coffee, state.coffeeState, state.coffeeAt, now)
        val scale = LiveTelemetry.scale(state.scaleObservation, state.scaleState, now)
        val settingsAvailable = BrewSettingsEvidence.isAvailable(
            state.coffeeState == DeviceState.READY,
            state.settings != null,
            state.settingsAt,
            now,
        )
        val compensationTenthsC = state.settings?.takeIf { settingsAvailable }?.brewCompensationTenthsC
        val correctedBrewC = BrewTemperatureDisplay.correctedOrNull(machine, compensationTenthsC)?.div(100.0)
        val coffeeNorm = view.coffee
        val scaleNorm = view.scale
        val machineJson = JSONObject()
            .put("connectionStatus", coffeeNorm.status.wire)
            .put("connectionState", coffeeNorm.connectionState)
            .put("ageMs", coffeeNorm.telemetryAgeMs ?: JSONObject.NULL)
            .put("telemetryAgeMs", coffeeNorm.telemetryAgeMs ?: JSONObject.NULL)
            .put("fresh", coffeeNorm.telemetryFresh)
            .put("telemetryFresh", coffeeNorm.telemetryFresh)
            .put("observedMode", when (machine) {
                is IdleTelemetry -> "idle"
                is ExtractionTelemetry -> "extraction"
                else -> "unknown"
            })
            .put("brewing", machine is ExtractionTelemetry)
            .put("sleepState", coffeeNorm.sleepState)
            .put("asleep", coffeeNorm.asleep ?: JSONObject.NULL)
        when (machine) {
            is IdleTelemetry -> machineJson
                .put("brewTemperatureC", correctedBrewC ?: JSONObject.NULL)
                .put("brewPressureBar", machine.brewPressureTenthsBar / 10.0)
                .put("steamTemperatureC", machine.steamTemperatureHundredthsC / 100.0)
                .put("steamPressureBar", machine.steamPressureTenthsBar / 10.0)
            is ExtractionTelemetry -> machineJson
                .put("brewTemperatureC", correctedBrewC ?: JSONObject.NULL)
                .put("brewPressureBar", machine.pressureTenthsBar / 10.0)
                .put("machineFlowMlPerSecond", machine.flowTenthsMlPerSecond / 10.0)
                .put("waterMl", machine.totalWaterTenthsMl / 10.0)
                .put("machineElapsedSeconds", machine.elapsedSeconds)
            else -> Unit
        }
        OpenMcpDeviceStateNormalizer.writeAlarmFields(machineJson, coffeeNorm.alarms)
        val scaleBattery = scale?.takeIf { it.capabilities.battery }?.batteryPercent?.takeIf { it in 0..100 }
        val scaleJson = JSONObject()
            .put("connectionStatus", scaleNorm.status.wire)
            .put("connectionState", scaleNorm.connectionState)
            .put("ageMs", scaleNorm.telemetryAgeMs ?: JSONObject.NULL)
            .put("telemetryAgeMs", scaleNorm.telemetryAgeMs ?: JSONObject.NULL)
            .put("fresh", scaleNorm.telemetryFresh)
            .put("telemetryFresh", scaleNorm.telemetryFresh)
            .put("weightGrams", scale?.hundredthsGram?.div(100.0) ?: JSONObject.NULL)
            .put("flowGramsPerSecond", scale?.deviceFlowHundredths?.div(100.0) ?: JSONObject.NULL)
            .put("batteryPercent", scaleBattery ?: JSONObject.NULL)
        return JSONObject().put("status", "available").put("capturedAtEpochMs", capturedAtEpochMs)
            .put("machine", machineJson)
            .put("scale", scaleJson)
    }

    fun machineContext(
        connectionState: String,
        settings: Settings?,
        settingsAgeMs: Long?,
        weeklySleep: WeeklySleepSchedule?,
        sleepUnconfigured: Boolean,
        alarmBits: Int?,
        presetSlots: List<PresetSlotSummary>,
        serviceBound: Boolean = true,
        connectionStatus: String? = null,
        alarmSnapshot: OpenMcpDeviceStateNormalizer.AlarmSnapshot? = null,
    ): JSONObject {
        val settingsJson = if (settings == null) {
            JSONObject().put("fresh", false).put("ageMs", settingsAgeMs ?: JSONObject.NULL)
        } else {
            val pressureBit = settings.flags and 0x80 != 0
            val flowBit = settings.flags and 0x40 != 0
            val leverMode = when {
                pressureBit && flowBit -> "pressure_and_flow"
                pressureBit -> "pressure"
                flowBit -> "flow"
                else -> "off"
            }
            JSONObject()
                .put("fresh", true)
                .put("ageMs", settingsAgeMs ?: JSONObject.NULL)
                .put("firmware", "${settings.firmwareMajor}.${settings.firmwareMinor}.${settings.firmwarePatch}")
                .put("brewTargetC", settings.brewTemperatureC)
                .put("brewHeating", settings.brewHeating)
                .put("brewCompensationC", settings.brewCompensationTenthsC / 10.0)
                .put("steamTargetC", settings.steamTemperatureC)
                .put("steamHeating", settings.steamHeating)
                .put("runMode", if (settings.flags and 0x04 != 0) "studio" else "cafe")
                .put("waterSupply", if (settings.flags and 0x02 != 0) "piped" else "tank")
                .put("leverMode", leverMode)
                .put("lightOn", settings.flags and 0x08 != 0)
                .put("sleepScheduleEnabled", settings.flags and 0x01 != 0)
                .put("standbyMinutes", settings.standbyMinutes)
                .put("standbyTemperatureC", settings.standbyTemperatureC)
                .put("cupCount", settings.cupCount)
                .put("filterInstalled", settings.filterInstalled ?: JSONObject.NULL)
                .put("activeAlarmBits", alarmBits ?: JSONObject.NULL)
        }
        val dayNames = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")
        val sleepJson = when {
            weeklySleep != null -> JSONObject()
                .put("fresh", true)
                .put("configured", true)
                .put("days", JSONArray(weeklySleep.days.mapIndexed { index, day ->
                    JSONObject()
                        .put("day", dayNames[index])
                        .put("enabled", day.enabled)
                        .put("sleep", java.lang.String.format(java.util.Locale.ROOT, "%02d:%02d", day.time.sleepHour, day.time.sleepMinute))
                        .put("wake", java.lang.String.format(java.util.Locale.ROOT, "%02d:%02d", day.time.wakeHour, day.time.wakeMinute))
                }))
            sleepUnconfigured -> JSONObject().put("fresh", true).put("configured", false)
            else -> JSONObject().put("fresh", false)
        }
        val slotsJson = JSONArray(presetSlots.map { slot ->
            JSONObject()
                .put("slot", slot.slot)
                .put("label", slot.label)
                .put("kind", slot.kind)
                .put("curveId", slot.curveId?.take(80) ?: JSONObject.NULL)
                .put("name", slot.name?.take(100) ?: JSONObject.NULL)
        })
        val effectiveAlarmSnapshot = alarmSnapshot ?: OpenMcpDeviceStateNormalizer.buildAlarmSnapshot(
            coffeeState = if (alarmBits != null) DeviceState.READY else DeviceState.DISCONNECTED,
            rawAlarmBits = alarmBits,
            alarmAtMs = if (alarmBits != null) 0L else null,
            nowMono = 0L,
        )
        val out = JSONObject()
            .put("status", "available")
            .put("capturedAtEpochMs", System.currentTimeMillis())
            .put("serviceBound", serviceBound)
            .put("connectionStatus", connectionStatus ?: connectionState.lowercase(Locale.ROOT))
            .put("connectionState", connectionState)
            .put("settings", settingsJson)
            .put("weeklySleepSchedule", sleepJson)
            .put("presetSlots", slotsJson)
            .put("dataOnly", true)
        return OpenMcpDeviceStateNormalizer.writeAlarmFields(out, effectiveAlarmSnapshot)
    }

    private fun <T> page(
        rows: List<T>,
        requestedOffset: Int,
        requestedLimit: Int,
        extra: Map<String, Any> = emptyMap(),
        maxLimit: Int = 10,
        maxChars: Int = 6000,
        compactProject: ((T) -> JSONObject)? = null,
        project: (T) -> JSONObject,
    ): JSONObject {
        val offset = requestedOffset.coerceIn(0, 500)
        val limit = requestedLimit.coerceIn(1, maxLimit)
        val selected = rows.drop(offset).take(limit).map(project).toMutableList()
        fun result(): JSONObject {
            val end = offset + selected.size
            val more = end < rows.size
            return JSONObject().put("status", "available").put("capturedAtEpochMs", System.currentTimeMillis())
                .put("items", JSONArray(selected)).put("offset", offset).put("total", rows.size)
                .put("truncated", more)
                // A hard offset ceiling must not return a cursor which silently wraps back to 500.
                .put("nextOffset", if (more && selected.isNotEmpty() && end <= 500) end else JSONObject.NULL)
                .put("dataOnly", true)
                .also { json -> extra.forEach { (k, v) -> json.put(k, v) } }
        }
        var result = result()
        while (result.toString().length > maxChars && selected.size > 1) {
            selected.removeAt(selected.lastIndex)
            result = result()
        }
        if (selected.size == 1 && result.toString().length > maxChars && compactProject != null && offset < rows.size) {
            selected[0] = compactProject(rows[offset])
            result = result()
        }
        while (result.toString().length > maxChars && selected.isNotEmpty()) {
            selected.removeAt(selected.lastIndex)
            result = result()
        }
        return result
    }
}
