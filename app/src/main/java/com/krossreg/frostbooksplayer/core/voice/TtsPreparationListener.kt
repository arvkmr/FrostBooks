package com.krossreg.frostbooksplayer.core.voice

import com.example.pocket_tts_engine.CloneListener

/** Reports both asset downloads and on-device voice processing to the UI. */
interface TtsPreparationListener : CloneListener {
    fun onAssetProgress(
        fileName: String,
        progress: Int,
        totalFiles: Int,
        currentFileIndex: Int,
    )
}
