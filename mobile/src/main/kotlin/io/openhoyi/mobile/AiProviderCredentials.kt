package io.openhoyi.mobile

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Per-provider AAD codec for non-DeepSeek providers. DeepSeek continues using AiKeyCodec untouched. */
internal object AiProviderKeyCodec {
    private fun aad(providerId: String): ByteArray {
        require(AiProviderCatalog.validProviderId(providerId) && providerId != AiProviderCatalog.DEEPSEEK_ID)
        return "openhoyi:provider:api-key:v1:$providerId".toByteArray(Charsets.UTF_8)
    }

    fun encrypt(key: SecretKey, providerId: String, value: String): String {
        require(AiKeyCodec.valid(value))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad(providerId))
        require(cipher.iv.size == 12)
        val plain = value.toByteArray(Charsets.UTF_8)
        return try { Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain)) }
        finally { plain.fill(0) }
    }

    fun decrypt(key: SecretKey, providerId: String, value: String): String {
        require(value.length <= 1024)
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(aad(providerId))
        val plain = cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        return try { String(plain, Charsets.UTF_8).also { require(AiKeyCodec.valid(it)) } } finally { plain.fill(0) }
    }
}

internal interface AiProviderCiphertextStorage {
    fun contains(providerId: String): Boolean
    fun read(providerId: String): String?
    fun write(providerId: String, ciphertext: String?): Boolean
    fun readEpoch(providerId: String): String?
    fun ensureEpoch(providerId: String): String?
    fun removeProvider(providerId: String): Boolean
}

internal class PreferencesAiProviderCiphertextStorage(
    context: Context,
    name: String = PREFS_NAME,
) : AiProviderCiphertextStorage {
    private val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun sealedKey(providerId: String) = "sealed_$providerId"
    private fun epochKey(providerId: String) = "epoch_$providerId"

    override fun contains(providerId: String): Boolean = prefs.contains(sealedKey(providerId))
    override fun read(providerId: String): String? = prefs.getString(sealedKey(providerId), null)

    override fun readEpoch(providerId: String): String? {
        val raw = prefs.getString(epochKey(providerId), null) ?: return null
        return if (raw.matches(Regex("[a-f0-9-]{36}"))) raw else null
    }

    override fun ensureEpoch(providerId: String): String? {
        readEpoch(providerId)?.let { return it }
        val created = UUID.randomUUID().toString()
        return if (prefs.edit().putString(epochKey(providerId), created).commit()) created else null
    }

    override fun write(providerId: String, ciphertext: String?): Boolean = prefs.edit().run {
        putString(epochKey(providerId), UUID.randomUUID().toString())
        if (ciphertext == null) remove(sealedKey(providerId)) else putString(sealedKey(providerId), ciphertext)
        commit()
    }

    override fun removeProvider(providerId: String): Boolean = prefs.edit().run {
        remove(sealedKey(providerId))
        remove(epochKey(providerId))
        commit()
    }

    companion object {
        const val PREFS_NAME = "ai_provider_credentials_v1"
    }
}

/**
 * Multi-provider credential facade.
 * - providerId == "deepseek" delegates 100% directly to legacy AiKeyStore (same prefs, KeyStore alias, AAD, epoch).
 * - Other providers use isolated SharedPreferences("ai_provider_credentials_v1") + dedicated KeyStore alias + per-provider AAD.
 * - Mutating any non-DeepSeek provider NEVER touches DeepSeek's epoch, revision, or ciphertext.
 */
