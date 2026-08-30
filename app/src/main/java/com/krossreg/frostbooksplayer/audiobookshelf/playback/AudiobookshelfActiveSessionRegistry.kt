package com.krossreg.frostbooksplayer.audiobookshelf.playback

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tracks playback sessions owned by this process so crash recovery cannot close a live stream.
 * The registry is intentionally in-memory: after process death, persisted sessions are no longer
 * active and can safely be recovered by the progress synchronizer.
 */
@Singleton
class AudiobookshelfActiveSessionRegistry @Inject constructor() {
    private val sessionIds = ConcurrentHashMap.newKeySet<String>()

    fun activate(sessionId: String) {
        sessionIds += sessionId
    }

    fun deactivate(sessionId: String) {
        sessionIds -= sessionId
    }

    fun isActive(sessionId: String): Boolean = sessionId in sessionIds
}
