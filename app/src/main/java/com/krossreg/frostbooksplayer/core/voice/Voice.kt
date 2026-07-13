package com.krossreg.frostbooksplayer.core.voice

data class Voice(
    val name: String,
    val displayName: String,
    val gender: Gender,
    val languageCode: String,
    val region: String,
    val wavFileName: String,
    val wavUrl: String,
    val source: String,
    val isNonEnglish: Boolean = false,
    val isPremium: Boolean = true
) {
    /** File-safe identifier, same as [name]. */
    val id: String get() = name

    companion object {
        private val CAPITALIZE_RE = Regex("(?<=_)[a-z]|^[a-z]")

        fun nameToDisplay(name: String): String = name
            .replace("_", " ")
            .let { CAPITALIZE_RE.replace(it) { m -> m.value.uppercase() } }
    }
}
