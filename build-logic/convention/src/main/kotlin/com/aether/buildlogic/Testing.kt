package com.aether.buildlogic

import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.withType
import java.time.Duration

/**
 * JUnit 5 (Jupiter) is the default test engine. The Vintage engine is also on the runtime classpath so
 * JUnit4-only runners (Robolectric, Compose UI tests, Roborazzi) execute through the same JUnit Platform.
 */
internal fun Project.configureJUnit5(android: Boolean) {
    dependencies {
        add("testImplementation", platform(libs.lib("junit5-bom")))
        add("testImplementation", libs.lib("junit5-api"))
        add("testImplementation", libs.lib("junit5-params"))
        add("testImplementation", libs.lib("kotlinx-coroutines-test"))
        add("testImplementation", libs.lib("turbine"))
        add("testImplementation", libs.lib("mockk"))
        add("testImplementation", libs.lib("junit4"))
        add("testRuntimeOnly", libs.lib("junit5-engine"))
        add("testRuntimeOnly", libs.lib("junit5-vintage"))
        add("testRuntimeOnly", libs.lib("junit-platform-launcher"))
        if (android) {
            add("testImplementation", libs.lib("robolectric"))
            add("testImplementation", libs.lib("androidx-test-core"))
            add("testImplementation", libs.lib("androidx-test-ext-junit"))
        }
    }
    val ci = System.getenv("CI") == "true"
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // A hung test fails its module's task instead of eating the whole CI job; on CI every test start is logged,
        // so the last "STARTED" line of a timed-out task names the test that hung.
        timeout.set(Duration.ofMinutes(TEST_TASK_TIMEOUT_MINUTES))
        testLogging {
            if (ci) events("started", "failed", "skipped") else events("failed", "skipped")
            exceptionFormat = TestExceptionFormat.FULL
            showStandardStreams = false
        }
    }
}

private const val TEST_TASK_TIMEOUT_MINUTES = 30L
