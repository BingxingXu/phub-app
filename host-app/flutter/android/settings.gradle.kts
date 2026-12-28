pluginManagement {
    val flutterSdk = java.util.Properties().run {
        file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
        getProperty("flutter.sdk") ?: System.getenv("FLUTTER_ROOT") ?: error("Run flutter pub get in host-app/flutter")
    }
    // Offline builders may supply the plugin compiled from the same pinned SDK.
    val pluginCache = System.getenv("PHUB_FLUTTER_PLUGIN_REPO")
    if (pluginCache == null) {
        includeBuild("$flutterSdk/packages/flutter_tools/gradle")
    } else {
        repositories.maven { url = uri(pluginCache); content { includeGroup("dev.flutter.plugin") } }
        resolutionStrategy.eachPlugin {
            if (requested.id.id.startsWith("dev.flutter.")) useModule("dev.flutter.plugin:gradle:1.0.0")
        }
    }
    repositories {
        System.getenv("PHUB_MAVEN_REPO")?.let { maven { url = uri(it) } }
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

buildscript {
    repositories {
        System.getenv("PHUB_MAVEN_REPO")?.let { maven { url = uri(it) } }
        google()
        mavenCentral()
    }
    dependencies {
        classpath("org.lynxsdk.lynx:lynx-library-plugin:3.9.0")
    }
}

plugins {
    id("dev.flutter.flutter-plugin-loader") version "1.0.0"
    id("com.android.application") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
}

apply(plugin = "org.lynxsdk.library-settings")

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        System.getenv("PHUB_MAVEN_REPO")?.let { maven { url = uri(it) } }
        google()
        mavenCentral()
        run {
            maven {
                val storage = System.getenv("FLUTTER_STORAGE_BASE_URL") ?: "https://storage.googleapis.com"
                url = uri("${storage.trimEnd('/')}/download.flutter.io")
                content { includeGroup("io.flutter") }
            }
        }
    }
}

rootProject.name = "phub"
include(":app", ":service-runtime", ":iris")

// BEGIN SPARKLING AUTOLINK
val sparklingAutolinkProjects =
    listOf<Pair<String, java.io.File>>(
        "sparkling-navigation" to file("node_modules/sparkling-navigation/android"),
    )
sparklingAutolinkProjects.forEach { (name, dir) ->
    include(":$name")
    project(":$name").projectDir = dir
}
// END SPARKLING AUTOLINK
