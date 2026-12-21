package io.openhoyi.mobile

import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest
import java.util.UUID

/**
 * Security-isolated store for serverId and paired client HMAC authTokens
 * (`files/beanshelf_sync_secrets_v1.json`).
 *
 * STRICT SECURITY RULE: This file MUST NEVER be added to AppBackupSpec.CORE_FILES
 * or any backup whitelist so pairing secrets are never exported in backup archives.
 */
internal class BeanSyncSecretsStore(
    private val storage: Storage,
    private val serverIdGenerator: () -> String = { "hoyi-srv-${UUID.randomUUID()}" },
) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    data class PairedDevice(
        val clientId: String,
        val clientAppId: String,
        val clientVersionName: String,
        val clientDeviceName: String,
        val authToken: String,
        val pairedAtMs: Long,
        val lastConnectedAtMs: Long = pairedAtMs,
    )

    private data class State(
        val serverId: String,
        val devices: LinkedHashMap<String, PairedDevice>,
    )

    private var state: State

    init {
        val loaded = storage.read()?.let(::decode)
        if (loaded != null) {
            state = loaded
        } else {
            val fresh = State(serverId = serverIdGenerator(), devices = linkedMapOf())
            storage.write(encode(fresh))
            state = fresh
        }
    }

    @Synchronized
    fun serverId(): String = state.serverId

    @Synchronized
    fun authTokenOf(clientId: String): String? = state.devices[clientId]?.authToken

    @Synchronized
    fun findDevice(clientId: String): PairedDevice? = state.devices[clientId]

    @Synchronized
    fun pairedDevices(): List<PairedDevice> = state.devices.values.sortedByDescending { it.lastConnectedAtMs }

    @Synchronized
    fun savePairedDevice(device: PairedDevice) {
        require(device.clientId.isNotBlank() && device.authToken.isNotBlank()) { "Invalid paired device" }
        val next = LinkedHashMap(state.devices)
        next[device.clientId] = device
        commit(state.copy(devices = next))
    }

    @Synchronized
    fun touchLastConnected(clientId: String, nowMs: Long) {
        val cur = state.devices[clientId] ?: return
        if (nowMs <= cur.lastConnectedAtMs) return
        val next = LinkedHashMap(state.devices)
        next[clientId] = cur.copy(lastConnectedAtMs = nowMs)
        commit(state.copy(devices = next))
    }

    @Synchronized
    fun unpairDevice(clientId: String): Boolean {
        val next = LinkedHashMap(state.devices)
        if (next.remove(clientId) == null) return false
        commit(state.copy(devices = next))
        return true
    }

    private fun commit(next: State) {
        if (next == state) return
        storage.write(encode(next))
        state = next
    }

    private fun encode(s: State): String {
        val devicesObj = JSONObject()
        s.devices.keys.sorted().forEach { id ->
            val d = s.devices.getValue(id)
            devicesObj.put(
                id,
                JSONObject()
                    .put("clientAppId", d.clientAppId)
                    .put("clientVersionName", d.clientVersionName)
                    .put("clientDeviceName", d.clientDeviceName)
                    .put("authToken", d.authToken)
                    .put("pairedAtMs", d.pairedAtMs)
                    .put("lastConnectedAtMs", d.lastConnectedAtMs),
            )
        }
        val payload = JSONObject()
            .put("serverId", s.serverId)
            .put("devices", devicesObj)
        return JSONObject()
            .put("schema", SCHEMA_VERSION)
            .put("payload", payload)
            .put("checksum", checksum(payload))
            .toString()
    }

    private fun decode(raw: String): State {
        try {
            val tok = JSONTokener(raw)
            val root = tok.nextValue()
            require(root is JSONObject && tok.nextClean() == '\u0000') { "Invalid sync secrets JSON" }
            require(root.keys().asSequence().toSet() == setOf("schema", "payload", "checksum")) { "Unexpected root keys" }
            require((root.get("schema") as Number).toInt() == SCHEMA_VERSION) { "Unsupported sync secrets schema" }
            val payload = root.getJSONObject("payload")
            require(root.get("checksum") is String && root.getString("checksum") == checksum(payload)) {
                "Sync secrets checksum mismatch"
            }
            val serverId = payload.getString("serverId")
            require(serverId.isNotBlank()) { "Blank serverId" }
            val devices = linkedMapOf<String, PairedDevice>()
            val devicesObj = payload.getJSONObject("devices")
            devicesObj.keys().asSequence().sorted().forEach { cid ->
                val o = devicesObj.getJSONObject(cid)
                devices[cid] = PairedDevice(
                    clientId = cid,
                    clientAppId = o.optString("clientAppId", ""),
                    clientVersionName = o.optString("clientVersionName", ""),
                    clientDeviceName = o.optString("clientDeviceName", ""),
                    authToken = o.getString("authToken"),
                    pairedAtMs = o.optLong("pairedAtMs", 0L),
                    lastConnectedAtMs = o.optLong("lastConnectedAtMs", 0L),
                )
            }
            return State(serverId = serverId, devices = devices)
        } catch (e: Exception) {
            throw IllegalStateException("Bean sync secrets document is damaged or unsupported", e)
        }
    }

    private fun canonical(value: Any?): String = when {
        value == null || value === JSONObject.NULL -> "z"
        value is JSONObject -> "{" + value.keys().asSequence().toList().sorted()
            .joinToString("") { canonical(it) + canonical(value.get(it)) } + "}"
        value is String -> "s${value.length}:$value"
        value is Number -> "n$value;"
        value is Boolean -> if (value) "t" else "f"
        else -> error("Unsupported sync secrets value")
    }

    private fun checksum(payload: JSONObject): String =
        MessageDigest.getInstance("SHA-256").digest(canonical(payload).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val SCHEMA_VERSION = 1
        const val FILE_NAME = "beanshelf_sync_secrets_v1.json"
    }
}
