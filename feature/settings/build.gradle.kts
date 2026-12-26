plugins {
    alias(libs.plugins.aether.android.feature)
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "com.aether.feature.settings"
}

dependencies {
    implementation(projects.core.database)
    implementation(projects.core.media)
    implementation(projects.core.crypto)
    implementation(projects.core.sync)
    implementation(projects.core.network)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material.iconsCore)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.playServices)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.zstd.jni)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit)
}

roborazzi {
    outputDir.set(file("src/test/snapshots"))
}
