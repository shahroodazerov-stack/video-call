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

// The Snowflake client (BSD-3-clause), a way into Tor where Tor itself is blocked. It is a program of its own that
// Tor starts, built from the source pinned in tools/snowflake; Android only lets an app run what is packaged among
// its native libraries, hence the name. Needs Go on the path.
val snowflakeSource = rootProject.layout.projectDirectory.dir("tools/snowflake")
val snowflakeDir = layout.buildDirectory.dir("snowflake")
val snowflakeTargets = mapOf(
    "arm64-v8a" to ("arm64" to "aarch64-linux-android"),
    "armeabi-v7a" to ("arm" to "armv7a-linux-androideabi"),
    "x86_64" to ("amd64" to "x86_64-linux-android"),
)
val minSdkLevel = libs.versions.minSdk.get()
// The Android Gradle plugin downloads an NDK only for its own native builds, so this one is fetched here if missing.
val ndkRelease = "28.2.13676358"
val sdk = androidComponents.sdkComponents.sdkDirectory
val ndk = sdk.map { it.dir("ndk/$ndkRelease") }
val installNdk = tasks.register<Exec>("installNdk") {
    val present = ndk.map { it.file("source.properties").asFile }
    onlyIf { !present.get().isFile }
    val manager = sdk.map { it.file("cmdline-tools/latest/bin/sdkmanager").asFile.path }
    commandLine("sdkmanager")
    doFirst { commandLine(manager.get(), "--install", "ndk;$ndkRelease") }
}
val buildSnowflake = snowflakeTargets.map { (abi, target) ->
    val (arch, triple) = target
    tasks.register<Exec>("buildSnowflake_$abi") {
        dependsOn(installNdk)
        val out = snowflakeDir.map { it.file("$abi/libsnowflake.so") }
        inputs.files(snowflakeSource.file("go.mod"), snowflakeSource.file("go.sum"))
        inputs.property("minSdk", minSdkLevel)
        outputs.file(out)
        workingDir(snowflakeSource)
        environment(mapOf("CGO_ENABLED" to "1", "GOOS" to "android", "GOARCH" to arch, "GOTOOLCHAIN" to "auto"))
        commandLine(
            "go", "build", "-mod=readonly", "-trimpath", "-buildvcs=false",
            "-ldflags=-s -w -buildid= -checklinkname=0", "-o", out.get().asFile.path,
            "gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake/v2/client",
        )
        val compilers = ndk.map { it.dir("toolchains/llvm/prebuilt") }
        doFirst {
            val host = compilers.get().asFile.listFiles()!!.single()
            environment("CC", host.resolve("bin/$triple$minSdkLevel-clang").path)
        }
    }
}
tasks.named("preBuild") { dependsOn(buildSnowflake) }

android {
    namespace = "org.torproject.jni"
    sourceSets.getByName("main").jniLibs.srcDir(torDir.map { it.dir("jni") })
    sourceSets.getByName("main").jniLibs.srcDir(snowflakeDir)
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
}

dependencies {
    torAar(variantOf(libs.tor.android) { artifactType("aar") })
    api(files(torDir.map { it.file("classes.jar") }).builtBy(unpackTor))
    implementation(libs.androidx.localbroadcastmanager)
}
