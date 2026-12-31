// The Tor client (tor-android, Guardian Project). Its AAR declares minCompileSdk 37, which AGP 8.10 cannot compile
// against, and its code needs nothing that new: the classes and native libraries are taken out of it and packaged
// here, under its own package name. It must be Tor 0.4.9 or newer; the network refuses 0.4.8 since September 2026.
plugins {
    alias(libs.plugins.aether.android.library)
}

val torAar: Configuration by configurations.creating { isTransitive = false }
val torDir = layout.buildDirectory.dir("tor")
val unpackTor = tasks.register<Sync>("unpackTor") {
    from({ zipTree(torAar.singleFile) }) { include("classes.jar", "jni/**") }
    into(torDir)
}
tasks.named("preBuild") { dependsOn(unpackTor) }

android {
    namespace = "org.torproject.jni"
    sourceSets.getByName("main").jniLibs.srcDir(torDir.map { it.dir("jni") })
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
}

dependencies {
    torAar(variantOf(libs.tor.android) { artifactType("aar") })
    api(files(torDir.map { it.file("classes.jar") }).builtBy(unpackTor))
    implementation(libs.androidx.localbroadcastmanager)
}
