package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.Locale
import java.util.UUID

/**
 * Atomic, checksum-verified persistence for user-defined curve groups (`curve_groups_v1.json`).
 *
 * Design invariants:
 * - Playlist / multi-membership model: any curve ID (factory, built-in advanced preset,
 *   custom draft, built-in or user sequence) can belong to 0..N groups simultaneously.
 * - Lazy persistence: when 0 groups exist, `curve_groups_v1.json` is never created (and is
 *   deleted when the last group is removed), keeping backups from users without custom groups
 *   100% compatible with older App versions.
 * - Undo-friendly lazy filtering: [visibleCurveIds] filters against live library IDs without
 *   mutating stored membership, so soft-deleted curves restored within the 6-second Undo window
 *   reappear in their original groups and exact positions.
 * - Fail-closed decode: malformed JSON, schema mismatch, or SHA-256 tampering throws
 *   [IllegalStateException] without overwriting the stored file; use [openOrRecover] or
 *   [readOnlySnapshot] when callers want quarantine/fallback behavior.
 */
internal class CurveGroupStore(
    private val storage: Storage,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
        fun delete()
    }

    enum class ErrorReason {
        EMPTY_NAME,
        NAME_TOO_LONG,
        DUPLICATE_NAME,
        MAX_GROUPS_REACHED,
        GROUP_NOT_FOUND,
        INVALID_CURVE_ID,
        MAX_CURVES_IN_GROUP_REACHED,
        INVALID_GROUP_ORDER,
        INVALID_CURVE_ORDER,
    }

    class ValidationException(
        val reason: ErrorReason,
        message: String,
    ) : IllegalArgumentException(message)

    data class CurveGroup(
        val id: String,
        val name: String,
        val curveIds: List<String>,
        val createdAtMs: Long,
        val updatedAtMs: Long,
    )

    data class Snapshot(
        val groups: List<CurveGroup>,
        val revision: Long,
    ) {
        val isEmpty: Boolean get() = groups.isEmpty()

        companion object {
            val EMPTY = Snapshot(emptyList(), 0L)
        }
    }

    private var entries: List<CurveGroup> = storage.read()?.let(::decode) ?: emptyList()

    @Volatile
    var revision: Long = 0L
        private set

    // ---- Queries ----

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(Collections.unmodifiableList(entries.toList()), revision)

    @Synchronized
    fun groups(): List<CurveGroup> = Collections.unmodifiableList(entries.toList())

    @Synchronized
    fun hasGroups(): Boolean = entries.isNotEmpty()

    @Synchronized
    fun groupCount(): Int = entries.size

    @Synchronized
    fun findGroup(groupId: String): CurveGroup? = entries.firstOrNull { it.id == groupId }

    @Synchronized
    fun containsCurve(groupId: String, curveId: String): Boolean =
        entries.firstOrNull { it.id == groupId }?.curveIds?.contains(curveId) == true

    @Synchronized
    fun groupsForCurve(curveId: String): List<CurveGroup> {
        if (curveId.isEmpty()) return emptyList()
        return Collections.unmodifiableList(entries.filter { curveId in it.curveIds })
    }

    @Synchronized
    fun groupIdsForCurve(curveId: String): Set<String> {
        if (curveId.isEmpty()) return emptySet()
        val out = linkedSetOf<String>()
        for (group in entries) {
            if (curveId in group.curveIds) out += group.id
        }
        return Collections.unmodifiableSet(out)
    }

    @Synchronized
    fun groupNamesForCurve(curveId: String): List<String> {
        if (curveId.isEmpty()) return emptyList()
        return Collections.unmodifiableList(entries.mapNotNull { if (curveId in it.curveIds) it.name else null })
    }

    /**
     * Returns visible curve IDs in this group's manual order, lazily filtering out IDs not
     * present in [existingCurveIds] without mutating stored membership (preserving 6s Undo).
     */
    @Synchronized
    fun visibleCurveIds(groupId: String, existingCurveIds: Set<String>): List<String> {
        val group = entries.firstOrNull { it.id == groupId } ?: return emptyList()
        return Collections.unmodifiableList(group.curveIds.filter { it in existingCurveIds })
    }

    @Synchronized
    fun visibleCount(groupId: String, existingCurveIds: Set<String>): Int {
        val group = entries.firstOrNull { it.id == groupId } ?: return 0
        return group.curveIds.count { it in existingCurveIds }
    }

    // ---- Group Management ----

    @Synchronized
    fun createGroup(name: String, initialCurveIds: Collection<String> = emptyList()): CurveGroup {
        if (entries.size >= MAX_GROUPS) {
            throw ValidationException(
                ErrorReason.MAX_GROUPS_REACHED,
                "At most $MAX_GROUPS custom groups are allowed",
            )
        }
        val normalizedName = normalizeName(name)
        ensureUniqueName(normalizedName, excludeGroupId = null)
        val normalizedCurves = normalizeCurveIdList(initialCurveIds)
        val now = currentTimestampMs()
        var id: String
        do {
            id = newGroupId()
        } while (entries.any { it.id == id })
        val created = CurveGroup(
            id = id,
            name = normalizedName,
            curveIds = normalizedCurves,
            createdAtMs = now,
            updatedAtMs = now,
        )
        commit(entries + created)
        return created
    }

    @Synchronized
    fun renameGroup(groupId: String, newName: String): CurveGroup {
        val index = entries.indexOfFirst { it.id == groupId }
        if (index < 0) {
            throw ValidationException(ErrorReason.GROUP_NOT_FOUND, "Curve group not found: $groupId")
        }
        val existing = entries[index]
        val normalizedName = normalizeName(newName)
        ensureUniqueName(normalizedName, excludeGroupId = groupId)
        if (normalizedName == existing.name) return existing
        val updated = existing.copy(name = normalizedName, updatedAtMs = currentTimestampMs())
        val next = entries.toMutableList().apply { set(index, updated) }
        commit(next)
        return updated
    }

    /** Deletes the group definition only; never deletes or modifies any curve recipe. */
    @Synchronized
    fun deleteGroup(groupId: String): Boolean {
        val index = entries.indexOfFirst { it.id == groupId }
        if (index < 0) return false
        val next = entries.toMutableList().apply { removeAt(index) }
        commit(next)
        return true
    }

    @Synchronized
    fun reorderGroups(orderedGroupIds: List<String>): List<CurveGroup> {
        if (orderedGroupIds.size != entries.size) {
            throw ValidationException(
                ErrorReason.INVALID_GROUP_ORDER,
                "Reorder list must contain every existing group exactly once",
            )
        }
        val byId = entries.associateBy { it.id }
        val seen = HashSet<String>(orderedGroupIds.size)
        val reordered = ArrayList<CurveGroup>(orderedGroupIds.size)
        for (id in orderedGroupIds) {
            if (!seen.add(id)) {
                throw ValidationException(ErrorReason.INVALID_GROUP_ORDER, "Duplicate group ID in reorder: $id")
            }
            val group = byId[id]
                ?: throw ValidationException(ErrorReason.INVALID_GROUP_ORDER, "Unknown group ID in reorder: $id")
            reordered += group
        }
        if (reordered.map { it.id } == entries.map { it.id }) {
            return groups()
        }
        commit(reordered)
        return groups()
    }

    // ---- Curve Membership & Ordering ----

    /**
     * Atomically assigns [curveId] to exactly [targetGroupIds].
     *
     * Ordering semantics:
     * - Groups that already contain [curveId] and remain selected keep [curveId] at its exact
     *   existing position without modifying `updatedAtMs`.
     * - Newly selected groups append [curveId] to the end of `curveIds`.
     * - Deselected groups remove [curveId] while preserving the relative order of remaining curves.
     *
     * Returns `true` if any group changed, or `false` on a no-op.
     */
    @Synchronized
    fun setGroupsForCurve(curveId: String, targetGroupIds: Set<String>): Boolean {
        val cleanCurveId = validateCurveId(curveId)
        val knownGroupIds = entries.mapTo(HashSet(entries.size)) { it.id }
        for (groupId in targetGroupIds) {
            if (groupId !in knownGroupIds) {
                throw ValidationException(ErrorReason.GROUP_NOT_FOUND, "Curve group not found: $groupId")
            }
        }
        val now = currentTimestampMs()
        var changed = false
        val next = entries.map { group ->
            val shouldContain = group.id in targetGroupIds
            val alreadyContains = cleanCurveId in group.curveIds
            when {
                shouldContain && !alreadyContains -> {
                    if (group.curveIds.size >= MAX_CURVES_PER_GROUP) {
                        throw ValidationException(
                            ErrorReason.MAX_CURVES_IN_GROUP_REACHED,
                            "Group '${group.name}' reached maximum of $MAX_CURVES_PER_GROUP curves",
                        )
                    }
                    changed = true
                    group.copy(
                        curveIds = Collections.unmodifiableList(group.curveIds + cleanCurveId),
                        updatedAtMs = now,
                    )
                }
                !shouldContain && alreadyContains -> {
                    changed = true
                    group.copy(
                        curveIds = Collections.unmodifiableList(group.curveIds.filter { it != cleanCurveId }),
                        updatedAtMs = now,
                    )
                }
                else -> group
            }
        }
        if (!changed) return false
        commit(next)
        return true
    }

    /** Appends [curveIds] to [groupId], deduplicating while preserving existing and incoming order. */
    @Synchronized
    fun addCurvesToGroup(groupId: String, curveIds: Collection<String>): CurveGroup {
        val index = entries.indexOfFirst { it.id == groupId }
        if (index < 0) {
            throw ValidationException(ErrorReason.GROUP_NOT_FOUND, "Curve group not found: $groupId")
        }
        val existing = entries[index]
        val incoming = normalizeCurveIdList(curveIds)
        val present = existing.curveIds.toHashSet()
        val toAppend = incoming.filter { it !in present }
        if (toAppend.isEmpty()) return existing
        if (existing.curveIds.size + toAppend.size > MAX_CURVES_PER_GROUP) {
            throw ValidationException(
                ErrorReason.MAX_CURVES_IN_GROUP_REACHED,
                "Group '${existing.name}' cannot exceed $MAX_CURVES_PER_GROUP curves",
            )
        }
        val updated = existing.copy(
            curveIds = Collections.unmodifiableList(existing.curveIds + toAppend),
            updatedAtMs = currentTimestampMs(),
        )
        val next = entries.toMutableList().apply { set(index, updated) }
        commit(next)
        return updated
    }

    /** Removes [curveIds] from [groupId] while preserving the relative order of remaining curves. */
    @Synchronized
    fun removeCurvesFromGroup(groupId: String, curveIds: Collection<String>): CurveGroup {
        val index = entries.indexOfFirst { it.id == groupId }
        if (index < 0) {
            throw ValidationException(ErrorReason.GROUP_NOT_FOUND, "Curve group not found: $groupId")
        }
        val existing = entries[index]
        if (curveIds.isEmpty()) return existing
        val removeSet = curveIds.toHashSet()
        val remaining = existing.curveIds.filter { it !in removeSet }
        if (remaining.size == existing.curveIds.size) return existing
        val updated = existing.copy(
            curveIds = Collections.unmodifiableList(remaining),
            updatedAtMs = currentTimestampMs(),
        )
        val next = entries.toMutableList().apply { set(index, updated) }
        commit(next)
        return updated
    }

    /**
     * Reorders curves inside [groupId] according to [orderedCurveIds].
     *
     * Supports partial visible-only lists (e.g. while a soft-deleted curve is hidden during the
     * 6-second Undo window): any stored curve ID absent from [orderedCurveIds] remains anchored
     * at its original index, while the visible slots are filled in [orderedCurveIds] order.
     */
    @Synchronized
    fun reorderCurvesInGroup(groupId: String, orderedCurveIds: List<String>): CurveGroup {
        val index = entries.indexOfFirst { it.id == groupId }
        if (index < 0) {
            throw ValidationException(ErrorReason.GROUP_NOT_FOUND, "Curve group not found: $groupId")
        }
        val existing = entries[index]
        if (orderedCurveIds.isEmpty()) return existing
        val existingSet = existing.curveIds.toHashSet()
        val seen = HashSet<String>(orderedCurveIds.size)
        for (curveId in orderedCurveIds) {
            if (!seen.add(curveId)) {
                throw ValidationException(ErrorReason.INVALID_CURVE_ORDER, "Duplicate curve ID in reorder: $curveId")
            }
            if (curveId !in existingSet) {
                throw ValidationException(
                    ErrorReason.INVALID_CURVE_ORDER,
                    "Curve ID is not in group $groupId: $curveId",
                )
            }
        }
        val merged = if (orderedCurveIds.size == existing.curveIds.size) {
            orderedCurveIds.toList()
        } else {
            val reorderedIter = orderedCurveIds.iterator()
            existing.curveIds.map { currentId ->
                if (currentId in seen) reorderedIter.next() else currentId
            }
        }
        if (merged == existing.curveIds) return existing
        val updated = existing.copy(
            curveIds = Collections.unmodifiableList(merged),
            updatedAtMs = currentTimestampMs(),
        )
        val next = entries.toMutableList().apply { set(index, updated) }
        commit(next)
        return updated
    }

    // ---- Internal Helpers ----

    private fun currentTimestampMs(): Long = clock().coerceAtLeast(0L)

    private fun ensureUniqueName(normalizedName: String, excludeGroupId: String?) {
        val key = normalizedName.lowercase(Locale.ROOT)
        val conflict = entries.any { it.id != excludeGroupId && it.name.lowercase(Locale.ROOT) == key }
        if (conflict) {
            throw ValidationException(
                ErrorReason.DUPLICATE_NAME,
                "A curve group named '$normalizedName' already exists",
            )
        }
    }

    private fun commit(next: List<CurveGroup>) {
        val frozen = Collections.unmodifiableList(
            next.map { it.copy(curveIds = Collections.unmodifiableList(it.curveIds.toList())) },
        )
        if (frozen.isEmpty()) {
            storage.delete()
        } else {
            storage.write(encode(frozen))
        }
        entries = frozen
        revision++
    }

    private fun encode(groups: List<CurveGroup>): String {
        val groupsArray = JSONArray()
        for (group in groups) {
            val curveArray = JSONArray()
            group.curveIds.forEach(curveArray::put)
            groupsArray.put(
                JSONObject()
                    .put("id", group.id)
                    .put("name", group.name)
                    .put("curveIds", curveArray)
                    .put("createdAtMs", group.createdAtMs)
                    .put("updatedAtMs", group.updatedAtMs),
            )
        }
        return JSONObject()
            .put("schema", SCHEMA_VERSION)
            .put("groups", groupsArray)
            .put("checksum", CurveDocumentJson.checksum(groupsArray))
            .toString()
    }

    private fun decode(raw: String): List<CurveGroup> {
        try {
            val root = CurveDocumentJson.objectFrom(raw)
            CurveDocumentJson.keys(root, ROOT_KEYS)
            val schema = CurveDocumentJson.number(root, "schema")
            require(schema == SCHEMA_VERSION) { "Unsupported curve groups schema: $schema" }
            val groupsArray = root.getJSONArray("groups")
            require(groupsArray.length() <= MAX_GROUPS) { "Too many stored curve groups" }
            val expectedChecksum = CurveDocumentJson.string(root, "checksum")
            require(expectedChecksum == CurveDocumentJson.checksum(groupsArray)) {
                "Curve groups checksum mismatch"
            }
            val seenIds = HashSet<String>(groupsArray.length())
            val seenNames = HashSet<String>(groupsArray.length())
            val decoded = ArrayList<CurveGroup>(groupsArray.length())
            for (index in 0 until groupsArray.length()) {
                val obj = groupsArray.getJSONObject(index)
                CurveDocumentJson.keys(obj, GROUP_KEYS)
                val id = CurveDocumentJson.string(obj, "id")
                require(isValidGroupId(id)) { "Invalid group ID: $id" }
                require(seenIds.add(id)) { "Duplicate group ID: $id" }
                val rawName = CurveDocumentJson.string(obj, "name")
                val name = normalizeName(rawName)
                require(name == rawName) { "Unnormalized stored group name" }
                require(seenNames.add(name.lowercase(Locale.ROOT))) { "Duplicate stored group name: $name" }
                val curvesJson = obj.getJSONArray("curveIds")
                require(curvesJson.length() <= MAX_CURVES_PER_GROUP) { "Too many curves in stored group $id" }
                val curveSeen = LinkedHashSet<String>(curvesJson.length())
                for (cIdx in 0 until curvesJson.length()) {
                    val rawCurveId = curvesJson.get(cIdx)
                    require(rawCurveId is String) { "Curve ID must be string" }
                    val cleanId = validateCurveId(rawCurveId)
                    require(curveSeen.add(cleanId)) { "Duplicate curve ID $cleanId in group $id" }
                }
                val createdAtMs = requireNonNegativeLong(obj, "createdAtMs")
                val updatedAtMs = requireNonNegativeLong(obj, "updatedAtMs")
                decoded += CurveGroup(
                    id = id,
                    name = name,
                    curveIds = Collections.unmodifiableList(curveSeen.toList()),
                    createdAtMs = createdAtMs,
                    updatedAtMs = updatedAtMs,
                )
            }
            return Collections.unmodifiableList(decoded)
        } catch (e: Exception) {
            throw IllegalStateException("Curve group data unavailable; original file retained", e)
        }
    }

    private fun requireNonNegativeLong(obj: JSONObject, key: String): Long {
        val raw = obj.get(key)
        require(raw is Int || raw is Long) { "$key must be integer" }
        val value = (raw as Number).toLong()
        require(value >= 0L) { "$key must be non-negative" }
        return value
    }

    companion object {
        const val FILE_NAME = "curve_groups_v1.json"
        const val SCHEMA_VERSION = 1
        const val ID_PREFIX = "grp-"
        const val MAX_GROUPS = 30
        const val MAX_NAME_LENGTH = 20
        const val MAX_CURVE_ID_CHARS = 256
        const val MAX_CURVES_PER_GROUP = 1_000

        private val ROOT_KEYS = setOf("schema", "groups", "checksum")
        private val GROUP_KEYS = setOf("id", "name", "curveIds", "createdAtMs", "updatedAtMs")

        fun newGroupId(): String = "$ID_PREFIX${UUID.randomUUID()}"

        fun isValidGroupId(id: String): Boolean {
            if (!id.startsWith(ID_PREFIX)) return false
            val suffix = id.removePrefix(ID_PREFIX)
            return runCatching { UUID.fromString(suffix).toString() == suffix }.getOrDefault(false)
        }

        fun normalizeName(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (c in raw) {
                when {
                    c == '\r' -> continue
                    c == '\n' || c == '\t' -> sb.append(' ')
                    c.code >= 0x20 && c.code != 0x7F -> sb.append(c)
                }
            }
            val cleaned = sb.toString().trim()
            if (cleaned.isEmpty()) {
                throw ValidationException(ErrorReason.EMPTY_NAME, "Group name cannot be empty")
            }
            val codePoints = cleaned.codePointCount(0, cleaned.length)
            if (codePoints > MAX_NAME_LENGTH) {
                throw ValidationException(
                    ErrorReason.NAME_TOO_LONG,
                    "Group name must be at most $MAX_NAME_LENGTH characters",
                )
            }
            return cleaned
        }

        fun validateCurveId(curveId: String): String {
            if (curveId.isEmpty() ||
                curveId.length > MAX_CURVE_ID_CHARS ||
                curveId.any { it.isISOControl() || it.isWhitespace() }
            ) {
                throw ValidationException(ErrorReason.INVALID_CURVE_ID, "Invalid curve ID: $curveId")
            }
            return curveId
        }

        private fun normalizeCurveIdList(curveIds: Collection<String>): List<String> {
            val deduped = LinkedHashSet<String>(curveIds.size)
            for (curveId in curveIds) {
                deduped += validateCurveId(curveId)
            }
            if (deduped.size > MAX_CURVES_PER_GROUP) {
                throw ValidationException(
                    ErrorReason.MAX_CURVES_IN_GROUP_REACHED,
                    "A group cannot exceed $MAX_CURVES_PER_GROUP curves",
                )
            }
            return Collections.unmodifiableList(deduped.toList())
        }

        /** Atomic filesystem storage backed by [AtomicDocumentStorage] with lazy-delete support. */
        fun fileStorage(file: Path): Storage {
            val atomic = AtomicDocumentStorage(file)
            return object : Storage {
                override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
                override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
                override fun delete() {
                    Files.deleteIfExists(file)
                }
            }
        }

        /**
         * Safe read-only helper for auxiliary readers (e.g. backup summary, AI context):
         * returns [Snapshot.EMPTY] if the stored document is damaged, without touching disk.
         */
        fun readOnlySnapshot(
            storage: Storage,
            onCorrupt: ((Throwable) -> Unit)? = null,
        ): Snapshot = runCatching {
            CurveGroupStore(storage).snapshot()
        }.getOrElse { error ->
            onCorrupt?.invoke(error)
            Snapshot.EMPTY
        }

        /**
         * Opens [file] safely: if an existing file is damaged/tampered, quarantines the original
         * bytes to a sibling `.corrupt-<timestamp>.json` file (preserving evidence) and recovers
         * to a clean empty store without crashing startup.
         */
        fun openOrRecover(
            file: Path,
            clock: () -> Long = System::currentTimeMillis,
            onCorrupt: ((quarantinedPath: Path?, error: Throwable) -> Unit)? = null,
        ): CurveGroupStore {
            val storage = fileStorage(file)
            return try {
                CurveGroupStore(storage, clock)
            } catch (error: IllegalStateException) {
                val quarantined = quarantineCorruptFile(file, clock)
                onCorrupt?.invoke(quarantined, error)
                CurveGroupStore(storage, clock)
            }
        }

        private fun quarantineCorruptFile(file: Path, clock: () -> Long): Path? {
            if (Files.notExists(file)) return null
            val parent = file.toAbsolutePath().parent ?: return null
            val baseName = file.fileName.toString().removeSuffix(".json")
            val stamp = clock().coerceAtLeast(0L)
            var candidate = parent.resolve("$baseName.corrupt-$stamp.json")
            var suffix = 1
            while (Files.exists(candidate)) {
                candidate = parent.resolve("$baseName.corrupt-$stamp-$suffix.json")
                suffix++
            }
            return runCatching {
                Files.move(file, candidate, StandardCopyOption.REPLACE_EXISTING)
                candidate
            }.getOrElse {
                runCatching { Files.deleteIfExists(file) }
                null
            }
        }
    }
}