internal class AiProviderKeyStore internal constructor(
    private val deepSeekStore: AiKeyStore,
    private val otherStorage: AiProviderCiphertextStorage,
    private val otherKeys: AiKeySource,
) {
    constructor(context: Context) : this(
        deepSeekStore = AiKeyStore(context),
        otherStorage = PreferencesAiProviderCiphertextStorage(context),
        otherKeys = AndroidAiKeySource(PROVIDER_KEY_ALIAS),
    )

    private fun isDeepSeek(providerId: String): Boolean = providerId == AiProviderCatalog.DEEPSEEK_ID
    private fun generationFor(providerId: String): AtomicLong =
        generations.computeIfAbsent(providerId) { AtomicLong() }
    private fun failedFor(providerId: String): AtomicBoolean =
        failedWrites.computeIfAbsent(providerId) { AtomicBoolean() }

    fun status(providerId: String): AiKeyStatus {
        if (isDeepSeek(providerId)) return deepSeekStore.status()
        return synchronized(providerLock) {
            runCatching {
                when {
                    failedFor(providerId).get() -> AiKeyStatus.UNAVAILABLE
                    !otherStorage.contains(providerId) -> AiKeyStatus.MISSING
                    otherKeys.existing() != null -> AiKeyStatus.SAVED
                    else -> AiKeyStatus.UNAVAILABLE
                }
            }.getOrDefault(AiKeyStatus.UNAVAILABLE)
        }
    }

    fun hasSavedKey(providerId: String): Boolean =
        if (isDeepSeek(providerId)) deepSeekStore.hasSavedValue()
        else !failedFor(providerId).get() && runCatching { otherStorage.contains(providerId) }.getOrDefault(false)

    fun isReady(provider: AiProviderConfig): Boolean {
        val st = status(provider.id)
        if (st == AiKeyStatus.UNAVAILABLE) return false
        if (provider.authMode == AiAuthMode.REQUIRED_BEARER) {
            if (st != AiKeyStatus.SAVED) return false
        }
        return provider.baseUrl.isNotBlank() && provider.models.isNotEmpty()
    }

    fun credentialEpoch(providerId: String, createIfMissing: Boolean = false): String? {
        if (isDeepSeek(providerId)) return deepSeekStore.credentialEpoch()
        return synchronized(providerLock) {
            if (failedFor(providerId).get()) return@synchronized null
            runCatching {
                if (createIfMissing) otherStorage.ensureEpoch(providerId)
                else otherStorage.readEpoch(providerId) ?: otherStorage.ensureEpoch(providerId)
            }.getOrElse { failedFor(providerId).set(true); null }
        }
    }

    fun revision(providerId: String): Long =
        if (isDeepSeek(providerId)) deepSeekStore.revision()
        else generationFor(providerId).get()

    internal fun publishForRevision(
        providerId: String,
        expected: Long,
        allowMissing: Boolean = false,
        publish: (String) -> Boolean,
    ): Boolean {
        if (isDeepSeek(providerId)) return deepSeekStore.publishForRevision(expected, publish)
        return synchronized(providerLock) {
            if (failedFor(providerId).get() || expected != revision(providerId)) false
            else if (!allowMissing && !hasSavedKey(providerId)) false
            else credentialEpoch(providerId, createIfMissing = true)?.let(publish) ?: false
        }
    }

    fun observeMutation(providerId: String, observer: () -> Unit): () -> Unit {
        if (isDeepSeek(providerId)) return deepSeekStore.observeMutation(observer)
        val entry = providerId to observer
        synchronized(observers) { observers += entry }
        return { synchronized(observers) { observers -= entry } }
    }

    fun observeAnyMutation(observer: () -> Unit): () -> Unit {
        val stopDeepSeek = deepSeekStore.observeMutation(observer)
        val entry = "*" to observer
        synchronized(observers) { observers += entry }
        return {
            stopDeepSeek()
            synchronized(observers) { observers -= entry }
        }
    }

    fun readForRequest(providerId: String, expectedRevision: Long = revision(providerId), allowMissing: Boolean = false): String {
        if (isDeepSeek(providerId)) return deepSeekStore.readForRequest(expectedRevision)
        return synchronized(providerLock) {
            try {
                if (failedFor(providerId).get() || expectedRevision != revision(providerId)) throw AiFailure(AiProblem.KEY)
                val blob = otherStorage.read(providerId)
                if (blob == null) {
                    if (allowMissing) return@synchronized ""
                    throw AiFailure(AiProblem.KEY)
                }
                AiProviderKeyCodec.decrypt(otherKeys.existing() ?: throw AiFailure(AiProblem.KEY), providerId, blob)
            } catch (_: Exception) {
                throw AiFailure(AiProblem.KEY)
            }
        }
    }

    fun save(providerId: String, value: String): Boolean {
        if (isDeepSeek(providerId)) return deepSeekStore.save(value)
        require(AiProviderCatalog.validProviderId(providerId))
        return mutate(providerId) {
            require(AiKeyCodec.valid(value))
            val sealed = try {
                AiProviderKeyCodec.encrypt(otherKeys.existing() ?: otherKeys.create(), providerId, value)
            } catch (failure: Exception) {
                if (generateSequence<Throwable>(failure) { it.cause }.take(8)
                        .none { it is KeyPermanentlyInvalidatedException }) throw failure
                AiProviderKeyCodec.encrypt(otherKeys.replacePermanentlyInvalidated(), providerId, value)
            }
            otherStorage.write(providerId, sealed)
        }
    }

    fun delete(providerId: String): Boolean {
        if (isDeepSeek(providerId)) return deepSeekStore.delete()
        require(AiProviderCatalog.validProviderId(providerId))
        return mutate(providerId) { otherStorage.write(providerId, null) }
    }

    fun removeCustomProvider(providerId: String): Boolean {
        require(!isDeepSeek(providerId) && AiProviderCatalog.validProviderId(providerId))
        return mutate(providerId) { otherStorage.removeProvider(providerId) }
    }

    private fun mutate(providerId: String, write: () -> Boolean): Boolean {
        val saved = synchronized(providerLock) {
            generationFor(providerId).incrementAndGet()
            runCatching(write).getOrDefault(false).also { failedFor(providerId).set(!it) }
        }
        synchronized(observers) { observers.toList() }
            .filter { it.first == providerId || it.first == "*" }
            .forEach { runCatching(it.second) }
        return saved
    }

    companion object {
        const val PROVIDER_KEY_ALIAS = "io.openhoyi.mobile.ai_provider_api_key.v1"
        private val providerLock = Any()
        private val generations = ConcurrentHashMap<String, AtomicLong>()
        private val failedWrites = ConcurrentHashMap<String, AtomicBoolean>()
        private val observers = mutableSetOf<Pair<String, () -> Unit>>()
    }
}
