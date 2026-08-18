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
import androidx.core.content.edit
import java.io.File

/** Runtime-selectable Qwen experiments. Preferences are ignored by release builds. */
object QwenDebugOptions {
    enum class MtpProfile(
        val preferenceValue: String,
        val displayName: String,
        val detail: String,
        internal val frameFile: String?,
        internal val npuPrecision: String? = null,
        internal val nativeWeightsFile: String? = null,
    ) {
        FUSED_FP32_NPU(
            "fused_fp32_npu",
            "Fused FP32 · Qualcomm NPU",
            "Exact 15/15 path; verified fused INT8 CPU fallback",
            "mtp_frame_greedy_int8.tflite",
            "fp32",
        ),
        FUSED_INT4_5L(
            "fused_int4_5l",
            "Fused INT4 · 5 layers",
            "Default speed-first path; best current balance",
            "mtp_frame_greedy_int4.tflite",
        ),
        FUSED_INT4_SKIP_MLP3(
            "fused_int4_skip_mlp3",
            "Fused INT4 · skip MLP 3",
            "Experimental; 8.5% faster on desktop, device quality unverified",
            "mtp_frame_greedy_skipmlp3_int4.tflite",
        ),
        FUSED_INT4_4L(
            "fused_int4_4l",
            "Fused INT4 · 4 layers",
            "Maximum speed; 17.8% faster but may miss EOS or reduce quality",
            "mtp_frame_greedy_l4_int4.tflite",
        ),
        SEQUENTIAL_INT8(
            "sequential_int8",
            "Sequential INT8 · verified",
            "15/15 reference agreement; substantially slower fallback",
            null,
        ),
        NATIVE_I8_SDOT(
            "native_i8_sdot",
            "Native INT8 · dynamic-A8 SDOT",
            "Native Code Predictor (one call per frame, no TFLite)",
            null,
            null,
            "mtp_frame_native_i8_v1.bin",
        ),
    }

    val defaultMtpProfile: MtpProfile = MtpProfile.FUSED_INT4_5L
    val mtpProfiles: List<MtpProfile> = MtpProfile.entries

    // Native Code Predictor worker count for the native_i8_sdot profile:
    // j1 = sequential (baseline), j2 = persistent-worker SDOT row split.
    // Release builds always use the default (j2).
    const val NATIVE_MTP_THREADS_DEFAULT = 2

    fun selectedNativeMtpThreads(context: Context): Int {
        if (!BuildConfig.DEBUG) return NATIVE_MTP_THREADS_DEFAULT
        val stored = preferences(context).getInt(NATIVE_MTP_THREADS_KEY, NATIVE_MTP_THREADS_DEFAULT)
        return if (stored in 1..2) stored else NATIVE_MTP_THREADS_DEFAULT
    }

    fun setNativeMtpThreads(context: Context, threads: Int) {
        if (!BuildConfig.DEBUG) return
        require(threads in 1..2) { "native MTP threads must be 1 or 2" }
        preferences(context).edit { putInt(NATIVE_MTP_THREADS_KEY, threads) }
    }

    fun selectedMtpProfile(context: Context): MtpProfile {
        if (!BuildConfig.DEBUG) return defaultMtpProfile
        val stored = preferences(context).getString(MTP_PROFILE_KEY, null)
        return MtpProfile.entries.firstOrNull { it.preferenceValue == stored }
            ?: defaultMtpProfile
    }

    fun setMtpProfile(context: Context, profile: MtpProfile) {
        if (!BuildConfig.DEBUG) return
        preferences(context).edit { putString(MTP_PROFILE_KEY, profile.preferenceValue) }
    }

    fun isInstalled(context: Context, profile: MtpProfile): Boolean {
        val requiredFile = profile.nativeWeightsFile
            ?: profile.frameFile
            ?: "mtp_int8.tflite"
        val modelDir = File(context.applicationContext.filesDir, "qwen_tts/models")
        if (!File(modelDir, requiredFile).isFile) return false
        val precision = profile.npuPrecision ?: return true
        return modelDir.listFiles().orEmpty().any { file ->
            file.isFile && file.name.matches(
                Regex("mtp_frame_greedy_${precision}_sm\\d{4}_npu\\.tflite",
                    RegexOption.IGNORE_CASE),
            )
        }
    }

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    private const val PREFERENCES_NAME = "qwen_tts_debug"
    private const val MTP_PROFILE_KEY = "mtp_profile"
    private const val NATIVE_MTP_THREADS_KEY = "native_mtp_threads"
}
