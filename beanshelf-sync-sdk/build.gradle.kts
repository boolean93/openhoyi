import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.Deflater

plugins {
    id("com.android.library")
}

android {
    namespace = "com.openhoyi.sync"
    compileSdk = 35

    defaultConfig {
        minSdk = 21
    }

    buildFeatures {
        buildConfig = false
        resValues = false
    }

    androidResources {
        enable = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Strictly zero third-party runtime dependencies: only JDK 8 + Android API 21 framework.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.withType<JavaCompile>().configureEach {
    if (name.contains("Release")) {
        options.isDebug = false
    }
}

val exportStandaloneJar by tasks.registering {
    group = "build"
    description = "Exports pure Java 8 zero-dependency openhoyi-beanshelf-sync-sdk.jar for BeanShelf integration"
    dependsOn("compileReleaseJavaWithJavac")

    val classesDir = layout.buildDirectory.dir("intermediates/javac/release/compileReleaseJavaWithJavac/classes")
    val outJar = layout.buildDirectory.file("libs/openhoyi-beanshelf-sync-sdk.jar")
    inputs.dir(classesDir)
    outputs.file(outJar)

    doLast {
        val rootDir = classesDir.get().asFile
        val jarFile = outJar.get().asFile
        jarFile.parentFile.mkdirs()

        val classFiles = rootDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".class") }
            .map { it.relativeTo(rootDir).invariantSeparatorsPath to it }
            .filter { (rel, _) -> rel.startsWith("com/openhoyi/sync/") }
            .sortedBy { it.first }
            .toList()

        if (classFiles.isEmpty()) {
            throw GradleException("Standalone SDK jar contains no classes")
        }

        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            jos.setLevel(Deflater.BEST_COMPRESSION)
            // Use DOS-representable timestamp (1980-02-01) to stay reproducible without 18B extended-time extra fields per entry.
            val dosEpochMs = 318211200000L
            for ((relPath, file) in classFiles) {
                val entry = JarEntry(relPath).apply { time = dosEpochMs }
                jos.putNextEntry(entry)
                jos.write(file.readBytes())
                jos.closeEntry()
            }
        }

        val maxBytes = 80 * 1024L
        if (jarFile.length() >= maxBytes) {
            throw GradleException("Standalone SDK jar exceeds 80KB budget: ${jarFile.length()} bytes")
        }
        var classCount = 0
        JarFile(jarFile).use { jf ->
            val entries = jf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory || entry.name == "META-INF/MANIFEST.MF") continue
                if (!entry.name.startsWith("com/openhoyi/sync/") || !entry.name.endsWith(".class")) {
                    throw GradleException("Unexpected entry in standalone SDK jar: ${entry.name}")
                }
                jf.getInputStream(entry).use { input ->
                    val header = ByteArray(8)
                    val read = input.read(header)
                    if (read < 8 ||
                        (header[0].toInt() and 0xFF) != 0xCA ||
                        (header[1].toInt() and 0xFF) != 0xFE ||
                        (header[2].toInt() and 0xFF) != 0xBA ||
                        (header[3].toInt() and 0xFF) != 0xBE
                    ) {
                        throw GradleException("Invalid class file header: ${entry.name}")
                    }
                    val majorVersion = ((header[6].toInt() and 0xFF) shl 8) or (header[7].toInt() and 0xFF)
                    if (majorVersion > 52) {
                        throw GradleException("Class ${entry.name} targets bytecode major version $majorVersion (> 52 / Java 8)")
                    }
                }
                classCount++
            }
        }
        logger.lifecycle("Verified standalone SDK jar: ${jarFile.absolutePath} (${jarFile.length()} bytes, $classCount classes, Java 8 target)")
    }
}
