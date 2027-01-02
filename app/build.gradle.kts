import java.security.MessageDigest
import java.io.File
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// App version with one decimal place. CI passes the next number (-PappVersion=1.1);
// local builds default to 1.0.
val appVersion = (findProperty("appVersion") as String?) ?: "1.0"
require(Regex("""\d+\.\d""").matches(appVersion)) { "appVersion must look like 1.0, got $appVersion" }
val appVersionCode = appVersion.split(".").let { (major, minor) -> major.toInt() * 10 + minor.toInt() }

android {
    namespace = "com.pixelcast.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.pixelcast.app"
        minSdk = 26
        targetSdk = 37
        // One decimal place: 1.0, 1.1 … 1.9, 2.0. versionCode 1.4 -> 14 (always goes up).
        versionName = appVersion + ((findProperty("appVersionSuffix") as String?) ?: "")
        // The speech library is native code: 32-bit x86 phones no longer exist.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        versionCode = (findProperty("appVersionCode") as String?)?.toIntOrNull() ?: appVersionCode
    }


    buildTypes {
        getByName("debug") { versionNameSuffix = "-debug" }
        getByName("release") {
            // R8 removes unused code (most of Compose) and resources: ~32 MB -> a few MB.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Left unsigned here: CI signs it with the private key (see .github/workflows/build.yml).
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    // The speech library is 10 MB for each kind of phone. Compressed, an update is a third of the
    // download, and the installed app is smaller too: Android unpacks only the one it needs.
    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Exact independently verified optional ARNE LAN artifact and Linux-only test fixture.
val networkCoreVersion = "0.1.0-exp-504f687a4a62"
val networkCoreChecksum = "298842d3409e41eabb88a9b21e39bf59fed641d81588f48f4f8a75f93d39d8ed"
val arneLanVersion = "0.1.0-exp-c4bc3bba1919"
val arneLanAarSha256 = "9d1a26b69d64b9d28d52b8d75e6a9c1be2017103bcea3142f2b18afd73e76e1d"
val arneLanHostSha256 = "4ea4bde86a8f27167375e42f8b8abb29651fe844fdd57d261a3c6f2ed838205b"
val arneLanHostFixture = configurations.create("arneLanHostFixture") {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
}
// Exact independently verified shared dashboard theme artifact.
val themeVersion = "0.1.0-exp-bbf520932885"
val themeAarSha256 = "dcb9757972cdc9c35683446157456371b9269a3ceb307e1c4f830e2b3878b812"
configurations.configureEach {
    resolutionStrategy.force("dev.n2k02:theme:$themeVersion")
    // Only updater traffic uses the regular engine; LAN remains a separate pinned Rust AAR.
    resolutionStrategy.dependencySubstitution {
        substitute(module("dev.n2k02:networkcore:$networkCoreVersion"))
            .using(module("dev.n2k02:networkcore-updater:$networkCoreVersion"))
    }
}

dependencies {
    // Material 3 Expressive (MaterialExpressiveTheme, expressive shapes/motion/components)
    implementation("androidx.compose.material3:material3:1.6.0-alpha03")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.13.1")
    // In-app updates (AppUpdater)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Recognizes speech on the phone, for subtitles (Apache 2.0)
    implementation("com.alphacephei:vosk-android:0.3.75")
}

 // Opt-in compile-only shared library evaluation; no production runtime cutover.
dependencies {
    implementation("dev.n2k02:theme:$themeVersion") { version { strictly(themeVersion) } }
    implementation("dev.n2k02:updater:0.1.0-exp-3de2e7f2c331") { version { strictly("0.1.0-exp-3de2e7f2c331") } }
    implementation("dev.n2k02:networkcore-lan:$arneLanVersion")
    add(arneLanHostFixture.name, "dev.n2k02:networkcore-lan-host-linux-x86_64:$arneLanVersion@jar")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213") // Android's own is only a stub in unit tests
}

 
// Shared updater compatibility contract: every Android build must use a pinned
// dev.n2k02:updater version >= 0.1.19, or the exact owner-approved experimental artifact below.
val verifySharedUpdaterVersion = tasks.register("verifySharedUpdaterVersion") {
    group = "verification"
    description = "Reject missing, dynamic, or outdated shared Android updater dependencies"
    doLast {
        val updaterDependencies = configurations
            .filter { it.name == "implementation" || it.name == "api" || it.name.endsWith("Implementation") }
            .flatMap { it.dependencies }
            .filter { it.group == "dev.n2k02" && it.name == "updater" }
        check(updaterDependencies.isNotEmpty()) {
            "Missing dev.n2k02:updater dependency. Require a pinned version >= 0.1.19."
        }
        updaterDependencies.forEach { dependency ->
            val version = dependency.version ?: error("dev.n2k02:updater must have a pinned version >= 0.1.19")
            // Only the verified immutable Rust metadata updater is exempt from the stable minimum.
            if (version == "0.1.0-exp-3de2e7f2c331") return@forEach
            val segments = version.split('.').map { it.toIntOrNull() }
            check(segments.size >= 3 && segments.all { it != null }) {
                "dev.n2k02:updater:$version is not a pinned numeric release version."
            }
            val different = segments.filterNotNull().zip(listOf(0, 1, 19))
                .firstOrNull { (actual, minimum) -> actual != minimum }
            check(different == null || different.first > different.second) {
                "dev.n2k02:updater:$version is outdated; require >= 0.1.19."
            }
        }
    }
}
// preBuild precedes both release and debug APK builds; check covers verification.
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifySharedUpdaterVersion)
}

