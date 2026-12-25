import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

buildscript {
    // The R8 bundled with this AGP gives two builds of one commit different output once baseline profiles are compiled
    // in: it orders and lists merged constructors differently from run to run, which breaks reproducible releases.
    dependencies { classpath(libs.r8) }
}

// Root build: plugin versions are declared once here (apply false) and consumed by modules/build-logic.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.protobuf) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.dependency.guard) apply false
    alias(libs.plugins.android.junit5) apply false
    alias(libs.plugins.kover)
}

/**
 * Module boundary guard (Phase 003). Enforces strict unidirectional dependencies:
 *  - :core:common and :core:proto depend on no Aether module except (proto → common).
 *  - :core:* may only depend on the core modules listed in [allowedCore].
 *  - :feature:* may depend on :core:* only — never on another feature or :app.
 *  - Only :app (and :benchmark via targetProjectPath) may depend on features.
 */
val allowedCore = mapOf(
    ":core:common" to emptySet(),
    ":core:proto" to setOf(":core:common"),
    ":core:designsystem" to setOf(":core:common"),
    ":core:database" to setOf(":core:common"),
    ":core:crypto" to setOf(":core:common"),
    ":core:network" to setOf(":core:common", ":core:proto"),
    ":core:sync" to setOf(":core:common", ":core:proto", ":core:database", ":core:network", ":core:crypto"),
    ":core:media" to setOf(":core:common", ":core:crypto", ":core:network", ":core:database", ":core:designsystem"),
    ":core:webrtc" to setOf(":core:common", ":core:proto", ":core:network", ":core:crypto", ":core:database"),
)

val verifyModuleBoundaries by tasks.registering {
    group = "verification"
    description = "Fails the build if any module violates the Aether module dependency rules."
    val edges = provider {
        subprojects.flatMap { p ->
            p.configurations
                .filter { it.name in setOf("api", "implementation", "compileOnly", "runtimeOnly") }
                .flatMap { c -> c.dependencies.withType<ProjectDependency>().map { p.path to it.path } }
        }
    }
    doLast {
        val violations = edges.get().mapNotNull { (from, to) ->
            when {
                from == ":app" || from == ":benchmark" -> null
                from.startsWith(":feature:") && (to.startsWith(":feature:") || to == ":app") -> "$from → $to (feature isolation)"
                from.startsWith(":feature:") -> null
                from.startsWith(":core:") && to !in allowedCore.getValue(from) -> "$from → $to (not an allowed core edge)"
                else -> null
            }
        }.distinct()
        check(violations.isEmpty()) { "Module boundary violations:\n" + violations.joinToString("\n") { "  - $it" } }
        logger.lifecycle("Module boundaries OK (${edges.get().size} project edges checked)")
    }
}

/*
 * Phase 194 — reproducible builds. Every JAR/ZIP the build produces (library class jars, AAR contents, source and
 * test archives) gets fixed timestamps and a stable entry order, so release artifacts depend only on the commit.
 * AGP already writes APK/AAB entries with fixed timestamps; scripts/verify_reproducible_build.sh checks the result.
 */
subprojects {
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}

/*
 * Phase 198 — line coverage of :core:* (definition of done: >= 85 %). Every core module contributes its host unit
 * tests (Android modules: the debug variant; JVM modules: jvm) to the merged `core` variant at the root:
 *   ./gradlew koverLogCore koverXmlReportCore koverHtmlReportCore koverVerifyCore
 * Generated code (Hilt/Dagger factories, Room *_Impl, protobuf messages, R/BuildConfig) is excluded.
 */
val coverageModules = listOf(
    ":core:common", ":core:proto", ":core:crypto", ":core:database", ":core:designsystem",
    ":core:network", ":core:sync", ":core:media", ":core:webrtc",
)
val coverageMinimumPercent = providers.gradleProperty("aether.coverageMinimum").map(String::toInt).getOrElse(85)

subprojects {
    if (path !in coverageModules) return@subprojects
    apply(plugin = "org.jetbrains.kotlinx.kover")
    val android = path !in setOf(":core:common", ":core:proto")
    extensions.configure<kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension> {
        currentProject {
            createVariant("core") { add(if (android) "debug" else "jvm") }
        }
    }
}

dependencies { coverageModules.forEach { kover(project(it)) } }

/**
 * Kover's report engine keeps process-wide state, so report and verification tasks that run at the same time can merge
 * wrong numbers (CI once verified 78.9 % while the merged log of the same run printed 86.9 %). They take turns.
 */
abstract class KoverReportLock : BuildService<BuildServiceParameters.None>

val koverReportLock = gradle.sharedServices.registerIfAbsent("koverReportLock", KoverReportLock::class) {
    maxParallelUsages.set(1)
}
val koverReportTask = Regex("^kover(Log|CachedVerify|Verify|XmlReport|HtmlReport|BinaryReport|PrintCoverage)")
allprojects {
    tasks.configureEach { if (koverReportTask.containsMatchIn(name)) usesService(koverReportLock) }
}

kover {
    currentProject { createVariant("core") {} }
    reports {
        filters {
            excludes {
                classes(
                    "*.BuildConfig", "*.R", "*.R$*", "*_Factory", "*_Factory$*", "*_MembersInjector", "*_HiltModules*",
                    "Hilt_*", "Dagger*", "*_Impl", "*_Impl$*", "*.di.*", "com.aether.core.proto.wire.*",
                    "*ComposableSingletons*",
                )
                annotatedBy("dagger.Module", "androidx.compose.ui.tooling.preview.Preview")
            }
        }
        verify {
            rule("core line coverage") {
                bound { minValue = coverageMinimumPercent }
            }
        }
    }
}
