plugins {
    id("mihon.library")
    kotlin("android")
}

android {
    namespace = "chimahon.local.ocr"
    ndkVersion = "29.0.14206865"

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild {
            cmake {
                cppFlags("-std=c++17")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        getByName("debug") {
            externalNativeBuild {
                cmake {
                    abiFilters(
                        *(providers.gradleProperty("chimahon.debugAbi").orNull ?: "arm64-v8a")
                            .split(",").map(String::trim).toTypedArray(),
                    )
                    val keepNativeDebugSymbols = providers.gradleProperty("chimahon.nativeDebugSymbols").orNull.toBoolean()
                    if (!keepNativeDebugSymbols) {
                        cFlags("-g0")
                        cppFlags("-g0")
                    }
                }
            }
        }
    }
}

dependencies {
    implementation(project(":chimahon"))
    implementation(project(":chimahon-upscaler"))
    implementation(project(":presentation-core"))
    implementation(project(":domain"))

    implementation(platform(kotlinx.coroutines.bom))
    implementation(kotlinx.coroutines.core)
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")

    implementation(compose.foundation)
    implementation(compose.material3.core)

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("junit:junit:4.13.2")
}

val cleanNative = providers.gradleProperty("chimahon.cleanNative").orNull.toBoolean() ||
    providers.environmentVariable("CI").isPresent
tasks.matching { it.name.startsWith("externalNativeBuildClean") }.configureEach {
    enabled = cleanNative
}
