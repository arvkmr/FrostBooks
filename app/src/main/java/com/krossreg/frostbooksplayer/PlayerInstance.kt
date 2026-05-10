package com.krossreg.frostbooksplayer

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.Media3PlayerService
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.core.TtsPlayer

@SuppressLint("StaticFieldLeak")
object PlayerInstance {

    private var audioBookPlayer: AudioBookPlayer? = null
    private var ttsPlayer: TtsPlayer? = null
    private var mContext: Context? = null

    fun getInstance() :AudioBookPlayer  {
        return audioBookPlayer!!;
    }

    fun getTtsPlayer(): TtsPlayer {
        if (ttsPlayer == null && mContext != null) {
            ttsPlayer = TtsPlayer(mContext!!)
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
            if (Build.VERSION.SDK_INT >= 26) {
                mContext!!.startForegroundService(intent)
            } else {
                mContext!!.startService(intent)
            }
        }
    }


}


