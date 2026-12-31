import com.android.build.api.variant.BuildConfigField
import groovy.json.JsonSlurper
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    id("dev.flutter.flutter-gradle-plugin")
}

apply(plugin = "org.lynxsdk.library-build")

val clientConfig = listOf("WORKBENCH_RELEASE_ORIGIN", "WORKBENCH_AUTH_ORIGIN", "WORKBENCH_AUTH_KEY")
    .associateWith { providers.environmentVariable(it).orElse(providers.gradleProperty(it)).orNull.orEmpty() }
val googleWebClientId = providers.environmentVariable("GOOGLE_WEB_CLIENT_ID")
    .orElse(providers.gradleProperty("GOOGLE_WEB_CLIENT_ID")).orNull.orEmpty().trim()
require(googleWebClientId.isEmpty() || googleWebClientId.matches(Regex("""[0-9]+-[a-zA-Z0-9_-]+\.apps\.googleusercontent\.com"""))) {
    "GOOGLE_WEB_CLIENT_ID must be a Google OAuth Web client ID"
}

if (clientConfig.values.any { it.isNotEmpty() }) {
    require(clientConfig.values.all { it.isNotBlank() }) { "Set all three WORKBENCH client fields together" }
    clientConfig.filterKeys { it.endsWith("_ORIGIN") }.forEach { (name, value) ->
        val origin = runCatching { URI(value) }.getOrNull()
        require(origin != null && origin.scheme == "https" && origin.host != null &&
            origin.rawUserInfo == null && origin.rawPath.isEmpty() && origin.rawQuery == null &&
            origin.rawFragment == null && origin.port in -1..65535 && origin.port != 0) {
            "$name must be an HTTPS origin without a path"
        }
    }
    val key = clientConfig.getValue("WORKBENCH_AUTH_KEY")
    val anon = runCatching {
        val parts = key.split('.')
        require(parts.size == 3 && parts.all { it.matches(Regex("[A-Za-z0-9_-]+")) })
        val claims = JsonSlurper().parseText(String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8))
        (claims as? Map<*, *>)?.get("role") == "anon"
    }.getOrDefault(false)
    require(anon || key.matches(Regex("sb_publishable_[a-zA-Z0-9_-]+"))) {
        "Only Supabase publishable or legacy anon keys may be embedded"
    }
}

flutter { source = "../.." }
val rigRoot = providers.gradleProperty("phubRigRoot").orNull?.let { file(it) }
val distributionDir = file(providers.gradleProperty("phubDistributionDir")
    .orElse("../../../../../workbench/shared").get())
val phaserNative = providers.gradleProperty("phaserNative").isPresent
val phaserReviewedRelease = providers.gradleProperty("phaserReviewedRelease").orNull.let {
    it == "" || it == "true"
}
// Stage only the reviewed demo, never arbitrary files from a developer's fixture directory.
val demoAssets = tasks.register<Sync>("prepareCommunityDemoAssets") {
    val fixtures = file("../../../../shared/fixtures")
    val lock = fixtures.resolve("android.sha256.json")
    val root = fixtures.resolve("android")
    val paths = setOf("example-miniapp/main.lynx.bundle", "example-miniapp/service-dependencies.json",
        "example-service/manifest.json", "example-service/api.json", "example-service/service.js")
    inputs.file(lock)
    paths.forEach { inputs.file(root.resolve(it)) }
    from(root) { include(paths) }
    into(layout.buildDirectory.dir("generated/community-demo"))
    doFirst {
        val pins = JsonSlurper().parse(lock) as Map<*, *>
        require(pins.keys == paths) { "Unexpected demo fixture list" }
        for (path in paths) {
            val source = root.resolve(path)
            require(source.canonicalFile == root.canonicalFile.resolve(path)) { "Linked demo asset: $path" }
            val sha = MessageDigest.getInstance("SHA-256").digest(source.readBytes())
                .joinToString("") { "%02x".format(it) }
            require(sha == pins[path]) { "Unreviewed demo asset: $path" }
        }
    }
}

