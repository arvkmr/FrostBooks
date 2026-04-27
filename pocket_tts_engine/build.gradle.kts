import org.gradle.api.tasks.Exec

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// ── ORT AAR extraction ──────────────────────────────────────────────────────
// Resolves the QNN AAR without pulling its transitive deps into the main
// compile classpath, then unzips headers + .so for each ABI into
// src/main/cpp/ort/ so CMake can IMPORT it at a stable local path.
val ortAarConfig: Configuration by configurations.creating {
    isTransitive = false
}

val extractOrt by tasks.registering {
    val outDir = layout.projectDirectory.dir("src/main/cpp/ort")

    // Declare inputs/outputs so Gradle skips the task on subsequent builds
    // if nothing has changed (standard up-to-date checking).
    inputs.property("ortVersion", "1.25.0")
    outputs.dir(outDir)

    doLast {
        val aar = ortAarConfig.resolvedConfiguration.resolvedArtifacts
            .first { it.name.contains("onnxruntime") }.file

        delete(outDir)

        copy {
            from(zipTree(aar)) {
                // Pull headers and both ABIs; CMake picks the right ABI at
                // configure time via ANDROID_ABI.
                include("headers/**")
                include("jni/arm64-v8a/libonnxruntime.so")
            }
            into(outDir)
            eachFile {
                path = when {
                    // headers/onnxruntime_cxx_api.h → include/onnxruntime_cxx_api.h
                    path.startsWith("headers/") ->
                        "include/" + path.removePrefix("headers/")
                    // jni/arm64-v8a/libonnxruntime.so → lib/arm64-v8a/libonnxruntime.so
                    path.startsWith("jni/") ->
                        "lib/" + path.removePrefix("jni/")
                    else -> path
                }
            }
            includeEmptyDirs = false
        }
        logger.lifecycle("ORT native libs extracted to ${outDir.asFile}")
    }
}

// ── Android config ──────────────────────────────────────────────────────────
android {
    namespace = "com.example.pocket_tts_engine"
    compileSdk = 36

    buildFeatures {
        prefab = false   // Not needed — we link manually via the extracted path
    }


    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                cppFlags("-O3", "-fexceptions", "-frtti")
                arguments("-DANDROID_STL=c++_shared")
            }
        }

        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        jniLibs {
            pickFirsts.add("lib/arm64-v8a/libonnxruntime.so")

        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    // The QNN AAR — used both as a runtime dependency AND resolved by
    // ortAarConfig above to extract native files for CMake.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.25.0") {
        //exclude(group = "com.qualcomm.qti", module = "qnn-runtime")
    }
    ortAarConfig("com.microsoft.onnxruntime:onnxruntime-android:1.25.0")  // ← did this one get changed too?

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
}

tasks.named("preBuild") {
    dependsOn(extractOrt)
}

tasks.register<Exec>("fetchPocketTtsAssets") {
    workingDir = projectDir
    commandLine("powershell", "-ExecutionPolicy", "Bypass", "-File", "fetch_assets.ps1")
}

//val copyQnnLibs by tasks.registering(Copy::class) {
//    val qnnSdk = "C:\\Users\\Arveen\\Documents\\v2.45.0\\qairt\\2.45.0.260326"
//    val outDir = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a")
//
//    // Coverage:
//    //   V68 → Snapdragon 8cx Gen 3, 7c+ Gen 3
//    //   V69 → Snapdragon 8 Gen 1 / 8+ Gen 1 / 7+ Gen 2, QCM6490
//    //   V73 → Snapdragon 8 Gen 2 / 7 Gen 3 / X Elite (some)
//    //   V75 → Snapdragon 8 Gen 3 / 8s Gen 3   ← S24 Ultra
//    //   V79 → Snapdragon 8 Elite (8 Gen 4) / X2 Elite
//    //
//    // Adds ~70 MB to arm64-v8a slice; users only download their ABI's slice
//    // via App Bundle, and only the matching skel is dlopen'd at runtime.
//    val hexagonVersions = listOf(68, 69, 73, 75, 79)
//
//    // ── Core QNN runtime libs (~10 MB total) ────────────────────────────
//    // libQnnHtp.so          : the EP entry point
//    // libQnnSystem.so       : platform info + SoC detection
//    // libQnnHtpPrepare.so   : graph compilation on host CPU before NPU offload
//    from("$qnnSdk/lib/aarch64-android") {
//        include(
//            "libQnnHtp.so",
//            "libQnnSystem.so",
//            "libQnnHtpPrepare.so"
//        )
//    }
//
//    // ── Per-Hexagon-version dispatch stubs (~50–80 KB each) ─────────────
//    // libQnnHtp.so picks the right one at runtime based on SoC.
//    from("$qnnSdk/lib/aarch64-android") {
//        include(hexagonVersions.map { "libQnnHtpV${it}Stub.so" })
//    }
//
//    // ── Per-Hexagon-version DSP skels (~10 MB each) ─────────────────────
//    // The actual code that runs on the Hexagon NPU. Loaded over FastRPC by
//    // the matching stub. Lives under hexagon-vNN/unsigned/ in the SDK.
//    hexagonVersions.forEach { v ->
//        from("$qnnSdk/lib/hexagon-v${v}/unsigned") {
//            include("libQnnHtpV${v}Skel.so")
//        }
//    }
//
//    into(outDir)
//
//    // Make missing files a hard failure rather than silently shipping a
//    // half-populated jniLibs directory. If your QNN SDK is too old for V79,
//    // the build dies here with a clear message instead of users hitting
//    // QNN_DEVICE_ERROR_INVALID_CONFIG at runtime.
//    doLast {
//        val expected = buildList {
//            addAll(listOf("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpPrepare.so"))
//            hexagonVersions.forEach {
//                add("libQnnHtpV${it}Stub.so")
//                add("libQnnHtpV${it}Skel.so")
//            }
//        }
//        val missing = expected.filterNot { outDir.file(it).asFile.exists() }
//        if (missing.isNotEmpty()) {
//            throw GradleException(
//                "Missing QNN libs after copy: ${missing.joinToString()}\n" +
//                        "Check that QNN_SDK_ROOT ($qnnSdk) contains all expected " +
//                        "Hexagon versions. Newer SDKs add V79+; older ones may lack V75/V79."
//            )
//        }
//        logger.lifecycle(
//            "QNN libs copied to ${outDir.asFile} (${expected.size} files, " +
//                    "Hexagon V${hexagonVersions.first()}–V${hexagonVersions.last()})"
//        )
//    }
//}

//tasks.named("preBuild") { dependsOn(copyQnnLibs) }