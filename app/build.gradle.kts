import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.FilterConfiguration
import java.net.URI

plugins {
    alias(libs.plugins.aether.android.application)
    alias(libs.plugins.aether.android.compose)
    alias(libs.plugins.aether.android.hilt)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.baselineprofile)
}

/*
 * Phase 191/194 release signing. The keystore never lives in the repository: CI decodes it from repository secrets
 * into a temporary file and exports AETHER_KEYSTORE_FILE, AETHER_KEYSTORE_PASSWORD, AETHER_KEY_ALIAS and
 * AETHER_KEY_PASSWORD. Without them (local builds, forks, pull requests) release falls back to the debug key so the
 * shrunk APK still installs for smoke tests; -Paether.requireReleaseSigning=true turns that fallback into an error.
 */
val releaseSigningEnv = listOf("AETHER_KEYSTORE_FILE", "AETHER_KEYSTORE_PASSWORD", "AETHER_KEY_ALIAS", "AETHER_KEY_PASSWORD")
    .associateWith { providers.environmentVariable(it).orNull?.takeIf(String::isNotBlank) }
val hasReleaseKeystore = releaseSigningEnv.values.all { it != null }
val requireReleaseSigning = providers.gradleProperty("aether.requireReleaseSigning").map(String::toBoolean).getOrElse(false)
if (requireReleaseSigning && !hasReleaseKeystore) {
    val missing = releaseSigningEnv.filterValues { it == null }.keys
    throw GradleException("aether.requireReleaseSigning=true but release signing variables are missing: $missing")
}

/*
 * Phase 192 — size. Only three ABIs ship (32-bit x86, MIPS and armeabi are dropped). The Play artifact is the App
 * Bundle, split by ABI and density; per-ABI APKs for sideloading are produced with -Paether.abiSplits=true
 * (AGP forbids combining ndk.abiFilters with APK ABI splits, so exactly one of the two is active).
 */
val abiVersionStride = 10
val shippedAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val abiSplits = providers.gradleProperty("aether.abiSplits").map(String::toBoolean).getOrElse(false)
if (abiSplits && gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }) {
    // The bundle task cannot consume multiple APK split outputs; App Bundles are split by Play/bundletool instead.
    throw GradleException("-Paether.abiSplits=true is for per-ABI APKs only; build the App Bundle without it")
}

/*
 * Phase 199 — release endpoints. Debug and the two benchmark build types talk to the local docker-compose stack
 * (gradle.properties: aether.apiUrl / aether.rpId, 10.0.2.2 being the emulator's host loopback). The `release`
 * variant never inherits those: it takes the deployment's public endpoint from -Paether.releaseApiUrl /
 * -Paether.releaseRpId (or AETHER_RELEASE_API_URL / AETHER_RELEASE_RP_ID), and checkReleaseEndpoints fails any
 * release build whose endpoint is missing, not HTTPS, or a loopback, private or .local address.
 */
fun releaseSetting(property: String, env: String): String =
    providers.gradleProperty(property).orElse(providers.environmentVariable(env)).getOrElse("").trim()
val releaseApiUrl = releaseSetting("aether.releaseApiUrl", "AETHER_RELEASE_API_URL")
val releaseRpId = releaseSetting("aether.releaseRpId", "AETHER_RELEASE_RP_ID")

/*
 * Push over Firebase Cloud Messaging needs the four public identifiers of the operator's Firebase project (Project
 * settings > Your apps): -Paether.firebaseProjectId, -Paether.firebaseAppId, -Paether.firebaseApiKey and
 * -Paether.firebaseSenderId, or AETHER_FIREBASE_PROJECT_ID and so on. Without them the app builds and uses UnifiedPush
 * or periodic checks. The gateway needs the project's service account (AETHER_FCM_CREDENTIALS), which never goes in here.
 */
val firebaseSettings = mapOf(
    "FIREBASE_PROJECT_ID" to releaseSetting("aether.firebaseProjectId", "AETHER_FIREBASE_PROJECT_ID"),
    "FIREBASE_APP_ID" to releaseSetting("aether.firebaseAppId", "AETHER_FIREBASE_APP_ID"),
    "FIREBASE_API_KEY" to releaseSetting("aether.firebaseApiKey", "AETHER_FIREBASE_API_KEY"),
    "FIREBASE_SENDER_ID" to releaseSetting("aether.firebaseSenderId", "AETHER_FIREBASE_SENDER_ID"),
)
if (firebaseSettings.values.any { it.isNotEmpty() } && firebaseSettings.values.any { it.isEmpty() }) {
    throw GradleException("incomplete Firebase settings, missing: ${firebaseSettings.filterValues { it.isEmpty() }.keys}")
}

