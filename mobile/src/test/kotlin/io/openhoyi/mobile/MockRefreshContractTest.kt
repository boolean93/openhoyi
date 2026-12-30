package io.openhoyi.mobile

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MockRefreshContractTest {
    @Test
    fun mobileServiceExposesTypedInternalRefreshMockSnapshot() {
        val typedRef: (MobileService, Long) -> Unit = MobileService::refreshMockSnapshot
        assertNotNull(typedRef)

        val method = MobileService::class.java.declaredMethods.firstOrNull { candidate ->
            val name = candidate.name
            val matchesName = name == "refreshMockSnapshot" ||
                (name.startsWith("refreshMockSnapshot$") && !name.endsWith("\$default"))
            matchesName &&
                candidate.parameterTypes.contentEquals(arrayOf(java.lang.Long.TYPE)) &&
                candidate.returnType == Void.TYPE
        }
        assertNotNull(
            "MobileService must expose internal refreshMockSnapshot(long) for Mock instrumentation tests",
            method,
        )
    }

    @Test
    fun androidTestsDoNotReflectOnPrivateRefreshMock() {
        val androidTestRoot = listOf(
            File("src/androidTest/kotlin"),
            File("mobile/src/androidTest/kotlin"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expected mobile/src/androidTest/kotlin directory to exist", androidTestRoot)

        val kotlinFiles = requireNotNull(androidTestRoot)
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        assertTrue("Expected Kotlin instrumentation sources under $androidTestRoot", kotlinFiles.isNotEmpty())

        val forbiddenReflection = Regex("""get(?:Declared)?Method\s*\(\s*"refreshMock"""")
        val offenders = kotlinFiles.mapNotNull { file ->
            if (forbiddenReflection.containsMatchIn(file.readText())) file.name else null
        }
        assertTrue(
            "androidTest files must call MobileService.refreshMockSnapshot(...) directly instead of reflecting on private refreshMock: $offenders",
            offenders.isEmpty(),
        )

        val migratedChecks = listOf(
            "ShortcutDirectStartWindowChecks.kt",
            "LiveShortcutWindowChecks.kt",
            "MachineLeverRecipeWindowChecks.kt",
        )
        for (fileName in migratedChecks) {
            val file = kotlinFiles.firstOrNull { it.name == fileName }
            assertNotNull("Missing expected instrumentation check file: $fileName", file)
            assertTrue(
                "$fileName should call refreshMockSnapshot(...)",
                requireNotNull(file).readText().contains("refreshMockSnapshot("),
            )
        }
    }
}
