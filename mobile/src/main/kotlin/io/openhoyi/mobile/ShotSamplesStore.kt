package io.openhoyi.mobile

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Persisted stage-cut marker for advanced hot-switch shots; optional sidecar keeps old records 100% compatible. */
data class ShotStageMarker(
    val stageNumber: Int,
    val elapsedMs: Long,
    val summary: String = "",
)

/** Legacy raw samples stay unchanged; optional proven beverage & stage-marker readings live in bound sidecars. */
class ShotSamplesStore(private val directory: File, private val now: () -> Long = System::currentTimeMillis) {
    fun save(id: String, points: List<ShotPoint>, stageMarkers: List<ShotStageMarker> = emptyList()) {
        val target = file(id)
        require(points.size <= ShotSeries.MAX_POINTS)
        require(points.all {
            it.elapsedMs >= 0 &&
                (it.statusBits == null || it.statusBits in 0..255) &&
                (it.leverOpeningPercent == null || it.leverOpeningPercent in 0..100)
        })
        require(points.all {
            (it.beverageHundredthsGram == null) == (it.beverageSource == null) &&
                (it.beverageHundredthsGram == null) == (it.beverageSegmentId == null) &&
                (it.beverageHundredthsGram == null || (it.beverageHundredthsGram >= 0 &&
                    it.beverageSegmentId!! >= 0 && it.weightHundredthsGram != null))
        })
        require(points.zipWithNext().all { (a, b) -> a.elapsedMs < b.elapsedMs })
        val compensations = points.map { it.brewCompensationTenthsC }.distinct()
        require(compensations.size <= 1) { "Shot temperature compensation must be uniform across a shot" }
        val compensation = compensations.singleOrNull()
        require(compensation == null || compensation in MIN_COMPENSATION_TENTHS_C..MAX_COMPENSATION_TENTHS_C) {
            "Shot temperature compensation out of range"
        }
        if (!directory.isDirectory && !directory.mkdirs()) error("Cannot create sample directory")
        val temporary = File.createTempFile("samples-", ".tmp", directory)
        try {
            temporary.bufferedWriter(Charsets.UTF_8).use { writer ->
                val withLever = points.any { it.leverOpeningPercent != null }
                val withStatus = withLever || points.any { it.statusBits != null }
                writer.appendLine(when {
                    withLever -> HEADER_V5
                    withStatus -> HEADER_V4
                    else -> HEADER_V3
                })
                points.forEach { point ->
                    val fields = mutableListOf<Any>(point.elapsedMs, point.pressureTenthsBar,
                        point.machineFlowTenthsMlPerSecond, point.waterTenthsMl,
                        point.temperatureHundredthsC, point.weightHundredthsGram ?: "",
                        point.scaleFlowHundredths ?: "", point.brewing?.toString() ?: "")
                    if (withStatus) fields += (point.statusBits ?: "")
                    if (withLever) fields += (point.leverOpeningPercent ?: "")
                    writer.appendLine(fields.joinToString("\t"))
                }
            }
            val digest = sha256(temporary.readBytes())
            // A same-raw overwrite may revoke net values or temperature compensation. Invalidate before
            // changing raw, so a crash cannot resurrect an old sidecar whose raw hash happens to be unchanged.
            val sidecar = beverageFile(id)
            val canWriteBeverage = !sidecar.exists() || isOwnedBeverageFile(sidecar)
            if (sidecar.exists() && canWriteBeverage)
                check(sidecar.delete()) { "Cannot invalidate beverage samples" }
            val compSidecar = compensationFile(id)
            val canWriteCompensation = !compSidecar.exists() || isOwnedCompensationFile(compSidecar)
            if (compSidecar.exists() && canWriteCompensation)
                check(compSidecar.delete()) { "Cannot invalidate temperature compensation samples" }
            val markerSidecar = stageMarkersFile(id)
            val canWriteMarkers = !markerSidecar.exists() || isOwnedStageMarkersFile(markerSidecar)
            if (markerSidecar.exists() && canWriteMarkers)
                check(markerSidecar.delete()) { "Cannot invalidate stage markers" }
            // Optional unknown/corrupt evidence must not block saving authoritative raw data.
            // Preserve it for recovery/future readers, and do not replace it with a new sidecar.
            replace(temporary, target)
            if (canWriteBeverage && points.any { it.beverageHundredthsGram != null })
                saveBeverage(sidecar, digest, points)
            if (canWriteCompensation && compensation != null)
                saveCompensation(compSidecar, digest, compensation)
            if (canWriteMarkers && stageMarkers.isNotEmpty())
                saveStageMarkers(markerSidecar, digest, stageMarkers)
        } finally { temporary.delete() }
    }

