package com.krossreg.frostbooksplayer.core.voice

import com.example.pocket_tts_engine.PocketTtsLanguage

/** Temporary product policy while non-English narration quality is being improved. */
object TtsLanguageAvailability {
    val selectableLanguages: List<PocketTtsLanguage> = listOf(PocketTtsLanguage.ENGLISH)

    fun normalizeSelection(languageCode: String?): PocketTtsLanguage {
        val requested = PocketTtsLanguage.fromCode(languageCode.orEmpty())
        return selectableLanguages.firstOrNull { it == requested } ?: PocketTtsLanguage.ENGLISH
    }

    fun isSelectable(languageCode: String?): Boolean =
        PocketTtsLanguage.fromCode(languageCode.orEmpty()) in selectableLanguages
}
