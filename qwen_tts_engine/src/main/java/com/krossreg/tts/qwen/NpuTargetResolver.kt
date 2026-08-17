/*
 * Copyright 2026 The Google AI Edge Authors. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.krossreg.tts.qwen

import android.content.Context
import android.os.Build
import com.google.ai.edge.litert.NpuCompatibilityChecker
import com.krossreg.tts.api.TtsNpuVendor
import java.io.File
import java.util.zip.ZipFile

internal enum class QwenNpuVendor(
    val manifestValue: String,
    val apiValue: TtsNpuVendor,
    val dispatchLibrary: String,
) {
    QUALCOMM("qualcomm", TtsNpuVendor.QUALCOMM, "libLiteRtDispatch_Qualcomm.so"),
    MEDIATEK("mediatek", TtsNpuVendor.MEDIATEK, "libLiteRtDispatch_MediaTek.so"),
}

internal data class ResolvedNpuTarget(
    val vendor: QwenNpuVendor,
    val socModel: String,
    val artifact: String,
)

internal data class NpuDeviceInfo(
    val apiLevel: Int,
    val supportedAbis: List<String>,
    val socModel: String?,
    val board: String?,
    val device: String?,
    val hardware: String?,
)

internal interface NpuRuntimeProbe {
    fun isDeviceSupported(vendor: QwenNpuVendor): Boolean
    fun isDispatchPackaged(vendor: QwenNpuVendor): Boolean
}

internal data class NpuResolution(
    val target: ResolvedNpuTarget? = null,
    val fallbackReason: String? = null,
)

class NpuTargetResolver internal constructor(
    private val deviceInfo: NpuDeviceInfo,
    private val runtimeProbe: NpuRuntimeProbe,
) {
    internal fun resolve(install: ValidatedQwenInstall): NpuResolution {
        if (!install.npuEligible) {
            return NpuResolution(
                fallbackReason = install.npuUnavailableReason
                    ?: "Reinstall Qwen models with a schema-2 manifest for NPU use",
            )
        }
        if (deviceInfo.supportedAbis.none { it.equals(ARM64, ignoreCase = true) }) {
            return NpuResolution(fallbackReason = "NPU execution requires ARM64")
        }
        if (deviceInfo.apiLevel < MIN_NPU_API) {
            return NpuResolution(
                fallbackReason = "NPU execution requires Android API $MIN_NPU_API or newer",
            )
        }
        val (vendor, soc) = canonicalTarget(deviceInfo)
            ?: return NpuResolution(fallbackReason = "Cannot determine an exact NPU SoC target")
        if (vendor == QwenNpuVendor.MEDIATEK && !BuildConfig.QWEN_MEDIATEK_NPU_ENABLED) {
            return NpuResolution(
                fallbackReason =
                    "MediaTek NPU requires the universal LiteRT 2.1.6 runtime profile",
            )
        }
        if (!runtimeProbe.isDeviceSupported(vendor)) {
            return NpuResolution(
                fallbackReason = "LiteRT does not report ${vendor.apiValue.displayName} compatibility",
            )
        }
        val artifact = install.manifest.artifacts.singleOrNull {
            it.role == QwenArtifactManifest.NPU_ROLE &&
                it.vendor?.equals(vendor.manifestValue, ignoreCase = true) == true &&
                it.socModel?.equals(soc, ignoreCase = true) == true
        } ?: return NpuResolution(
            fallbackReason = "No compiled ${vendor.apiValue.displayName} codec for $soc",
        )
        if (!runtimeProbe.isDispatchPackaged(vendor)) {
            return NpuResolution(
                fallbackReason = "${vendor.apiValue.displayName} dispatch runtime is not packaged",
            )
        }
        return NpuResolution(
            target = ResolvedNpuTarget(vendor, soc, artifact.destination),
        )
    }

    companion object {
        const val MIN_NPU_API = 31
        private const val ARM64 = "arm64-v8a"
        private val SOC_PATTERN = Regex("(?:SM|MT)\\d{4}", RegexOption.IGNORE_CASE)
        private val BOARD_TO_SOC = mapOf(
            "lahaina" to "SM8350",
            "taro" to "SM8450",
            "kalama" to "SM8550",
            "pineapple" to "SM8650",
            "sun" to "SM8750",
            "beach" to "SM8850",
            "peach" to "SM8850",
        )

        fun fromAndroid(context: Context): NpuTargetResolver {
            val appContext = context.applicationContext
            val deviceInfo = NpuDeviceInfo(
                apiLevel = Build.VERSION.SDK_INT,
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
                socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Build.SOC_MODEL
                } else {
                    null
                },
                board = Build.BOARD,
                device = Build.DEVICE,
                hardware = Build.HARDWARE,
            )
            return NpuTargetResolver(deviceInfo, object : NpuRuntimeProbe {
                override fun isDeviceSupported(vendor: QwenNpuVendor): Boolean =
                    runCatching {
                        when (vendor) {
                            QwenNpuVendor.QUALCOMM ->
                                NpuCompatibilityChecker.Qualcomm.isDeviceSupported()
                            QwenNpuVendor.MEDIATEK ->
                                NpuCompatibilityChecker.Mediatek.isDeviceSupported()
                        }
                    }.getOrDefault(false)

                override fun isDispatchPackaged(vendor: QwenNpuVendor): Boolean =
                    appContext.applicationInfo.let { applicationInfo ->
                        isNativeLibraryPackaged(
                            nativeLibraryDir = applicationInfo.nativeLibraryDir,
                            apkPaths = buildList {
                                applicationInfo.sourceDir?.let(::add)
                                applicationInfo.splitSourceDirs?.let(::addAll)
                            },
                            library = vendor.dispatchLibrary,
                        )
                    }
            })
        }

        /**
         * Production extracts libraries because LiteRT's dispatch delegate
         * requires a real directory. Inspect base/split APK entries too so
         * availability remains accurate for alternate build variants before
         * engine initialization reports a runtime fallback.
         */
        internal fun isNativeLibraryPackaged(
            nativeLibraryDir: String?,
            apkPaths: List<String>,
            library: String,
        ): Boolean {
            if (
                nativeLibraryDir != null &&
                File(nativeLibraryDir, library).isFile
            ) {
                return true
            }
            val entry = "lib/$ARM64/$library"
            return apkPaths.any { apkPath ->
                runCatching {
                    ZipFile(apkPath).use { archive -> archive.getEntry(entry) != null }
                }.getOrDefault(false)
            }
        }

        internal fun canonicalTarget(info: NpuDeviceInfo): Pair<QwenNpuVendor, String>? {
            sequenceOf(info.socModel, info.board, info.device, info.hardware)
                .filterNotNull()
                .mapNotNull { SOC_PATTERN.find(it)?.value?.uppercase() }
                .firstOrNull()
                ?.let(::targetFromSoc)
                ?.let { return it }
            sequenceOf(info.board, info.device, info.hardware)
                .filterNotNull()
                .map { it.lowercase() }
                .mapNotNull(BOARD_TO_SOC::get)
                .firstOrNull()
                ?.let(::targetFromSoc)
                ?.let { return it }
            return null
        }

        private fun targetFromSoc(rawSoc: String): Pair<QwenNpuVendor, String>? {
            val soc = when (rawSoc.uppercase()) {
                "SM8475" -> "SM8450"
                else -> rawSoc.uppercase()
            }
            return when {
                soc.matches(Regex("SM\\d{4}")) -> QwenNpuVendor.QUALCOMM to soc
                soc.matches(Regex("MT\\d{4}")) -> QwenNpuVendor.MEDIATEK to soc
                else -> null
            }
        }
    }
}
