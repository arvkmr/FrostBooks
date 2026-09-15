package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudioOutputDisconnectReceiverTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audiobook = mockk<AudioBookPlayer>(relaxed = true)
    private val narration = mockk<TtsPlayer>(relaxed = true)
    private val receiver = AudioOutputDisconnectReceiver({ audiobook }, { narration })

    @Test fun disconnectPausesLocalPlayersEvenBeforeAudioStartsAndCancelsRecovery() {
        val store = PlaybackRecoveryStore(context)
        store.save(PlaybackRecoveryStore.Checkpoint(42, 0, 10f, System.currentTimeMillis()))
        receiver.onReceive(context, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        verify(exactly = 1) { audiobook.pause() }
        verify(exactly = 1) { narration.pause() }
        assertNull(store.read())
    }

    @Test fun disconnectDoesNotPauseRemoteOutputs() {
        every { audiobook.isExternalOutputActive() } returns true
        every { narration.isCasting } returns true
        receiver.onReceive(context, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        verify(exactly = 0) { audiobook.pause() }
        verify(exactly = 0) { narration.pause() }
    }

    @Test fun unrelatedBroadcastDoesNotChangePlayback() {
        receiver.onReceive(context, Intent(Intent.ACTION_HEADSET_PLUG))
        verify(exactly = 0) { audiobook.pause() }
        verify(exactly = 0) { narration.pause() }
    }

    @Test fun disconnectWithNoPlayersIsSafe() {
        AudioOutputDisconnectReceiver({ null }, { null })
            .onReceive(context, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }
}
