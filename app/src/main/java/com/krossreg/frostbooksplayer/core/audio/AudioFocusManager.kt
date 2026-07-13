package com.krossreg.frostbooksplayer.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

class AudioFocusManager(
    private val context: Context,
    private val onAudioFocusLoss: () -> Unit,
    private val onAudioFocusGain: () -> Unit,
    private val onVolumeChange: (Float) -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var transientVolume = 1f
    private var resumeOnGain = false
    private val focusLock = Any()
    private var focusRequest: AudioFocusRequest? = null

    var disableAudioFocus: Boolean = false

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> onAudioFocusLoss()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                transientVolume = 0.2f
                onVolumeChange(transientVolume)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                transientVolume = 1.0f
                onVolumeChange(transientVolume)
                if (resumeOnGain) onAudioFocusGain()
            }
        }
    }

    fun transients(): Float = transientVolume

    fun requestFocus(): Boolean {
        if (disableAudioFocus) return true

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
        focusRequest?.let {
            val result = audioManager.requestAudioFocus(it)
            synchronized(focusLock) {
                when (result) {
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> return true
                    AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                        resumeOnGain = true
                        return false
                    }
                }
            }
        }
        return false
    }

    fun abandonFocus() {
        resumeOnGain = false
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusChangeListener)
        }
    }
}
