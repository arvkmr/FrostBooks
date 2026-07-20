package com.krossreg.frostbooksplayer.core.statistics

import android.content.Context
import android.os.SystemClock
import com.krossreg.frostbooksplayer.core.db.ActivityEventDao
import com.krossreg.frostbooksplayer.core.db.ActivityEventEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.math.abs

/**
 * Process-wide recorder for audiobook, narration, and foreground reading time.
 * Each channel is independent, which lets a user read an ebook while a separate
 * audiobook keeps playing without conflating either statistic.
 */
class ActivityTracker internal constructor(
    private val dao: ActivityEventDao,
    private val clock: Clock = AndroidClock,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS
) {
    interface Clock {
        fun wallTimeMs(): Long
        fun elapsedRealtimeMs(): Long
    }

    private object AndroidClock : Clock {
        override fun wallTimeMs(): Long = System.currentTimeMillis()
        override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    }

    private data class ActiveEvent(
        val databaseId: Long,
        val sessionId: String,
        val activityType: String,
        val contentId: Long,
        val playbackRate: Float,
        val startedAtEpochMs: Long,
        val startedAtElapsedMs: Long
    )

    private val mutex = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private val activeEvents = mutableMapOf<String, ActiveEvent>()

    init {
        scope.launch {
            mutex.withLock { dao.closeStaleOpenEvents() }
            ready.complete(Unit)
            while (isActive && heartbeatIntervalMs > 0L) {
                delay(heartbeatIntervalMs)
                mutex.withLock {
                    activeEvents.values.toList().forEach { persistLocked(it, keepOpen = true) }
                }
            }
        }
    }

    fun start(
        channel: String,
        activityType: String,
        contentId: Long,
        playbackRate: Float = 1f
    ) = enqueue {
        val safeRate = playbackRate.takeIf { it.isFinite() && it > 0f } ?: 1f
        val current = activeEvents[channel]
        if (
            current != null &&
            current.activityType == activityType &&
            current.contentId == contentId &&
            abs(current.playbackRate - safeRate) < RATE_EPSILON
        ) {
            return@enqueue
        }

        current?.let { finalizeLocked(it) }

        val nowWall = clock.wallTimeMs()
        val latest = dao.getLatest(activityType, contentId)
        val sessionId = if (
            latest != null &&
            nowWall >= latest.endedAtEpochMs &&
            nowWall - latest.endedAtEpochMs <= SESSION_GAP_MS
        ) {
            latest.sessionId
        } else {
            UUID.randomUUID().toString()
        }

        val event = ActivityEventEntity(
            sessionId = sessionId,
            activityType = activityType,
            contentId = contentId,
            startedAtEpochMs = nowWall,
            endedAtEpochMs = nowWall,
            activeDurationMs = 0L,
            playbackRate = safeRate,
            isOpen = true
        )
        val id = dao.insert(event)
        activeEvents[channel] = ActiveEvent(
            databaseId = id,
            sessionId = sessionId,
            activityType = activityType,
            contentId = contentId,
            playbackRate = safeRate,
            startedAtEpochMs = nowWall,
            startedAtElapsedMs = clock.elapsedRealtimeMs()
        )
    }

    fun stop(channel: String) = enqueue {
        activeEvents.remove(channel)?.let { finalizeLocked(it) }
    }

    fun heartbeat(channel: String) = enqueue {
        activeEvents[channel]?.let { persistLocked(it, keepOpen = true) }
    }

    fun stopAll() = enqueue {
        val snapshot = activeEvents.values.toList()
        activeEvents.clear()
        snapshot.forEach { finalizeLocked(it) }
    }

    suspend fun stopAllAndWait() {
        ready.await()
        mutex.withLock {
            val snapshot = activeEvents.values.toList()
            activeEvents.clear()
            snapshot.forEach { finalizeLocked(it) }
        }
    }

    private fun enqueue(block: suspend () -> Unit) {
        // UNDISTPATCHED preserves call ordering until the first suspension; the mutex
        // then serializes database mutations from player and UI callback threads.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ready.await()
            mutex.withLock { block() }
        }
    }

    private suspend fun finalizeLocked(event: ActiveEvent) {
        persistLocked(event, keepOpen = false)
    }

    private suspend fun persistLocked(event: ActiveEvent, keepOpen: Boolean) {
        val duration = (clock.elapsedRealtimeMs() - event.startedAtElapsedMs).coerceAtLeast(0L)
        dao.updateTiming(
            id = event.databaseId,
            endedAtEpochMs = event.startedAtEpochMs + duration,
            activeDurationMs = duration,
            isOpen = keepOpen
        )
    }

    companion object {
        const val CHANNEL_AUDIOBOOK = "audiobook_playback"
        const val CHANNEL_EBOOK_TTS = "ebook_tts_playback"
        const val CHANNEL_EBOOK_READING = "ebook_silent_reading"

        const val SESSION_GAP_MS = 5 * 60 * 1000L
        const val READING_IDLE_TIMEOUT_MS = 5 * 60 * 1000L
        private const val HEARTBEAT_INTERVAL_MS = 15_000L
        private const val RATE_EPSILON = 0.001f

        @Volatile private var instance: ActivityTracker? = null

        fun get(context: Context): ActivityTracker = instance ?: synchronized(this) {
            instance ?: ActivityTracker(
                AudioDatabase.getDatabase(context.applicationContext).getActivityEventDao()
            ).also { instance = it }
        }

        fun isListeningType(activityType: String): Boolean = activityType in ActivityTypes.listening
    }
}
