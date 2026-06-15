package com.krossreg.frostbooksplayer

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.Media3PlayerService
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.core.TtsPlayer
import com.krossreg.frostbooksplayer.core.cast.MediaCastServer

@SuppressLint("StaticFieldLeak")
object PlayerInstance {

    @Volatile
    private var audioBookPlayer: AudioBookPlayer? = null
    @Volatile
    private var ttsPlayer: TtsPlayer? = null
    var mediaCastServer: MediaCastServer? = null
    private var mContext: Context? = null

    fun isInitialized(): Boolean = audioBookPlayer != null

    fun getInstance(): AudioBookPlayer {
        return audioBookPlayer ?: throw IllegalStateException("PlayerInstance not initialized")
    }

    fun getTtsPlayer(): TtsPlayer {
        if (ttsPlayer == null) {
            val context = mContext ?: throw IllegalStateException("PlayerInstance not initialized")
            ttsPlayer = TtsPlayer(context)
        }
        return ttsPlayer!!
    }

    /** Returns the TTS player only if it has already been created — never
     *  constructs one (which would spin up Cast). Used by the widget to read
     *  narration state without side effects. */
    fun peekTtsPlayer(): TtsPlayer? = ttsPlayer

    fun initialize(
        context: Context,
        bookmarkDao: com.krossreg.frostbooksplayer.core.db.BookmarkDao? = null,
        audioFileDao: com.krossreg.frostbooksplayer.core.db.AudioFileDao? = null,
        audiobookDao: com.krossreg.frostbooksplayer.core.db.AudiobookDao? = null
    ) {
        if (audioBookPlayer != null) return

        mContext = context.applicationContext
        audioBookPlayer = AudioBookPlayer(mContext!!, bookmarkDao, audioFileDao, audiobookDao)
        audioBookPlayer!!.addStateListener { state ->
            if (state === State.PLAYING) {
                startService()
            }
        }
    }

    fun startService() {
        if (mContext != null) {
            val intent = Intent(mContext, Media3PlayerService::class.java)
            mContext!!.startService(intent)
        }
    }
}
