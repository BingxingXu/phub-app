plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.mydeepdesign.phub.runtime"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 24
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64") }
        consumerProguardFiles("consumer-rules.pro")
    }
    buildFeatures { aidl = true }
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("../../../native/service-runtime/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main").java.srcDir(layout.buildDirectory.dir("generated/bridge"))
}

val bridgeSources = tasks.register<Sync>("bridgeSources") {
    from("../../../debug-verifier-overlay") { include("HostQuickJs.kt") }
    filteringCharset = "UTF-8"
    filter { line -> line.replace("__PACKAGE__", "com.mydeepdesign.phub") }
    into(layout.buildDirectory.dir("generated/bridge"))
}
tasks.named("preBuild").configure { dependsOn(bridgeSources) }
