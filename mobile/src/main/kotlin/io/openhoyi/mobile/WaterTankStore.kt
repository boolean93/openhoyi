package io.openhoyi.mobile

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-owned single-writer persistent store for per-machine water-tank prediction records.
 *
 * Persisted synchronously via [SharedPreferences.Editor.commit] under `"water_tank_v1"` and
 * registered in [AppBackupSpec.APP_PREFERENCES] for local backup & restore.
 */
internal class WaterTankStore(
    private val storage: Storage,
    private val elapsedClock: () -> Long = { MobileMonotonicClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) : WaterTankStoreContract {
    interface Storage {
        fun read(): String?
        fun write(value: String): Boolean
    }

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val records = linkedMapOf<String, WaterTankRecord>()
    private var lastActiveAddress: String? = null
    private var activeUndo: WaterTankUndoSnapshot? = null

    init {
        loadFromStorage()
    }

    fun observe(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    @Synchronized
    fun lastActiveMachineAddress(): String? = lastActiveAddress

    @Synchronized
    override fun touchActiveMachine(address: String) {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        if (lastActiveAddress != key) {
            lastActiveAddress = key
            records.putIfAbsent(key, WaterTankRecord(address = key))
            persistLocked()
            notifyListeners()
        }
    }

    @Synchronized
    override fun recordFor(address: String): WaterTankRecord {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        return records[key] ?: WaterTankRecord(address = key)
    }

    @Synchronized
    fun existingRecordFor(address: String?): WaterTankRecord? {
        val key = WaterTankMeter.normalizeAddressOrNull(address) ?: return null
        return records[key]
    }

    @Synchronized
    override fun saveRecord(record: WaterTankRecord, persistNow: Boolean) {
        val key = MachineLeverRecipeStore.normalizeAddress(record.address)
        val sanitized = sanitize(record.copy(address = key))
        val changed = records[key] != sanitized
        records[key] = sanitized
        if (persistNow) {
            persistLocked()
        }
        if (changed) notifyListeners()
    }

    @Synchronized
    override fun flush(address: String) {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        if (key in records) {
            persistLocked()
        }
    }

    @Synchronized
    fun setEnabled(address: String, enabled: Boolean): WaterTankRecord {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        val current = recordFor(key)
        val next = current.copy(enabled = enabled)
        records[key] = next
        if (!enabled && activeUndo?.address == key) activeUndo = null
        persistLocked()
        notifyListeners()
        return next
    }

    @Synchronized
    fun setCapacityMl(address: String, capacityMl: Int): WaterTankRecord {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        val current = recordFor(key)
        val clamped = WaterTankPolicy.clampCapacityMl(capacityMl)
        val nextRemaining = current.remainingTenthsMl.coerceAtMost(clamped * 10)
        val next = current.copy(
            capacityMl = clamped,
            remainingTenthsMl = nextRemaining,
        )
        records[key] = next
        persistLocked()
        notifyListeners()
        return next
    }

    @Synchronized
    fun setLowThresholdPercent(address: String, thresholdPercent: Int): WaterTankRecord {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        val current = recordFor(key)
        val normalized = WaterTankPolicy.normalizeThresholdPercent(thresholdPercent)
        val next = current.copy(lowThresholdPercent = normalized)
        records[key] = next
        persistLocked()
        notifyListeners()
        return next
    }

    /**
     * Marks tank as refilled to 100%, resets cycle dispensed counter and drift/prompt flags,
     * and arms an in-place 5-second undo snapshot.
     */
    @Synchronized
    fun markRefilled(address: String, armUndo: Boolean = true): WaterTankRecord {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        val previous = recordFor(key)
        val nowElapsed = elapsedClock()
        val nowWall = wallClock()
        val next = previous.copy(
            calibrated = true,
            remainingTenthsMl = previous.capacityTenthsMl,
            cycleDispensedTenthsMl = 0,
            lastRefillAtMs = nowWall,
            offlineDriftCups = 0,
            refillPromptPending = false,
        )
        records[key] = next
        lastActiveAddress = key
        activeUndo = if (armUndo) {
            WaterTankUndoSnapshot(
                address = key,
                previous = previous,
                refilledCapacityMl = next.capacityMl,
                createdAtElapsedMs = nowElapsed,
                expiresAtElapsedMs = nowElapsed + WaterTankPolicy.UNDO_WINDOW_MS,
            )
        } else null
        persistLocked()
        notifyListeners()
        return next
    }

    /** Restores the pre-refill record if within the 5-second undo window. */
    @Synchronized
    fun undoRefill(address: String): Boolean {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        val snapshot = activeUndo ?: return false
        val nowElapsed = elapsedClock()
        if (snapshot.address != key || !snapshot.isActive(nowElapsed)) {
            if (!snapshot.isActive(nowElapsed)) activeUndo = null
            return false
        }
        records[key] = sanitize(snapshot.previous)
        activeUndo = null
        persistLocked()
        notifyListeners()
        return true
    }

    @Synchronized
    fun activeUndoFor(address: String?): WaterTankUndoSnapshot? {
        val key = WaterTankMeter.normalizeAddressOrNull(address) ?: return null
        val snapshot = activeUndo ?: return null
        val nowElapsed = elapsedClock()
        if (!snapshot.isActive(nowElapsed)) {
            activeUndo = null
            return null
        }
        return snapshot.takeIf { it.address == key }
    }

    /** Visual calibration (quick preset or 50 mL slider): immediate apply, clears drift and refill prompt. */
    @Synchronized
    fun calibrateRemainingMl(address: String, remainingMl: Int): WaterTankRecord {
        val key = MachineLeverRecipeStore.normalizeAddress(address)
        val current = recordFor(key)
        val clampedTenths = (remainingMl.coerceIn(0, current.capacityMl) * 10)
        val isFull = clampedTenths >= current.capacityTenthsMl
        val next = current.copy(
            calibrated = true,
            remainingTenthsMl = clampedTenths,
            cycleDispensedTenthsMl = if (isFull) 0 else current.cycleDispensedTenthsMl,
            lastRefillAtMs = if (isFull) wallClock() else current.lastRefillAtMs,
            offlineDriftCups = 0,
            refillPromptPending = false,
        )
        records[key] = next
        lastActiveAddress = key
        if (activeUndo?.address == key) activeUndo = null
        persistLocked()
        notifyListeners()
        return next
    }

    private fun sanitize(record: WaterTankRecord): WaterTankRecord {
        val cap = WaterTankPolicy.clampCapacityMl(record.capacityMl)
        val threshold = WaterTankPolicy.normalizeThresholdPercent(record.lowThresholdPercent)
        return record.copy(
            capacityMl = cap,
            lowThresholdPercent = threshold,
            remainingTenthsMl = record.remainingTenthsMl.coerceIn(0, cap * 10),
            cycleDispensedTenthsMl = record.cycleDispensedTenthsMl.coerceAtLeast(0),
            offlineDriftCups = record.offlineDriftCups.coerceAtLeast(0),
        )
    }

    private fun loadFromStorage() {
        val raw = runCatching { storage.read() }.getOrNull() ?: return
        if (raw.isBlank()) return
        runCatching {
            val root = JSONObject(raw)
            if (root.optInt("version", 0) != SCHEMA_VERSION) return
            lastActiveAddress = root.optString("lastActiveAddress", "")
                .takeIf { it.isNotBlank() }
                ?.let(WaterTankMeter::normalizeAddressOrNull)
            val rows = root.optJSONArray("records") ?: JSONArray()
            for (i in 0 until rows.length()) {
                val obj = rows.optJSONObject(i) ?: continue
                val addr = WaterTankMeter.normalizeAddressOrNull(obj.optString("address", "")) ?: continue
                val supply = runCatching {
                    WaterSupplyMode.valueOf(obj.optString("lastWaterSupply", WaterSupplyMode.UNKNOWN.name))
                }.getOrDefault(WaterSupplyMode.UNKNOWN)
                val filterInstalled = if (obj.has("lastFilterInstalled") && !obj.isNull("lastFilterInstalled")) {
                    obj.optBoolean("lastFilterInstalled")
                } else null
                val cupCount = if (obj.has("lastKnownCupCount") && !obj.isNull("lastKnownCupCount")) {
                    obj.optInt("lastKnownCupCount")
                } else null
                val lastRefill = if (obj.has("lastRefillAtMs") && !obj.isNull("lastRefillAtMs")) {
                    obj.optLong("lastRefillAtMs")
                } else null
                records[addr] = sanitize(
                    WaterTankRecord(
                        address = addr,
                        enabled = obj.optBoolean("enabled", true),
                        capacityMl = obj.optInt("capacityMl", WaterTankPolicy.DEFAULT_CAPACITY_ML),
                        lowThresholdPercent = obj.optInt("lowThresholdPercent", WaterTankPolicy.DEFAULT_LOW_THRESHOLD_PERCENT),
                        calibrated = obj.optBoolean("calibrated", false),
                        remainingTenthsMl = obj.optInt("remainingTenthsMl", 0),
                        cycleDispensedTenthsMl = obj.optInt("cycleDispensedTenthsMl", 0),
                        lastRefillAtMs = lastRefill,
                        lastWaterSupply = supply,
                        lastFilterInstalled = filterInstalled,
                        lastKnownCupCount = cupCount,
                        offlineDriftCups = obj.optInt("offlineDriftCups", 0),
                        refillPromptPending = obj.optBoolean("refillPromptPending", false),
                    ),
                )
            }
        }
    }

    private fun persistLocked() {
        val rows = JSONArray()
        records.values.forEach { r ->
            val obj = JSONObject()
                .put("address", r.address)
                .put("enabled", r.enabled)
                .put("capacityMl", r.capacityMl)
                .put("lowThresholdPercent", r.lowThresholdPercent)
                .put("calibrated", r.calibrated)
                .put("remainingTenthsMl", r.remainingTenthsMl)
                .put("cycleDispensedTenthsMl", r.cycleDispensedTenthsMl)
                .put("lastWaterSupply", r.lastWaterSupply.name)
                .put("offlineDriftCups", r.offlineDriftCups)
                .put("refillPromptPending", r.refillPromptPending)
            r.lastRefillAtMs?.let { obj.put("lastRefillAtMs", it) }
            r.lastFilterInstalled?.let { obj.put("lastFilterInstalled", it) }
            r.lastKnownCupCount?.let { obj.put("lastKnownCupCount", it) }
            rows.put(obj)
        }
        val payload = JSONObject()
            .put("version", SCHEMA_VERSION)
            .put("lastActiveAddress", lastActiveAddress ?: JSONObject.NULL)
            .put("records", rows)
            .toString()
        runCatching { storage.write(payload) }
    }

    private fun notifyListeners() {
        listeners.forEach { listener -> runCatching(listener) }
    }

    companion object {
        const val PREFS_NAME = "water_tank_v1"
        private const val KEY_STATE = "state_v1"
        private const val SCHEMA_VERSION = 1

        fun fromContext(context: Context): WaterTankStore {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return WaterTankStore(
                storage = object : Storage {
                    override fun read(): String? = prefs.getString(KEY_STATE, null)
                    override fun write(value: String): Boolean = prefs.edit().putString(KEY_STATE, value).commit()
                },
            )
        }
    }
}
