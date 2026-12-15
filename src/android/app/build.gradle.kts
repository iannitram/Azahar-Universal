// Copyright 2023-2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

import android.databinding.tool.ext.capitalizeUS
import de.undercouch.gradle.tasks.download.Download
import de.undercouch.gradle.tasks.download.Verify
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("de.undercouch.download") version "5.5.0"
    id("kotlin-parcelize")
    kotlin("plugin.serialization") version "2.0.20"
    id("androidx.navigation.safeargs.kotlin")
    id("org.jlleitschuh.gradle.ktlint")
}

/**
 * Use the number of seconds/10 since Jan 1 2016 as the versionCode.
 * This lets us upload a new build at most every 10 seconds for the
 * next 680 years.
 */
val autoVersion = (((System.currentTimeMillis() / 1000) - 1451606400) / 10).toInt()
val abiFilter = listOf("arm64-v8a", "x86_64")

val downloadedJniLibsPath = "${layout.buildDirectory.get().asFile.path}/downloadedJniLibs"

// save-relay (MIT): the save sync library, libsave_relay.so for the ABIs below, called through its
// Kotlin wrapper (org.saverelay). Where it comes from: app/save-relay.properties and
// docs/save-relay.md.
val saveRelayPin = Properties().apply {
    file("save-relay.properties").inputStream().use { load(it) }
}
val localProperties = Properties().apply {
    val localFile = rootProject.file("local.properties")
    if (localFile.isFile) localFile.inputStream().use { load(it) }
}

fun saveRelayProperty(name: String): String? =
    (findProperty(name) as String?)?.takeIf { it.isNotBlank() }
        ?: localProperties.getProperty(name)?.takeIf { it.isNotBlank() }

// The ABIs save-relay is linked for and their Rust targets. The app's other ABIs build without it.
val saveRelayRustTargets = mapOf("arm64-v8a" to "aarch64-linux-android")
val saveRelayBuildDir = layout.buildDirectory.dir("save-relay").get().asFile
val saveRelayLocalDir = saveRelayProperty("saveRelayDir")?.let { rootProject.file(it) }
val saveRelaySha256 = saveRelayPin.getProperty("sha256").orEmpty().trim().lowercase()
val saveRelayMode = when {
    saveRelayProperty("saveRelay") == "off" -> "off"
    saveRelayLocalDir != null -> "local"
    saveRelaySha256.isNotEmpty() -> "release"
    else -> "off"
}

// Local mode: the checkout's sources are used as they are, and cargo's `<abi>/libsave_relay.a` for
// each ABI above goes here.
val saveRelayLibDir = File(saveRelayBuildDir, "lib")

// Release mode: the pinned .aar (libsave_relay.so for arm64-v8a and the compiled wrapper), used only
// after its SHA-256 matched the pin.
val saveRelayAar = File(
    saveRelayBuildDir,
    "save-relay-${saveRelayPin.getProperty("version")}-aarch64-linux-android.aar"
)

