pluginManagement {
    val isGitHubActions = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
    repositories {
        if (isGitHubActions) {
            exclusiveContent {
                forRepository { google() }
                filter {
                    includeGroupByRegex("com\\.android.*")
                    includeGroupByRegex("androidx.*")
                    includeGroupByRegex("com\\.google\\.android\\..*")
                    includeGroupByRegex("com\\.google\\.testing.*")
                }
            }
            maven("https://maven-central.storage-download.googleapis.com/maven2")
            mavenCentral()
            gradlePluginPortal()
        } else {
            mavenCentral()
            google { content { includeGroupByRegex("com\\.android.*"); includeGroupByRegex("androidx.*"); includeGroupByRegex("com\\.google\\.testing.*") } }
            gradlePluginPortal()
        }
    }
    resolutionStrategy.eachPlugin {
        if (requested.id.id.startsWith("org.jetbrains.kotlin")) useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
        if (requested.id.id.startsWith("com.android.")) useModule("com.android.tools.build:gradle:${requested.version}")
    }
}
dependencyResolutionManagement {
    val isGitHubActions = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
    repositories {
        if (isGitHubActions) {
            exclusiveContent {
                forRepository { google() }
                filter {
                    includeGroupByRegex("com\\.android.*")
                    includeGroupByRegex("androidx.*")
                    includeGroupByRegex("com\\.google\\.android\\..*")
                    includeGroupByRegex("com\\.google\\.testing.*")
                }
            }
            maven("https://maven-central.storage-download.googleapis.com/maven2")
            mavenCentral()
            exclusiveContent {
                forRepository { maven("https://maven.cnb.cool/tencent-dem/release/-/packages/") }
                filter { includeGroup("com.tencent.tdem") }
            }
        } else {
            exclusiveContent {
                forRepository { maven("https://maven.cnb.cool/tencent-dem/release/-/packages/") }
                filter { includeGroup("com.tencent.tdem") }
            }
            mavenCentral()
            // Optional repository mirror for networks unable to reach dl.google.com.
            if (providers.gradleProperty("googleMirror").orNull == "aliyun") {
                maven("https://maven.aliyun.com/repository/google") { content { includeGroupByRegex("com\\.android.*"); includeGroupByRegex("androidx.*") } }
            }
            google()
        }
    }
}
rootProject.name = "openhoyi"
include(":protocol-core", ":device-session", ":bluetooth-android", ":trace-core", ":app", ":mobile")
include(":bean-core")
include(":label-printer-core")
include(":beanshelf-sync-sdk")
include(":open-mcp-core")
