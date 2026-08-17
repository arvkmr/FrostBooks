import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val qwenRuntimeProfile = providers.gradleProperty("qwenRuntimeProfile")
    .orElse("qualcomm_fast")
    .get()
check(qwenRuntimeProfile in setOf("qualcomm_fast", "universal")) {
    "Unsupported qwenRuntimeProfile '$qwenRuntimeProfile'; use qualcomm_fast or universal"
}
val isQualcommFastProfile = qwenRuntimeProfile == "qualcomm_fast"
val qwenTalkerCache = providers.gradleProperty("qwenTalkerCache")
    .orElse("auto")
    .get()
    .lowercase()
val qwenCodecContext = providers.gradleProperty("qwenCodecContext")
    .orElse("1")
    .get()
    .toInt()
check(qwenCodecContext in 1..25) {
    "qwenCodecContext must be between 1 and 25 frames"
}
check(qwenTalkerCache in setOf("auto", "256", "512", "experimental-int4-512")) {
    "Unsupported qwenTalkerCache '$qwenTalkerCache'; use auto, 256, 512, or " +
        "experimental-int4-512"
}
val liteRtVersion = if (isQualcommFastProfile) "2.1.5" else "2.1.6"
val qnnRuntimeVersion = if (isQualcommFastProfile) "2.44.0" else "2.47.0"
val qualcommSdkVersion = if (isQualcommFastProfile) {
    "QAIRT_2.44.0"
} else {
    "QAIRT_2.47.0.260601"
}
val npuRuntimeUrl =
    "https://github.com/google-ai-edge/LiteRT/releases/download/v$liteRtVersion/" +
        "litert_npu_runtime_libraries.zip"
val npuRuntimeSha256 = if (isQualcommFastProfile) {
    "fc08caac5212796b4e4b8b554931c95daf83e62dd41d848f6ca820a5a81dc347"
} else {
    "98aabbdce8607f6dc6ab7cb92217326eef24a8c97b973b69e62bd0ce14b7495b"
}
val npuRuntimeArchive =
    layout.buildDirectory.file("downloads/litert_npu_runtime_libraries-$liteRtVersion.zip")
val generatedQualcommJniDir =
    layout.buildDirectory.dir("generated/qualcommJni-$qwenRuntimeProfile")
val mediaTekDispatch =
    layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libLiteRtDispatch_MediaTek.so")
val mediaTekProvenance =
    layout.projectDirectory.file(
        "src/main/assets/qwen_tts/libLiteRtDispatch_MediaTek.provenance.json",
    )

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

val verifyMediaTekNpuRuntime by tasks.registering {
    doLast {
        if (isQualcommFastProfile) {
            logger.lifecycle(
                "MediaTek NPU is disabled in the Qualcomm fast profile; " +
                    "build with -PqwenRuntimeProfile=universal for LiteRT 2.1.6 MediaTek support",
            )
            return@doLast
        }
        val library = mediaTekDispatch.asFile
        if (!library.isFile) {
            logger.lifecycle(
                "MediaTek dispatch is not installed; exact MediaTek companions " +
                    "will use the FP32 CPU fallback",
            )
            return@doLast
        }
        val provenance = mediaTekProvenance.asFile
        check(provenance.isFile) {
            "${provenance.absolutePath} is required when MediaTek dispatch is packaged"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        library.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val record = provenance.readText()
        check(record.contains("\"litert_version\": \"2.1.6\"")) {
            "MediaTek dispatch provenance is not for LiteRT 2.1.6"
        }
        check(
            record.contains(
                "\"litert_source_sha\": " +
                    "\"1461b6b2def31713f5c71446eab844aae05d02e9\"",
            ),
        ) {
            "MediaTek dispatch provenance has the wrong LiteRT source commit"
        }
        check(record.contains("\"binary_sha256\": \"$sha256\"")) {
            "MediaTek dispatch does not match its provenance SHA-256"
        }
        check(record.contains("\"elf_load_alignment\": 16384")) {
            "MediaTek dispatch provenance does not record 16 KiB alignment"
        }
        check(Regex("\"binary_build_id\"\\s*:\\s*\"[0-9a-fA-F]+\"").containsMatchIn(record)) {
            "MediaTek dispatch provenance does not record an ELF build ID"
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
        buildConfigField("String", "QWEN_RUNTIME_PROFILE", "\"$qwenRuntimeProfile\"")
        buildConfigField("String", "QWEN_TALKER_CACHE", "\"$qwenTalkerCache\"")
        buildConfigField("int", "QWEN_CODEC_CONTEXT", qwenCodecContext.toString())
        buildConfigField("String", "QWEN_LITERT_VERSION", "\"$liteRtVersion\"")
        buildConfigField("String", "QWEN_QNN_VERSION", "\"$qnnRuntimeVersion\"")
        buildConfigField("String", "QWEN_QUALCOMM_SDK", "\"$qualcommSdkVersion\"")
        buildConfigField("boolean", "QWEN_MEDIATEK_NPU_ENABLED", (!isQualcommFastProfile).toString())
        buildConfigField(
            "boolean",
            "QWEN_QUALCOMM_VENDOR_QUALIFIED_ARTIFACT",
            (!isQualcommFastProfile).toString(),
        )
    }

    buildFeatures { buildConfig = true }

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
            // LiteRT DispatchDelegate requires a filesystem directory and
            // does not load dispatch implementations from base.apk!/lib.
            // The application also enables extraction; ELF segment alignment
            // remains independently audited at 16 KiB.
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
            if (isQualcommFastProfile) {
                excludes += "**/libLiteRtDispatch_MediaTek.so"
            }
        }
    }

    sourceSets.getByName("main").jniLibs.srcDir(
        generatedQualcommJniDir.get().asFile,
    )
}

tasks.named("preBuild") {
    dependsOn(prepareQualcommNpuRuntime, verifyMediaTekNpuRuntime)
}

dependencies {
    api(project(":tts_engine_api"))
    implementation("com.google.ai.edge.litert:litert:$liteRtVersion")
    implementation("com.qualcomm.qti:qnn-runtime:$qnnRuntimeVersion")
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.gson)
    testImplementation(libs.junit)
}
