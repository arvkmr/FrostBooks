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
    private var hasFocus = false
    private var focusRequested = false
    var disableAudioFocus: Boolean = false

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                focusRequested = false
                resumeOnGain = false
                transientVolume = 1f
                onVolumeChange(transientVolume)
                onAudioFocusLoss()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                transientVolume = 0.2f
                onVolumeChange(transientVolume)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                transientVolume = 1.0f
                onVolumeChange(transientVolume)
                val shouldResume = resumeOnGain
                resumeOnGain = false
                if (shouldResume) onAudioFocusGain()
            }
        }
    }

    private val focusRequest: AudioFocusRequest? = if (Build.VERSION.SDK_INT >= 26) {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
    } else null

    fun transients(): Float = transientVolume

    fun requestFocus(): Boolean {
        if (disableAudioFocus) return true
        synchronized(focusLock) {
            if (focusRequested) return hasFocus
            val result = if (Build.VERSION.SDK_INT >= 26) {
                audioManager.requestAudioFocus(requireNotNull(focusRequest))
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN,
                )
            }
            when (result) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                    focusRequested = true
                    hasFocus = true
                    resumeOnGain = false
                    return true
                }
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                    focusRequested = true
                    resumeOnGain = true
                    return false
                }
            }
        }
        return false
    }

    fun abandonFocus() {
        synchronized(focusLock) {
            resumeOnGain = false
            if (focusRequested) {
                if (Build.VERSION.SDK_INT >= 26) {
                    focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.abandonAudioFocus(focusChangeListener)
                }
                hasFocus = false
                focusRequested = false
            }
            if (transientVolume != 1f) {
                transientVolume = 1f
                onVolumeChange(transientVolume)
            }
        }
    }
}
