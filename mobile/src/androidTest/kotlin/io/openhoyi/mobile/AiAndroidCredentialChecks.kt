package io.openhoyi.mobile

import android.content.Context
import android.os.Process
import java.security.KeyStore
import java.util.Base64

/**
 * Real Android prefs + Keystore checks, exclusively in a disposable Mock emulator.
 * The runner must verify MOCK_MODE and disposable-emulator consent before constructing this class.
 * seed and verifyAfterRestart must run in different target processes. Only a safe assertion count
 * is returned; neither credentials, ciphertext nor provider exceptions become instrumentation output.
 * Failed commit / system Keystore unavailable remain JVM fake tests, not simulated by damaging Android.
 */
internal class AiAndroidCredentialChecks(context: Context) {
    private val context = context.applicationContext
    init { check(BuildConfig.MOCK_MODE) { "Credential checks require Mock" } }

    /** Leaves this UUID-scoped fixture for the next process; cleans its own fixture on failure. */
    fun seed(id: String): Int {
        validate(id)
        var assertions = 0
        fun expect(condition: Boolean) { check(condition); assertions++ }
        try {
            val prefs = prefs(id)
            expect(prefs.all.isEmpty() && !keyStore().containsAlias(alias(id)) && !keyStore().containsAlias(wrongAlias(id)))
            val storage = storage(id)
            val store = store(id)
            val token = fakeToken(id)
            expect(store.status() == AiKeyStatus.MISSING)
            expect(store.save(token))
            val first = requireNotNull(storage.read())
            val firstEpoch = requireNotNull(store.credentialEpoch())
            expect(validEpoch(firstEpoch) && firstEpoch != token)
            expect(!first.contains(token))
            expect(store.readForRequest() == token)
            expect(store.save(token))
            val second = requireNotNull(storage.read())
            val secondEpoch = requireNotNull(store.credentialEpoch())
            expect(validEpoch(secondEpoch) && secondEpoch != firstEpoch)
            expect(prefs.getString("epoch", null) == secondEpoch)
            expect(first != second)
            expect(!Base64.getDecoder().decode(first).copyOfRange(0, 12)
                .contentEquals(Base64.getDecoder().decode(second).copyOfRange(0, 12)))
            expect(store.status() == AiKeyStatus.SAVED)
            // Test-only non-secret snapshot, so a later target process can verify stable identity.
            expect(prefs.edit().putInt("seedPid", Process.myPid()).putString("seedEpoch", secondEpoch).commit())
            expect(prefs.all.keys == setOf("sealed", "epoch", "seedPid", "seedEpoch"))
            expect(prefs.all.values.filterIsInstance<String>().none { it.contains(token) })
            return assertions
        } catch (_: Exception) {
            runCatching { cleanup(id) }
            throw IllegalStateException("Credential seed check failed")
        }
    }