// Check the *resolved* Material 3 implementation, not just the requested dependency.
val verifyComposeMaterial3RuntimeAbi = tasks.register("verifyComposeMaterial3RuntimeAbi") {
    group = "verification"
    description = "Check resolved Material 3 ABI and published shared pins on compile/runtime classpaths"
    doLast {
        val expected = "1.6.0-alpha03"
        listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath").forEach { name ->
            val resolution = configurations.getByName(name).incoming.resolutionResult
            val resolved = resolution.allComponents.mapNotNull { it.moduleVersion }
            check(resolved.none { it.group == "dev.n2k02" && it.name == "networkcore-lan-host-linux-x86_64" }) {
                "$name must not resolve the test-only ARNE LAN host fixture"
            }
            val modules = resolved.filter { it.group == "androidx.compose.material3" && it.name in setOf("material3", "material3-android") }
            check(modules.isNotEmpty() && modules.all { it.version == expected }) {
                "$name resolves Material 3 $modules, expected $expected (runtime ABI mismatch)"
            }
            mapOf("theme" to themeVersion, "updater" to "0.1.0-exp-3de2e7f2c331", "networkcore-lan" to arneLanVersion).forEach { (artifact, version) ->
                val actual = resolved.filter { it.group == "dev.n2k02" && it.name == artifact }
                check(actual.isNotEmpty() && actual.all { it.version == version }) {
                    "$name resolves dev.n2k02:$artifact $actual, expected $version"
                }
                logger.lifecycle("$name resolved dev.n2k02:$artifact:$version")
            }
            // Regular Core is only the updater's runtime implementation, not an app API.
            check(resolved.none { it.group == "dev.n2k02" && it.name == "networkcore" }) { "$name contains unused full NetworkCore" }
            val core = resolved.filter { it.group == "dev.n2k02" && it.name == "networkcore-updater" }
            check(core.all { it.version == networkCoreVersion }) { "$name resolved unexpected NetworkCore $core" }
            if (name.endsWith("RuntimeClasspath")) {
                check(core.size == 1) { "$name missing updater's transitive NetworkCore" }
                check(resolution.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>().any { edge ->
                    val parent = edge.from.moduleVersion
                    val selected = edge.selected.moduleVersion
                    val requested = edge.requested as? org.gradle.api.artifacts.component.ModuleComponentSelector
                    parent?.group == "dev.n2k02" && parent.name == "updater" &&
                        parent.version == "0.1.0-exp-3de2e7f2c331" &&
                        requested?.group == "dev.n2k02" && requested.module == "networkcore" && requested.version == networkCoreVersion &&
                        selected?.group == "dev.n2k02" && selected.name == "networkcore-updater" &&
                        selected.version == networkCoreVersion
                }) { "$name missing exact updater -> NetworkCore runtime dependency" }
                logger.lifecycle("$name verified updater runtime edge to NetworkCore $networkCoreVersion")
            }
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyComposeMaterial3RuntimeAbi)
}


