package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.ActivityEventDao
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.goodreads.GoodreadsSyncCoordinator
import com.krossreg.frostbooksplayer.storygraph.StoryGraphSyncCoordinator
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Whole percentages keep pause-triggered unofficial web updates intentionally sparse. */
internal fun progressPercentForSync(progress: Float): Int? =
    (progress.coerceIn(0f, 1f) * 100f).toInt().takeIf { it in 1..99 }

internal fun qualifiesForStartedSync(activeDurationMs: Long): Boolean =
    activeDurationMs >= ReadingActivitySyncCoordinator.MIN_STARTED_ACTIVITY_MS

/** Single fan-out point for local reading activity. Provider queues remain independent. */
class ReadingActivitySyncCoordinator(
    private val storyGraph: StoryGraphSyncCoordinator,
    private val goodreads: GoodreadsSyncCoordinator,
    private val activityEventDao: ActivityEventDao
) {
    private data class Gate(val channels: MutableSet<String>, var job: Job? = null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val gates = mutableMapOf<String, Gate>()
    private val qualified = ConcurrentHashMap.newKeySet<String>()
    private val finished = ConcurrentHashMap.newKeySet<String>()

    fun recordActivityStarted(book: AudioBook, channel: String) {
        val key = "audio:${book.audioBookId}"
        if (book.isFinished) prepareReread(key)
        startGate(
            key = key, channel = channel,
            activityTypes = listOf(ActivityTypes.AUDIOBOOK), contentId = book.audioBookId
        ) { storyGraph.recordStarted(book); goodreads.recordStarted(book) }
    }

    fun recordActivityStopped(book: AudioBook, channel: String) = stopGate("audio:${book.audioBookId}", channel)

    fun recordActivityStarted(book: EbookEntity, channel: String) {
        val key = "ebook:${book.id}"
        if (book.isFinished) prepareReread(key)
        startGate(
            key = key, channel = channel,
            activityTypes = listOf(ActivityTypes.EBOOK_READING, ActivityTypes.EBOOK_TTS), contentId = book.id.toLong()
        ) { storyGraph.recordStarted(book); goodreads.recordStarted(book) }
    }

    fun recordActivityStopped(book: EbookEntity, channel: String) = stopGate("ebook:${book.id}", channel)

    fun recordProgress(book: AudioBook, progress: Float) {
        recordProgressWhenQualified(
            "audio:${book.audioBookId}", listOf(ActivityTypes.AUDIOBOOK), book.audioBookId,
            sendStarted = { storyGraph.recordStarted(book); goodreads.recordStarted(book) },
            sendProgress = { storyGraph.recordProgress(book, progress); goodreads.recordProgress(book, progress) }
        )
    }
    fun recordFinished(book: AudioBook, finishedOn: LocalDate = LocalDate.now()) {
        markFinished("audio:${book.audioBookId}")
        storyGraph.recordFinished(book, finishedOn); goodreads.recordFinished(book, finishedOn)
    }
    fun recordProgress(book: EbookEntity, progress: Float) {
        recordProgressWhenQualified(
            "ebook:${book.id}", listOf(ActivityTypes.EBOOK_READING, ActivityTypes.EBOOK_TTS), book.id.toLong(),
            sendStarted = { storyGraph.recordStarted(book); goodreads.recordStarted(book) },
            sendProgress = { storyGraph.recordProgress(book, progress); goodreads.recordProgress(book, progress) }
        )
    }
    fun recordFinished(book: EbookEntity, finishedOn: LocalDate = LocalDate.now()) {
        markFinished("ebook:${book.id}")
        storyGraph.recordFinished(book, finishedOn); goodreads.recordFinished(book, finishedOn)
    }

    private fun startGate(
        key: String,
        channel: String,
        activityTypes: List<String>,
        contentId: Long,
        sendStarted: () -> Unit
    ) {
        synchronized(lock) {
            val gate = gates.getOrPut(key) { Gate(mutableSetOf()) }
            gate.channels += channel
            if (qualified.contains(key) || gate.job?.isActive == true) return
            gate.job = scope.launch {
                while (!finished.contains(key)) {
                    val elapsed = activityEventDao.getActiveDurationMs(activityTypes, contentId)
                    if (qualifiesForStartedSync(elapsed)) {
                        qualified += key
                        sendStarted()
                        return@launch
                    }
                    delay(minOf(START_GATE_POLL_MS, MIN_STARTED_ACTIVITY_MS - elapsed).coerceAtLeast(1_000L))
                }
            }
        }
    }

    private fun stopGate(key: String, channel: String) = synchronized(lock) {
        val gate = gates[key] ?: return@synchronized
        gate.channels -= channel
        if (gate.channels.isEmpty()) {
            gate.job?.cancel()
            gates.remove(key)
        }
    }

    private fun markFinished(key: String) {
        finished += key
        synchronized(lock) { gates.remove(key)?.job?.cancel() }
    }

    private fun prepareReread(key: String) {
        if (finished.remove(key)) qualified.remove(key)
    }

    private fun recordProgressWhenQualified(
        key: String,
        activityTypes: List<String>,
        contentId: Long,
        sendStarted: () -> Unit,
        sendProgress: () -> Unit
    ) {
        if (finished.contains(key)) return
        if (qualified.contains(key)) {
            sendProgress()
            return
        }
        scope.launch {
            if (finished.contains(key)) return@launch
            repeat(STOP_FLUSH_CHECKS) { check ->
                if (qualifiesForStartedSync(activityEventDao.getActiveDurationMs(activityTypes, contentId))) {
                    if (qualified.add(key)) sendStarted()
                    sendProgress()
                    return@launch
                }
                // ActivityTracker finalizes its Room row asynchronously when pause is
                // pressed. Briefly allow that write to land before suppressing progress.
                if (check < STOP_FLUSH_CHECKS - 1) delay(STOP_FLUSH_CHECK_DELAY_MS)
            }
        }
    }

    companion object {
        const val MIN_STARTED_ACTIVITY_MS = 5 * 60 * 1000L
        private const val START_GATE_POLL_MS = 15_000L
        private const val STOP_FLUSH_CHECKS = 5
        private const val STOP_FLUSH_CHECK_DELAY_MS = 100L
    }
}
