plugins {
    alias(libs.plugins.aether.android.library)
    alias(libs.plugins.aether.android.hilt)
}

android {
    namespace = "com.aether.core.webrtc"
}

dependencies {
    implementation(projects.core.common)
    implementation(projects.core.proto)
    implementation(projects.core.network)
    implementation(projects.core.crypto)
    implementation(projects.core.database)

    // LiveKit bundles the prefixed native libwebrtc (livekit.org.webrtc.*) used for both SFU rooms and 1:1 P2P calls.
    api(libs.livekit.android)
    implementation(libs.vosk.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.kotlinx.collections.immutable)

    androidTestImplementation(libs.androidx.test.rules)
}
