import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "app.spherecam"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "app.spherecam"
        minSdk = 26
        targetSdk = 36

        val rawAppVersion = providers.gradleProperty("APP_VERSION").orElse("0.1.0").get().trim()
        val versionParts = Regex("""^(\d+)\.(\d+)\.(\d+)$""").matchEntire(rawAppVersion)?.destructured
            ?: error("Invalid APP_VERSION '$rawAppVersion'. Expected MAJOR.MINOR.PATCH (e.g. 0.1.0).")
        val (majorStr, minorStr, patchStr) = versionParts
        val major = majorStr.toInt()
        val minor = minorStr.toInt()
        val patch = patchStr.toInt()
        require(minor in 0..99 && patch in 0..99) {
            "APP_VERSION minor and patch must be in 0..99 for deterministic versionCode formula."
        }
        // Deterministic formula: major * 10000 + minor * 100 + patch (e.g. 0.1.0 -> 100, 1.2.3 -> 10203).
        versionCode = major * 10000 + minor * 100 + patch
        versionName = rawAppVersion
    }

    // Do not remove or modify these signingConfigs. They are necessary for building, installing,
    // and updating Android apps in AI Studio.
    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
            storeFile = file(keystorePath)
            storePassword = System.getenv("STORE_PASSWORD")
            keyAlias = "upload"
            keyPassword = System.getenv("KEY_PASSWORD")
        }
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            ndk {
                abiFilters += listOf("arm64-v8a")
                // Export symbol table (without stripping .so inside APK beyond AGP defaults) for Play Console native crash symbolication.
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
            // AI Studio.
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
            // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
            // AI Studio.
            signingConfig = signingConfigs.getByName("debugConfig")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            pickFirsts += "**/libc++_shared.so"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":stitcher"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Archive R8 mapping and unused-code usage reports alongside release outputs for crash symbolication.
tasks.register<Copy>("archiveReleaseMappings") {
    mustRunAfter("minifyReleaseWithR8", "bundleRelease")
    val mappingFile = layout.buildDirectory.file("outputs/mapping/release/mapping.txt")
    val usageFile = layout.buildDirectory.file("outputs/mapping/release/usage.txt")
    from(mappingFile, usageFile)
    into(layout.buildDirectory.dir("outputs/release-mappings/${android.defaultConfig.versionName}-${android.defaultConfig.versionCode}"))
    onlyIf { mappingFile.get().asFile.exists() || usageFile.get().asFile.exists() }
}