    fun load(id: String): List<ShotPoint> {
        val source = file(id)
        if (!source.exists()) return emptyList()
        if (!source.isFile || source.length() > 512L * 1024) throw IOException("Invalid shot samples file")
        val rawBytes = readBounded(source)
        val lines = rawBytes.inputStream().bufferedReader(Charsets.UTF_8).use { it.readLines() }
        val fieldCount = when (lines.firstOrNull()) {
            HEADER_V1 -> 6
            HEADER_V2 -> 7
            HEADER_V3 -> 8
            HEADER_V4 -> 9
            HEADER_V5 -> 10
            else -> throw IOException("Invalid shot samples header")
        }
        if (lines.size > ShotSeries.MAX_POINTS + 1)
            throw IOException("Invalid shot samples header or size")
        val points = lines.drop(1).map { line ->
            val fields = line.split('\t')
            if (fields.size != fieldCount) throw IOException("Invalid shot sample row")
            val numbers = fields.take(5).map { it.toLongOrNull() ?: throw IOException("Invalid shot sample value") }
            val weight = fields[5].takeIf(String::isNotEmpty)?.toIntOrNull()
            if (fields[5].isNotEmpty() && weight == null) throw IOException("Invalid shot sample weight")
            val scaleFlow = fields.getOrNull(6)?.takeIf(String::isNotEmpty)?.toIntOrNull()
            if (fieldCount >= 7 && fields[6].isNotEmpty() && scaleFlow == null)
                throw IOException("Invalid shot sample scale flow")
            val brewing = when(fields.getOrNull(7)) {
                null, "" -> null
                "true" -> true
                "false" -> false
                else -> throw IOException("Invalid shot sample brewing evidence")
            }
            val status = fields.getOrNull(8)?.takeIf(String::isNotEmpty)?.let {
                it.toIntOrNull()?.takeIf { value -> value in 0..255 }
                    ?: throw IOException("Invalid shot sample status bits")
            }
            val leverOpening = fields.getOrNull(9)?.takeIf(String::isNotEmpty)?.let {
                it.toIntOrNull()?.takeIf { value -> value in 0..100 }
                    ?: throw IOException("Invalid shot sample lever opening")
            }
            try {
                ShotPoint(numbers[0], Math.toIntExact(numbers[1]), Math.toIntExact(numbers[2]),
                    Math.toIntExact(numbers[3]), Math.toIntExact(numbers[4]), weight, scaleFlow, brewing, status,
                    leverOpeningPercent = leverOpening)
            } catch (_: ArithmeticException) { throw IOException("Shot sample value outside integer range") }
        }
        if (points.any { it.elapsedMs < 0 } ||
            points.zipWithNext().any { (a, b) -> a.elapsedMs >= b.elapsedMs })
            throw IOException("Invalid shot sample times")
        return withCompensation(id, rawBytes, withBeverage(id, rawBytes, points))
    }

