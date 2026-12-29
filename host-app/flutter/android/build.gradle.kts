buildscript {
    repositories {
        System.getenv("PHUB_MAVEN_REPO")?.let { maven { url = uri(it) } }
        google()
        mavenCentral()
    }
    dependencies {
        classpath("org.lynxsdk.lynx:lynx-library-plugin:4.2.0")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.android.library) apply false
}

// Use the pinned host toolchain for the BLE plugin's legacy buildscript too.
subprojects {
    if (name == "bluetooth_low_energy_android" || name == "permission_handler_android") {
        buildscript.configurations.configureEach {
            // Already supplied by the root plugins block above.
            exclude(group = "com.android.tools.build", module = "gradle")
            exclude(group = "org.jetbrains.kotlin", module = "kotlin-gradle-plugin")
        }
    }
    plugins.withId("com.android.library") {
        if (name == "jni" || name == "jni_flutter") {
            extensions.configure<com.android.build.api.variant.LibraryAndroidComponentsExtension> {
                finalizeDsl {
                    it.ndkVersion = "27.0.12077973"
                    it.compileSdk = 36
                    if (project.name == "jni") it.externalNativeBuild.cmake.version = "3.22.1"
                }
            }
        }
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            buildToolsVersion = providers.gradleProperty("phubBuildTools").getOrElse("37.0.0")
        }
    }
}

subprojects {
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.lynxsdk.lynx") {
                if (requested.name == "primjs") useVersion("4.2.1")
                else if (requested.name == "lynx" || requested.name.startsWith("lynx-") || requested.name.startsWith("xelement") || requested.name == "base-devtool") useVersion("4.2.0")
            }
        }
    }
}

// Lynx publishes the legacy extensions runtime against a different Kotlin line.
subprojects {
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.jetbrains.kotlin") {
                useVersion(if (requested.name == "kotlin-android-extensions-runtime") "2.0.21" else rootProject.libs.versions.kotlin.get())
            }
        }
    }
}