val legacyPolicy = distributionDir.resolve("legacy-storage/legacy-storage.json")
val legacyResources = tasks.register<Sync>("prepareLegacyResources") {
    from(legacyPolicy)
    into(layout.buildDirectory.dir("generated/legacyResources"))
}
val canvasKey = distributionDir.resolve("canvas-review-key.txt")
val reviewedResources = tasks.register<Sync>("prepareReviewedResources") {
    from(canvasKey)
    into(layout.buildDirectory.dir("generated/reviewedResources"))
}
if (phaserReviewedRelease) {
    require(canvasKey.isFile && canvasKey.readText().trim().matches(Regex("3059301306072a8648ce3d020106082a8648ce3d03010703420004[a-f0-9]{128}"))) {
        "Missing or invalid Canvas review public key"
    }
    require(rigRoot != null) { "Reviewed games need Rig for companion and one-step actions. Build native/rig-runtime/android.sh first." }
    require(!phaserNative && listOf("miniGameSandbox", "videoSandbox", "voiceSandbox").none {
        providers.gradleProperty(it).isPresent
    }) { "-PphaserReviewedRelease is incompatible with debug sandboxes" }
}
val phaserOutput = file("../../../native/phaser-runtime/out/android")
if (phaserNative) {
    require(providers.gradleProperty("miniGameSandbox").isPresent &&
        !providers.gradleProperty("videoSandbox").isPresent && !providers.gradleProperty("voiceSandbox").isPresent) {
        "-PphaserNative requires the isolated -PminiGameSandbox host"
    }
}
if (phaserNative || phaserReviewedRelease) {
    val engineFiles = setOf("environment.js", "phaser.min.js", "adapter.js", "host.js",
        "LICENSE-Canvas", "LICENSE-QuickJS", "LICENSE.md").map { "phaser-runtime/$it" }
    val assets = phaserOutput.resolve("assets")
    val packaged = assets.walkTopDown().filter { it.isFile }.map { it.relativeTo(assets).invariantSeparatorsPath }.toSet()
    val licensed = engineFiles.toSet() + "phaser-runtime/LICENSE-Skia"
    require(packaged == licensed || (!phaserReviewedRelease && packaged == engineFiles.toSet())) {
        "Expected engine-only Phaser assets including LICENSE-Skia for release. Run tools/android.sh again."
    }
    (packaged.map { "assets/$it" } + "jniLibs/arm64-v8a/libphub_phaser.so").forEach { path ->
        require(phaserOutput.resolve(path).let { it.isFile && it.length() > 0 }) {
            "Missing Phaser runtime $path. Run ../../../native/phaser-runtime/tools/android.sh first."
        }
    }
}

val commonAssets = tasks.register<Sync>("prepareCommonAssets") {
    from("src/main/assets") {
        exclude("audio-tagging/**", "vf.lynx.bundle", "media-session.lynx.bundle", "portraits/**")
        exclude("skg/**")
        exclude("tts/.gitkeep")
        exclude("**/device-service.json", "**/device-defines.json")
        // A Git-ignored file under assets would otherwise still ship in the APK.
        val localInput = Regex("""(?i)(?:\.env(?:\..*)?|.+\.env|.+\.(?:p12|pfx|jks|keystore|key|pem|symbols|idsig)|key\.properties|local\.properties|output-metadata\.json|mapping\.txt|app\..+\.map\.json)""")
        exclude { localInput.matches(it.name) }
    }
    into(layout.buildDirectory.dir("generated/common-assets"))
}

// The preview is explicit per invocation. Never reuse a stale player staged by
// a previous prepare.sh, even if Gradle skips an empty Sync task.
val mediaPreview = providers.environmentVariable("PHUB_MEDIA_PREVIEW_BUNDLE")
    .orElse(providers.environmentVariable("VF_GAME_BUNDLE")).orNull?.takeIf { it.isNotBlank() }
val officialAssets = tasks.register<Sync>("prepareOfficialAssets") {
    mediaPreview?.let { path ->
        val player = rootProject.file(path)
        require(player.isFile && player.length() in 1L..(48L shl 20)) { "Invalid media preview bundle" }
        from(player) { rename { "media-session.lynx.bundle" } }
    }
    into(layout.buildDirectory.dir("generated/official-assets"))
}

