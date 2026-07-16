package com.krossreg.frostbooksplayer.core.voice

/** Naming rules shared by every TTS entry point. */
internal object VoiceSpeedVariants {

    private val generatedSuffixes = listOf("_normal", "_brisk", "_fast", "_very_fast")

    fun baseName(voiceName: String): String = voiceName
        .removeSuffix(".safetensors")
        .removeSuffix("_very_fast")
        .removeSuffix("_brisk")
        .removeSuffix("_fast")
        .removeSuffix("_normal")

    fun suffix(speed: String): String = when (speed) {
        "brisk" -> "_brisk"
        "fast" -> "_fast"
        "turbo" -> "_very_fast"
        else -> "_normal"
    }

    fun fileName(voiceName: String, speed: String): String =
        "${baseName(voiceName)}${suffix(speed)}.safetensors"

    fun fallbackFileNames(voiceName: String, speed: String): List<String> {
        val base = baseName(voiceName)
        return buildList {
            add(fileName(base, speed))
            add("$base.safetensors")
            generatedSuffixes.forEach { add("$base$it.safetensors") }
        }.distinct()
    }
}
