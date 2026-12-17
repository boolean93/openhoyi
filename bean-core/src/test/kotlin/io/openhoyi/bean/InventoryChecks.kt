package io.openhoyi.bean

import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

private class MemoryStorage : InventoryStorage {
    var bytes: ByteArray? = null
    var fail = false
    override fun read(): ByteArray? = bytes?.clone()
    override fun write(bytes: ByteArray) {
        if (fail) error("disk full")
        this.bytes = bytes.clone()
    }
}
private fun rejects(block: () -> Unit) {
    check(runCatching(block).isFailure) { "Expected rejection" }
}
private fun batch(id: String = "batch") = BeanBatch(id, Bean("bean", "Ethiopia"), 250_000,
    LocalDate.of(2026, 10, 1), LocalDate.of(2026, 9, 28), null)

fun main() {
    var now = 1_765_000_000_000L
    val storage = MemoryStorage()
    val inventory = BeanInventory(storage, clock = { now })
    val added = inventory.addBatch("add", batch())
    check(added.balanceMg == 250_000L && added.occurredAtEpochMs == now)
    check(inventory.batches().single().batch == batch())
    now += 60_000L
    val used = inventory.consume("brew", "batch", 18_000)
    check(used.balanceMg == 232_000L && used.occurredAtEpochMs == now)
    now += 120_000L
    // Idempotent replay keeps the original timestamp even when the clock advances.
    check(inventory.consume("brew", "batch", 18_000) == used)
    check(inventory.consume("brew", "batch", 18_000, occurredAtEpochMs = now) == used)
    rejects { inventory.consume("negative-time", "batch", 1_000, occurredAtEpochMs = -1L) }
    rejects { inventory.consume("brew", "batch", 19_000) }
    rejects { inventory.adjust("brew", "batch", -18_000, "Different kind") }
    rejects { inventory.addBatch("add", batch().copy(initialMg = 100_000)) }
    rejects { inventory.addBatch("another", batch("other").copy(bean = Bean("bean", "Different"))) }
    rejects { inventory.consume("missing", "missing", 1) }
    rejects { inventory.consume("too-much", "batch", 999_999) }
    rejects { inventory.consume("zero", "batch", 0) }
    rejects { inventory.addBatch("duplicate-batch", batch()) }
    val adjusted = inventory.adjust("correction", "batch", -2_000, "Measured loss")
    check(adjusted.balanceMg == 230_000L && adjusted.occurredAtEpochMs == now)
    check(inventory.adjust("restock", "batch", 5_000, "Weighed again").balanceMg == 235_000L)
    rejects { inventory.adjust("invalid", "batch", -999_999, "Loss") }
    rejects { inventory.adjust("no-reason", "batch", 1, " ") }
    rejects { inventory.adjust("zero-adjust", "batch", 0, "Correction") }
    check(inventory.adjust("correction", "batch", -2_000, "Measured loss") == adjusted)
    rejects { inventory.adjust("correction", "batch", -2_000, "Different reason") }
    check(inventory.events().sumOf { it.deltaMg } == inventory.batches().single().balanceMg)
    val restored = BeanInventory(storage, clock = { now + 999_000L })
    check(restored.batches() == inventory.batches())
    check(restored.events() == inventory.events())
    check(restored.consume("brew", "batch", 18_000) == used)
    storage.fail = true
    rejects { restored.consume("failed", "batch", 10_000) }
    check(restored.batches().single().balanceMg == 235_000L)
    check(restored.events().none { it.eventId == "failed" })
    storage.fail = false
    check(restored.consume("failed", "batch", 10_000).balanceMg == 225_000L)

    // Backward compatibility with legacy v1 inventory files lacking timestamps.
    val legacyPayload = java.io.ByteArrayOutputStream().also { stream ->
        java.io.DataOutputStream(stream).use { out ->
            out.writeInt(0x484F5949)
            out.writeInt(1)
            out.writeInt(2)
            out.writeByte(InventoryEventKind.ADD.ordinal)
            out.writeUTF("v1-add")
            out.writeUTF("v1-batch")
            out.writeLong(200_000L)
            out.writeLong(200_000L)
            out.writeUTF("v1-bean")
            out.writeUTF("Legacy Roast")
            out.writeByte(0); out.writeByte(0); out.writeByte(0)
            out.writeByte(InventoryEventKind.CONSUME.ordinal)
            out.writeUTF("v1-consume")
            out.writeUTF("v1-batch")
            out.writeLong(-18_000L)
            out.writeLong(182_000L)
        }
    }.toByteArray()
    val legacyStorage = MemoryStorage().apply {
        bytes = legacyPayload + java.security.MessageDigest.getInstance("SHA-256").digest(legacyPayload)
    }
    val migrated = BeanInventory(legacyStorage, clock = { 1_765_100_000_000L })
    check(migrated.batches().single().balanceMg == 182_000L)
    check(migrated.events().map { it.occurredAtEpochMs } == listOf(null, null))
    check(migrated.consume("v1-consume", "v1-batch", 18_000L) == migrated.events()[1])
    val postUpgrade = migrated.consume("v2-consume", "v1-batch", 15_000L)
    check(postUpgrade.occurredAtEpochMs == 1_765_100_000_000L && postUpgrade.balanceMg == 167_000L)
    val reloadedMigrated = BeanInventory(legacyStorage)
    check(reloadedMigrated.events().map { it.occurredAtEpochMs } == listOf(null, null, 1_765_100_000_000L))

    val concurrent = BeanInventory(MemoryStorage())
    concurrent.addBatch("add", batch())
    val start = CountDownLatch(1)
    val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
    val workers = (1..24).map {
        thread { start.await(); runCatching { concurrent.consume("same", "batch", 18_000) }.exceptionOrNull()?.let(failures::add) }
    }
    start.countDown(); workers.forEach { it.join() }
    check(failures.isEmpty())
    check(concurrent.batches().single().balanceMg == 232_000L)
    check(concurrent.events().size == 2)

    val unique = (1..24).map { index -> thread { concurrent.consume("unique-$index", "batch", 1_000) } }
    unique.forEach { it.join() }
    check(concurrent.batches().single().balanceMg == 208_000L)
    check(concurrent.events().sumOf { it.deltaMg } == 208_000L)
    listOf(byteArrayOf(), byteArrayOf(1, 2, 3), storage.bytes!!.dropLast(1).toByteArray(), storage.bytes!! + 0).forEach { corrupt ->
        val damaged = MemoryStorage().apply { bytes = corrupt }
        rejects { BeanInventory(damaged) }
        check(damaged.bytes!!.contentEquals(corrupt))
    }
    val payload = storage.bytes!!.copyOfRange(0, storage.bytes!!.size - 32)
    fun damagedPayload(change: (ByteArray) -> Unit) {
        val changed = payload.clone().also(change)
        val bytes = changed + java.security.MessageDigest.getInstance("SHA-256").digest(changed)
        val damaged = MemoryStorage().apply { this.bytes = bytes }
        rejects { BeanInventory(damaged) }
        check(damaged.bytes!!.contentEquals(bytes))
    }
    damagedPayload { it[7] = 3 } // Unknown version, valid checksum
    damagedPayload { it[12] = 99 } // Unknown event kind, valid checksum
    damagedPayload { it[11] = 100 } // Event count inconsistent with document
    damagedPayload { bytes ->
        val stream = java.io.ByteArrayInputStream(bytes)
        val input = java.io.DataInputStream(stream)
        input.readInt(); input.readInt(); input.readInt(); input.readByte()
        input.readUTF(); input.readUTF(); input.readLong()
        val balanceOffset = bytes.size - stream.available()
        bytes[balanceOffset + 7] = (bytes[balanceOffset + 7].toInt() xor 1).toByte()
    } // Recorded balance disagrees with replay, valid checksum
    damagedPayload { bytes -> bytes[bytes.size - 9] = 2 } // Invalid timestamp marker on last event
    val overflow = BeanInventory(MemoryStorage())
    overflow.addBatch("max", batch().copy(initialMg = Long.MAX_VALUE))
    rejects { overflow.adjust("overflow", "batch", 1, "Correction") }
    check(overflow.batches().single().balanceMg == Long.MAX_VALUE)
    println("Inventory checks passed: persistence, timestamps, v1 migration, idempotency, concurrency, adjustments, write failure, corruption, overflow")
}