    /** Always removes only this fixture, even when a check fails. */
    fun verifyAfterRestart(id: String): Int {
        validate(id)
        var assertions = 0
        fun expect(condition: Boolean) { check(condition); assertions++ }
        try {
            val prefs = prefs(id)
            val seedPid = prefs.getInt("seedPid", -1)
            expect(seedPid > 0 && seedPid != Process.myPid())
            val storage = storage(id)
            val store = store(id)
            val token = fakeToken(id)
            expect(prefs.all.keys == setOf("sealed", "epoch", "seedPid", "seedEpoch"))
            val seededEpoch = requireNotNull(prefs.getString("seedEpoch", null))
            val restoredEpoch = requireNotNull(store.credentialEpoch())
            expect(validEpoch(seededEpoch) && restoredEpoch == seededEpoch)
            expect(prefs.getString("epoch", null) == restoredEpoch && restoredEpoch != token)
            expect(store.status() == AiKeyStatus.SAVED)
            expect(store.readForRequest() == token)
            val original = requireNotNull(storage.read())
            expect(!original.contains(token))

            val damagedBytes = Base64.getDecoder().decode(original)
            damagedBytes[damagedBytes.lastIndex] = (damagedBytes.last().toInt() xor 1).toByte()
            val damaged = Base64.getEncoder().encodeToString(damagedBytes)
            expect(storage.write(damaged))
            safeKeyFailure { store.readForRequest() }; assertions++
            expect(storage.read() == damaged)
            expect(storage.write(original))

            // The second fixture alias contains genuinely different AndroidKeyStore AES material.
            val wrong = AndroidAiKeySource(wrongAlias(id))
            expect(wrong.existing() == null)
            wrong.create()
            safeKeyFailure { AiKeyStore(storage, wrong).readForRequest() }; assertions++
            expect(storage.read() == original)

            keyStore().deleteEntry(alias(id))
            expect(store.status() == AiKeyStatus.UNAVAILABLE)
            safeKeyFailure { store.readForRequest() }; assertions++
            expect(!keyStore().containsAlias(alias(id)))
            expect(storage.read() == original)

            // Only explicit reconfiguration can recreate the missing fixture alias.
            expect(store.save(token))
            expect(store.readForRequest() == token)
            var notifications = 0
            val unsubscribe = store.observeMutation { notifications++ }
            try {
                val old = store.revision()
                val replacement = fakeToken(java.util.UUID.randomUUID().toString())
                expect(store.save(replacement))
                safeKeyFailure { store.readForRequest(old) }; assertions++
                expect(store.readForRequest() == replacement)
                expect(notifications == 1)
                val beforeDelete = store.revision()
                val beforeDeleteEpoch = requireNotNull(store.credentialEpoch())
                expect(store.delete())
                val deletedEpoch = requireNotNull(store.credentialEpoch())
                expect(validEpoch(deletedEpoch) && deletedEpoch != beforeDeleteEpoch)
                expect(prefs.all.keys == setOf("epoch", "seedPid", "seedEpoch"))
                safeKeyFailure { store.readForRequest(beforeDelete) }; assertions++
                safeKeyFailure { store.readForRequest() }; assertions++
                expect(store.status() == AiKeyStatus.MISSING)
                expect(storage.read() == null)
                expect(notifications == 2)
            } finally { unsubscribe() }
            assertions += verifyMultiProviderIsolation(id)
            return assertions
        } catch (_: Exception) {
            throw IllegalStateException("Credential verification check failed")
        } finally {
            cleanup(id)
        }
    }

    /** Real AndroidKeyStore isolation between legacy DeepSeek and non-DeepSeek providers + isolated sessions. */
    fun verifyMultiProviderIsolation(id: String): Int {
        validate(id)
        var count = 0
        fun expect(cond: Boolean) { check(cond); count++ }
        val dsStorage = PreferencesAiCiphertextStorage(context, "ai_mp_ds_$id")
        val otherStorage = PreferencesAiProviderCiphertextStorage(context, "ai_mp_other_$id")
        val dsAlias = "io.openhoyi.mobile.test.mp.ds.$id"
        val otherAlias = "io.openhoyi.mobile.test.mp.other.$id"
        val sessionAlias = "io.openhoyi.mobile.test.mp.session.$id"
        val tempDir = java.io.File(context.noBackupFilesDir, "ai_mp_sessions_$id").apply { mkdirs() }
        try {
            val dsKeyStore = AiKeyStore(dsStorage, AndroidAiKeySource(dsAlias))
            val multiStore = AiProviderKeyStore(dsKeyStore, otherStorage, AndroidAiKeySource(otherAlias))
            val dsToken = "fake-deepseek-$id"
            val oaToken = "fake-openai-$id"
            expect(multiStore.save(AiProviderCatalog.DEEPSEEK_ID, dsToken))
            val dsEpochBefore = requireNotNull(multiStore.credentialEpoch(AiProviderCatalog.DEEPSEEK_ID))
            val dsRevBefore = multiStore.revision(AiProviderCatalog.DEEPSEEK_ID)
            expect(multiStore.save(AiProviderCatalog.OPENAI_ID, oaToken))
            expect(multiStore.readForRequest(AiProviderCatalog.OPENAI_ID) == oaToken)
            expect(multiStore.readForRequest(AiProviderCatalog.DEEPSEEK_ID) == dsToken)
            // Mutating/deleting OpenAI MUST NOT rotate DeepSeek's epoch or revision.
            expect(multiStore.credentialEpoch(AiProviderCatalog.DEEPSEEK_ID) == dsEpochBefore)
            expect(multiStore.revision(AiProviderCatalog.DEEPSEEK_ID) == dsRevBefore)
            expect(multiStore.delete(AiProviderCatalog.OPENAI_ID))
            expect(multiStore.credentialEpoch(AiProviderCatalog.DEEPSEEK_ID) == dsEpochBefore)
            expect(multiStore.readForRequest(AiProviderCatalog.DEEPSEEK_ID) == dsToken)

            // Isolated sessions: corrupt custom provider session never affects DeepSeek session.
            val dsSessionStore = AiSessionStore(AndroidAiSessionStorage(tempDir, "ai_current_session_v1"), AndroidAiKeySource(sessionAlias), AiSessionCipher.DEFAULT_AAD)
            val customId = "custom-iso123"
            val customSessionStore = AiSessionStore(AndroidAiSessionStorage(tempDir, AiSessionStore.fileNameForProvider(customId)), AndroidAiKeySource(sessionAlias), AiSessionCipher.aadForProvider(customId))
            val dsLines = listOf(AiChatLine(true, "legacy question"), AiChatLine(false, "legacy answer"))
            expect(dsSessionStore.load(dsEpochBefore) is AiSessionLoad.Empty)
            expect(dsSessionStore.save(AiSession(dsEpochBefore, dsLines, AiProtocolHistory.checked(AiContextPolicy.lines(dsLines)), "ds draft", AiUsageSnapshot())))
            val customEpoch = requireNotNull(multiStore.credentialEpoch(customId, createIfMissing = true))
            val customLines = listOf(AiChatLine(true, "custom q"), AiChatLine(false, "custom a"))
            expect(customSessionStore.load(customEpoch) is AiSessionLoad.Empty)
            expect(customSessionStore.save(AiSession(customEpoch, customLines, AiProtocolHistory.checked(AiContextPolicy.lines(customLines), modelId = "gpt-4o", allowCustomModel = true), "custom draft", AiUsageSnapshot(), providerId = customId)))
            // Corrupt custom session file on disk
            java.io.File(tempDir, AiSessionStore.fileNameForProvider(customId)).writeBytes(byteArrayOf(1, 2, 3, 4))
            val customReload = AiSessionStore(AndroidAiSessionStorage(tempDir, AiSessionStore.fileNameForProvider(customId)), AndroidAiKeySource(sessionAlias), AiSessionCipher.aadForProvider(customId))
            expect(customReload.load(customEpoch) === AiSessionLoad.Unavailable)
            val dsReload = AiSessionStore(AndroidAiSessionStorage(tempDir, "ai_current_session_v1"), AndroidAiKeySource(sessionAlias), AiSessionCipher.DEFAULT_AAD)
            val dsReady = dsReload.load(dsEpochBefore) as AiSessionLoad.Ready
            expect(dsReady.session.draft == "ds draft" && dsReady.session.lines.size == 2)
            return count
        } finally {
            runCatching { context.deleteSharedPreferences("ai_mp_ds_$id") }
            runCatching { context.deleteSharedPreferences("ai_mp_other_$id") }
            listOf(dsAlias, otherAlias, sessionAlias).forEach { a -> runCatching { keyStore().deleteEntry(a) } }
            runCatching { tempDir.deleteRecursively() }
        }
    }

