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

    private var audioBookPlayer: AudioBookPlayer? = null
    private var ttsPlayer: TtsPlayer? = null
    var mediaCastServer: MediaCastServer? = null
    private var mContext: Context? = null

    fun getInstance() :AudioBookPlayer  {
        return audioBookPlayer ?: throw IllegalStateException("PlayerInstance not initialized")
    }

    fun getTtsPlayer(): TtsPlayer {
        if (ttsPlayer == null) {
            val context = mContext ?: throw IllegalStateException("PlayerInstance not initialized")
            ttsPlayer = TtsPlayer(context)
        }
        return ttsPlayer!!
    }

    fun initialize(
        context: Context,
        bookmarkDao: com.krossreg.frostbooksplayer.core.db.BookmarkDao? = null,
        audioFileDao: com.krossreg.frostbooksplayer.core.db.AudioFileDao? = null,
        audiobookDao: com.krossreg.frostbooksplayer.core.db.AudiobookDao? = null
    ) {
        if (audioBookPlayer != null) {
            return
        }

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
            // Use startService instead of startForegroundService.
            // Media3's MediaSessionService will handle transitioning to foreground
            // when playback actually starts. This avoids ForegroundServiceStartNotAllowedException
            // and the 5-second startForeground() requirement when paused.
            mContext!!.startService(intent)
        }
    }


}
