package com.krossreg.krossbooksmanagerplayer

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import com.krossreg.krossbooksmanagerplayer.core.AudioBookPlayer
import com.krossreg.krossbooksmanagerplayer.core.Media3PlayerService
import com.krossreg.krossbooksmanagerplayer.core.PlayerService
import com.krossreg.krossbooksmanagerplayer.core.State
import com.krossreg.krossbooksmanagerplayer.core.StateListener
import com.krossreg.krossbooksmanagerplayer.core.db.BookmarkDao

@SuppressLint("StaticFieldLeak")
object PlayerInstance {

    private var audioBookPlayer: AudioBookPlayer? = null
    private var mContext: Context? = null
    private var mPlayerService: PlayerService? = null

    private val mServerConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val localBinder = binder as PlayerService.LocalBinder
            mPlayerService = localBinder.playerInstance
            mPlayerService!!.setPlayer(audioBookPlayer!!)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            mPlayerService = null
        }
    }

    fun getInstance() :AudioBookPlayer  {
        return audioBookPlayer!!;
    }

    fun initialize(
        context: Context,
        bookmarkDao: com.krossreg.krossbooksmanagerplayer.core.db.BookmarkDao? = null,
        audioFileDao: com.krossreg.krossbooksmanagerplayer.core.db.AudioFileDao? = null,
        audiobookDao: com.krossreg.krossbooksmanagerplayer.core.db.AudiobookDao? = null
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

    fun stopService() {
        if (mContext != null) {
            mContext!!.stopService(Intent(mContext, Media3PlayerService::class.java))
        }
    }
}