val miniGameAssets = tasks.register<Exec>("buildMiniGameSdk") {
    val sdk = file("../../../../sdk/minigame/src")
    val bundle = layout.buildDirectory.file("generated/minigame-assets/minigame.js").get().asFile
    inputs.dir(sdk)
    outputs.file(bundle)
    commandLine("bun", "build", sdk.resolve("android-adapter.ts"), "--target=browser",
        "--format=iife", "--outfile", bundle)
    doLast { check(bundle.length() > 0) { "Missing MiniGame SDK" } }
}

val qualitySandbox = providers.gradleProperty("videoQualitySandbox").isPresent
val mediaFfmpegRoot = providers.gradleProperty("phubMediaFfmpegRoot").orNull.orEmpty()
val mediaFixtureDir = providers.gradleProperty("phubMediaFixtureDir").orNull
val videoTestSources = tasks.register<Sync>("videoTestSources") {
    from("src/androidTest/java") {
        if (qualitySandbox) {
            include("**/RuntimeFixture.kt", "**/HostVideoLayoutTest.kt", "**/SplitTracksDeviceTest.kt", "**/DownloadWatchDeviceTest.kt",
                "**/NetworkMediaDeviceTest.kt", "**/PlaybackProxy.kt", "**/ClearKeyDeviceTest.kt", "**/VideoLibraryTest.kt")
        } else if (providers.gradleProperty("videoPrepSandbox").isPresent) {
            include("**/VideoPrepDeviceTest.kt", "**/DownloadWatchDeviceTest.kt", "**/RuntimeFixture.kt")
        } else include("**/RuntimeFixture.kt", "**/MiniSlotsDeviceTest.kt", "**/VideoLibraryTest.kt", "**/HostVideoLayoutTest.kt", "**/GameViewportTest.kt", "**/WatchLaunchTest.kt", "**/ChatElementsTest.kt")
    }
    into(layout.buildDirectory.dir("generated/video-tests"))
}

// Only digest data crosses the official build boundary. Older build wrappers may
// still point at a directory, but its Java/Kotlin sources are never compiled.
val reviewedProfiles = providers.gradleProperty("phubDeviceProfiles")
    .orElse(providers.gradleProperty("phubDeviceSources").map { "$it/device-profiles.sha256" })
    .map { path ->
        val source = file(path)
        require(source.isFile && source.length() in 1L..65536L) { "Missing or oversized device profile list" }
        val pins = source.readLines()
        require(pins.size in 1..512 && pins.distinct().size == pins.size &&
            pins.all { it.matches(Regex("[a-f0-9]{64}")) }) { "Invalid device profile digests" }
        pins.joinToString(",")
    }

