plugins {
    alias(libs.plugins.aether.android.library)
    alias(libs.plugins.aether.android.compose)
    alias(libs.plugins.aether.android.hilt)
}

android {
    namespace = "com.aether.core.media"
    providers.gradleProperty("aether.codec2Dir").orNull?.let { directory ->
        val native = file(directory)
        val notices = native.resolveSibling("assets")
        require(notices.resolve("third-party/codec2/COPYING").isFile)
        require(notices.resolve("third-party/codec2/NOTICE.txt").isFile)
        listOf("debug", "release").forEach { variant ->
            sourceSets.getByName(variant).apply {
                jniLibs.srcDir(native)
                assets.srcDir(notices)
            }
        }
    }
}

dependencies {
    implementation(projects.core.common)
    implementation(projects.core.crypto)
    implementation(projects.core.network)
    implementation(projects.core.database)
    implementation(projects.core.designsystem)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(libs.media3.common)
    implementation(libs.media3.transformer)
    implementation(libs.media3.effect)
    implementation(libs.media3.datasource)
    implementation(libs.media3.exoplayer)

    api(libs.okhttp)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    implementation(libs.vosk.android)
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.video)
    implementation(libs.camerax.view)
    implementation(libs.camerax.extensions)
    implementation(libs.zxing.core)
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.lottie.compose)
    implementation(libs.mlkit.subjectSegmentation)
    implementation(libs.kotlinx.coroutines.playServices)
    ksp(libs.androidx.hilt.compiler)

    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.sqlite.framework)
    testImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.androidx.test.rules)
}