fun isPublicHost(host: String): Boolean {
    val h = host.lowercase().trim('[', ']')
    if (h.isEmpty() || h == "localhost" || h.endsWith(".local") || h.endsWith(".localhost") || h == "::1") return false
    val octets = h.split('.').mapNotNull(String::toIntOrNull)
    if (octets.size == 4) {
        val (a, b) = octets
        val private = a == 10 || a == 127 || a == 0 || (a == 169 && b == 254) || (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) || (a == 100 && b in 64..127)
        if (private) return false
    }
    return !(h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:"))
}

fun releaseEndpointProblems(): List<String> = buildList {
    val uri = runCatching { URI(releaseApiUrl) }.getOrNull()
    when {
        releaseApiUrl.isEmpty() -> add("aether.releaseApiUrl / AETHER_RELEASE_API_URL is not set")
        uri?.scheme != "https" || uri.host.isNullOrEmpty() -> add("release API URL '$releaseApiUrl' is not an https URL")
        !isPublicHost(uri.host) -> add("release API URL '$releaseApiUrl' points at a loopback, private or .local host")
    }
    when {
        releaseRpId.isEmpty() -> add("aether.releaseRpId / AETHER_RELEASE_RP_ID is not set")
        releaseRpId.contains('/') || releaseRpId.contains(':') || !isPublicHost(releaseRpId) ->
            add("release relying-party id '$releaseRpId' must be a public host name")
    }
}

val checkReleaseEndpoints by tasks.registering {
    group = "verification"
    description = "Fails release builds that would ship a development or missing backend endpoint."
    val problems = releaseEndpointProblems()
    doLast {
        if (problems.isNotEmpty()) throw GradleException("Release endpoints invalid:\n - " + problems.joinToString("\n - "))
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseEndpoints) }

android {
    namespace = "com.aether.app"
    // Phase 199: lint the app together with every module it ships, so resources no module references are reported.
    lint { checkDependencies = true }
    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(releaseSigningEnv.getValue("AETHER_KEYSTORE_FILE")!!)
                storePassword = releaseSigningEnv.getValue("AETHER_KEYSTORE_PASSWORD")
                keyAlias = releaseSigningEnv.getValue("AETHER_KEY_ALIAS")
                keyPassword = releaseSigningEnv.getValue("AETHER_KEY_PASSWORD")
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }
    defaultConfig {
        applicationId = "com.aether.messenger"
        versionCode = 1
        versionName = "1.0.0-rc1"
        // Play rejects an upload whose version code it has already seen; the signed release job sets a rising one.
        providers.environmentVariable("AETHER_VERSION_CODE").orNull?.takeIf(String::isNotBlank)
            ?.let { versionCode = it.toInt() }

        // Development endpoints (the docker-compose stack via the emulator's host loopback 10.0.2.2). The release
        // variant replaces all three below with the checked public endpoint (see checkReleaseEndpoints).
        buildConfigField("String", "AETHER_API_URL", "\"${providers.gradleProperty("aether.apiUrl").get()}\"")
        buildConfigField("String", "AETHER_RP_ID", "\"${providers.gradleProperty("aether.rpId").get()}\"")
        // Verified App Links (Phase 179) live on the WebAuthn relying-party domain, which already serves assetlinks.json.
        manifestPlaceholders["appLinkHost"] = providers.gradleProperty("aether.rpId").get()
        buildConfigField("String", "AETHER_GIF_PROXY_URL", "\"${providers.gradleProperty("aether.gifProxyUrl").getOrElse("")}\"")
        val stealthBridges = releaseSetting("aether.stealthBridges", "AETHER_STEALTH_BRIDGES")
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        buildConfigField("String", "AETHER_STEALTH_BRIDGES", "\"$stealthBridges\"")
        // Set with -Paether.privacyPolicyUrl or AETHER_PRIVACY_POLICY_URL; Google Play requires the link inside the app.
        releaseSetting("aether.privacyPolicyUrl", "AETHER_PRIVACY_POLICY_URL")
            .takeIf { it.isNotEmpty() }
            ?.let { resValue("string", "aether_privacy_policy_url", it) }
        firebaseSettings.forEach { (name, value) -> buildConfigField("String", name, "\"$value\"") }
        if (!abiSplits) ndk { abiFilters += shippedAbis }
    }
    splits {
        abi {
            isEnable = abiSplits
            reset()
            include(*shippedAbis.toTypedArray())
            isUniversalApk = false
        }
    }
    // Native libraries (libwebrtc, Vosk, SQLCipher: ~26 MB per ABI) are stored compressed: the APK an arm64 phone
    // downloads over 2G stays under the 25 MB budget, at the cost of a one-time extraction on install.
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
    // Library translations beyond the five shipped languages (must match res/xml/locales_config.xml) are stripped.
    androidResources {
        localeFilters += listOf("en", "es", "ar", "hi", "fr")
    }
    // Phase 194: the APK signing block would otherwise carry an encrypted (randomised) dependency report, which
    // makes two builds of the same commit differ byte-for-byte. Play still receives it inside the App Bundle.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = true
    }
    bundle {
        abi { enableSplit = true }
        density { enableSplit = true }
        // The in-app language picker (phase 175) switches to any shipped language at runtime, so every language
        // must be installed with the base module.
        language { enableSplit = false }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    /*
     * Phase 181: the androidx.baselineprofile plugin adds two release-derived build types, nonMinifiedRelease (profile
     * generation) and benchmarkRelease (macrobenchmarks). Only those two get the benchmark fixture (a registered
     * account plus a deterministic chat corpus seeded by `am broadcast`); debug and release never contain it.
     */
    sourceSets {
        listOf("nonMinifiedRelease", "benchmarkRelease").forEach { name ->
            maybeCreate(name).apply {
                kotlin.srcDirs("src/benchmarkFixture/kotlin", "src/benchmarkCorpus/kotlin")
            }
        }
        // The plugin's build types have no unit-test variants, so the pure corpus planner is unit-tested with debug.
        getByName("testDebug").kotlin.srcDirs("src/benchmarkCorpus/kotlin", "src/testBenchmarkCorpus/kotlin")
    }
}

