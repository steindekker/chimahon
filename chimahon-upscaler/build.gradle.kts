import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.net.URI
import java.util.zip.ZipInputStream

plugins {
    id("mihon.library")
    kotlin("android")
}

abstract class EnsureNcnnSdkTask : DefaultTask() {
    @get:Input
    abstract val ncnnUrl: Property<String>

    @get:Input
    abstract val archiveName: Property<String>

    @get:OutputDirectory
    abstract val ncnnRootDir: DirectoryProperty

    @TaskAction
    fun run() {
        val root = ncnnRootDir.get().asFile
        val sdkDir = root.resolve(archiveName.get())
        val marker = sdkDir.resolve("arm64-v8a/lib/libncnn.so")
        if (marker.isFile) return

        root.mkdirs()
        val zipFile = root.resolve("${archiveName.get()}.zip")
        if (!zipFile.isFile) {
            logger.lifecycle("Downloading ${archiveName.get()}...")
            URI(ncnnUrl.get()).toURL().openStream().use { input ->
                zipFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = root.resolve(entry.name)
                if (!outFile.canonicalPath.startsWith(root.canonicalPath)) {
                    throw SecurityException("Zip entry outside target dir: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile.mkdirs()
                    outFile.outputStream().use { zis.copyTo(it) }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        zipFile.delete()
    }
}

abstract class SyncNcnnJniLibsTask : DefaultTask() {
    @get:Input
    abstract val archiveName: Property<String>

    @get:OutputDirectory
    abstract val ncnnRootDir: DirectoryProperty

    @get:OutputDirectory
    abstract val jniLibsOutDir: DirectoryProperty

    @TaskAction
    fun run() {
        val sdkDir = ncnnRootDir.get().asFile.resolve(archiveName.get())
        val outRoot = jniLibsOutDir.get().asFile
        listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64").forEach { abi ->
            val src = sdkDir.resolve("$abi/lib/libncnn.so")
            if (src.isFile) {
                val dst = outRoot.resolve("$abi/libncnn.so")
                dst.parentFile.mkdirs()
                if (!dst.isFile || dst.length() != src.length()) {
                    src.copyTo(dst, overwrite = true)
                }
            }
        }
    }
}

val ncnnVersion = "20261020"
val ncnnArchiveName = "ncnn-$ncnnVersion-android-vulkan-shared"
val ncnnUrlValue = "https://github.com/Tencent/ncnn/releases/download/$ncnnVersion/$ncnnArchiveName.zip"
val ncnnRootDirectory = layout.projectDirectory.dir(".ncnn")
val ncnnSdkDir = ncnnRootDirectory.dir(ncnnArchiveName).asFile
val ncnnJniLibsDir = layout.buildDirectory.dir("generated/ncnnJniLibs")

val ensureNcnnSdk by tasks.registering(EnsureNcnnSdkTask::class) {
    ncnnUrl.set(ncnnUrlValue)
    archiveName.set(ncnnArchiveName)
    ncnnRootDir.set(ncnnRootDirectory)
}

val syncNcnnJniLibs by tasks.registering(SyncNcnnJniLibsTask::class) {
    dependsOn(ensureNcnnSdk)
    archiveName.set(ncnnArchiveName)
    ncnnRootDir.set(ncnnRootDirectory)
    jniLibsOutDir.set(ncnnJniLibsDir)
}

android {
    namespace = "chimahon.upscaler"
    ndkVersion = "29.0.14206865"

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                cppFlags("-std=c++17", "-O3", "-fno-exceptions", "-fno-rtti")
                arguments("-DNCNN_SDK_DIR=${ncnnSdkDir.absolutePath}")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(ncnnJniLibsDir)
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

tasks.configureEach {
    if (name.startsWith("configureCMake") || (name.startsWith("pre") && name.endsWith("Build"))) {
        dependsOn(ensureNcnnSdk, syncNcnnJniLibs)
    }
}

dependencies {
    implementation(platform(kotlinx.coroutines.bom))
    implementation(kotlinx.coroutines.core)
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")

    testImplementation(libs.bundles.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

val cleanNative = providers.gradleProperty("chimahon.cleanNative").orNull.toBoolean() ||
    providers.environmentVariable("CI").isPresent
tasks.matching { it.name.startsWith("externalNativeBuildClean") }.configureEach {
    enabled = cleanNative
}