val saveRelayVersion: String = when (saveRelayMode) {
    "local" -> {
        val cargoToml = File(saveRelayLocalDir, "Cargo.toml")
        if (!cargoToml.isFile) {
            throw GradleException("saveRelayDir has no Cargo.toml: $saveRelayLocalDir")
        }
        Regex("""(?m)^version\s*=\s*"([^"]+)"""").find(cargoToml.readText())?.groupValues?.get(1)
            ?: throw GradleException("no version in $cargoToml")
    }

    "release" -> saveRelayPin.getProperty("version")

    else -> ""
}
logger.lifecycle(
    if (saveRelayMode == "off") {
        "save-relay: not linked (see docs/save-relay.md)"
    } else {
        "save-relay: $saveRelayVersion ($saveRelayMode)"
    }
)

android {
    namespace = "org.citra.citra_emu"

    compileSdkVersion = "android-37"
    ndkVersion = "27.3.13750724"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    androidResources {
        generateLocaleConfig = true
    }

    packaging {
        // This is necessary for libadrenotools custom driver loading
        jniLibs.useLegacyPackaging = true
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        // This is important as it will run lint but not abort on error
        // Lint has some overly obnoxious "errors" that should really be warnings
        abortOnError = false
    }

    defaultConfig {
        // The application ID refers to Lime3DS to allow for
        // the Play Store listing, which was originally set up for Lime3DS, to still be used.
        // Azahar-Universal (#15): our own id, so the fork installs beside the official Azahar app. Fork-owned: an
        // upstream merge keeps these id lines (#7).
        applicationId = "io.github.iannitram.azahar_universal"
        minSdk = 29
        targetSdk = 37
        versionCode = autoVersion
        versionName = getGitVersion()

        ndk {
            //noinspection ChromeOsAbiSupport
            abiFilters += abiFilter
        }

        externalNativeBuild {
            cmake {
                arguments(
                    "-DENABLE_QT=0", // Don't use QT
                    "-DENABLE_SDL2=0", // Don't use SDL
                    "-DANDROID_ARM_NEON=true", // cryptopp requires Neon to work
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON", // Support Android 15 16KiB page
                    // sizes
                    "-DENABLE_GDBSTUB=OFF" // Disable GDB stub
                )
                if (saveRelayMode == "local") {
                    arguments(
                        "-DSAVE_RELAY_DIR=${saveRelayLocalDir!!.absolutePath}",
                        "-DSAVE_RELAY_LIB_DIR=${saveRelayLibDir.absolutePath}",
                        "-DSAVE_RELAY_ABIS=${saveRelayRustTargets.keys.joinToString(";")}"
                    )
                }
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The linked save-relay's version, empty when the build has none.
        buildConfigField("String", "SAVE_RELAY_VERSION", "\"$saveRelayVersion\"")

        buildConfigField("String", "GIT_VERSION", "\"${getGitVersion()}\"")
        // ^ Has no suffix, unlike VERSION_NAME
        buildConfigField("String", "GIT_HASH", "\"${getGitHash()}\"")
        buildConfigField("String", "BRANCH", "\"${getBranch()}\"")
    }

    val keystoreFile = System.getenv("ANDROID_KEYSTORE_FILE")
    if (keystoreFile != null) {
        signingConfigs {
            create("release") {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASS")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEYSTORE_PASS")
            }
        }
    }

    // Define build types, which are orthogonal to product flavors.
    buildTypes {
        // Signed by release key, allowing for upload to Play Store.
        release {
            signingConfig = if (keystoreFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android.txt"),
                "proguard-rules.pro"
            )
        }

        // builds a release build that doesn't need signing
        // Attaches 'debug' suffix to version and package name, allowing installation alongside the release build.
        register("relWithDebInfo") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            signingConfig = signingConfigs.getByName("debug")
            isShrinkResources = true
            // TODO: ^- Does this actually do anything when isDebuggable is enabled? -OS
            isDebuggable = true
            isJniDebuggable = true
            proguardFiles(
                getDefaultProguardFile("proguard-android.txt"),
                "proguard-rules.pro"
            )
            isDefault = true
        }

        // Same as above, but with isDebuggable disabled.
        // Primarily exists to allow development on hardened_malloc systems (e.g. GrapheneOS)
        // without constantly tripping over years-old and seemingly harmless memory bugs.
        // We should fix those bugs eventually, but for now this exists as a workaround to
        // allow other work to be done on these devices.
        register("relWithDebInfoLite") {
            initWith(getByName("relWithDebInfo"))
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            installation {
                enableBaselineProfile = false // Disabled by default when isDebuggable is true
            }
            lint {
                checkReleaseBuilds = false // Ditto
                // ^- The name of this property is misleading, this doesn't actually disable linting for the `release` build.
            }
        }

        // Signed by debug key disallowing distribution on Play Store.
        // Attaches 'debug' suffix to version and package name, allowing installation alongside the release build.
        debug {
            // TODO If this is ever modified, change application_id in debug/strings.xml
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isDebuggable = true
            isJniDebuggable = true
        }
    }

    flavorDimensions.add("version")

    productFlavors {
        register("vanilla") {
            isDefault = true
            dimension = "version"
            versionNameSuffix = "-vanilla"
        }
        register("googlePlay") {
            dimension = "version"
            versionNameSuffix = "-googleplay"
            applicationId = "io.github.iannitram.azahar_universal.googleplay" // fork-owned (#15)
        }
    }

    externalNativeBuild {
        cmake {
            version = "3.25.0+"
            path = file("../../../CMakeLists.txt")
        }
    }

    sourceSets {
        named("main") {
            // Set up path for downloaded native libraries
            jniLibs.srcDir(downloadedJniLibsPath)
            if (saveRelayMode == "local") {
                // The Kotlin wrapper, used from the checkout as it is (not copied here).
                java.srcDir(File(saveRelayLocalDir, "bindings/android/src/main/kotlin"))
            }
            if (saveRelayMode != "off") {
                // The sync hooks' link to the wrapper (SaveRelayLink), only with save-relay.
                java.srcDir("src/saveRelay/java")
                // Its LICENSE and NOTICE, as assets/licenses/save-relay/.
                assets.srcDir(File(saveRelayBuildDir, "assets"))
            }
        }
        if (saveRelayMode != "off") {
            named("androidTest") {
                java.srcDir("src/androidTest/saveRelay")
            }
        }
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.fragment:fragment-ktx:1.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.5")
    implementation("androidx.navigation:navigation-fragment-ktx:2.8.0")
    implementation("androidx.navigation:navigation-ui-ktx:2.8.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.slidingpanelayout:slidingpanelayout:1.2.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.work:work-runtime:2.9.1")
    implementation("com.google.android.material:material:1.9.0")
    implementation("info.debatty:java-string-similarity:2.0.0")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("org.ini4j:ini4j:0.5.4")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.2")
    // Azahar-Universal: save-relay's HTTP for any method, WebDAV included (#30). The version
    // Coil already brings in, so the APK gains no second copy.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Azahar-Universal: JVM unit tests for the save-relay sync package (saverelay/).
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")

    if (saveRelayMode == "release") {
        implementation(files(saveRelayAar).builtBy("verifySaveRelay"))
    }

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

// Download Vulkan Validation Layers from the KhronosGroup GitHub.
val downloadVulkanValidationLayers = tasks.register<Download>("downloadVulkanValidationLayers") {
    src(
        "https://github.com/KhronosGroup/Vulkan-ValidationLayers/releases/download/vulkan-sdk-1.4.313.0/android-binaries-1.4.313.0.zip"
    )
    dest(file("${layout.buildDirectory.get().asFile.path}/tmp/Vulkan-ValidationLayers.zip"))
    onlyIfModified(true)
}

// Extract Vulkan Validation Layers into the downloaded native libraries directory.
val unzipVulkanValidationLayers = tasks.register<Copy>("unzipVulkanValidationLayers") {
    dependsOn(downloadVulkanValidationLayers)
    from(zipTree(downloadVulkanValidationLayers.get().dest)) {
        // Exclude the top level directory in the zip as it violates the expected jniLibs directory structure.
        eachFile {
            relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray())
        }
        includeEmptyDirs = false
    }
    into(downloadedJniLibsPath)
}

tasks.named("preBuild") {
    dependsOn(unzipVulkanValidationLayers)
}

// save-relay: in local mode its static library for each ABI (CMake links it with the JNI glue), in
// release mode the verified .aar; then its LICENSE and NOTICE as assets.
val prepareSaveRelay: TaskProvider<*>? = when (saveRelayMode) {
    "local" -> tasks.register("buildSaveRelayLocal") {
        description = "Builds libsave_relay.a with cargo from the saveRelayDir checkout"
        doLast {
            val host = System.getProperty("os.name").lowercase().let {
                when {
                    it.contains("mac") -> "darwin-x86_64"
                    it.contains("windows") -> "windows-x86_64"
                    else -> "linux-x86_64"
                }
            }
            val ndkBin = android.ndkDirectory.resolve("toolchains/llvm/prebuilt/$host/bin")
            val minSdk = android.defaultConfig.minSdk!!
            val cargoTargetDir = File(saveRelayBuildDir, "cargo")
            saveRelayRustTargets.forEach { (abi, target) ->
                val clang = ndkBin.resolve("$target$minSdk-clang").path
                val builder = ProcessBuilder(
                    "cargo", "build", "--locked", "--release", "--lib", "--target", target,
                    "--no-default-features", "--features", "ffi"
                ).directory(saveRelayLocalDir).redirectErrorStream(true)
                builder.environment().apply {
                    put("CARGO_TARGET_DIR", cargoTargetDir.path)
                    put("CARGO_TARGET_${target.uppercase().replace('-', '_')}_LINKER", clang)
                    put("CC_${target.replace('-', '_')}", clang)
                    put("AR_${target.replace('-', '_')}", ndkBin.resolve("llvm-ar").path)
                }
                val process = builder.start()
                val output = process.inputStream.bufferedReader().readText()
                if (process.waitFor() != 0) {
                    logger.error(output)
                    throw GradleException("cargo could not build save-relay for $target")
                }
                logger.info(output)
                val dest = File(saveRelayLibDir, "$abi/libsave_relay.a")
                dest.parentFile.mkdirs()
                cargoTargetDir
                    .resolve("$target/release/libsave_relay.a")
                    .copyTo(dest, overwrite = true)
            }
        }
    }

    "release" -> {
        val download = tasks.register<Download>("downloadSaveRelay") {
            src(saveRelayPin.getProperty("url"))
            dest(saveRelayAar)
            onlyIfModified(true)
        }
        // The .aar's SHA-256 must be the pinned one before anything uses it: the dependency
        // below is built by this task.
        tasks.register<Verify>("verifySaveRelay") {
            dependsOn(download)
            src(saveRelayAar)
            algorithm("SHA-256")
            checksum(saveRelaySha256)
        }
    }

    else -> null
}

if (prepareSaveRelay != null) {
    val saveRelayLicences = tasks.register<Sync>("saveRelayLicences") {
        dependsOn(prepareSaveRelay)
        if (saveRelayMode == "local") {
            from(File(saveRelayLocalDir, "LICENSE"), File(saveRelayLocalDir, "NOTICE"))
        } else {
            from(zipTree(saveRelayAar)) { include("LICENSE", "NOTICE") }
        }
        into(File(saveRelayBuildDir, "assets/licenses/save-relay"))
    }
    tasks.named("preBuild") {
        dependsOn(prepareSaveRelay, saveRelayLicences)
    }
}

ktlint {
    version = "1.8.0"
}

// save-relay's Kotlin wrapper is its own code with its own style.
tasks.withType<org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask>().configureEach {
    exclude("**/org/saverelay/**")
}

fun getGitVersion(): String {
    var versionName = "0.0"

    try {
        versionName = ProcessBuilder("git", "describe", "--always", "--long")
            .directory(project.rootDir)
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
            .start().inputStream.bufferedReader().use { it.readText() }
            .trim()
            .replace(Regex("(-0)?-[^-]+$"), "")
    } catch (e: Exception) {
        logger.error("Cannot find git, defaulting to dummy version number")
    }

    if (System.getenv("GITHUB_ACTIONS") != null) {
        val gitTag = System.getenv("GIT_TAG_NAME")
        versionName = gitTag ?: versionName
    }

    return versionName
}

fun getGitHash(): String =
    runGitCommand(ProcessBuilder("git", "rev-parse", "--short", "HEAD")) ?: "dummy-hash"

fun getBranch(): String =
    runGitCommand(ProcessBuilder("git", "rev-parse", "--abbrev-ref", "HEAD")) ?: "dummy-branch"

fun runGitCommand(command: ProcessBuilder): String? {
    try {
        command.directory(project.rootDir)
        val process = command.start()
        val inputStream = process.inputStream
        val errorStream = process.errorStream
        process.waitFor()

        return if (process.exitValue() == 0) {
            inputStream.bufferedReader()
                .use { it.readText().trim() } // return the value of gitHash
        } else {
            val errorMessage = errorStream.bufferedReader().use { it.readText().trim() }
            logger.error("Error running git command: $errorMessage")
            return null
        }
    } catch (e: Exception) {
        logger.error("$e: Cannot find git")
        return null
    }
}

android.applicationVariants.configureEach {
    val variant = this
    val capitalizedName = variant.name.capitalizeUS()

    val copyTask = tasks.register("copyBundle$capitalizedName") {
        doLast {
            project.copy {
                from(variant.outputs.first().outputFile.parentFile)
                include("*.apk")
                into(layout.buildDirectory.dir("bundle"))
            }
            project.copy {
                from(layout.buildDirectory.dir("outputs/bundle/${variant.name}"))
                include("*.aab")
                into(layout.buildDirectory.dir("bundle"))
            }
        }
    }
    tasks.named("bundle$capitalizedName").configure { finalizedBy(copyTask) }
}
