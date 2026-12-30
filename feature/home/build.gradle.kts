plugins {
    alias(libs.plugins.aether.android.feature)
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "com.aether.feature.home"
}

dependencies {
    implementation(projects.core.database)
    implementation(projects.core.sync)
    implementation(projects.core.crypto)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)

    testImplementation(projects.core.proto)
    testImplementation(libs.androidx.sqlite.framework)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit)
    testImplementation(libs.androidx.compose.ui.test.junit4.accessibility)
}

roborazzi {
    outputDir.set(file("src/test/snapshots"))
}
