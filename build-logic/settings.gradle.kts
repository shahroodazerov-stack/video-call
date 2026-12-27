pluginManagement {
    repositories {
        google()
        // This build's own plugins (kotlin-dsl) come through here. Without the mirror the plugin portal redirects
        // them to Maven Central, which answers shared CI runners with 429 Too Many Requests.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        // Google's mirror of Maven Central, tried first: Central answers shared CI runners with 429 Too Many Requests.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
include(":convention")
