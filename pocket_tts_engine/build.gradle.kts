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
                include("jni/armeabi-v7a/libonnxruntime.so")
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

// Hook extraction before any source compilation — CMake runs as part of
// externalNativeBuild which is triggered by preBuild.
tasks.named("preBuild") {
    dependsOn(extractOrt)
}

// ── Android config ──────────────────────────────────────────────────────────
android {
    namespace = "com.example.pocket_tts_engine"
    compileSdk = 36

    buildFeatures {
        prefab = false   // Not needed — we link manually via the extracted path
    }

    packagingOptions {
        // Safety net: if the AAR's .so somehow still conflicts at packaging
        // time, always prefer the QNN-enabled copy from the AAR.
        pickFirst("lib/arm64-v8a/libonnxruntime.so")
        pickFirst("lib/armeabi-v7a/libonnxruntime.so")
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
            abiFilters.add("armeabi-v7a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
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
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.25.0")
    ortAarConfig("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.25.0")

    implementation("com.qualcomm.qti:qnn-runtime:2.42.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
}

tasks.register<Exec>("fetchPocketTtsAssets") {
    workingDir = projectDir
    commandLine("powershell", "-ExecutionPolicy", "Bypass", "-File", "fetch_assets.ps1")
}