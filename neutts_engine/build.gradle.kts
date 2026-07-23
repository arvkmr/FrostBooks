plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val ortAarConfig: Configuration by configurations.creating {
    isTransitive = false
}

val extractOrt by tasks.registering {
    val outDir = layout.buildDirectory.dir("ort")
    inputs.property("ortVersion", "1.25.0")
    outputs.dir(outDir)

    doLast {
        val aar = ortAarConfig.resolvedConfiguration.resolvedArtifacts
            .first { it.name.contains("onnxruntime") }.file
        val destination = outDir.get().asFile
        delete(destination)
        copy {
            from(zipTree(aar)) {
                include("headers/**")
                include("jni/arm64-v8a/libonnxruntime.so")
            }
            into(destination)
            eachFile {
                path = when {
                    path.startsWith("headers/") -> "include/" + path.removePrefix("headers/")
                    path.startsWith("jni/") -> "lib/" + path.removePrefix("jni/")
                    else -> path
                }
            }
            includeEmptyDirs = false
        }
    }
}

android {
    namespace = "com.neuphonic.neutts"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                cFlags("-O3", "-DNDEBUG")
                cppFlags("-O3", "-DNDEBUG", "-fexceptions", "-frtti")
                arguments(
                    "-DANDROID_STL=c++_shared",
                    "-DNEUTTS_ORT_DIR=${layout.buildDirectory.dir("ort").get().asFile.absolutePath}",
                )
            }
        }

        ndk {
            abiFilters.add("arm64-v8a")
        }

        consumerProguardFiles("consumer-rules.pro")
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

    packaging {
        jniLibs.pickFirsts.add("lib/arm64-v8a/libonnxruntime.so")
    }

    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.25.0")
    ortAarConfig("com.microsoft.onnxruntime:onnxruntime-android:1.25.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:core:1.7.0")
}

tasks.named("preBuild") {
    dependsOn(extractOrt)
}
