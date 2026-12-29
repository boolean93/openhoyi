package io.openhoyi.mobile

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Local device preference for the persistent default extraction coffee bean.
 *
 * Persisted in dedicated SharedPreferences ("default_bean") and included in local app backups,
 * never synced over LAN BeanShelf sync. [skipNextShot] is intentionally process-memory only so
 * an app restart or a settled real extraction automatically returns to the default bean.
 */
internal class DefaultBeanPreference(private val storage: Storage) {
    interface Storage {
        fun readBeanId(): String?
        fun readPreferredBatchId(): String?
        fun readDoseMg(): Long?
        fun write(beanId: String?, preferredBatchId: String?, doseMg: Long?)
        fun observe(onChange: () -> Unit): () -> Unit = {}
    }

    data class Config(
        val beanId: String,
        val preferredBatchId: String? = null,
        val doseMg: Long? = null,
    )

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var skipNextShotFlag: Boolean = false

    @Volatile
    var revision: Long = 0L
        private set

    val skipNextShot: Boolean
        get() = skipNextShotFlag && current() != null

    @Synchronized
    fun current(): Config? {
        val beanId = storage.readBeanId()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val preferredBatchId = storage.readPreferredBatchId()?.trim()?.takeIf { it.isNotEmpty() }
        val doseMg = storage.readDoseMg()?.takeIf { it in 1L..BeanMetadataStore.MAX_DOSE_MG }
        return Config(
            beanId = beanId,
            preferredBatchId = preferredBatchId,
            doseMg = doseMg,
        )
    }

    @Synchronized
    fun isDefaultBean(beanId: String?): Boolean {
        val id = beanId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return current()?.beanId == id
    }

    @Synchronized
    fun set(
        beanId: String,
        preferredBatchId: String? = null,
        doseMg: Long? = null,
    ) {
        val cleanBeanId = beanId.trim()
        require(cleanBeanId.isNotEmpty() && cleanBeanId.length <= BeanMetadataStore.MAX_BEAN_ID_CHARS) {
            "Invalid default bean ID"
        }
        val cleanBatchId = preferredBatchId?.trim()?.takeIf { it.isNotEmpty() }
        require(cleanBatchId == null || cleanBatchId.length <= BeanMetadataStore.MAX_BEAN_ID_CHARS) {
            "Invalid preferred batch ID"
        }
        val cleanDose = doseMg?.also {
            require(it in 1L..BeanMetadataStore.MAX_DOSE_MG) { "Invalid default dose" }
        }
        val previous = current()
        val hadSkip = skipNextShotFlag
        skipNextShotFlag = false
        val next = Config(cleanBeanId, cleanBatchId, cleanDose)
        if (previous != next || hadSkip) {
            storage.write(cleanBeanId, cleanBatchId, cleanDose)
            revision++
            notifyListeners()
        }
    }

    @Synchronized
    fun updateDoseIfMatches(beanId: String, doseMg: Long): Boolean {
        require(doseMg in 1L..BeanMetadataStore.MAX_DOSE_MG) { "Invalid default dose" }
        val existing = current() ?: return false
        if (existing.beanId != beanId.trim()) return false
        if (existing.doseMg == doseMg) return false
        storage.write(existing.beanId, existing.preferredBatchId, doseMg)
        revision++
        notifyListeners()
        return true
    }

    @Synchronized
    fun updatePreferredBatchIfMatches(beanId: String, batchId: String?): Boolean {
        val existing = current() ?: return false
        if (existing.beanId != beanId.trim()) return false
        val cleanBatchId = batchId?.trim()?.takeIf { it.isNotEmpty() }
        if (existing.preferredBatchId == cleanBatchId) return false
        storage.write(existing.beanId, cleanBatchId, existing.doseMg)
        revision++
        notifyListeners()
        return true
    }

    @Synchronized
    fun clear() {
        val hadConfig = current() != null
        val hadSkip = skipNextShotFlag
        skipNextShotFlag = false
        if (hadConfig || hadSkip) {
            storage.write(null, null, null)
            revision++
            notifyListeners()
        }
    }

    @Synchronized
    fun skipNextShot(): Boolean {
        if (current() == null) return false
        if (skipNextShotFlag) return false
        skipNextShotFlag = true
        revision++
        notifyListeners()
        return true
    }

    @Synchronized
    fun restoreAfterSkip(): Boolean {
        if (!skipNextShotFlag) return false
        skipNextShotFlag = false
        revision++
        notifyListeners()
        return true
    }

    fun observe(onChange: () -> Unit): () -> Unit {
        listeners.add(onChange)
        val unsubStorage = storage.observe(onChange)
        return {
            listeners.remove(onChange)
            unsubStorage()
        }
    }

    private fun notifyListeners() {
        listeners.forEach { listener -> runCatching { listener() } }
    }

    companion object {
        const val PREFS_NAME = "default_bean"
        const val KEY_BEAN_ID = "bean_id"
        const val KEY_PREFERRED_BATCH_ID = "preferred_batch_id"
        const val KEY_DOSE_MG = "dose_mg"
        const val FALLBACK_DOSE_MG = 18_000L

        fun fromContext(context: Context): DefaultBeanPreference {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return DefaultBeanPreference(object : Storage {
                override fun readBeanId(): String? = prefs.getString(KEY_BEAN_ID, null)

                override fun readPreferredBatchId(): String? = prefs.getString(KEY_PREFERRED_BATCH_ID, null)

                override fun readDoseMg(): Long? =
                    if (prefs.contains(KEY_DOSE_MG)) prefs.getLong(KEY_DOSE_MG, 0L).takeIf { it > 0L } else null

                override fun write(beanId: String?, preferredBatchId: String?, doseMg: Long?) {
                    prefs.edit().apply {
                        if (beanId.isNullOrBlank()) remove(KEY_BEAN_ID) else putString(KEY_BEAN_ID, beanId)
                        if (preferredBatchId.isNullOrBlank()) remove(KEY_PREFERRED_BATCH_ID)
                        else putString(KEY_PREFERRED_BATCH_ID, preferredBatchId)
                        if (doseMg == null || doseMg <= 0L) remove(KEY_DOSE_MG) else putLong(KEY_DOSE_MG, doseMg)
                    }.apply()
                }

                override fun observe(onChange: () -> Unit): () -> Unit {
                    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                        if (key == null || key == KEY_BEAN_ID || key == KEY_PREFERRED_BATCH_ID || key == KEY_DOSE_MG) {
                            onChange()
                        }
                    }
                    prefs.registerOnSharedPreferenceChangeListener(listener)
                    return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
                }
            })
        }
    }
}
