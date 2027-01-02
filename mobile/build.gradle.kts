import java.io.File as JavaIoFile
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey

plugins { id("com.android.application"); kotlin("android") }
// BEGIN VERBATIM DISTRIBUTION LOGIC: scope matches the former applied script.
run {

// Local developer defaults remain unchanged. Release requires explicit declarations.
val declaredCode = providers.gradleProperty("hoyiVersionCode").orNull
val declaredName = providers.gradleProperty("hoyiVersionName").orNull
val previousCode = providers.gradleProperty("hoyiPreviousVersionCode").orNull
val buildCode = declaredCode?.toIntOrNull() ?: if (declaredCode == null) 1 else 0
if (buildCode <= 0) throw GradleException("hoyiVersionCode must be a positive Android version code")
val buildName = declaredName ?: "0.1.0"
if (buildName.length > 64 || !buildName.matches(Regex("[0-9]+(?:\\.[0-9]+){1,3}(?:[-+][0-9A-Za-z.-]+)?"))) {
    throw GradleException("hoyiVersionName must be a version identifier")
}
extra["hoyiDistributionVersionCode"] = buildCode
extra["hoyiDistributionVersionName"] = buildName

val externalSigning = listOf("STORE_FILE", "STORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD", "CERT_SHA256")
    .associateWith { providers.environmentVariable("HOYI_RELEASE_$it").orNull }
val signingComplete = externalSigning.values.all { !it.isNullOrEmpty() }
extra["hoyiExternalSigning"] = externalSigning
extra["hoyiExternalSigningComplete"] = signingComplete

val verifyReleaseDistribution = tasks.register("verifyReleaseDistribution") {
    group = "verification"
    description = "Require declared increasing release version and verified external signing identity"
    // Validate on every invocation; no cached success for changed keys or environment.
    doLast {
        if (declaredCode == null || declaredName == null || previousCode == null) {
            throw GradleException("Release builds require explicit version properties")
        }
        val previous = previousCode.toIntOrNull()
        if (previous == null || previous < 0 || buildCode <= previous) {
            throw GradleException("Release version must be greater than the declared previous version")
        }
        if (!signingComplete) throw GradleException("Release signing configuration is incomplete")
        val suppliedFile = JavaIoFile(externalSigning.getValue("STORE_FILE")!!)
        if (!suppliedFile.isAbsolute) throw GradleException("Release signing key path must be absolute")
        val keyFile = suppliedFile.canonicalFile
        if (keyFile.toPath().startsWith(rootProject.projectDir.canonicalFile.toPath())) {
            throw GradleException("Release signing key must be outside the repository")
        }
        if (!keyFile.isFile) throw GradleException("Release signing key file is unavailable")
        val expected = externalSigning.getValue("CERT_SHA256")!!
        if (!expected.matches(Regex("[0-9a-fA-F]{64}"))) {
            throw GradleException("Release signing certificate must be a SHA256 hex digest")
        }
        val storePassword = externalSigning.getValue("STORE_PASSWORD")!!.toCharArray()
        val keyPassword = externalSigning.getValue("KEY_PASSWORD")!!.toCharArray()
        val actual = try {
            val store = KeyStore.getInstance(keyFile, storePassword)
            val alias = externalSigning.getValue("KEY_ALIAS")!!
            if (store.getKey(alias, keyPassword) !is PrivateKey) throw IllegalStateException()
            val certificate = store.getCertificate(alias) ?: throw IllegalStateException()
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } catch (_: Exception) {
            // Do not include provider exceptions, paths, aliases, or passwords in errors.
            throw GradleException("Release signing keystore cannot be opened")
        } finally {
            storePassword.fill('\u0000')
            keyPassword.fill('\u0000')
        }
        if (!actual.equals(expected, ignoreCase = true)) {
            throw GradleException("Release signing certificate does not match the expected identity")
        }
        logger.lifecycle("Release distribution configuration verified")
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(verifyReleaseDistribution)
}
}
// END VERBATIM DISTRIBUTION LOGIC
@Suppress("UNCHECKED_CAST")
val externalSigning = extra["hoyiExternalSigning"] as Map<String, String?>
val externalSigningComplete = extra["hoyiExternalSigningComplete"] as Boolean
val updateChecks = providers.gradleProperty("hoyiUpdateChecks").orNull?.let {
    when (it) { "true" -> true; "false" -> false; else -> throw GradleException("hoyiUpdateChecks must be true or false") }
} ?: false
// Candidate-only opt-in: do not change normal Mock, Debug or Release behavior.
val optimizeMock = providers.gradleProperty("hoyiOptimizeMock").orNull?.let {
    when (it) { "true" -> true; "false" -> false; else -> throw GradleException("hoyiOptimizeMock must be true or false") }
} ?: false
if (optimizeMock && updateChecks) throw GradleException("Optimized Mock cannot be used for update fixtures")
val mockOptimizationControl = providers.gradleProperty("hoyiMockOptimizationControl").orNull?.let {
    when (it) { "true" -> true; "false" -> false; else -> throw GradleException("hoyiMockOptimizationControl must be true or false") }
} ?: false
if (mockOptimizationControl && (optimizeMock || updateChecks)) {
    throw GradleException("Mock optimization control cannot be combined with optimization or update fixtures")
}
val bleV2DeliveryOverride = providers.gradleProperty("hoyiBleV2Delivery").orNull?.let {
    when (it) { "true" -> true; "false" -> false; else -> throw GradleException("hoyiBleV2Delivery must be true or false") }
}
val bleV2Delivery = bleV2DeliveryOverride ?: true
val bleSameIdQa = providers.gradleProperty("hoyiBleSameIdQa").orNull?.let {
    when (it) { "true" -> true; "false" -> false; else -> throw GradleException("hoyiBleSameIdQa must be true or false") }
} ?: false
if (bleSameIdQa && (bleV2DeliveryOverride != true || updateChecks || optimizeMock || mockOptimizationControl)) {
    throw GradleException("Same-ID BLE QA requires V2 and a plain standalone Mock build")
}
val bleV2SplitAdmissionOverride = providers.gradleProperty("hoyiBleV2SplitAdmission").orNull?.let {
    when (it) { "true" -> true; "false" -> false; else -> throw GradleException("hoyiBleV2SplitAdmission must be true or false") }
}
val bleV2SplitAdmission = bleV2SplitAdmissionOverride ?: bleV2Delivery
if (bleV2SplitAdmission && !bleV2Delivery) throw GradleException("Split admission requires BLE V2 delivery")
val realBleExistingId = providers.gradleProperty("hoyiRealBleExistingId").orNull?.let {
    when (it) { "true" -> true; "false" -> false; else -> throw GradleException("hoyiRealBleExistingId must be true or false") }
} ?: false
if (realBleExistingId && (updateChecks || optimizeMock || mockOptimizationControl || bleSameIdQa ||
    bleV2DeliveryOverride == true || bleV2SplitAdmissionOverride == true)) {
    throw GradleException("Real BLE on the existing ID requires its own isolated configuration")
}
if (realBleExistingId) {
    val code = extra["hoyiDistributionVersionCode"] as Int
    val name = extra["hoyiDistributionVersionName"] as String
    if (code < 170 || name != "0.2.0-blev2debug.$code") {
        throw GradleException("Real BLE on the existing ID requires an explicit Debug version code >=170 and a matching version name")
    }
}
val enableRumInDebug = providers.gradleProperty("enableRumInDebug").orNull?.let {
    when (it) { "true" -> true; "false" -> false; else -> throw GradleException("enableRumInDebug must be true or false") }
} ?: false
val rumProjectKey = providers.gradleProperty("rumProjectKey").orNull?.trim()
    ?.takeIf { it.isNotEmpty() } ?: "efcNGgRhLVyv"
val rumServerUrl = providers.gradleProperty("rumServerUrl").orNull?.trim()
    ?.takeIf { it.isNotEmpty() } ?: "https://dem.rumt-zh.com"
fun quoteBuildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
android {
    namespace = "io.openhoyi.mobile"
    compileSdk = 35
    testBuildType = if (updateChecks) "updateFixture" else "mock"
    defaultConfig {
        applicationId = "io.openhoyi.mobile"
        buildConfigField("boolean", "MANUAL_REAL_BLE_EXISTING_ID", "false")
        buildConfigField("boolean", "BLE_V2_DELIVERY", bleV2Delivery.toString())
        buildConfigField("boolean", "BLE_SAME_ID_QA", "false")
        buildConfigField("boolean", "BLE_V2_SPLIT_ADMISSION", bleV2SplitAdmission.toString())
        buildConfigField("boolean", "RUM_FORCE_ENABLE_DEBUG", enableRumInDebug.toString())
        buildConfigField("String", "RUM_PROJECT_KEY", quoteBuildConfigString(rumProjectKey))
        buildConfigField("String", "RUM_SERVER_URL", quoteBuildConfigString(rumServerUrl))
        minSdk = 26
        targetSdk = 35
        // Filter transitive AndroidX locales as well as application translations.
        resourceConfigurations += listOf("zh", "en")
        versionCode = extra["hoyiDistributionVersionCode"] as Int
        versionName = extra["hoyiDistributionVersionName"] as String
        testInstrumentationRunner = if (updateChecks) "io.openhoyi.mobile.UpdateAcceptanceInstrumentation" else "io.openhoyi.mobile.BrewAudioInstrumentation"
    }
    buildFeatures { buildConfig = true }
    if (externalSigningComplete) {
        signingConfigs.create("externalRelease") {
            storeFile = file(externalSigning.getValue("STORE_FILE")!!)
            storePassword = externalSigning.getValue("STORE_PASSWORD")
            keyAlias = externalSigning.getValue("KEY_ALIAS")
            keyPassword = externalSigning.getValue("KEY_PASSWORD")
        }
    }
    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "MOCK_MODE", "false")
        }
        getByName("release") {
            buildConfigField("boolean", "MOCK_MODE", "false")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-release.pro")
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
            if (externalSigningComplete) signingConfig = signingConfigs.getByName("externalRelease")
        }
        if (realBleExistingId) create("realBleExistingId") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".mock"
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "MANUAL_REAL_BLE_EXISTING_ID", "true")
            buildConfigField("boolean", "MOCK_MODE", "false")
            buildConfigField("boolean", "BLE_V2_DELIVERY", "true")
            buildConfigField("boolean", "BLE_V2_SPLIT_ADMISSION", "true")
            buildConfigField("boolean", "BLE_SAME_ID_QA", "false")
        }
        create("mock") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".mock"
            buildConfigField("boolean", "BLE_V2_DELIVERY", "false")
            buildConfigField("boolean", "BLE_SAME_ID_QA", bleSameIdQa.toString())
            buildConfigField("boolean", "BLE_V2_SPLIT_ADMISSION", "false")
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "MOCK_MODE", "true")
            if (mockOptimizationControl) {
                // Same non-debuggable baseline as the optimized candidate.
                isDebuggable = false
                isMinifyEnabled = false
                isShrinkResources = false
            }
            if (optimizeMock) {
                // R8 debug mode limits optimizations. Keep Mock behavior/signing,
                // but build this explicit candidate in non-debuggable mode.
                isDebuggable = false
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-mock-optimize.pro")
            }
        }
    }
    if (updateChecks) {
        buildTypes.create("updateFixture") {
            initWith(buildTypes.getByName("mock"))
            applicationIdSuffix = ".updatefixture"
            matchingFallbacks += listOf("mock", "debug")
        }
        sourceSets.getByName("updateFixture") {
            java.srcDir("src/mock/kotlin")
            res.srcDir("src/mock/res")
        }
        sourceSets.getByName("androidTest") {
            manifest.srcFile("src/updateFixtureTest/AndroidManifest.xml")
            java.setSrcDirs(listOf("src/updateFixtureTest/kotlin"))
        }
    }
    if (bleSameIdQa) {
        sourceSets.getByName("mock").java.srcDir("src/bleSameIdQa/kotlin")
    } else {
        sourceSets.getByName("mock").java.srcDir("src/bleSameIdQaStub/kotlin")
    }
    sourceSets.getByName("debug").java.srcDir("src/bleSameIdQaStub/kotlin")
    sourceSets.getByName("release").java.srcDir("src/bleSameIdQaStub/kotlin")
    if (realBleExistingId) sourceSets.getByName("realBleExistingId").java.srcDir("src/bleSameIdQaStub/kotlin")
    if (updateChecks) sourceSets.getByName("updateFixture").java.srcDir("src/bleSameIdQaStub/kotlin")
    sourceSets.getByName("debug").java.srcDir("src/firmwareVmStub/kotlin")
    sourceSets.getByName("release").java.srcDir("src/firmwareVmStub/kotlin")
    if (realBleExistingId) sourceSets.getByName("realBleExistingId").java.srcDir("src/firmwareVmStub/kotlin")
    sourceSets.getByName("test").java.srcDir("src/compatTest/kotlin")
    sourceSets.getByName("androidTest").java.srcDir("src/compatTest/kotlin")
    packaging {
        resources {
            excludes += setOf(
                "org/fusesource/jansi/**",
                "META-INF/native-image/**",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "META-INF/*.version",
            )
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
configurations.configureEach {
    exclude(group = "org.slf4j", module = "slf4j-simple")
    exclude(group = "ai.koog", module = "prompt-executor-deepseek-client-android")
}
dependencies {
    implementation("ai.koog:agents-core:1.3.0")
    // The Android 1.3.0-beta publication invokes List.removeLast (API35) in its merge path.
    // Use the official same-version JVM client as one closed module; keep shared dependencies Android-native.
    implementation("ai.koog:prompt-executor-deepseek-client-jvm:1.3.0-beta") { isTransitive = false }
    implementation("ai.koog:prompt-executor-openai-client-base:1.3.0")
    implementation("io.github.oshai:kotlin-logging:8.0.01")
    implementation("org.slf4j:slf4j-nop:2.0.17")
    implementation("androidx.fragment:fragment:1.8.6")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation(project(":bean-core"))
    implementation(project(":beanshelf-sync-sdk"))
    implementation(project(":open-mcp-core"))
    implementation(project(":bluetooth-android"))
    implementation(project(":label-printer-core"))
    implementation(project(":trace-core"))
    implementation("com.android.tools.build:apksig:8.10.0")
    implementation("io.nayuki:qrcodegen:1.8.0")
    implementation("io.github.zxing-cpp:android:3.0.2")
    implementation("androidx.camera:camera-core:1.5.2")
    implementation("androidx.camera:camera-camera2:1.5.2")
    implementation("androidx.camera:camera-lifecycle:1.5.2")
    implementation("com.tencent.tdem:tdem:0.1.24")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// JVM presentation tests read these staged catalogs/default templates directly from disk.
// Register them so changes cannot reuse an old passing Test result.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.files(rootProject.fileTree("localization") {
        include("catalog/*.json", "drafts/**/*.json")
    }).withPropertyName("languageCatalogs")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    inputs.files(fileTree("src/main/res") { include("values-*/strings.xml") })
        .withPropertyName("translatedStringTemplates")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    inputs.file(file("src/main/res/values/strings.xml"))
        .withPropertyName("defaultStringTemplates")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
}

