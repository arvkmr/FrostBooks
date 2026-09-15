package com.krossreg.frostbooksplayer.core

import android.content.Context

/** A recent local-playback lease; never used by ordinary app launches. */
internal class PlaybackRecoveryStore(context: Context) {
    private val prefs = context.getSharedPreferences("playback_recovery", Context.MODE_PRIVATE)

    data class Checkpoint(val bookId: Long, val chapter: Int, val seconds: Float, val savedAt: Long)

    fun save(checkpoint: Checkpoint) {
        prefs.edit().putLong("book", checkpoint.bookId).putInt("chapter", checkpoint.chapter)
            .putFloat("seconds", checkpoint.seconds).putLong("savedAt", checkpoint.savedAt).apply()
    }

    fun read(now: Long = System.currentTimeMillis()): Checkpoint? {
        if (!prefs.contains("book")) return null
        val checkpoint = Checkpoint(prefs.getLong("book", 0), prefs.getInt("chapter", -1),
            prefs.getFloat("seconds", -1f), prefs.getLong("savedAt", 0))
        return checkpoint.takeIf {
            now - it.savedAt in 0..120_000 && it.chapter >= 0 &&
                it.seconds.isFinite() && it.seconds >= 0f
        }
    }

    fun clear() { prefs.edit().clear().apply() }
}