    private fun saveCompensation(target: File, digest: String, compensationTenthsC: Int) {
        val temporary = File.createTempFile("compensation-", ".tmp", directory)
        try {
            temporary.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.appendLine(COMPENSATION_HEADER)
                writer.appendLine(COMPENSATION_SOURCE)
                writer.appendLine("# raw-sha256=$digest")
                writer.appendLine("$COMPENSATION_FIELD_PREFIX$compensationTenthsC")
            }
            replace(temporary, target)
        } finally { temporary.delete() }
    }

    /** Optional compensation evidence must never prevent reading authoritative raw observations. */
    private fun withCompensation(id: String, raw: ByteArray, points: List<ShotPoint>): List<ShotPoint> {
        if (points.isEmpty()) return points
        val sidecar = compensationFile(id)
        if (!sidecar.isFile || sidecar.length() > MAX_FILE_BYTES) return points
        return try {
            val bytes = readBounded(sidecar)
            val lines = bytes.inputStream().bufferedReader(Charsets.UTF_8).use { it.readLines() }
            if (lines.size != 4 ||
                lines[0] != COMPENSATION_HEADER || lines[1] != COMPENSATION_SOURCE ||
                lines[2] != "# raw-sha256=${sha256(raw)}") return points
            val valueLine = lines[3]
            if (!valueLine.startsWith(COMPENSATION_FIELD_PREFIX)) return points
            val value = valueLine.removePrefix(COMPENSATION_FIELD_PREFIX).toIntOrNull()
                ?.takeIf { it in MIN_COMPENSATION_TENTHS_C..MAX_COMPENSATION_TENTHS_C }
                ?: return points
            points.map { it.copy(brewCompensationTenthsC = value) }
        } catch (_: IOException) { points }
        catch (_: SecurityException) { points }
    }

    private fun saveBeverage(target: File, digest: String, points: List<ShotPoint>) {
        val temporary = File.createTempFile("beverage-", ".tmp", directory)
        try {
            temporary.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.appendLine(BEVERAGE_HEADER)
                writer.appendLine(BEVERAGE_SOURCE)
                writer.appendLine("# raw-sha256=$digest")
                points.forEach { writer.appendLine("${it.elapsedMs}\t${it.beverageHundredthsGram ?: ""}\t${it.beverageSource?.name ?: ""}\t${it.beverageSegmentId ?: ""}") }
            }
            replace(temporary, target)
        } finally { temporary.delete() }
    }

    /** Optional evidence must never prevent reading the authoritative legacy observations. */
    private fun withBeverage(id: String, raw: ByteArray, points: List<ShotPoint>): List<ShotPoint> {
        val sidecar = beverageFile(id)
        if (!sidecar.isFile || sidecar.length() > MAX_FILE_BYTES) return points
        return try {
            val bytes = readBounded(sidecar)
            val lines = bytes.inputStream().bufferedReader(Charsets.UTF_8).use { it.readLines() }
            if (lines.size != points.size + 3 || lines.size > ShotSeries.MAX_POINTS + 3 ||
                lines.getOrNull(0) != BEVERAGE_HEADER || lines.getOrNull(1) != BEVERAGE_SOURCE ||
                lines.getOrNull(2) != "# raw-sha256=${sha256(raw)}") return points
            val values = lines.drop(3).mapIndexed { index, line ->
                val fields = line.split('\t')
                if (fields.size != 4 || fields[0].toLongOrNull() != points[index].elapsedMs) return points
                val value = fields[1].takeIf(String::isNotEmpty)?.toIntOrNull()
                if (fields[1].isNotEmpty() && value == null) return points
                val source = fields[2].takeIf(String::isNotEmpty)?.let { name ->
                    BeverageWeightSource.entries.firstOrNull { it.name == name }
                }
                if (fields[2].isNotEmpty() && source == null) return points
                val segment = fields[3].takeIf(String::isNotEmpty)?.toIntOrNull()
                if (fields[3].isNotEmpty() && segment == null) return points
                if ((value == null) != (source == null) || (value == null) != (segment == null) ||
                    value != null && (value < 0 || segment!! < 0 || points[index].weightHundredthsGram == null)) return points
                Triple(value, source, segment)
            }
            points.mapIndexed { index, point -> point.copy(beverageHundredthsGram = values[index].first,
                beverageSource = values[index].second, beverageSegmentId = values[index].third) }
        } catch (_: IOException) { points }
        catch (_: SecurityException) { points }
    }

    private fun replace(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun readBounded(file: File): ByteArray = file.inputStream().use { input ->
        val bytes = ByteArray(MAX_FILE_BYTES + 1)
        var size = 0
        while (size < bytes.size) {
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) break
            size += count
        }
        if (size > MAX_FILE_BYTES) throw IOException("Invalid sample file size")
        bytes.copyOf(size)
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun isOwnedBeverageFile(file: File): Boolean = try {
        file.isFile && file.length() <= MAX_FILE_BYTES &&
            readBounded(file).inputStream().bufferedReader(Charsets.UTF_8).use {
                it.readLine() == BEVERAGE_HEADER && it.readLine() == BEVERAGE_SOURCE
            }
    } catch (_: IOException) { false }
    catch (_: SecurityException) { false }

    private fun isOwnedCompensationFile(file: File): Boolean = try {
        file.isFile && file.length() <= MAX_FILE_BYTES &&
            readBounded(file).inputStream().bufferedReader(Charsets.UTF_8).use {
                it.readLine() == COMPENSATION_HEADER && it.readLine() == COMPENSATION_SOURCE
            }
    } catch (_: IOException) { false }
    catch (_: SecurityException) { false }

    private fun saveStageMarkers(target: File, digest: String, markers: List<ShotStageMarker>) {
        val temporary = File.createTempFile("stage-markers-", ".tmp", directory)
        try {
            temporary.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.appendLine(STAGE_MARKERS_HEADER)
                writer.appendLine(STAGE_MARKERS_SOURCE)
                writer.appendLine("# raw-sha256=$digest")
                markers.forEach { marker ->
                    val cleanSummary = marker.summary.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').take(48)
                    writer.appendLine("${marker.stageNumber}\t${marker.elapsedMs}\t$cleanSummary")
                }
            }
            replace(temporary, target)
        } finally { temporary.delete() }
    }

    /** Optional persisted stage-cut markers for history replay; returns empty for legacy/missing/mismatched files. */
    fun loadStageMarkers(id: String): List<ShotStageMarker> {
        val raw = runCatching { file(id) }.getOrNull() ?: return emptyList()
        if (!raw.isFile || raw.length() > MAX_FILE_BYTES) return emptyList()
        val sidecar = runCatching { stageMarkersFile(id) }.getOrNull() ?: return emptyList()
        if (!sidecar.isFile || sidecar.length() > MAX_FILE_BYTES) return emptyList()
        return try {
            val rawDigest = sha256(readBounded(raw))
            val lines = readBounded(sidecar).inputStream().bufferedReader(Charsets.UTF_8).use { it.readLines() }
            if (lines.size < 4 || lines.size > 3 + AdvancedCurveProfile.MAX_STAGES * 2 ||
                lines[0] != STAGE_MARKERS_HEADER || lines[1] != STAGE_MARKERS_SOURCE ||
                lines[2] != "# raw-sha256=$rawDigest") return emptyList()
            lines.drop(3).mapNotNull { line ->
                val fields = line.split('\t')
                if (fields.size < 2) return@mapNotNull null
                val stageNumber = fields[0].toIntOrNull()?.takeIf { it in 1..AdvancedCurveProfile.MAX_STAGES } ?: return@mapNotNull null
                val elapsedMs = fields[1].toLongOrNull()?.takeIf { it >= 0L } ?: return@mapNotNull null
                val summary = fields.getOrNull(2).orEmpty()
                ShotStageMarker(stageNumber, elapsedMs, summary)
            }
        } catch (_: IOException) { emptyList() }
        catch (_: SecurityException) { emptyList() }
    }

    private fun isOwnedStageMarkersFile(file: File): Boolean = try {
        file.isFile && file.length() <= MAX_FILE_BYTES &&
            readBounded(file).inputStream().bufferedReader(Charsets.UTF_8).use {
                it.readLine() == STAGE_MARKERS_HEADER && it.readLine() == STAGE_MARKERS_SOURCE
            }
    } catch (_: IOException) { false }
    catch (_: SecurityException) { false }

    fun delete(id: String) {
        if (!directory.isDirectory) return
        val raw = runCatching { file(id) }.getOrNull() ?: return
        if (raw.exists()) raw.delete()
        val sidecar = runCatching { beverageFile(id) }.getOrNull()
        if (sidecar != null && sidecar.exists() && isOwnedBeverageFile(sidecar)) sidecar.delete()
        val compSidecar = runCatching { compensationFile(id) }.getOrNull()
        if (compSidecar != null && compSidecar.exists() && isOwnedCompensationFile(compSidecar)) compSidecar.delete()
        val markerSidecar = runCatching { stageMarkersFile(id) }.getOrNull()
        if (markerSidecar != null && markerSidecar.exists() && isOwnedStageMarkersFile(markerSidecar)) markerSidecar.delete()
    }

    fun prune(retainedIds: Set<String>) {
        if (!directory.isDirectory) return
        // A missing/corrupt history index must not erase recoverable recent samples.
        val cutoff = now() - 30L * 24 * 60 * 60 * 1000
        directory.listFiles()?.filter { it.isFile && it.name.matches(FILE_PATTERN) }?.forEach { file ->
            val id = file.name.removePrefix("samples-").removeSuffix(".tsv")
            val modifiedAt = file.lastModified()
            if (id !in retainedIds && modifiedAt > 0 && modifiedAt <= cutoff) {
                check(file.delete()) { "Cannot prune samples" }
                val sidecar = beverageFile(id)
                if (isOwnedBeverageFile(sidecar)) check(sidecar.delete()) { "Cannot prune beverage samples" }
                val compSidecar = compensationFile(id)
                if (isOwnedCompensationFile(compSidecar)) check(compSidecar.delete()) { "Cannot prune temperature compensation samples" }
                val markerSidecar = stageMarkersFile(id)
                if (isOwnedStageMarkersFile(markerSidecar)) check(markerSidecar.delete()) { "Cannot prune stage markers" }
            }
        }
        // Only old, orphaned files from our exact namespace/schema may be removed. Preserve
        // retained IDs, recent checkpoints, unknown future formats, and every raw sample file.
        directory.listFiles()?.filter { it.isFile && it.name.matches(BEVERAGE_PATTERN) }?.forEach { sidecar ->
            val id = sidecar.name.removePrefix("beverage-samples-").removeSuffix(".tsv")
            val modifiedAt = sidecar.lastModified()
            if (id !in retainedIds && !file(id).exists() && modifiedAt > 0 && modifiedAt <= cutoff &&
                isOwnedBeverageFile(sidecar)) check(sidecar.delete()) { "Cannot prune orphaned beverage samples" }
        }
        directory.listFiles()?.filter { it.isFile && it.name.matches(COMPENSATION_PATTERN) }?.forEach { sidecar ->
            val id = sidecar.name.removePrefix("compensation-samples-").removeSuffix(".tsv")
            val modifiedAt = sidecar.lastModified()
            if (id !in retainedIds && !file(id).exists() && modifiedAt > 0 && modifiedAt <= cutoff &&
                isOwnedCompensationFile(sidecar)) check(sidecar.delete()) { "Cannot prune orphaned temperature compensation samples" }
        }
        directory.listFiles()?.filter { it.isFile && it.name.matches(STAGE_MARKERS_PATTERN) }?.forEach { sidecar ->
            val id = sidecar.name.removePrefix("stage-markers-").removeSuffix(".tsv")
            val modifiedAt = sidecar.lastModified()
            if (id !in retainedIds && !file(id).exists() && modifiedAt > 0 && modifiedAt <= cutoff &&
                isOwnedStageMarkersFile(sidecar)) check(sidecar.delete()) { "Cannot prune orphaned stage markers" }
        }
        directory.listFiles()?.filter {
            it.isFile && it.name.endsWith(".tmp") && (it.name.startsWith("samples-") ||
                it.name.startsWith("beverage-") || it.name.startsWith("compensation-") ||
                it.name.startsWith("stage-markers-"))
        }?.forEach { check(it.delete()) { "Cannot prune temporary sample file" } }
    }

    private fun file(id: String): File {
        require(id.matches(ID_PATTERN)) { "Invalid shot ID" }
        return File(directory, "samples-$id.tsv")
    }
    private fun beverageFile(id: String): File {
        require(id.matches(ID_PATTERN)) { "Invalid shot ID" }
        return File(directory, "beverage-samples-$id.tsv")
    }
    private fun compensationFile(id: String): File {
        require(id.matches(ID_PATTERN)) { "Invalid shot ID" }
        return File(directory, "compensation-samples-$id.tsv")
    }
    private fun stageMarkersFile(id: String): File {
        require(id.matches(ID_PATTERN)) { "Invalid shot ID" }
        return File(directory, "stage-markers-$id.tsv")
    }
    companion object {
        private const val MAX_FILE_BYTES = 512 * 1024
        private const val BEVERAGE_HEADER = "# openhoyi-shot-beverage-v1"
        private const val BEVERAGE_SOURCE = "# source=app-shot-baseline-v1"
        private val BEVERAGE_PATTERN = Regex("beverage-samples-[A-Za-z0-9-]{1,64}\\.tsv")
        private const val COMPENSATION_HEADER = "# openhoyi-shot-temp-compensation-v1"
        private const val COMPENSATION_SOURCE = "# source=app-shot-settings-v1"
        private const val COMPENSATION_FIELD_PREFIX = "brewCompensationTenthsC="
        private val COMPENSATION_PATTERN = Regex("compensation-samples-[A-Za-z0-9-]{1,64}\\.tsv")
        private const val STAGE_MARKERS_HEADER = "# openhoyi-shot-stage-markers-v1"
        private const val STAGE_MARKERS_SOURCE = "# source=app-shot-hotswitch-v1"
        private val STAGE_MARKERS_PATTERN = Regex("stage-markers-[A-Za-z0-9-]{1,64}\\.tsv")
        private const val MIN_COMPENSATION_TENTHS_C = -500
        private const val MAX_COMPENSATION_TENTHS_C = 500
        private const val HEADER_V1 = "# openhoyi-shot-points-v1"
        private const val HEADER_V2 = "# openhoyi-shot-points-v2"
        private const val HEADER_V3 = "# openhoyi-shot-points-v3"
        private const val HEADER_V4 = "# openhoyi-shot-points-v4"
        private const val HEADER_V5 = "# openhoyi-shot-points-v5"
        private val ID_PATTERN = Regex("[A-Za-z0-9-]{1,64}")
        private val FILE_PATTERN = Regex("samples-[A-Za-z0-9-]{1,64}\\.tsv")
    }
}