// Direct asset/provenance readers must not reuse stale passing JVM results.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.files(fileTree("src/main/assets/brew-feedback"))
        .withPropertyName("brewFeedbackAssets")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("docs/evidence/local-brew-audio-assets.json"))
        .withPropertyName("brewFeedbackProvenance")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
}

// Exercise the actual runtime APK-signature verifier using tiny, locally generated signed bytes.
// Fixture keys are generated outside the repository and destroyed before this task returns.
val updateApkFixtureDirectory = layout.buildDirectory.dir("update-apk-fixtures")
val prepareUpdateApkFixtures = tasks.register<Exec>("prepareUpdateApkFixtures") {
    inputs.file(rootProject.file("scripts/prepare_update_apk_fixtures.py"))
    outputs.dir(updateApkFixtureDirectory)
    commandLine("python3", rootProject.file("scripts/prepare_update_apk_fixtures.py").absolutePath,
        "--sdk", android.sdkDirectory.absolutePath, "--output", updateApkFixtureDirectory.get().asFile.absolutePath)
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(prepareUpdateApkFixtures)
    systemProperty("hoyi.update.fixture.dir", updateApkFixtureDirectory.get().asFile.absolutePath)
}

if (updateChecks) {
    android.sourceSets.getByName("updateFixture").assets.srcDir(updateApkFixtureDirectory)
    tasks.matching { it.name == "mergeUpdateFixtureAssets" }.configureEach { dependsOn(prepareUpdateApkFixtures) }
}
if (updateChecks) {
    kotlin.sourceSets.getByName("androidTest").kotlin.setSrcDirs(listOf("src/updateFixtureTest/kotlin"))
}

// Source guards read text/XML, not only bytecode. Comments/resources must invalidate cached results too.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.files(fileTree("src/main/kotlin") { include("**/*.kt") })
        .withPropertyName("appTypographySourceGuard").withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    inputs.files(file("src/main/AndroidManifest.xml"), fileTree("src/main/res") { include("**/*.xml") })
        .withPropertyName("appTypographyResourceGuard").withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
}

// Prompt fixtures/text changes must invalidate their real-parser JVM contract checks.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.files(rootProject.fileTree("docs/curve-import"))
        .withPropertyName("curveImportPromptContract")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    systemProperty("hoyi.curve.prompt.dir", rootProject.file("docs/curve-import").absolutePath)
}
