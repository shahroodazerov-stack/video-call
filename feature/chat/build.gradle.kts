plugins {
    alias(libs.plugins.aether.android.feature)
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "com.aether.feature.chat"
    // Fixtures (sample messages, recording commands, screen harness) shared by Robolectric and device tests.
    sourceSets {
        getByName("test").kotlin.srcDir("src/sharedTest/kotlin")
        getByName("androidTest").kotlin.srcDir("src/sharedTest/kotlin")
    }
}

dependencies {
    implementation(projects.core.database)
    implementation(projects.core.sync)
    implementation(projects.core.network)
    implementation(projects.core.crypto)
    implementation(projects.core.media)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.coil.compose)

    testImplementation(libs.androidx.paging.testing)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit)
}

roborazzi {
    outputDir.set(file("src/test/snapshots"))
}
