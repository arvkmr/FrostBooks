package com.krossreg.frostbooksplayer.core.narration

import android.content.Context
import com.neuphonic.neutts.NeuTtsSpeaker

enum class ReaderNarrationEngineChoice { POCKET_TTS, NEU_TTS }

object NarrationPreferences {
    const val PREFERENCES_NAME = "kross_books"
    const val KEY_ENGINE = "reader_narration_engine"
    const val KEY_AUTOMATIC_DIALOGUE_EMOTION = "reader_dialogue_emotion"
    const val KEY_NEUTTS_SPEAKER = "reader_neutts_speaker"
    const val KEY_DOWNLOAD_ACKNOWLEDGED = "reader_neutts_download_acknowledged"

    fun engine(context: Context): ReaderNarrationEngineChoice {
        val stored = preferences(context).getString(KEY_ENGINE, ReaderNarrationEngineChoice.POCKET_TTS.name)
        return ReaderNarrationEngineChoice.entries.firstOrNull { it.name == stored } ?: ReaderNarrationEngineChoice.POCKET_TTS
    }

    fun automaticDialogueEmotion(context: Context): Boolean =
        preferences(context).getBoolean(KEY_AUTOMATIC_DIALOGUE_EMOTION, true)

    fun speaker(context: Context): NeuTtsSpeaker {
        val stored = preferences(context).getString(KEY_NEUTTS_SPEAKER, NeuTtsSpeaker.EMILY.name)
        return NeuTtsSpeaker.entries.firstOrNull { it.name == stored } ?: NeuTtsSpeaker.EMILY
    }

    fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
}
