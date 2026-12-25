plugins {
    alias(libs.plugins.aether.android.feature)
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "com.aether.feature.calls"
}

dependencies {
    implementation(projects.core.webrtc)
    implementation(projects.core.database)
    implementation(projects.core.network)
    implementation(projects.core.sync)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.compose.material.iconsExtended)
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.common)

    testImplementation(libs.androidx.paging.testing)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit)
}

roborazzi {
    outputDir.set(file("src/test/snapshots"))
}
