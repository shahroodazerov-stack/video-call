pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Google's mirror of Maven Central, tried first: Central answers shared CI runners with 429 Too Many Requests.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Google's mirror of Maven Central, tried first: Central answers shared CI runners with 429 Too Many Requests.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
        // LiveKit's audioswitch dependency is only published on JitPack.
        maven("https://jitpack.io") {
            content { includeGroup("com.github.davidliu") }
        }
    }
}

rootProject.name = "Aether"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

// 18 Gradle modules (Phase 003). Allowed dependency directions are enforced by :verifyModuleBoundaries.
include(":app")
include(":core:common")
include(":core:proto")
include(":core:designsystem")
include(":core:database")
include(":core:crypto")
include(":core:network")
include(":core:sync")
include(":core:media")
include(":core:webrtc")
include(":core:tor")
include(":feature:auth")
include(":feature:home")
include(":feature:chat")
include(":feature:groups")
include(":feature:calls")
include(":feature:stories")
include(":feature:settings")
include(":benchmark")
