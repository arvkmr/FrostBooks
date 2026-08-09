package com.krossreg.frostbooksplayer.core.cast

import android.content.Context
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.CastMediaControlIntent

class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions {
        return CastOptions.Builder()
            .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setResumeSavedSession(true)
            // When we end a session (our teardown, or the user disconnecting), the
            // receiver app is closed so it can never keep playing its queue on its
            // own. Without this the Default Media Receiver continues playing after
            // the sender leaves ("Cast and Leave"), which for a phone-first
            // audiobook app leaves the speaker playing the next chapter.
            .setStopReceiverApplicationWhenEndingSession(true)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? {
        return null
    }
}