/** BLE callbacks enqueue disk work; an in-memory pending copy keeps new history immediately readable. */
class ShotSamplesRepository(directory: File, private val onError: (Throwable) -> Unit = {}) {
    private val store = ShotSamplesStore(directory)
    private class Pending(val points: List<ShotPoint>, val stageMarkers: List<ShotStageMarker>)
    private val pending = ConcurrentHashMap<String, Pending>()
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "shot-samples").apply { isDaemon = true }
    }
    fun save(
        id: String,
        points: List<ShotPoint>,
        stageMarkers: List<ShotStageMarker> = emptyList(),
        onPersisted: ((List<ShotPoint>) -> Unit)? = null,
    ) {
        val latest = Pending(points.toList(), stageMarkers.toList())
        pending[id] = latest
        writer.execute {
            try {
                store.save(id, latest.points, latest.stageMarkers)
            } catch (error: Throwable) {
                pending.remove(id, latest)
                onError(error)
                return@execute
            }
            if (pending.remove(id, latest) && onPersisted != null) {
                // The original snapshot may include optional beverage evidence whose foreign
                // sidecar prevented replacement. Only offer what the store can actually decode.
                try { onPersisted(store.load(id)) } catch (error: Exception) { onError(error) }
            }
        }
    }
    fun load(id: String): List<ShotPoint> = pending[id]?.points ?: loadPersisted(id)
    fun loadStageMarkers(id: String): List<ShotStageMarker> = pending[id]?.stageMarkers ?: store.loadStageMarkers(id)

    /** Explicit review must not promise a sample file that is still queued for persistence. */
    internal fun loadPersisted(id: String): List<ShotPoint> = store.load(id)
    fun delete(id: String) {
        pending.remove(id)
        writer.execute { try { store.delete(id) } catch (error: Throwable) { onError(error) } }
    }
    fun prune(retainedIds: Set<String>) {
        writer.execute { try { store.prune(retainedIds) } catch (error: Throwable) { onError(error) } }
    }
}
