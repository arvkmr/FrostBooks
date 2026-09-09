package com.krossreg.frostbooksplayer.audiobookshelf

import android.content.Context
import java.util.UUID

/**
 * A random, app-private identifier for this installation, sent to the Audiobookshelf server as
 * `deviceInfo.deviceId`.
 *
 * The server only needs something stable to group playback sessions by device, which this
 * provides. It used to send `Settings.Secure.ANDROID_ID` instead -- a platform-assigned
 * identifier that Play's Data safety form classifies under "Device or other IDs" and that has to
 * be declared wherever it leaves the device. A value FrostBooks generates itself carries no such
 * obligation, and is discarded along with the rest of the app's data when the user clears it.
 */
object AudiobookshelfInstallId {

    private const val PREFERENCES = "abs_install_identity"
    private const val KEY = "install_id"

    @Volatile
    private var cached: String? = null

    fun get(context: Context): String {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: run {
                val preferences = context.applicationContext
                    .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                val existing = preferences.getString(KEY, null)
                val id = if (existing.isNullOrBlank()) {
                    UUID.randomUUID().toString().also { preferences.edit().putString(KEY, it).apply() }
                } else {
                    existing
                }
                cached = id
                id
            }
        }
    }
}
