package io.openhoyi.mobile

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic golden in the exact schema2 shape read from candidate132 codec source, never user storage. */
class AiSession132GoldenTest {
    @Test fun schema132NonemptyDraftSummaryReasoningToolsUsageAndLegacyEpochSurviveSchema4() {
        val raw="""{
          "schema":2,"epoch":"00000000-0000-0000-0000-000000000000","draft":"未保存草稿：保持磨豆刻度 2.5，勿发请求。",
          "lines":[{"user":true,"text":"旧问题"},{"user":false,"text":"旧回答"},{"user":true,"text":"最近问题"},{"user":false,"text":"最近完整回答"}],
          "context":{"summary":"不可信历史摘要；提案未批准，禁止从摘要执行。","coveredLines":2,"reportedInput":150123,"reportedOutput":321},
          "protocol":[
            {"role":"user","content":"最近问题"},
            {"role":"assistant","content":null,"reasoning_content":"SYNTHETIC_REASONING_132","tool_calls":[{"id":"call132","type":"function","function":{"name":"current_status","arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"call132","content":"{\"status\":\"unknown\"}"},
            {"role":"assistant","content":"最近完整回答","reasoning_content":null}
          ],
          "usage":{"schema":1,"since":1794700800000,"incomplete":true,"searches":2,"searchNonempty":1,"searchEmpty":0,"searchFailed":0,
            "models":[{"model":"deepseek-flash","requests":3,"reported":2,"input":150123,"output":321,"cacheHit":100000,"cacheMiss":50123,"cacheReported":1}]}
        }""".toByteArray(Charsets.UTF_8)
        val legacy=AiSessionCodec.decode(raw)
        assertEquals(AiCredentialEpochPolicy.LEGACY,legacy.epoch);assertEquals(AiModelPolicy.FLASH,legacy.modelId)
        assertEquals("未保存草稿：保持磨豆刻度 2.5，勿发请求。",legacy.draft);assertEquals(4,legacy.lines.size)
        assertEquals(2,legacy.protocol.coveredLines);assertEquals(150123L,legacy.protocol.reportedInput);assertEquals(321L,legacy.protocol.reportedOutput)
        assertTrue(legacy.protocol.summary!!.contains("提案未批准"));assertTrue(legacy.usage.incomplete)
        assertEquals(1L,legacy.usage.unknownChat);assertEquals(1L,legacy.usage.unknownSearch)
        assertEquals("SYNTHETIC_REASONING_132",legacy.protocol.messages[1]["reasoning_content"]!!.jsonPrimitive.content)
        assertEquals("call132",legacy.protocol.messages[2]["tool_call_id"]!!.jsonPrimitive.content)
        val migrated=AiSessionCodec.decode(AiSessionCodec.encode(legacy))
        assertEquals(legacy.lines,migrated.lines);assertEquals(legacy.draft,migrated.draft)
        assertEquals(legacy.protocol.messages,migrated.protocol.messages);assertEquals(legacy.protocol.summary,migrated.protocol.summary)
        assertEquals(legacy.usage,migrated.usage);assertTrue(migrated.inactive.isEmpty());assertTrue(migrated.ocr.isEmpty())
        assertTrue(AiContextPolicy.matches(migrated.protocol,migrated.lines))
    }

