plugins {
    alias(libs.plugins.aether.android.library)
    alias(libs.plugins.aether.android.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.aether.core.network"
}

dependencies {
    implementation(projects.core.common)
    implementation(projects.core.proto)
    // Android: the AAR ships libzstd-jni for every ABI. JVM unit tests: the plain jar carries host natives.
    implementation("${libs.zstd.jni.get()}@aar")
    testImplementation(libs.zstd.jni)

    api(libs.okhttp)
    implementation(libs.okhttp.brotli)
    api(libs.cronet.api)
    implementation(libs.playServices.cronet)
    implementation(libs.kotlinx.coroutines.playServices)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.process)

    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
}