// Phase 181: baseline + startup profiles come from :benchmark (`./gradlew :app:generateBaselineProfile`, run in CI on
// an API 34 emulator) and are written to src/main/generated/baselineProfiles, which AGP compiles into every release.
baselineProfile {
    mergeIntoMain = true
    saveInSrc = true
    automaticGenerationDuringBuild = false
    dexLayoutOptimization = true
}

// The fixture's receiver is declared in an extra manifest that only the two benchmark build types merge.
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.buildConfigFields?.put(
            "AETHER_API_URL",
            BuildConfigField("String", "\"$releaseApiUrl\"", "release gateway (Phase 199)"),
        )
        variant.buildConfigFields?.put(
            "AETHER_RP_ID",
            BuildConfigField("String", "\"$releaseRpId\"", "release relying party (Phase 199)"),
        )
        variant.manifestPlaceholders.put("appLinkHost", releaseRpId)
    }
    onVariants { variant ->
        if (variant.buildType in setOf("nonMinifiedRelease", "benchmarkRelease")) {
            variant.sources.manifests.addStaticManifestFile("src/benchmarkFixture/AndroidManifest.xml")
        }
    }
}

// Per-ABI APKs get distinct version codes (base * 10 + ABI index) so they can coexist on a store or update server.
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters.firstOrNull { it.filterType == FilterConfiguration.FilterType.ABI }?.identifier
            val index = shippedAbis.indexOf(abi)
            val base = output.versionCode.orNull
            if (index >= 0 && base != null) output.versionCode.set(base * abiVersionStride + index + 1)
        }
    }
}

dependencies {
    implementation(projects.core.common)
    implementation(projects.core.proto)
    implementation(projects.core.designsystem)
    implementation(projects.core.database)
    implementation(projects.core.crypto)
    implementation(projects.core.network)
    implementation(projects.core.sync)
    implementation(projects.core.media)
    implementation(projects.core.webrtc)
    implementation(projects.feature.auth)
    implementation(projects.feature.home)
    implementation(projects.feature.chat)
    implementation(projects.feature.groups)
    implementation(projects.feature.calls)
    implementation(projects.feature.stories)
    implementation(projects.feature.settings)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.compose.material.iconsCore)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.startup)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.coil.compose)
    implementation(libs.playServices.cronet)
    implementation(libs.firebase.messaging)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.androidx.compose.ui.test.junit4.accessibility)
    implementation(libs.androidx.profileinstaller)
    baselineProfile(projects.benchmark)

    // Phase 185: leak detection in debug builds only; the release runtime classpath never sees LeakCanary.
    debugImplementation(libs.leakcanary)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.leakcanary.instrumentation)
    androidTestImplementation(libs.androidx.paging.compose)
}