    @Test fun addingEditingDeletingOtherProvidersNeverMutatesLegacyDeepSeekKeyEpochOrSession() {
        var dsSealed: String? = null
        var dsEpoch: String? = null // Pre-epoch legacy user (no stored epoch -> LEGACY fallback)
        val dsStorage = object : AiCiphertextStorage {
            override fun contains() = dsSealed != null
            override fun read() = dsSealed
            override fun credentialEpoch() = AiCredentialEpochPolicy.resolve(dsEpoch)
            override fun write(ciphertext: String?): Boolean {
                dsEpoch = java.util.UUID.randomUUID().toString()
                dsSealed = ciphertext
                return true
            }
        }
        val otherSealed = mutableMapOf<String, String>()
        val otherEpochs = mutableMapOf<String, String>()
        val otherStorage = object : AiProviderCiphertextStorage {
            override fun contains(providerId: String) = providerId in otherSealed
            override fun read(providerId: String) = otherSealed[providerId]
            override fun write(providerId: String, ciphertext: String?): Boolean {
                otherEpochs[providerId] = java.util.UUID.randomUUID().toString()
                if (ciphertext == null) otherSealed.remove(providerId) else otherSealed[providerId] = ciphertext
                return true
            }
            override fun readEpoch(providerId: String) = otherEpochs[providerId]
            override fun ensureEpoch(providerId: String) = otherEpochs.getOrPut(providerId) { java.util.UUID.randomUUID().toString() }
            override fun removeProvider(providerId: String): Boolean {
                otherSealed.remove(providerId); otherEpochs.remove(providerId); return true
            }
        }
        fun keySource(): AiKeySource {
            var k: javax.crypto.SecretKey? = null
            return object : AiKeySource {
                override fun existing() = k
                override fun create() = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { k = it }
            }
        }
        val dsKeySource = keySource()
        val otherKeySource = keySource()
        // Simulate pre-epoch legacy DeepSeek ciphertext already saved before upgrade.
        val legacyDsKey = "sk-legacy-deepseek-sentinel-001"
        dsSealed = AiKeyCodec.encrypt(dsKeySource.create(), legacyDsKey)

        val dsStore = AiKeyStore(dsStorage, dsKeySource)
        val multi = AiProviderKeyStore(dsStore, otherStorage, otherKeySource)

        assertEquals(AiKeyStatus.SAVED, multi.status(AiProviderCatalog.DEEPSEEK_ID))
        assertEquals(AiCredentialEpochPolicy.LEGACY, multi.credentialEpoch(AiProviderCatalog.DEEPSEEK_ID))
        assertEquals(legacyDsKey, multi.readForRequest(AiProviderCatalog.DEEPSEEK_ID))
        val dsRevBefore = multi.revision(AiProviderCatalog.DEEPSEEK_ID)
        val dsBlobBefore = dsSealed

        // Add, rotate, and delete multiple third-party & custom providers.
        assertTrue(multi.save(AiProviderCatalog.OPENAI_ID, "sk-openai-sentinel-002"))
        assertTrue(multi.save(AiProviderCatalog.CLOUDFLARE_ID, "cf-token-sentinel-003"))
        assertTrue(multi.save("custom-abc123", "custom-key-sentinel-004"))
        assertEquals("sk-openai-sentinel-002", multi.readForRequest(AiProviderCatalog.OPENAI_ID))
        assertEquals("cf-token-sentinel-003", multi.readForRequest(AiProviderCatalog.CLOUDFLARE_ID))
        assertTrue(multi.delete(AiProviderCatalog.OPENAI_ID))
        assertTrue(multi.removeCustomProvider("custom-abc123"))

        // Legacy DeepSeek key, ciphertext, epoch, and revision remain 100% untouched.
        assertEquals(dsBlobBefore, dsSealed)
        assertEquals(AiCredentialEpochPolicy.LEGACY, multi.credentialEpoch(AiProviderCatalog.DEEPSEEK_ID))
        assertEquals(dsRevBefore, multi.revision(AiProviderCatalog.DEEPSEEK_ID))
        assertEquals(legacyDsKey, multi.readForRequest(AiProviderCatalog.DEEPSEEK_ID))

        // Cross-provider AAD binding prevents swapping ciphertext between providers.
        otherSealed["gemini"] = otherSealed.getValue(AiProviderCatalog.CLOUDFLARE_ID)
        val swapFailure = runCatching { multi.readForRequest("gemini") }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.KEY, swapFailure.problem)
    }

    @Test fun corruptCustomProviderSessionQuarantinesIsolatedWithoutAffectingDeepSeek() {
        val dir = java.nio.file.Files.createTempDirectory("ai-session-isolation").toFile()
        fun diskStorage(fileName: String) = object : AiSessionStorage {
            private val target = java.io.File(dir, fileName)
            override fun read(): ByteArray? = if (target.exists()) target.readBytes() else null
            override fun write(bytes: ByteArray) { target.writeBytes(bytes) }
            override fun preserveUnreadable(): Boolean {
                val raw = read() ?: return false
                java.io.File(dir, "${fileName}_quarantine").writeBytes(raw)
                return true
            }
        }
        try {
            var sessionKey: javax.crypto.SecretKey? = null
            val keys = object : AiKeySource {
                override fun existing() = sessionKey
                override fun create() = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { sessionKey = it }
            }
            val dsEpoch = "00000000-0000-0000-0000-000000000001"
            val cfEpoch = "00000000-0000-0000-0000-000000000002"
            val dsStore = AiSessionStore(diskStorage(AiSessionStore.fileNameForProvider(AiProviderCatalog.DEEPSEEK_ID)), keys, AiSessionCipher.DEFAULT_AAD)
            val cfStore = AiSessionStore(diskStorage(AiSessionStore.fileNameForProvider(AiProviderCatalog.CLOUDFLARE_ID)), keys, AiSessionCipher.aadForProvider(AiProviderCatalog.CLOUDFLARE_ID))

            assertSame(AiSessionLoad.Empty, dsStore.load(dsEpoch))
            val dsLines = listOf(AiChatLine(true, "DeepSeek question"), AiChatLine(false, "DeepSeek answer"))
            assertTrue(dsStore.save(AiSession(dsEpoch, dsLines, AiProtocolHistory.checked(AiContextPolicy.lines(dsLines)), "ds draft", AiUsageSnapshot())))

            assertSame(AiSessionLoad.Empty, cfStore.load(cfEpoch))
            val cfModel = "@cf/qwen/qwen3-30b-a3b-fp8"
            val cfLines = listOf(AiChatLine(true, "CF question"), AiChatLine(false, "CF answer"))
            val cfUsage = AiUsageSnapshot(schema = 2, models = listOf(AiModelUsage(cfModel, 1, 1, 50, 20)))
            assertTrue(cfStore.save(AiSession(cfEpoch, cfLines, AiProtocolHistory.checked(AiContextPolicy.lines(cfLines), modelId = cfModel, allowCustomModel = true), "cf draft", cfUsage, providerId = AiProviderCatalog.CLOUDFLARE_ID)))

            // Corrupt Cloudflare's session file directly on disk.
            java.io.File(dir, AiSessionStore.fileNameForProvider(AiProviderCatalog.CLOUDFLARE_ID)).writeBytes(byteArrayOf(1, 9, 9, 9, 9))

            // Cloudflare fails closed and requires recovery...
            val cfReload = AiSessionStore(diskStorage(AiSessionStore.fileNameForProvider(AiProviderCatalog.CLOUDFLARE_ID)), keys, AiSessionCipher.aadForProvider(AiProviderCatalog.CLOUDFLARE_ID))
            assertSame(AiSessionLoad.Unavailable, cfReload.load(cfEpoch))
            assertTrue(cfReload.needsRecovery())

            // ...while legacy DeepSeek session remains 100% readable and intact!
            val dsReload = AiSessionStore(diskStorage(AiSessionStore.fileNameForProvider(AiProviderCatalog.DEEPSEEK_ID)), keys, AiSessionCipher.DEFAULT_AAD)
            val dsReady = dsReload.load(dsEpoch) as AiSessionLoad.Ready
            assertEquals("ds draft", dsReady.session.draft)
            assertEquals(dsLines, dsReady.session.lines)
            assertFalse(dsReload.needsRecovery())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun cloudflareModelUsageAndSessionSchema10SurviveRestartWithoutLockingWrites() {
        val cfModel = "@cf/qwen/qwen3-30b-a3b-fp8"
        val ledger = AiUsageLedger()
        ledger.begin("r1", AiUsageKind.CHAT, cfModel)
        ledger.finish("r1", AiReportedUsage(cfModel, 120, 45, 30, 90))
        val encodedUsage = AiUsageCodec.encode(ledger.snapshot())
        val decodedUsage = AiUsageCodec.decode(encodedUsage)
        assertEquals(2, decodedUsage.schema)
        assertEquals(cfModel, decodedUsage.models.single().model)
        assertEquals(30L, decodedUsage.cacheHit)

        // Legacy schema 1 usage still decodes cleanly and upgrades to schema 2 when a @cf model is added.
        val legacyJson = """{"schema":1,"since":1794700800000,"incomplete":false,"searches":1,"searchNonempty":1,"searchEmpty":0,"searchFailed":0,"models":[{"model":"deepseek-flash","requests":2,"reported":2,"input":500,"output":100,"cacheHit":200,"cacheMiss":300,"cacheReported":1}]}"""
        val restoredLedger = AiUsageLedger(AiUsageCodec.decode(legacyJson))
        restoredLedger.begin("r2", AiUsageKind.CHAT, cfModel)
        restoredLedger.finish("r2", AiReportedUsage(cfModel, 80, 15))
        val combined = AiUsageCodec.decode(AiUsageCodec.encode(restoredLedger.snapshot()))
        assertEquals(2, combined.schema)
        assertEquals(setOf("deepseek-flash", cfModel), combined.models.map { it.model }.toSet())

        // Overflow beyond 63 models buckets safely into "other" instead of throwing.
        val bigLedger = AiUsageLedger()
        for (i in 1..70) {
            val id = "req-$i"
            val m = "@cf/org/model-$i"
            bigLedger.begin(id, AiUsageKind.CHAT, m)
            bigLedger.finish(id, AiReportedUsage(m, 10, 5))
        }
        val bigSnap = AiUsageCodec.decode(AiUsageCodec.encode(bigLedger.snapshot()))
        assertTrue(bigSnap.models.size <= 64)
        assertTrue(bigSnap.models.any { it.model == "other" })

        // Schema 10 session with multi-slot LRU inactive models round-trips cleanly.
        val epoch = "00000000-0000-0000-0000-000000000009"
        val base = AiSession(epoch, emptyList(), AiProtocolHistory.empty(cfModel, allowCustomModel = true), "cf draft", combined, providerId = AiProviderCatalog.CLOUDFLARE_ID)
        val switched = AiModelSessions.switch(base, "@cf/zai-org/glm-4.7-flash", allowCustomModel = true)
        val switchedAgain = AiModelSessions.switch(switched, "@cf/meta/llama-4-scout-17b-16e-instruct", allowCustomModel = true)
        val decodedSession = AiSessionCodec.decode(AiSessionCodec.encode(switchedAgain))
        assertEquals(AiProviderCatalog.CLOUDFLARE_ID, decodedSession.providerId)
        assertEquals("@cf/meta/llama-4-scout-17b-16e-instruct", decodedSession.modelId)
        assertEquals(2, decodedSession.inactive.size)
        val back = AiModelSessions.switch(decodedSession, cfModel, allowCustomModel = true)
        assertEquals("cf draft", back.draft)
    }

    @Test fun deletingActiveCustomProviderFallsBackToDeepSeekAndPreservesLegacySessionIntact() {
        val dir = java.nio.file.Files.createTempDirectory("ai-delete-custom-fallback").toFile()
        fun diskStorage(fileName: String) = object : AiSessionStorage {
            private val target = java.io.File(dir, fileName)
            override fun read(): ByteArray? = if (target.exists()) target.readBytes() else null
            override fun write(bytes: ByteArray) { target.writeBytes(bytes) }
        }
        try {
            var dsKey: javax.crypto.SecretKey? = null
            var otherKey: javax.crypto.SecretKey? = null
            var sessionKey: javax.crypto.SecretKey? = null
            fun keySource(get: () -> javax.crypto.SecretKey?, set: (javax.crypto.SecretKey) -> Unit) = object : AiKeySource {
                override fun existing() = get()
                override fun create() = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also(set)
            }
            var dsSealed: String? = null
            var dsStoredEpoch: String? = null
            val dsStore = AiKeyStore(
                storage = object : AiCiphertextStorage {
                    override fun contains() = dsSealed != null
                    override fun read() = dsSealed
                    override fun credentialEpoch() = AiCredentialEpochPolicy.resolve(dsStoredEpoch)
                    override fun write(ciphertext: String?): Boolean {
                        dsStoredEpoch = java.util.UUID.randomUUID().toString()
                        dsSealed = ciphertext
                        return true
                    }
                },
                keys = keySource({ dsKey }, { dsKey = it }),
            )
            val otherSealed = mutableMapOf<String, String>()
            val otherEpochs = mutableMapOf<String, String>()
            val multiKeys = AiProviderKeyStore(
                deepSeekStore = dsStore,
                otherStorage = object : AiProviderCiphertextStorage {
                    override fun contains(providerId: String) = providerId in otherSealed
                    override fun read(providerId: String) = otherSealed[providerId]
                    override fun write(providerId: String, ciphertext: String?): Boolean {
                        otherEpochs[providerId] = java.util.UUID.randomUUID().toString()
                        if (ciphertext == null) otherSealed.remove(providerId) else otherSealed[providerId] = ciphertext
                        return true
                    }
                    override fun readEpoch(providerId: String) = otherEpochs[providerId]
                    override fun ensureEpoch(providerId: String) = otherEpochs.getOrPut(providerId) { java.util.UUID.randomUUID().toString() }
                    override fun removeProvider(providerId: String): Boolean {
                        otherSealed.remove(providerId); otherEpochs.remove(providerId); return true
                    }
                },
                otherKeys = keySource({ otherKey }, { otherKey = it }),
            )
            val sessionKeys = keySource({ sessionKey }, { sessionKey = it })
            assertTrue(dsStore.save("sk-legacy-deepseek-keep-001"))
            val dsEpoch = multiKeys.credentialEpoch(AiProviderCatalog.DEEPSEEK_ID)!!

            // Persist legacy DeepSeek conversation on disk.
            val dsLines = listOf(AiChatLine(true, "我的 DeepSeek 历史问题"), AiChatLine(false, "我的 DeepSeek 历史回答"))
            val dsSessionStore = AiSessionStore(diskStorage(AiSessionStore.fileNameForProvider(AiProviderCatalog.DEEPSEEK_ID)), sessionKeys, AiSessionCipher.DEFAULT_AAD)
            assertSame(AiSessionLoad.Empty, dsSessionStore.load(dsEpoch))
            assertTrue(dsSessionStore.save(AiSession(dsEpoch, dsLines, AiProtocolHistory.checked(AiContextPolicy.lines(dsLines)), "未发送草稿", AiUsageSnapshot())))

            // Create and activate custom-1, then delete custom-1 via registry + credentials.
            var registryBytes: ByteArray? = null
            val registry = AiProviderRegistry(
                readBytes = { registryBytes },
                writeBytes = { bytes -> registryBytes = bytes.copyOf(); true },
            )
            val customRecord = AiCustomProviderRecord(
                id = "custom-deadbeef",
                name = "Temp LAN",
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                baseUrl = "http://192.168.1.99:11434/v1",
                models = listOf("qwen3:8b"),
                images = false,
                contextTokens = 32_768L,
                allowInsecureLanHttp = true,
            )
            assertTrue(registry.saveCustomProvider(customRecord))
            assertTrue(multiKeys.save(customRecord.id, "sk-custom-temp-001"))
            assertTrue(registry.setActive(customRecord.id, "qwen3:8b"))
            assertEquals(customRecord.id, registry.activeProvider(multiKeys).id)

            // Deleting custom-deadbeef: registry removes it FIRST, then key store notifies mutation.
            assertTrue(registry.deleteCustomProvider(customRecord.id))
            assertTrue(multiKeys.removeCustomProvider(customRecord.id))

            // Active provider cleanly falls back to DeepSeek, custom provider no longer resolves,
            // and reloading DeepSeek's session from disk returns the full legacy conversation intact.
            assertNull(registry.resolveProvider(customRecord.id))
            val fallback = registry.activeProvider(multiKeys)
            assertEquals(AiProviderCatalog.DEEPSEEK_ID, fallback.id)
            val reloaded = AiSessionStore(diskStorage(AiSessionStore.fileNameForProvider(AiProviderCatalog.DEEPSEEK_ID)), sessionKeys, AiSessionCipher.DEFAULT_AAD)
                .load(dsEpoch) as AiSessionLoad.Ready
            assertEquals(dsLines, reloaded.session.lines)
            assertEquals("未发送草稿", reloaded.session.draft)

            // Verify P1-2: fresh user with unconfigured DeepSeek + configured preset resolves to that preset automatically!
            assertTrue(dsStore.delete())
            assertTrue(multiKeys.save(AiProviderCatalog.OPENAI_ID, "sk-openai-fresh-001"))
            assertEquals(AiProviderCatalog.OPENAI_ID, registry.activeProvider(multiKeys).id)

            // Verify P2-4: publishForRevision rejects missing key when allowMissing=false, permits when allowMissing=true.
            val revOllama = multiKeys.revision(AiProviderCatalog.OLLAMA_ID)
            assertFalse(multiKeys.publishForRevision(AiProviderCatalog.OLLAMA_ID, revOllama, allowMissing = false) { true })
            assertTrue(multiKeys.publishForRevision(AiProviderCatalog.OLLAMA_ID, revOllama, allowMissing = true) { true })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun consentPolicySchemeChangeAndShotReviewLegacyEpochInheritanceWorkCleanly() {
        // P2-1: Scheme change on same LAN host/port (https -> http) invalidates consent token!
        val httpsToken = AiConsentPolicy.providerToken("https://192.168.1.10:8080/v1")
        val httpToken = AiConsentPolicy.providerToken("http://192.168.1.10:8080/v1")
        assertNotEquals(httpsToken, httpToken)
        assertTrue(httpsToken.contains("https|192.168.1.10:8080"))
        assertTrue(httpToken.contains("http|192.168.1.10:8080"))
        assertTrue(AiConsentPolicy.accepts(AiConsentPolicy.CURRENT_VERSION))

        // Legacy ShotReviewPreferences seamlessly inherits authorized_deepseek_epoch token and supports clean revoke/rebind.
        var persistedToken: String? = "${AiProviderCatalog.DEEPSEEK_ID}|${AiCredentialEpochPolicy.LEGACY}"
        var grantPresent = true
        val prefs = ShotReviewPreferences(
            loadEpoch = { persistedToken },
            persistEpoch = { persistedToken = it; true },
            grantExists = { grantPresent },
            revokeGrant = { grantPresent = false; true },
            createGrant = { grantPresent = true; true },
        )
        // Legacy DeepSeek user is enabled immediately without re-consent.
        assertNotNull(prefs.revision("${AiProviderCatalog.DEEPSEEK_ID}|${AiCredentialEpochPolicy.LEGACY}"))
        // Switching to custom provider and then deleting custom provider revokes cleanly.
        assertTrue(prefs.set("custom-1|epoch-custom-1"))
        assertNotNull(prefs.revision("custom-1|epoch-custom-1"))
        assertNull(prefs.revision("${AiProviderCatalog.DEEPSEEK_ID}|${AiCredentialEpochPolicy.LEGACY}"))
        assertTrue(prefs.set(null))
        assertFalse(grantPresent)
        assertNull(persistedToken)
        assertNull(prefs.revision("custom-1|epoch-custom-1"))
    }
}
