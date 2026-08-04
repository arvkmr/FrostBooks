import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val liteRtVersion = "2.1.5"
val qnnRuntimeVersion = "2.44.0"
val npuRuntimeUrl =
    "https://github.com/google-ai-edge/LiteRT/releases/download/v$liteRtVersion/" +
        "litert_npu_runtime_libraries.zip"
val npuRuntimeSha256 =
    "fc08caac5212796b4e4b8b554931c95daf83e62dd41d848f6ca820a5a81dc347"
val npuRuntimeArchive =
    layout.buildDirectory.file("downloads/litert_npu_runtime_libraries-$liteRtVersion.zip")
val generatedQualcommJniDir = layout.buildDirectory.dir("generated/qualcommJni")

val prepareQualcommNpuRuntime by tasks.registering {
    val output = generatedQualcommJniDir.map {
        it.file("arm64-v8a/libLiteRtDispatch_Qualcomm.so")
    }
    inputs.property("runtimeUrl", npuRuntimeUrl)
    inputs.property("runtimeSha256", npuRuntimeSha256)
    outputs.file(output)
    doLast {
        val archive = npuRuntimeArchive.get().asFile
        archive.parentFile.mkdirs()

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        if (!archive.isFile || sha256(archive) != npuRuntimeSha256) {
            val temporary = File(archive.parentFile, archive.name + ".part")
            URI(npuRuntimeUrl).toURL().openStream().use { input ->
                temporary.outputStream().buffered().use { outputStream ->
                    input.copyTo(outputStream)
                }
            }
            check(sha256(temporary) == npuRuntimeSha256) {
                "SHA-256 mismatch for $npuRuntimeUrl"
            }
            check(temporary.renameTo(archive)) {
                "Could not move ${temporary.absolutePath} to ${archive.absolutePath}"
            }
        }

        val destination = output.get().asFile
        destination.parentFile.deleteRecursively()
        destination.parentFile.mkdirs()
        val entryName = "qualcomm_runtime_v75/src/main/jni/arm64-v8a/" +
            "libLiteRtDispatch_Qualcomm.so"
        ZipFile(archive).use { zip ->
            val entry = checkNotNull(zip.getEntry(entryName)) {
                "$entryName is missing from ${archive.name}"
            }
            zip.getInputStream(entry).use { input ->
                destination.outputStream().use { input.copyTo(it) }
            }
        }
    }
}

android {
    namespace = "com.krossreg.tts.qwen"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        ndk { abiFilters += setOf("arm64-v8a") }
        externalNativeBuild {
            cmake { cppFlags += listOf("-std=c++17") }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlinOptions { jvmTarget = "21" }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += setOf(
                "**/libc++_shared.so",
                "**/libtensorflowlite_jni.so",
                "**/libtensorflowlite_gpu_jni.so",
            )
            excludes += setOf(
                "**/libQnnDsp*.so",
                "**/libQnnGpu.so",
                "**/libQnnHtpV68*.so",
                "**/libQnnHtpPrepare.so",
            )
        }
    }

    sourceSets.getByName("main").jniLibs.srcDir(
        layout.buildDirectory.dir("generated/qualcommJni").get().asFile,
    )
}

tasks.named("preBuild") { dependsOn(prepareQualcommNpuRuntime) }

dependencies {
    api(project(":tts_engine_api"))
    implementation("com.google.ai.edge.litert:litert:$liteRtVersion")
    implementation("com.qualcomm.qti:qnn-runtime:$qnnRuntimeVersion")
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.gson)
    testImplementation(libs.junit)
}