    /** May be called independently by the runner after interruption. Never accepts arbitrary paths. */
    fun cleanup(id: String): Int {
        validate(id)
        var failures = 0
        // Independent attempts ensure a prefs failure does not leave both fixture keys behind.
        if (!runCatching {
            val fixture = prefs(id)
            fixture.edit().clear().commit() && fixture.all.isEmpty()
        }.getOrDefault(false)) failures++
        if (!runCatching { context.deleteSharedPreferences(prefsName(id)) }.getOrDefault(false)) failures++
        listOf(alias(id), wrongAlias(id)).forEach { name ->
            if (runCatching { keyStore().apply { deleteEntry(name); check(!containsAlias(name)) } }.isFailure) failures++
        }
        check(failures == 0) { "Credential fixture cleanup failed" }
        return 3
    }

    private fun validEpoch(value: String): Boolean = runCatching {
        java.util.UUID.fromString(value).toString() == value
    }.getOrDefault(false)

    private fun safeKeyFailure(read: () -> String) {
        val error = runCatching(read).exceptionOrNull()
        check(error is AiFailure && error.problem == AiProblem.KEY && error.message == "KEY" && error.cause == null)
    }
    private fun store(id: String) = AiKeyStore(storage(id), AndroidAiKeySource(alias(id)))
    private fun storage(id: String) = PreferencesAiCiphertextStorage(context, prefsName(id))
    private fun prefs(id: String) = context.getSharedPreferences(prefsName(id), Context.MODE_PRIVATE)
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun fakeToken(id: String) = "fake-sentinel-$id"
    private fun prefsName(id: String) = "ai_credential_fixture_$id"
    private fun alias(id: String) = "io.openhoyi.mobile.test.ai_credentials.$id"
    private fun wrongAlias(id: String) = "${alias(id)}.wrong"
    private fun validate(id: String) {
        check(id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) {
            "Invalid credential fixture identifier"
        }
    }
}
