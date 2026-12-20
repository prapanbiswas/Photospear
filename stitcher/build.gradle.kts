import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

val thirdPartyDir = file("../cpp/third_party")
val hasThirdPartySources = file("$thirdPartyDir/libjpeg-turbo/CMakeLists.txt").isFile &&
    file("$thirdPartyDir/nlohmann/json.hpp").isFile

fun hasPrebuiltOpenCv(abi: String): Boolean {
    val base = file("$thirdPartyDir/opencv-android/$abi")
    val cmakeOk = file("$base/sdk/sdk/native/jni/OpenCVConfig.cmake").isFile ||
        file("$base/sdk/native/jni/OpenCVConfig.cmake").isFile
    val jpegOk = file("$base/jpeg/lib/libjpeg.a").isFile
    return cmakeOk && jpegOk
}

val availableDebugAbis = listOf("arm64-v8a", "x86_64").filter { hasPrebuiltOpenCv(it) }
val hasNativeDeps = hasThirdPartySources && hasPrebuiltOpenCv("arm64-v8a")

if (!hasNativeDeps) {
    logger.warn(
        "Skipping native stitcher CMake build: cpp/third_party sources or prebuilt static " +
            "OpenCV/libjpeg-turbo SDK not found. Run scripts/fetch_third_party.sh and " +
            "scripts/build_opencv_android.sh to enable libspherecam_stitcher.so."
    )
}

android {
    namespace = "app.spherecam.stitcher"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")

        if (hasNativeDeps) {
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DSPHERECAM_ANDROID=ON",
                        "-DANDROID_STL=c++_shared",
                        "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                        "-DCMAKE_BUILD_TYPE=Release"
                    )
                }
            }
        }
    }

    buildTypes {
        release {
            if (hasNativeDeps) {
                ndk {
                    abiFilters += listOf("arm64-v8a")
                }
            }
        }
        debug {
            if (hasNativeDeps) {
                ndk {
                    abiFilters += availableDebugAbis
                }
            }
        }
    }

    if (hasNativeDeps) {
        externalNativeBuild {
            cmake {
                path = file("../cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            pickFirsts += "**/libc++_shared.so"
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

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    // OpenCV 4.14.0 is linked statically from cpp/third_party/opencv-android via scripts/build_opencv_android.sh
    // because Maven org.opencv:opencv:4.14.0's libopencv_java4.so omits cv::detail::BestOf2NearestMatcher.

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}
