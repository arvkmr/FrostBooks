package com.krossreg.frostbooksplayer.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import com.krossreg.frostbooksplayer.PlayerInstance

/** Registered for the process lifetime so buffering and background playback are covered. */
internal class AudioOutputDisconnectReceiver(
    private val audiobook: () -> AudioBookPlayer? = {
        if (PlayerInstance.isInitialized()) PlayerInstance.getInstance() else null
    },
    private val narration: () -> TtsPlayer? = { PlayerInstance.peekTtsPlayer() },
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
        // Also cancel a pending process-death recovery before its DB lookup completes.
        PlaybackRecoveryStore(context).clear()
        audiobook()?.let { if (!it.isExternalOutputActive()) it.pause() }
        narration()?.let { if (!it.isCasting) it.pause() }
    }
}