android {
    // LLM weights are installed on demand and verified by LocalFiles.
    androidResources {
        ignoreAssetsPatterns.addAll(listOf("*.gguf", "*.safetensors"))
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packagingOptions { jniLibs {
        useLegacyPackaging = true
        pickFirsts += "**/libc++_shared.so"
        // Prefer the rebuilt 4.4.1 runtime in the local source set over the 4 KiB AAR.
        pickFirsts += "lib/arm64-v8a/libgodot_android.so"
    } }
    namespace = "com.mydeepdesign.phub"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    ndkVersion = "27.0.12077973"
    buildToolsVersion = providers.gradleProperty("phubBuildTools").getOrElse("37.0.0")

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    defaultConfig {
        externalNativeBuild.cmake.arguments += "-DPHUB_MEDIA_FFMPEG_ROOT=$mediaFfmpegRoot"
        buildConfigField("boolean", "RUNTIME_OVERLAY", (!providers.gradleProperty("overlayProbe").isPresent ||
            providers.gradleProperty("overlayIntegrated").isPresent).toString())
        clientConfig.forEach { (key, value) ->
            buildConfigField("String", key, "\"$value\"")
        }
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
        externalNativeBuild.cmake.arguments += "-DPHUB_BUILD_RIG_JNI=${if (rigRoot == null) "ON" else "OFF"}"
        buildConfigField("boolean", "PHUB_RIG", "true")
        buildConfigField("boolean", "PHUB_FLUTTER_HOST", "true")
        buildConfigField("boolean", "PHASER_NATIVE", "false")
        buildConfigField("boolean", "PHASER_REVIEWED_RELEASE", "false")
        buildConfigField("String", "PHASER_WEBGL_DIGEST", "\"\"")
        buildConfigField("String", "PHASER_DIGEST", "\"\"")
        applicationId = "com.mydeepdesign.phub"
        manifestPlaceholders["hostAppLabel"] = "@string/app_name"
        minSdk = 24
        targetSdk = 34
        val retiredId = providers.gradleProperty("phubRetiredDeviceId").orElse("").get()
        require(retiredId.isEmpty() || retiredId.matches(Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")))
        buildConfigField("String", "RETIRED_DEVICE_ID", "\"$retiredId\"")
        versionCode = 65
        versionName = "1.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("community") {
            dimension = "distribution"
            applicationIdSuffix = ".community"
            buildConfigField("String", "PHUB_DEVICE_PROFILE_DIGESTS", "\"\"")
        }
        create("official") {
            dimension = "distribution"
            val pins = reviewedProfiles.getOrElse("")
            buildConfigField("String", "PHUB_DEVICE_PROFILE_DIGESTS", "\"$pins\"")
        }
    }

    // Optional per-project debug key shared by the registered development hosts.
    val sharedDebugKey = file(System.getProperty("user.home") + "/.local/share/phub/android-signing/mac-debug.keystore")
    val useSharedDebugKey = providers.gradleProperty("phubSharedDebug").map { it.toBooleanStrict() }
        .getOrElse(false)
    if (useSharedDebugKey) {
        require(gradle.startParameter.taskNames.isNotEmpty() &&
            gradle.startParameter.taskNames.all { it.contains("OfficialDebug") }) {
            "Shared debug signing requires an explicit OfficialDebug task"
        }
        signingConfigs.create("phubShared") {
            initWith(signingConfigs.getByName("debug"))
            storeFile = sharedDebugKey
        }
    }

    buildTypes {
        debug {
            if (useSharedDebugKey) signingConfig = signingConfigs.getByName("phubShared")
            if (providers.gradleProperty("overlayProbe").isPresent) {
                applicationIdSuffix = ".overlay.minigametest"
                manifestPlaceholders["hostAppLabel"] = "PHub 覆盖层验证"
            } else if (qualitySandbox) {
                applicationIdSuffix = ".quality.minigametest"
                manifestPlaceholders["hostAppLabel"] = "phub 视频测试"
            } else if (providers.gradleProperty("videoSandbox").isPresent) {
                applicationIdSuffix = if (providers.gradleProperty("videoPrepSandbox").isPresent) ".prep.videotest" else ".videotest"
                manifestPlaceholders["hostAppLabel"] = if (providers.gradleProperty("videoPrepSandbox").isPresent) "PHub 备课验证" else "phub 视频测试"
            } else if (providers.gradleProperty("miniGameSandbox").isPresent) {
                val parity = providers.gradleProperty("paritySandbox").isPresent
                applicationIdSuffix = when {
                    parity -> ".parity.minigametest"
                    providers.gradleProperty("rigChatSandbox").isPresent -> ".rigchat.minigametest"
                    else -> ".minigametest"
                }
                manifestPlaceholders["hostAppLabel"] = when {
                    parity -> "PHub 宿主验证"
                    providers.gradleProperty("rigChatSandbox").isPresent -> "PHub Rig 验证"
                    else -> "phub 小游戏测试"
                }
            } else if (providers.gradleProperty("voiceSandbox").isPresent) {
                applicationIdSuffix = ".voicetest"
                manifestPlaceholders["hostAppLabel"] = "phub 语音测试"
            }
        }

        release {
            val probe = providers.gradleProperty("overlayProbe").isPresent
            if (probe) {
                require(gradle.startParameter.taskNames.all { it.endsWith("assembleCommunityRelease") || it.endsWith("assembleCommunityDebug") })
                applicationIdSuffix = ".overlay.minigametest"
                manifestPlaceholders["hostAppLabel"] = "PHub 覆盖层验证"
                signingConfig = signingConfigs.getByName("debug")
            }
            isMinifyEnabled = !probe
            isShrinkResources = !probe
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    sourceSets {
        rigRoot?.let { root ->
            require(root.resolve("arm64-v8a/libphub_rig.so").isFile)
            getByName("main").jniLibs.srcDir(root)
        }
        if (qualitySandbox) {
            if (mediaFixtureDir != null) getByName("androidTest").assets.srcDir(mediaFixtureDir)
            getByName("androidTest").java.setSrcDirs(listOf(layout.buildDirectory.dir("generated/video-tests").get().asFile))
        } else if (providers.gradleProperty("videoSandbox").isPresent) {
            // Exercise the production network policy in the isolated device tests.
            if (!providers.gradleProperty("videoPrepSandbox").isPresent) getByName("debug").manifest.srcFile("src/videoSandbox/AndroidManifest.xml")
            getByName("debug").res.srcDir("src/release/res")
            getByName("androidTest").java.setSrcDirs(listOf(layout.buildDirectory.dir("generated/video-tests").get().asFile))
        }
        // Old prepare scripts placed these in main. Never merge stale official assets.
        getByName("official").assets.setSrcDirs(if (mediaPreview != null) listOf(officialAssets) else emptyList<Any>())
        getByName("main").assets.setSrcDirs(listOf(commonAssets, layout.buildDirectory.dir("generated/minigame-assets")))
        // Optional signed-in rules for servers predating resource grants. No
        // policy in a standalone build means no unscoped network requests.
        if (legacyPolicy.isFile) getByName("main").resources.srcDir(layout.buildDirectory.dir("generated/legacyResources"))
        getByName("main").assets.srcDir("../build/neutts/assets")
        getByName("main").jniLibs.srcDir("../build/neutts/jniLibs")
        getByName("main").assets.srcDir("../avatar/build/assets")
        providers.gradleProperty("phubGodotAssets").orNull?.let {
            getByName("main").assets.srcDir(file(it))
        }
        getByName("main").jniLibs.srcDir("../avatar/build/jniLibs")
        val godotLibs = file("../.gradle/phub-godot/jniLibs")
        getByName("release").jniLibs.srcDir(godotLibs)
        if (providers.gradleProperty("phubAlignedGodot").isPresent) {
            for (name in listOf("libgodot_android.so", "libc++_shared.so")) {
                require(godotLibs.resolve("arm64-v8a/$name").isFile) {
                    "Missing $name. Run bash build-godot-arm64.sh before using -PphubAlignedGodot."
                }
            }
            getByName("debug").jniLibs.srcDir(godotLibs)
        }
        providers.gradleProperty("overlayProbe").orNull?.let { root ->
            require(providers.gradleProperty("target").orNull == if (providers.gradleProperty("overlayIntegrated").isPresent)
                "lib/main.dart" else "lib/overlay_probe.dart")
            val aot = gradle.startParameter.taskNames.any { it.endsWith("assembleCommunityRelease") }
            getByName(if (aot) "release" else "debug").apply {
                if (aot) assets.srcDir(demoAssets)
                manifest.srcFile("src/overlayProbe/AndroidManifest.xml")
                java.srcDir("src/overlayProbe/java")
                jniLibs.srcDir(file(root).resolve("lib"))
                assets.srcDir(file(root).resolve("assets"))
            }
        }
        maybeCreate("communityDebug").assets.srcDir(layout.buildDirectory.dir("generated/community-demo"))
        run {
            getByName("main").java.srcDir("src/flutterHost/java")
            // Engine-local plugins share the host's internal account and runtime types.
            for (feature in listOf("runtime", "media", "network", "agent", "device")) {
                getByName("main").java.srcDir("../../../plugins/phub_$feature/android/src/main/kotlin")
            }
            // Keep main, debug/release network policy and communityDebug overlays intact.
            for (flavor in listOf("community", "official")) {
                getByName(flavor).manifest.srcFile("src/flutterHost/AndroidManifest.xml")
            }
            if (!phaserNative) getByName("communityDebug").assets.srcDir(layout.buildDirectory.dir("generated/flutter-samples"))
        }
        if (phaserNative) getByName("communityDebug").apply {
            jniLibs.srcDir(phaserOutput.resolve("jniLibs"))
            assets.srcDir(phaserOutput.resolve("assets"))
        }
        if (phaserReviewedRelease) maybeCreate("officialRelease").apply {
            resources.srcDir(layout.buildDirectory.dir("generated/reviewedResources"))
            jniLibs.srcDir(phaserOutput.resolve("jniLibs"))
            assets.srcDir(phaserOutput.resolve("assets"))
        }
        getByName("test").resources.srcDir("../../../../shared/fixtures/host")
        getByName("test").resources.srcDir("../../../../shared/fixtures/minigame")
        getByName("test").resources.srcDir("../../../native/phaser-runtime/tests")
        if (providers.gradleProperty("avatarP0").orNull == "true") {
            getByName("communityDebug").apply {
                java.srcDir("../avatar-p0/java")
                manifest.srcFile("../avatar-p0/AndroidManifest.xml")
            }
            maybeCreate("androidTestCommunityDebug").java.srcDir("../avatar-p0/tests")
        }
        getByName("test").resources.srcDir("../../../../shared/fixtures/agent")
        getByName("test").resources.srcDir("../../../../shared/fixtures/miniservice/tools")
        getByName("debug").java.srcDir(layout.buildDirectory.dir("generated/host/debug"))
        getByName("main").java.srcDir(layout.buildDirectory.dir("generated/host/main"))
        getByName("main").java.srcDir(layout.buildDirectory.dir("generated/lynxImage"))
    }
}

if (phaserNative) {
    // A consistent package and companion index do not authorize arbitrary new code.
    val digest = file("../../../../shared/fixtures/minigame/phaser-canvas.sha256").readText().trim()
    require(digest.matches(Regex("[0-9a-f]{64}"))) { "Invalid Phaser fixture digest" }
    val webglDigest = file("../../../../shared/fixtures/minigame/phaser-webgl.sha256").readText().trim()
    require(webglDigest.matches(Regex("[0-9a-f]{64}")) && webglDigest != digest) { "Invalid Phaser WebGL digest" }
    androidComponents.onVariants(androidComponents.selector().withName("communityDebug")) { variant ->
        val fields = requireNotNull(variant.buildConfigFields)
        fields.put("PHASER_NATIVE", BuildConfigField("boolean", "true", null))
        fields.put("PHASER_WEBGL_DIGEST", BuildConfigField("String", "\"$webglDigest\"", null))
        fields.put("PHASER_DIGEST", BuildConfigField("String", "\"$digest\"", null))
    }
}

if (phaserReviewedRelease) {
    androidComponents.onVariants(androidComponents.selector().withName("officialRelease")) { variant ->
        val fields = requireNotNull(variant.buildConfigFields)
        fields.put("PHASER_REVIEWED_RELEASE", BuildConfigField("boolean", "true", null))
    }
}

// Official variants require a separately reviewed digest list.
androidComponents.beforeVariants(androidComponents.selector().withFlavor("distribution" to "official")) {
    it.enable = reviewedProfiles.isPresent
}

val hostSources = tasks.register<Sync>("hostSources") {
    from("../../../debug-verifier-overlay") {
        include("*.kt")
        // The previous key-only draft used a persistent, cross-session plaintext cache.
        exclude("HostQuickJs.kt", "SparklingVariantHooksImpl.kt", "HostCencMedia.kt")
        into("main")
    }
    from("../../../debug-verifier-overlay") {
        include("SparklingVariantHooksImpl.kt")
        into("debug")
    }
    filteringCharset = "UTF-8"
    filter { line -> line.replace("__PACKAGE__", "com.mydeepdesign.phub") }
    into(layout.buildDirectory.dir("generated/host"))
}
// Lynx 4.2's AAR invokes CloseableBitmap as a class. Fresco 3 exposes an
// interface. Compile upstream Java against the actual runtime for both variants.
val lynxImageSources by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
configurations.configureEach {
    if (name != lynxImageSources.name) {
        exclude(group = "org.lynxsdk.lynx", module = "lynx-service-image")
    }
}
val compileImageSources = tasks.register<Sync>("prepareLynxImageSources") {
    val archive = lynxImageSources.elements.map { artifacts ->
        val file = artifacts.single().asFile
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(hash == "55d35ef0c0fd913e17f3c7e288b915d9365694e3dbaa96624f6a928248651a90") {
            "Review Lynx image API compatibility before updating the pinned source archive"
        }
        file
    }
    from(zipTree(archive)) { include("com/lynx/service/image/**/*.java") }
    into(layout.buildDirectory.dir("generated/lynxImage"))
    filteringCharset = "UTF-8"
    // Fresco 3 widened the listener parameter to Drawable.
    filesMatching("**/LynxImageService.java") {
        filter { line -> line.replace("(AnimatedDrawable2 drawable)", "(Drawable drawable)")
            .replace("drawable.isRunning()", "animatedDrawable.isRunning()") }
    }
}
tasks.matching { it.name == "preCommunityDebugBuild" }.configureEach {
    dependsOn(demoAssets)
}
// Direct Gradle builds can bypass prepare.sh and pick up a pre-FFI JNI library.
val llamaSdk = androidComponents.sdkComponents.sdkDirectory
val verifyRigLlama = tasks.register("verifyRigLlama") {
    val library = file("src/main/jniLibs/arm64-v8a/libphub_llm.so")
    inputs.file(library)
    doLast {
        val bin = llamaSdk.get().asFile.resolve("ndk/27.0.12077973/toolchains/llvm/prebuilt")
        val nm = bin.listFiles().orEmpty().flatMap { root ->
            listOf(root.resolve("bin/llvm-nm"), root.resolve("bin/llvm-nm.exe"))
        }.firstOrNull { it.isFile } ?: error("Cannot locate llvm-nm in $bin")
        val probe = ProcessBuilder(nm.path, "-D", "--defined-only", library.path)
            .redirectErrorStream(true).start()
        val symbols = probe.inputStream.bufferedReader().use { it.readText() }
        check(probe.waitFor() == 0 && symbols.lineSequence().any { it.endsWith(" T phub_llama_v2") }) {
            "Rust role chat requires phub_llama_v2. Run bash build-llama.sh in flutter/android."
        }
    }
}
tasks.named("preBuild").configure {
    dependsOn(verifyRigLlama)
    dependsOn(hostSources, compileImageSources, commonAssets, miniGameAssets)
    if (legacyPolicy.isFile) dependsOn(legacyResources)
    if (phaserReviewedRelease) dependsOn(reviewedResources)
}

dependencies {
    implementation("org.godotengine:godot:4.4.1.stable")
    implementation("androidx.webkit:webkit:1.16.0")
    implementation(project(":iris"))
    implementation("io.github.junelegency:ai-elements-ui:0.7.0")
    lynxImageSources("org.lynxsdk.lynx:lynx-service-image:${libs.versions.lynxSdk.get()}:sources@jar")
    implementation(project(":service-runtime"))
    implementation(files("libs/sherpa.aar"))
    implementation("androidx.credentials:credentials:1.5.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation(libs.lynx.xelement.input)
    implementation(libs.lynx.xelement.video)
    implementation(libs.media3.common)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.datasource)
    implementation(libs.media3.hls)
    implementation(libs.media3.okhttp)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation("androidx.navigation3:navigation3-ui:1.2.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    implementation("com.tiktok.sparkling:sparkling:2.1.0-rc.36") {
        exclude(group = "org.lynxsdk.lynx", module = "lynx-service-devtool")
        exclude(group = "org.lynxsdk.lynx", module = "lynx-devtool")
        exclude(group = "org.lynxsdk.lynx", module = "debug-router")
        exclude(group = "org.lynxsdk.lynx", module = "base-devtool")
    }
    implementation("com.tiktok.sparkling:sparkling-method:2.1.0-rc.36")
    implementation(libs.okhttp)

    implementation(libs.fresco)
    implementation(libs.fresco.animated.gif)
    implementation(libs.fresco.animated.webp)
    implementation(libs.fresco.webp.support)
    implementation(libs.fresco.animated.base)
    implementation(libs.fresco.middleware)


    debugImplementation("com.tiktok.sparkling:sparkling-debug-tool:2.1.0-rc.36")

    // BEGIN SPARKLING AUTOLINK
    listOf(
        project(":sparkling-navigation"),
    ).forEach { dep -> add("implementation", dep) }
    // END SPARKLING AUTOLINK
}
if (qualitySandbox || providers.gradleProperty("videoSandbox").isPresent) tasks.named("preBuild").configure { dependsOn(videoTestSources) }
