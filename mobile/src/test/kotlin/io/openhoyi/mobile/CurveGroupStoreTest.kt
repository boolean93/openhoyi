package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class CurveGroupStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class MemoryStorage(
        var raw: String? = null,
        var failWrites: Boolean = false,
        var failDeletes: Boolean = false,
    ) : CurveGroupStore.Storage {
        var writeCount = 0
        var deleteCount = 0

        override fun read(): String? = raw

        override fun write(value: String) {
            if (failWrites) error("Disk full")
            writeCount++
            raw = value
        }

        override fun delete() {
            if (failDeletes) error("Delete failed")
            deleteCount++
            raw = null
        }
    }

    @Test
    fun lazyPersistenceDoesNotWriteWhenEmptyAndDeletesFileWhenLastGroupRemoved() {
        val file = tempFolder.root.toPath().resolve(CurveGroupStore.FILE_NAME)
        val store = CurveGroupStore(CurveGroupStore.fileStorage(file), clock = { 1_000L })

        assertFalse(Files.exists(file))
        assertFalse(store.hasGroups())
        assertEquals(0, store.groupCount())
        assertEquals(0L, store.revision)

        val g1 = store.createGroup("早八奶咖")
        assertTrue(Files.exists(file))
        assertEquals(1L, store.revision)

        val g2 = store.createGroup("浅烘手冲")
        assertTrue(Files.exists(file))
        assertEquals(2L, store.revision)

        assertTrue(store.deleteGroup(g1.id))
        assertTrue(Files.exists(file))
        assertEquals(3L, store.revision)

        assertTrue(store.deleteGroup(g2.id))
        assertFalse("File must be deleted once 0 groups remain", Files.exists(file))
        assertFalse(store.hasGroups())
        assertEquals(4L, store.revision)

        // Deleting a non-existent group is a no-op.
        assertFalse(store.deleteGroup(g2.id))
        assertEquals(4L, store.revision)
    }

    @Test
    fun crudAndNameValidationEnforceTrimLengthAndCaseInsensitiveUniqueness() {
        var now = 10_000L
        val storage = MemoryStorage()
        val store = CurveGroupStore(storage, clock = { now })

        val g1 = store.createGroup("  Morning Espresso  ")
        assertTrue(CurveGroupStore.isValidGroupId(g1.id))
        assertEquals("Morning Espresso", g1.name)
        assertEquals(10_000L, g1.createdAtMs)
        assertEquals(10_000L, g1.updatedAtMs)

        // Blank / whitespace-only / control-only names rejected.
        for (bad in listOf("", "   ", "\t\n\r", "\u0007")) {
            val ex = assertThrows(CurveGroupStore.ValidationException::class.java) {
                store.createGroup(bad)
            }
            assertEquals(CurveGroupStore.ErrorReason.EMPTY_NAME, ex.reason)
        }

        // Exact 20 code points allowed (including surrogate-pair emoji); 21 rejected.
        val exactly20 = "☕".repeat(20)
        val gEmoji = store.createGroup(exactly20)
        assertEquals(exactly20, gEmoji.name)

        val emojiSurrogate20 = "\uD83D\uDD25".repeat(20)
        val gFire = store.createGroup(emojiSurrogate20)
        assertEquals(emojiSurrogate20, gFire.name)

        val tooLong = assertThrows(CurveGroupStore.ValidationException::class.java) {
            store.createGroup("a".repeat(21))
        }
        assertEquals(CurveGroupStore.ErrorReason.NAME_TOO_LONG, tooLong.reason)

        // Case-insensitive duplicate rejected on create.
        val dupCreate = assertThrows(CurveGroupStore.ValidationException::class.java) {
            store.createGroup("  morning espresso ")
        }
        assertEquals(CurveGroupStore.ErrorReason.DUPLICATE_NAME, dupCreate.reason)

        // Rename self with exact same name is a no-op (no write, no revision bump).
        val revBeforeNoop = store.revision
        val writesBeforeNoop = storage.writeCount
        val same = store.renameGroup(g1.id, "  Morning Espresso ")
        assertEquals(g1, same)
        assertEquals(revBeforeNoop, store.revision)
        assertEquals(writesBeforeNoop, storage.writeCount)

        // Rename self changing only case is allowed.
        now = 20_000L
        val recased = store.renameGroup(g1.id, "morning espresso")
        assertEquals("morning espresso", recased.name)
        assertEquals(10_000L, recased.createdAtMs)
        assertEquals(20_000L, recased.updatedAtMs)
        assertEquals(revBeforeNoop + 1, store.revision)

        // Rename to another group's name (case-insensitive) is rejected.
        val g2 = store.createGroup("Pour Over")
        val dupRename = assertThrows(CurveGroupStore.ValidationException::class.java) {
            store.renameGroup(g2.id, "MORNING ESPRESSO")
        }
        assertEquals(CurveGroupStore.ErrorReason.DUPLICATE_NAME, dupRename.reason)

        // Rename missing group fails with GROUP_NOT_FOUND.
        val missing = assertThrows(CurveGroupStore.ValidationException::class.java) {
            store.renameGroup(CurveGroupStore.newGroupId(), "Valid")
        }
        assertEquals(CurveGroupStore.ErrorReason.GROUP_NOT_FOUND, missing.reason)
    }

    @Test
    fun enforcesMaxGroupsLimitOfThirty() {
        val storage = MemoryStorage()
        val store = CurveGroupStore(storage)

        val created = (1..CurveGroupStore.MAX_GROUPS).map { idx ->
            store.createGroup("分组 $idx")
        }
        assertEquals(30, store.groupCount())

        val overflow = assertThrows(CurveGroupStore.ValidationException::class.java) {
            store.createGroup("分组 31")
        }
        assertEquals(CurveGroupStore.ErrorReason.MAX_GROUPS_REACHED, overflow.reason)

        // Deleting one frees a slot.
        assertTrue(store.deleteGroup(created.first().id))
        val replacement = store.createGroup("分组 31")
        assertEquals("分组 31", replacement.name)
        assertEquals(30, store.groupCount())
    }

    @Test
    fun supportsMultiMembershipAcrossAllCurveIdTypesAndPreservesOrderOnSetGroups() {
        var now = 1_000L
        val storage = MemoryStorage()
        val store = CurveGroupStore(storage, clock = { now })

        val factoryId = "factory-v3-001"
        val advPresetId = AdvancedCurveCatalog.ID_CLASSIC_9_TO_6
        val draftId = CustomCurveDocument.newId()
        val seqPresetId = "seq-preset-light-five-pour"
        val userSeqId = CurveSequenceDocument.newId()

        val gMorning = store.createGroup("早八奶咖", listOf(factoryId, draftId))
        val gLight = store.createGroup("浅烘实验", listOf(advPresetId, factoryId, seqPresetId))
        val gGuest = store.createGroup("待客常用")

        // Multi-membership query preserves group display order.
        assertEquals(listOf(gMorning.id, gLight.id), store.groupsForCurve(factoryId).map { it.id })
        assertEquals(setOf(gMorning.id, gLight.id), store.groupIdsForCurve(factoryId))
        assertEquals(listOf("早八奶咖", "浅烘实验"), store.groupNamesForCurve(factoryId))

        // Add user sequence and built-in advanced preset via batch add.
        store.addCurvesToGroup(gMorning.id, listOf(draftId, userSeqId, advPresetId, userSeqId))
        assertEquals(
            listOf(factoryId, draftId, userSeqId, advPresetId),
            store.findGroup(gMorning.id)!!.curveIds,
        )

        // setGroupsForCurve keeps existing position in unchanged groups, appends to newly added groups, removes from deselected groups.
        now = 5_000L
        val revBefore = store.revision
        assertTrue(store.setGroupsForCurve(factoryId, setOf(gLight.id, gGuest.id)))
        assertEquals(revBefore + 1, store.revision)

        assertEquals(listOf(draftId, userSeqId, advPresetId), store.findGroup(gMorning.id)!!.curveIds)
        // factoryId remained at index 1 in gLight, and gLight.updatedAtMs stayed untouched (1_000L).
        val lightAfter = store.findGroup(gLight.id)!!
        assertEquals(listOf(advPresetId, factoryId, seqPresetId), lightAfter.curveIds)
        assertEquals(1_000L, lightAfter.updatedAtMs)
        // Appended to gGuest with updated timestamp.
        val guestAfter = store.findGroup(gGuest.id)!!
        assertEquals(listOf(factoryId), guestAfter.curveIds)
        assertEquals(5_000L, guestAfter.updatedAtMs)

        // Identical setGroupsForCurve is a no-op.
        val writesBefore = storage.writeCount
        assertFalse(store.setGroupsForCurve(factoryId, setOf(gLight.id, gGuest.id)))
        assertEquals(writesBefore, storage.writeCount)
        assertEquals(revBefore + 1, store.revision)
    }

    @Test
    fun batchAddRemoveAndGroupReorderWorkAndValidateInputs() {
        val storage = MemoryStorage()
        val store = CurveGroupStore(storage)

        val g1 = store.createGroup("A组")
        val g2 = store.createGroup("B组")
        val g3 = store.createGroup("C组")

        // Batch add deduplicates and preserves order.
        store.addCurvesToGroup(g1.id, listOf("factory-v3-001", "factory-v3-002", "factory-v3-001", "factory-v3-003"))
        assertEquals(listOf("factory-v3-001", "factory-v3-002", "factory-v3-003"), store.findGroup(g1.id)!!.curveIds)

        // Adding only already-present IDs is a no-op.
        val revNoopAdd = store.revision
        store.addCurvesToGroup(g1.id, listOf("factory-v3-002"))
        assertEquals(revNoopAdd, store.revision)

        // Batch remove preserves relative order of remaining curves.
        store.removeCurvesFromGroup(g1.id, listOf("factory-v3-002", "factory-v3-999"))
        assertEquals(listOf("factory-v3-001", "factory-v3-003"), store.findGroup(g1.id)!!.curveIds)

        // Removing non-members is a no-op.
        val revNoopRemove = store.revision
        store.removeCurvesFromGroup(g1.id, listOf("factory-v3-999"))
        assertEquals(revNoopRemove, store.revision)

        // Group reorder.
        val reordered = store.reorderGroups(listOf(g3.id, g1.id, g2.id))
        assertEquals(listOf(g3.id, g1.id, g2.id), reordered.map { it.id })

        // Same order is a no-op.
        val revSameOrder = store.revision
        store.reorderGroups(listOf(g3.id, g1.id, g2.id))
        assertEquals(revSameOrder, store.revision)

        // Invalid permutations rejected.
        assertEquals(
            CurveGroupStore.ErrorReason.INVALID_GROUP_ORDER,
            assertThrows(CurveGroupStore.ValidationException::class.java) {
                store.reorderGroups(listOf(g1.id, g2.id))
            }.reason,
        )
        assertEquals(
            CurveGroupStore.ErrorReason.INVALID_GROUP_ORDER,
            assertThrows(CurveGroupStore.ValidationException::class.java) {
                store.reorderGroups(listOf(g1.id, g1.id, g2.id))
            }.reason,
        )
        assertEquals(
            CurveGroupStore.ErrorReason.INVALID_CURVE_ID,
            assertThrows(CurveGroupStore.ValidationException::class.java) {
                store.addCurvesToGroup(g1.id, listOf("bad id with spaces"))
            }.reason,
        )
    }

    @Test
    fun lazyFilteringAndInGroupDragReorderPreserveSoftDeletedCurveForSixSecondUndo() {
        val storage = MemoryStorage()
        val store = CurveGroupStore(storage)

        val cA = "factory-v3-001"
        val cSoftDeleted = CustomCurveDocument.newId()
        val cC = "factory-v3-002"
        val cD = "adv-preset-blooming"

        val group = store.createGroup("主力意式", listOf(cA, cSoftDeleted, cC, cD))

        // Simulate cSoftDeleted archived during 6-second Undo window.
        val liveIdsWithoutDeleted = setOf(cA, cC, cD)
        assertEquals(listOf(cA, cC, cD), store.visibleCurveIds(group.id, liveIdsWithoutDeleted))
        assertEquals(3, store.visibleCount(group.id, liveIdsWithoutDeleted))
        // Stored list must NOT have been mutated by reading.
        assertEquals(listOf(cA, cSoftDeleted, cC, cD), store.findGroup(group.id)!!.curveIds)

        // User drags cD to the top among visible items: [cD, cA, cC].
        store.reorderCurvesInGroup(group.id, listOf(cD, cA, cC))
        // Visible order reflects drag exactly.
        assertEquals(listOf(cD, cA, cC), store.visibleCurveIds(group.id, liveIdsWithoutDeleted))
        // Hidden soft-deleted ID remains anchored at index 1!
        assertEquals(listOf(cD, cSoftDeleted, cA, cC), store.findGroup(group.id)!!.curveIds)

        // User clicks Undo within 6 seconds: cSoftDeleted becomes live again and reappears at index 1.
        val liveIdsAfterUndo = setOf(cA, cSoftDeleted, cC, cD)
        assertEquals(listOf(cD, cSoftDeleted, cA, cC), store.visibleCurveIds(group.id, liveIdsAfterUndo))
        assertEquals(4, store.visibleCount(group.id, liveIdsAfterUndo))

        // Full reorder works cleanly too.
        store.reorderCurvesInGroup(group.id, listOf(cC, cA, cD, cSoftDeleted))
        assertEquals(listOf(cC, cA, cD, cSoftDeleted), store.findGroup(group.id)!!.curveIds)

        // Rejects unknown or duplicate curve IDs during reorder.
        assertEquals(
            CurveGroupStore.ErrorReason.INVALID_CURVE_ORDER,
            assertThrows(CurveGroupStore.ValidationException::class.java) {
                store.reorderCurvesInGroup(group.id, listOf(cC, "factory-v3-099"))
            }.reason,
        )
        assertEquals(
            CurveGroupStore.ErrorReason.INVALID_CURVE_ORDER,
            assertThrows(CurveGroupStore.ValidationException::class.java) {
                store.reorderCurvesInGroup(group.id, listOf(cC, cC))
            }.reason,
        )
    }

    @Test
    fun roundTripsAcrossRestartAndPreservesStateOnWriteFailure() {
        val file = tempFolder.root.toPath().resolve(CurveGroupStore.FILE_NAME)
        var now = 100_000L
        val store = CurveGroupStore(CurveGroupStore.fileStorage(file), clock = { now })

        val g1 = store.createGroup("日常意式", listOf("factory-v3-001", "adv-preset-classic-9to6"))
        now = 200_000L
        val g2 = store.createGroup("周末手冲", listOf("seq-preset-light-five-pour"))
        store.reorderGroups(listOf(g2.id, g1.id))

        val reopened = CurveGroupStore(CurveGroupStore.fileStorage(file))
        assertEquals(listOf(g2, g1), reopened.groups())
        assertEquals(0L, reopened.revision)

        // Write failure keeps in-memory state and revision intact.
        val failingStorage = MemoryStorage()
        val memStore = CurveGroupStore(failingStorage)
        val created = memStore.createGroup("测试组")
        val revBeforeFail = memStore.revision
        failingStorage.failWrites = true
        assertThrows(IllegalStateException::class.java) {
            memStore.renameGroup(created.id, "改名失败")
        }
        assertEquals("测试组", memStore.findGroup(created.id)!!.name)
        assertEquals(revBeforeFail, memStore.revision)

        // Delete failure when removing last group also keeps in-memory state intact.
        failingStorage.failDeletes = true
        assertThrows(IllegalStateException::class.java) {
            memStore.deleteGroup(created.id)
        }
        assertEquals(1, memStore.groupCount())
        assertEquals(revBeforeFail, memStore.revision)
    }

    @Test
    fun detectsChecksumTamperingAndSupportsSafeFallbackAndQuarantineRecovery() {
        val file = tempFolder.root.toPath().resolve(CurveGroupStore.FILE_NAME)
        val storage = CurveGroupStore.fileStorage(file)
        val store = CurveGroupStore(storage, clock = { 50_000L })
        store.createGroup("花果浅烘", listOf("factory-v3-051"))

        val originalRaw = file.toFile().readText(Charsets.UTF_8)
        val tamperedRaw = originalRaw.replace("花果浅烘", "深烘浓缩")
        file.toFile().writeText(tamperedRaw, Charsets.UTF_8)

        // Strict constructor fails closed and retains original damaged file untouched.
        assertThrows(IllegalStateException::class.java) {
            CurveGroupStore(storage)
        }
        assertEquals(tamperedRaw, file.toFile().readText(Charsets.UTF_8))

        // Read-only fallback returns EMPTY without touching disk.
        var readOnlyError: Throwable? = null
        val fallbackSnapshot = CurveGroupStore.readOnlySnapshot(storage) { readOnlyError = it }
        assertNotNull(readOnlyError)
        assertTrue(fallbackSnapshot.isEmpty)
        assertEquals(tamperedRaw, file.toFile().readText(Charsets.UTF_8))

        // openOrRecover quarantines the damaged file to a sibling .corrupt file and recovers cleanly.
        var quarantinedPath: java.nio.file.Path? = null
        var recoverError: Throwable? = null
        val recovered = CurveGroupStore.openOrRecover(file, clock = { 99_999L }) { path, err ->
            quarantinedPath = path
            recoverError = err
        }
        assertNotNull(recoverError)
        assertNotNull(quarantinedPath)
        assertTrue(Files.exists(quarantinedPath!!))
        assertEquals(tamperedRaw, quarantinedPath!!.toFile().readText(Charsets.UTF_8))
        assertFalse("Recovered empty store should stay lazily uncreated", Files.exists(file))
        assertTrue(recovered.groups().isEmpty())

        // Recovered store can create new groups normally.
        val fresh = recovered.createGroup("全新分组")
        assertEquals("全新分组", fresh.name)
        assertTrue(Files.exists(file))

        // Trailing garbage or unsupported schema is also rejected by strict constructor.
        val badSchemaStorage = MemoryStorage(raw = "{\"schema\":99,\"groups\":[],\"checksum\":\"00\"}")
        assertThrows(IllegalStateException::class.java) {
            CurveGroupStore(badSchemaStorage)
        }
        val missingGroup = recovered.findGroup("grp-00000000-0000-0000-0000-000000000000")
        assertNull(missingGroup)
    }
}
