package com.krossreg.frostbooksplayer.core.tts

/**
 * Identifies a narration engine. The user's choice is persisted under
 * [PREFERENCE_KEY] in the app's default shared preferences file, using the
 * same key and value scheme introduced on the qwen-tts branch so both
 * branches stay compatible.
 */
enum class TtsEngineId(val preferenceValue: String, val displayName: String) {
    POCKET_TTS("pocket_tts", "Pocket-TTS"),
    SUPERTONIC3("supertonic3", "Supertonic-3");

    companion object {
        /** Shared-preferences key the selected engine's [preferenceValue] is stored under. */
        const val PREFERENCE_KEY = "tts_engine"

        fun fromPreference(value: String?): TtsEngineId =
            entries.firstOrNull { it.preferenceValue == value } ?: POCKET_TTS
    }
}
