import org.gradle.api.tasks.Exec

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Keep in step with the app module's abiFilters.
val supportedAbis = listOf("armeabi-v7a", "arm64-v8a", "x86_64")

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
    inputs.property("ortVersion", "1.27.0")
    inputs.property("supportedAbis", supportedAbis)
    outputs.dir(outDir)

    doLast {
        val aar = ortAarConfig.resolvedConfiguration.resolvedArtifacts
            .first { it.name.contains("onnxruntime") }.file

        delete(outDir)

        copy {
            from(zipTree(aar)) {
                // Pull headers and every supported ABI; CMake picks the right one at
                // configure time via ANDROID_ABI.
                include("headers/**")
                supportedAbis.forEach { abi ->
                    include("jni/$abi/libonnxruntime.so")
                }
            }
            into(outDir)
            eachFile {
                path = when {
                    // headers/onnxruntime_cxx_api.h → include/onnxruntime_cxx_api.h
                    path.startsWith("headers/") ->
                        "include/" + path.removePrefix("headers/")
                    // jni/<abi>/libonnxruntime.so → lib/<abi>/libonnxruntime.so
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
            abiFilters.addAll(supportedAbis)
        }
    }

    // Keep one offline bootstrap voice. Every other catalog voice is downloaded
    // and generated on demand, so packaging all 21 embeddings only bloats the app.
    androidResources {
        ignoreAssetsPattern = listOf(
            "!.svn", "!.git", "!.ds_store", "!*.scc", ".*", "<dir>_*",
            "!CVS", "!thumbs.db", "!picasa.ini", "!*~",
            "alba.safetensors", "azelma.safetensors", "bill_boerst.safetensors",
            "caro_davy.safetensors", "charles.safetensors", "cosette.safetensors",
            "eponine.safetensors", "eve.safetensors", "fantine.safetensors",
            "george.safetensors", "jane.safetensors", "javert.safetensors",
            "jean.safetensors", "marius.safetensors", "mary.safetensors",
            "michael.safetensors", "paul.safetensors", "peter_yearsley.safetensors",
            "stuart_bell.safetensors", "vera.safetensors",
        ).joinToString(":")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        jniLibs {
            pickFirsts.addAll(supportedAbis.map { abi -> "lib/$abi/libonnxruntime.so" })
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
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.27.0") {
        //exclude(group = "com.qualcomm.qti", module = "qnn-runtime")
    }
    ortAarConfig("com.microsoft.onnxruntime:onnxruntime-android:1.27.0")

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    testImplementation(libs.junit)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.espresso.core)
}

tasks.named("preBuild") {
    dependsOn(extractOrt)
}

tasks.register<Exec>("fetchPocketTtsAssets") {
    workingDir = projectDir
    commandLine("powershell", "-ExecutionPolicy", "Bypass", "-File", "fetch_assets.ps1")
}
