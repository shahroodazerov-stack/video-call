plugins {
    alias(libs.plugins.aether.android.library)
    alias(libs.plugins.aether.android.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.aether.core.network"
    val quinnDir = providers.gradleProperty("aether.h3NativeDir").orNull
    buildFeatures.buildConfig = true
    defaultConfig.buildConfigField("boolean", "QUINN_RELAY", (quinnDir != null).toString())
    val nativeWs = quinnDir != null && providers.gradleProperty("aether.nativeWs").orNull == "true"
    val adaptive = nativeWs && providers.gradleProperty("aether.adaptiveTls").orNull == "true"
    defaultConfig.buildConfigField("boolean", "ADAPTIVE_TLS", "false")
    buildTypes.getByName("debug").buildConfigField("boolean", "ADAPTIVE_TLS", adaptive.toString())
    defaultConfig.buildConfigField("boolean", "NATIVE_WS", "false")
    buildTypes.getByName("debug").buildConfigField("boolean", "NATIVE_WS", nativeWs.toString())
    if (quinnDir != null) sourceSets.getByName("main").jniLibs.srcDir(quinnDir)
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