// The original checked parser is now published as a small optional shared AAR.
// Verify the original external AAR, not AGP's transformed variant artifacts.
fun sha256ArneLan(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { stream ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            if (n > 0) digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
val verifyDashboardThemeArtifact = tasks.register("verifyDashboardThemeArtifact") {
    group = "verification"
    description = "Verify the original resolved dashboard Theme AAR digest before building"
    doLast {
        val dependency = project.dependencies.create("dev.n2k02:theme:$themeVersion@aar")
        val artifact = project.configurations.detachedConfiguration(dependency).apply { isTransitive = false }.singleFile
        check(sha256ArneLan(artifact) == themeAarSha256) { "Dashboard Theme AAR checksum mismatch" }
        logger.lifecycle("Verified original dashboard Theme AAR $themeVersion SHA-256 $themeAarSha256")
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyDashboardThemeArtifact)
}

val verifyArneLanArtifact = tasks.register("verifyArneLanArtifact") {
    group = "verification"
    description = "Verify exact ARNE LAN package digest before Android builds"
    doLast {
        val dependency = project.dependencies.create("dev.n2k02:networkcore-lan:$arneLanVersion@aar")
        val artifact = project.configurations.detachedConfiguration(dependency).apply { isTransitive = false }.singleFile
        check(sha256ArneLan(artifact) == arneLanAarSha256) { "ARNE LAN AAR checksum mismatch" }
        logger.lifecycle("Verified ARNE LAN AAR $arneLanVersion SHA-256")
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyArneLanArtifact)
}

// Use exact test-only host JNI bytes verified by shared library CI. Do not put this
// fixture on the app's compile/runtime classpaths or package it into any APK.
val arneLanHostDir = layout.buildDirectory.dir("generated/arne-lan/host")
val unpackArneLanHost = tasks.register("unpackArneLanHost") {
    inputs.files(arneLanHostFixture)
    inputs.property("hostDigest", arneLanHostSha256)
    outputs.dir(arneLanHostDir)
    doLast {
        check(System.getProperty("os.name").equals("Linux", ignoreCase = true) &&
            System.getProperty("os.arch") in setOf("amd64", "x86_64")) {
            "Actual ARNE LAN JNI host tests require Linux x86_64; use the app CI"
        }
        val fixture = arneLanHostFixture.singleFile
        check(sha256ArneLan(fixture) == arneLanHostSha256) { "ARNE LAN host fixture checksum mismatch" }
        val name = "libn2k02_networkcore_lan.so"
        ZipFile(fixture).use { archive ->
            val entries = archive.entries().asSequence().toList()
            val native = entries.filter { it.name == name }
            check(native.size == 1 && !native.single().isDirectory &&
                native.single().size in 1L..65536L) { "Invalid ARNE host fixture" }
            val destination = arneLanHostDir.get().asFile.resolve(name)
            destination.parentFile.mkdirs()
            val bytes = archive.getInputStream(native.single()).use { it.readNBytes(65537) }
            check(bytes.size.toLong() == native.single().size && bytes.size <= 65536) { "Invalid native payload length" }
            destination.writeBytes(bytes)
        }
    }
}
// Optional speech front-end uses the same three ABIs as the existing decoder.
val speechRustRoot = rootProject.file("rust/speech-pcm")
val speechRustOutput = layout.buildDirectory.dir("generated/rust/speech-pcm/jniLibs")
val buildRustSpeech = tasks.register<Exec>("buildRustSpeech") {
    inputs.files(fileTree(speechRustRoot) {
        include("Cargo.toml", "Cargo.lock", "rust-toolchain.toml", "src/**", "build-android.py")
    })
    outputs.dir(speechRustOutput)
    commandLine("python3", speechRustRoot.resolve("build-android.py"), speechRustOutput.get().asFile)
}
android.sourceSets.getByName("main").jniLibs.srcDir(speechRustOutput.get().asFile)
tasks.matching {
    it.name == "preBuild" || it.name.endsWith("JniLibFolders") || it.name.endsWith("NativeLibs")
}.configureEach { dependsOn(buildRustSpeech) }

val speechHostOutput = layout.buildDirectory.dir("generated/rust/speech-pcm/host")
val buildRustSpeechHost = tasks.register<Exec>("buildRustSpeechHost") {
    inputs.files(fileTree(speechRustRoot) { include("Cargo.toml", "Cargo.lock", "rust-toolchain.toml", "src/**") })
    outputs.dir(speechHostOutput)
    workingDir(speechRustRoot)
    commandLine("cargo", "build", "--locked", "--release", "--target-dir", speechHostOutput.get().asFile)
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(unpackArneLanHost)
    dependsOn(buildRustSpeechHost)
    systemProperty("java.library.path", arneLanHostDir.get().asFile.absolutePath + File.pathSeparator + speechHostOutput.get().asFile.resolve("release").absolutePath)
    jvmArgs("-Xcheck:jni")
    testLogging.showStandardStreams = true
}

// Verify the immutable updater AAR before any APK build. NetworkCore is also
// independently checksum-verified below, including its transitive use only for updates.
val verifyExperimentalUpdaterArtifact = tasks.register("verifyExperimentalUpdaterArtifact") {
    group = "verification"
    doLast {
        val expected = mapOf(
            "updater:0.1.0-exp-3de2e7f2c331" to "e43e422e92539bf870eb2dd0bd4e2c20a121e082e5e4bb79f49e06c5e6b4451f",
            "networkcore-updater:0.1.0-exp-504f687a4a62" to "298842d3409e41eabb88a9b21e39bf59fed641d81588f48f4f8a75f93d39d8ed"
        )
        expected.forEach { (coordinate, checksum) ->
            val dependency = project.dependencies.create("dev.n2k02:$coordinate@aar")
            val artifact = project.configurations.detachedConfiguration(dependency).apply { isTransitive = false }.singleFile
            val digest = MessageDigest.getInstance("SHA-256")
            artifact.inputStream().use { stream ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == checksum) {
                "Shared package checksum mismatch: $coordinate"
            }
            logger.lifecycle("Verified dev.n2k02:$coordinate AAR SHA-256")
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyExperimentalUpdaterArtifact)
}
