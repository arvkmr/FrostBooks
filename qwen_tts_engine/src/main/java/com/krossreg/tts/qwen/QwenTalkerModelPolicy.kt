package com.krossreg.tts.qwen

import java.io.File

/**
 * Selects a Talker artifact. These are Talker KV-cache slots, not MTP cache
 * slots. AUTO uses the speed-first INT8 graph when installed; the canonical
 * verified FP32 graph and legacy INT4 names remain recognized as fallbacks.
 */
internal object QwenTalkerModelPolicy {
    const val CANONICAL_FILE = "talker_fp32.tflite"
    const val FP32_CACHE_256_FILE = "talker_fp32_cache256.tflite"
    const val FP32_CACHE_512_FILE = "talker_fp32_cache512.tflite"
    const val INT8_FILE = "talker_int8.tflite"
    const val INT8_CACHE_256_FILE = "talker_int8_cache256.tflite"
    const val INT8_CACHE_512_FILE = "talker_int8_cache512.tflite"
    const val LEGACY_INT4_FILE = "talker_int4.tflite"
    const val INT4_CACHE_256_FILE = "talker_int4_cache256.tflite"
    const val INT4_CACHE_512_FILE = "talker_int4_cache512.tflite"
    const val INT4_256_FILE = "talker_int4_256.tflite"
    const val INT4_512_FILE = "talker_int4_512.tflite"

    val KNOWN_ARTIFACTS = setOf(
        CANONICAL_FILE,
        FP32_CACHE_256_FILE,
        FP32_CACHE_512_FILE,
        INT8_FILE,
        INT8_CACHE_256_FILE,
        INT8_CACHE_512_FILE,
        LEGACY_INT4_FILE,
        INT4_CACHE_256_FILE,
        INT4_CACHE_512_FILE,
        INT4_256_FILE,
        INT4_512_FILE,
    )

    enum class Preference(val propertyValue: String, val requestedSlots: Int?) {
        AUTO("auto", null),
        CACHE_256("256", 256),
        CACHE_512("512", 512),
        EXPERIMENTAL_INT4_CACHE_512("experimental-int4-512", 512),
        ;

        companion object {
            fun fromProperty(value: String?): Preference = when (value?.lowercase()) {
                "256" -> CACHE_256
                "512" -> CACHE_512
                "experimental-int4-512" -> EXPERIMENTAL_INT4_CACHE_512
                "auto", null, "" -> AUTO
                else -> error(
                    "Unsupported qwenTalkerCache '$value'; use auto, 256, 512, or " +
                        "experimental-int4-512",
                )
            }
        }
    }

    data class Selection(
        val file: String,
        val requestedSlots: Int?,
        val fallbackReason: String? = null,
    )

    fun select(
        modelDir: File,
        preference: Preference,
        allowedDestinations: Set<String>? = null,
    ): Selection {
        val candidates = when (preference) {
            // Prefer the manifest's speed-first INT8 graph. Experimental INT4
            // 512 artifacts require an explicit preference and are never
            // candidates for AUTO.
            Preference.AUTO -> listOf(
                INT8_FILE,
                INT8_CACHE_256_FILE,
                INT8_CACHE_512_FILE,
                CANONICAL_FILE,
                FP32_CACHE_256_FILE,
                INT4_CACHE_256_FILE,
                INT4_256_FILE,
                LEGACY_INT4_FILE,
                FP32_CACHE_512_FILE,
            )
            Preference.CACHE_256 -> listOf(
                CANONICAL_FILE,
                FP32_CACHE_256_FILE,
            )
            Preference.CACHE_512 -> listOf(
                FP32_CACHE_512_FILE,
            )
            Preference.EXPERIMENTAL_INT4_CACHE_512 -> listOf(
                INT4_CACHE_512_FILE,
                INT4_512_FILE,
            )
        }
        val selected = candidates.firstOrNull {
            File(modelDir, it).isFile &&
                (allowedDestinations == null || it in allowedDestinations)
        }
            ?: throw IllegalStateException(
                "No Qwen Talker artifact for ${preference.propertyValue} slots; " +
                    (preference.requestedSlots?.let {
                        "install a manifest-listed FP32 Talker artifact for ${it} slots " +
                            "or select auto for legacy INT4 compatibility; "
                    } ?: "install a cache-named Talker artifact or ") +
                    CANONICAL_FILE,
            )
        val fallbackReason = when {
            preference == Preference.AUTO && selected == FP32_CACHE_512_FILE ->
                "Auto selected FP32 512 Talker because no INT4 or FP32 256 artifact " +
                    "was available"
            preference != Preference.AUTO && selected == CANONICAL_FILE ->
                "Using manifest-default $CANONICAL_FILE; its graph must expose " +
                    "${preference.requestedSlots}-slot Talker KV cache"
            preference == Preference.AUTO && selected == CANONICAL_FILE ->
                "Using manifest-default $CANONICAL_FILE; cache size is read from the graph"
            else -> null
        }
        return Selection(selected, preference.requestedSlots, fallbackReason)
    }
}
