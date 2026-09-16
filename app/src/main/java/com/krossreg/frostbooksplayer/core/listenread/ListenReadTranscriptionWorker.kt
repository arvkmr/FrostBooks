package com.krossreg.frostbooksplayer.core.listenread

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.krossreg.frostbooksplayer.BuildConfig
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.ListenReadChapterStateEntity
import com.krossreg.frostbooksplayer.core.db.ListenReadDao
import com.krossreg.frostbooksplayer.core.db.ListenReadTranscriptEntity
import com.krossreg.frostbooksplayer.audiobookshelf.listenread.AudiobookshelfListenReadAudio
import com.krossreg.frostbooksplayer.audiobookshelf.listenread.AudiobookshelfListenReadEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ListenReadTranscriptionWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private val db = AudioDatabase.getDatabase(context)
    private val dao = db.getListenReadDao()
    private val decoder: StreamingAudioDecoder = MediaCodecStreamingAudioDecoder()
    private var speechModelsReady = false

    /** Set when the book finished mid-run; every loop level honors it. */
    private var stopRequested = false

    /**
     * Audiobookshelf chapters are logical locators, not files. The resolver maps them to
     * a downloaded track document or the server's file URL; null when Hilt is unavailable
     * (unit tests) or the chapter is a plain local file path.
     */
    private val absAudio: AudiobookshelfListenReadAudio? by lazy {
        runCatching {
            EntryPointAccessors.fromApplication(
                applicationContext,
                AudiobookshelfListenReadEntryPoint::class.java,
            ).audiobookshelfListenReadAudio()
        }.getOrNull()
    }

    override suspend fun doWork(): Result = PIPELINE_MUTEX.withLock { runWorker() }

    private suspend fun runWorker(): Result {
        val audioBookId = inputData.getLong(ListenReadConfig.AUDIOBOOK_ID, -1L)
        val requestedChapter = inputData.getInt(ListenReadConfig.CHAPTER_INDEX, -1)
        val requestedPositionMs = inputData.getLong(ListenReadConfig.CURRENT_POSITION_MS, 0L)
        // Audiobookshelf audioBookIds are signed hashes; only the sentinel means "missing".
        if (audioBookId == ListenReadConfig.NO_AUDIOBOOK_ID || requestedChapter < 0 || !Process.is64Bit()) {
            return Result.failure()
        }
        // Transcription runs while its reader is open or its audiobook is actively
        // playing; persisted jobs must not outlive both across a process restart.
        if (!ListenReadCoordinator.sessionCovers(audioBookId)) {
            Log.i(TAG, "worker skipped: no reader or playback session audiobook=$audioBookId")
            return Result.success()
        }

        Log.i(TAG, "worker start audiobook=$audioBookId chapter=$requestedChapter positionMs=$requestedPositionMs")

        setForeground(foregroundInfo("Preparing Listen & Read", null))
        val book = db.getAudioBookDao().getAudioBookSync(audioBookId) ?: return Result.success()
        // A finished book has had its transcripts discarded and will not be followed along
        // again. Queued work for one would otherwise recreate exactly what finishing deleted.
        if (book.book.isFinished) {
            Log.i(TAG, "worker skipped: audiobook=$audioBookId is finished")
            return Result.success()
        }
        val ebook = dao.getLinkedEbook(audioBookId) ?: return Result.success()
        val chapters = book.bookFiles.sortedBy { it.index ?: Int.MAX_VALUE }
        if (requestedChapter !in chapters.indices) return Result.success()

        val paragraphs = runCatching {
            // Precompute the matcher's normalized/tokenized view once per run; a
            // global ranking pass previously re-normalized every paragraph per
            // ASR turn (~16 s per pass on a large book).
            ListenReadMatcher.prepare(ListenReadEbookText.loadParagraphs(applicationContext, ebook))
        }
            .getOrElse { error ->
                markFailed(audioBookId, requestedChapter, "Could not read linked ebook: ${error.message}")
                return Result.failure()
            }

        val transcriber = SoniqoSpeechTranscriber(applicationContext)
        var activeChapterIndex = requestedChapter
        stopRequested = false
        try {
            val targetIndices = ListenReadBacklogPlanner.targetChapters(requestedChapter, chapters.size)
            // Backfill of the requested chapter runs after the ahead work of every
            // planned chapter: playback is moving forward, so the next chapters'
            // alignments matter far more than the already-listened history.
            val deferredBackfill = mutableListOf<Pair<Int, List<ListenReadProcessingRange>>>()
            for (chapterIndex in targetIndices) {
                activeChapterIndex = chapterIndex
                currentCoroutineContext().ensureActive()
                if (stopBecauseBookFinished(audioBookId)) return Result.success()
                val chapter = chapters[chapterIndex]
                val plan = ListenReadRangePlanner.urgentFirstPlan(
                    if (chapterIndex == requestedChapter) requestedPositionMs else null,
                    (chapter.durationInSecs * 1_000L).toLong().coerceAtLeast(0L),
                )
                if (plan.backfill.isNotEmpty()) deferredBackfill += chapterIndex to plan.backfill
                if (plan.ahead.isEmpty()) continue
                processChapter(
                    audioBookId = audioBookId,
                    chapterIndex = chapterIndex,
                    chapter = chapter,
                    ebookId = ebook.id,
                    paragraphs = paragraphs,
                    ranges = plan.ahead,
                    transcriber = transcriber,
                )
                if (stopRequested) return Result.success()
            }
            for ((chapterIndex, ranges) in deferredBackfill) {
                activeChapterIndex = chapterIndex
                currentCoroutineContext().ensureActive()
                if (stopBecauseBookFinished(audioBookId)) return Result.success()
                processChapter(
                    audioBookId = audioBookId,
                    chapterIndex = chapterIndex,
                    chapter = chapters[chapterIndex],
                    ebookId = ebook.id,
                    paragraphs = paragraphs,
                    ranges = ranges,
                    transcriber = transcriber,
                )
                if (stopRequested) return Result.success()
            }
            return Result.success()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            clearPlanForThisRun(audioBookId, requestedChapter, requestedPositionMs)
            Log.i(TAG, "worker cancelled audiobook=$audioBookId activeChapter=$activeChapterIndex")
            throw cancelled
        } catch (error: Throwable) {
            clearPlanForThisRun(audioBookId, requestedChapter, requestedPositionMs)
            Log.e(TAG, "worker failed audiobook=$audioBookId activeChapter=$activeChapterIndex", error)
            markFailed(audioBookId, activeChapterIndex, error.message ?: error.javaClass.simpleName)
            return Result.retry()
        } finally {
            transcriber.close()
        }
    }

    private fun clearPlanForThisRun(audioBookId: Long, chapterIndex: Int, positionMs: Long) {
        // Identity-guarded: a replaced run must not clear its successor's plan.
        ListenReadCoordinator.clearScheduledPlan(audioBookId, chapterIndex, positionMs)
    }

    /**
     * Re-checked per chapter: playback can reach the end while this job is running,
     * and the cleanup that fires then would otherwise be undone by the next chapter.
     */
    private suspend fun stopBecauseBookFinished(audioBookId: Long): Boolean {
        if (db.getAudioBookDao().isBookFinished(audioBookId) != true) return false
        Log.i(TAG, "worker stopping: audiobook=$audioBookId finished mid-run")
        db.getAudioBookDao().deleteListenReadTranscripts(audioBookId)
        db.getAudioBookDao().deleteListenReadChapterStates(audioBookId)
        return true
    }

    private suspend fun processChapter(
        audioBookId: Long,
        chapterIndex: Int,
        chapter: AudioBookFileEntity,
        ebookId: Int,
        paragraphs: ListenReadPreparedParagraphs,
        ranges: List<ListenReadProcessingRange>,
        transcriber: SpeechTranscriber,
    ) {
        val durationMs = (chapter.durationInSecs * 1_000L).toLong().coerceAtLeast(0L)
        if (durationMs == 0L) return
        if (!retainChapterOrPrune(audioBookId, chapterIndex)) return
        val fingerprint = ListenReadChapterFingerprint.create(chapter)
        dao.deleteStaleTranscripts(audioBookId, chapterIndex, fingerprint, ListenReadConfig.MODEL_REVISION)
        val state = dao.getChapterState(audioBookId, chapterIndex)
        if (state != null && (state.chapterFingerprint != fingerprint || state.modelRevision != ListenReadConfig.MODEL_REVISION)) {
            dao.deleteChapterState(audioBookId, chapterIndex)
        }

        val cached = dao.getTranscripts(audioBookId, chapterIndex).toMutableList()
        val hasAlignmentForLinkedEbook = cached.any {
            it.alignedEbookRowId == ebookId && it.paragraphStart != null && it.paragraphEnd != null
        }
        if (cached.isNotEmpty()) {
            updateState(audioBookId, chapterIndex, chapter, ListenReadChapterStatus.ALIGNING, coveredUntil(cached))
            if (!hasAlignmentForLinkedEbook) {
                // A relink clears only ebook alignment. Restore useful cached text before
                // doing any more audio work instead of waiting for the chapter to finish.
                realign(audioBookId, chapterIndex, ebookId, paragraphs)
            } else {
                // Keep accepted anchors and retry only missed turns. Rebuilding every
                // accepted segment made a cached chapter take around a minute to become
                // usable even though most of its alignments were already correct.
                repairCachedGaps(audioBookId, chapterIndex, ebookId, paragraphs, cached)
            }
            // Playback may have advanced while a cached chapter was being repaired.
            // Do not let that work recreate a chapter outside the retention window.
            if (!retainChapterOrPrune(audioBookId, chapterIndex)) return
            cached.clear()
            cached += dao.getTranscripts(audioBookId, chapterIndex)
            Log.i(
                TAG,
                "cached alignment retained audiobook=$audioBookId chapter=$chapterIndex " +
                    "segments=${cached.size} aligned=${cached.count { it.alignedEbookRowId == ebookId }}",
            )
        }
        if (cached.isNotEmpty() && coveredUntil(cached) >= durationMs - 250L) {
            updateState(audioBookId, chapterIndex, chapter, ListenReadChapterStatus.COMPLETE, durationMs)
            Log.i(TAG, "chapter cache complete audiobook=$audioBookId chapter=$chapterIndex segments=${cached.size}")
            return
        }

        updateState(audioBookId, chapterIndex, chapter, ListenReadChapterStatus.TRANSCRIBING, coveredUntil(cached))
        setForeground(foregroundInfo("Syncing ${chapter.name}", null))

        Log.i(
            TAG,
            "chapter work audiobook=$audioBookId chapter=$chapterIndex " +
                "ranges=${ranges.joinToString { "${it.startMs}-${it.endMs}" }} cached=${cached.size}",
        )
        for (range in ranges) {
            val retained = processRange(
                audioBookId, chapterIndex, chapter, fingerprint, range.startMs, range.endMs,
                cached, ebookId, paragraphs, transcriber,
            )
            if (!retained || stopRequested) return
        }
        if (!retainChapterOrPrune(audioBookId, chapterIndex)) return
        updateState(audioBookId, chapterIndex, chapter, ListenReadChapterStatus.ALIGNING, coveredUntil(cached))
        realign(audioBookId, chapterIndex, ebookId, paragraphs)
        if (!retainChapterOrPrune(audioBookId, chapterIndex)) return
        updateState(audioBookId, chapterIndex, chapter, ListenReadChapterStatus.COMPLETE, durationMs)
        Log.i(TAG, "chapter complete audiobook=$audioBookId chapter=$chapterIndex segments=${cached.size}")
    }

    private suspend fun processRange(
        audioBookId: Long,
        chapterIndex: Int,
        chapter: AudioBookFileEntity,
        fingerprint: String,
        rangeStartMs: Long,
        rangeEndMs: Long,
        cached: MutableList<ListenReadTranscriptEntity>,
        ebookId: Int,
        paragraphs: ListenReadPreparedParagraphs,
        transcriber: SpeechTranscriber,
    ): Boolean {
        var cursor = rangeStartMs
        var boundaryContext = FloatArray(0)
        while (cursor < rangeEndMs) {
            currentCoroutineContext().ensureActive()
            if (stopRequested) return false
            if (!retainChapterOrPrune(audioBookId, chapterIndex)) return false
            // The book can finish mid-range; a long chapter's ranges must not
            // keep recreating what finishing just deleted.
            if (stopBecauseBookFinished(audioBookId)) {
                stopRequested = true
                return false
            }
            val containing = cached.firstOrNull {
                cursor >= it.segmentStartMs && cursor < it.segmentEndMs
            }
            if (containing != null) {
                cursor = containing.segmentEndMs
                boundaryContext = FloatArray(0)
                continue
            }

            val nextCachedStart = cached.asSequence()
                .map(ListenReadTranscriptEntity::segmentStartMs)
                .filter { it > cursor }
                .minOrNull()
                ?: rangeEndMs
            val available = minOf(
                ListenReadConfig.MAX_SEGMENT_MS,
                rangeEndMs - cursor,
                nextCachedStart - cursor,
            )
            if (available <= 0L) break
            val source = absAudio?.resolve(chapter.path, cursor)
            val samples = decoder.decodeWindow(
                applicationContext,
                source?.uri ?: Uri.parse(chapter.path),
                source?.headers ?: emptyMap(),
                source?.startMs ?: chapter.startTimeMs + cursor,
                available,
            )
            if (samples.isEmpty()) break
            val decodedMs = samples.size * 1_000L / SAMPLE_RATE
            val cutMs = SilenceBoundary.findCutMs(samples, cursor + decodedMs >= rangeEndMs)
                .coerceAtLeast(1L)
            val cutSamples = minOf(samples.size, (cutMs * SAMPLE_RATE / 1_000L).toInt())
            val endMs = minOf(rangeEndMs, cursor + cutMs)
            // Anchor at speech onset, not the decode cursor: a leading pause
            // otherwise delays the first highlight of every segment by its length.
            val onsetSample = SilenceBoundary.speechOnsetSample(samples, cutSamples)
            val onsetMs: Long
            val segmentSamples: FloatArray
            if (
                onsetSample > 0 &&
                onsetSample * 1_000L / SAMPLE_RATE >= MIN_ONSET_TRIM_MS &&
                cutSamples - onsetSample >= MIN_ONSET_TAIL_SAMPLES
            ) {
                onsetMs = onsetSample * 1_000L / SAMPLE_RATE
                segmentSamples = samples.copyOfRange(onsetSample, cutSamples)
            } else {
                onsetMs = 0L
                segmentSamples = samples.copyOf(cutSamples)
            }
            val speechInput = FloatArray(boundaryContext.size + segmentSamples.size).also { combined ->
                boundaryContext.copyInto(combined)
                segmentSamples.copyInto(combined, boundaryContext.size)
            }
            val speech = if (segmentSamples.hasSpeech()) {
                ensureSpeechModelsReady(audioBookId, chapterIndex, chapter, transcriber)
                updateState(
                    audioBookId,
                    chapterIndex,
                    chapter,
                    ListenReadChapterStatus.TRANSCRIBING,
                    coveredUntil(cached),
                )
                transcriber.transcribe(speechInput)
            } else {
                SpeechTranscript("", 0f)
            }
            // Transcription can take long enough for playback to cross a chapter.
            // Re-check before persisting so stale backfill cannot recreate pruned rows.
            if (!retainChapterOrPrune(audioBookId, chapterIndex)) return false
            boundaryContext = segmentSamples.copyOfRange(
                (segmentSamples.size - BOUNDARY_CONTEXT_SAMPLES).coerceAtLeast(0),
                segmentSamples.size,
            )
            if (onsetMs > 0L) {
                // Silent filler keeps the transcript tiling gapless so cached
                // coverage and containment checks stay contiguous.
                val filler = ListenReadTranscriptEntity(
                    audioBookId = audioBookId,
                    audioChapterIndex = chapterIndex,
                    segmentStartMs = cursor,
                    segmentEndMs = cursor + onsetMs,
                    chapterFingerprint = fingerprint,
                    modelRevision = ListenReadConfig.MODEL_REVISION,
                    transcript = "",
                    confidence = 0f,
                )
                dao.upsertTranscript(filler)
                cached.removeAll { it.segmentStartMs == filler.segmentStartMs }
                cached += filler
            }
            val raw = ListenReadTranscriptEntity(
                audioBookId = audioBookId,
                audioChapterIndex = chapterIndex,
                segmentStartMs = cursor + onsetMs,
                segmentEndMs = endMs,
                chapterFingerprint = fingerprint,
                modelRevision = ListenReadConfig.MODEL_REVISION,
                transcript = speech.text,
                confidence = speech.confidence,
            )
            val alignment = align(raw, ebookId, paragraphs, cached)
            val aligned = alignment.entity
            dao.upsertTranscript(aligned)
            cached.removeAll { it.segmentStartMs == raw.segmentStartMs }
            cached += aligned
            repairPreviousGap(aligned, ebookId, paragraphs, cached)
            logAlignmentDecision(chapterIndex, raw, alignment, paragraphs)
            cursor = endMs
            updateState(audioBookId, chapterIndex, chapter, ListenReadChapterStatus.TRANSCRIBING, coveredUntil(cached))
        }
        return true
    }

    private suspend fun retainChapterOrPrune(audioBookId: Long, chapterIndex: Int): Boolean {
        val currentChapter = ListenReadCoordinator.playbackChapter(audioBookId) ?: return true
        if (ListenReadCacheRetention.shouldKeep(chapterIndex, currentChapter)) return true
        val oldestChapterToKeep = ListenReadCacheRetention.oldestChapterToKeep(currentChapter)
        dao.pruneCacheBeforeChapter(audioBookId, oldestChapterToKeep)
        Log.i(
            TAG,
            "chapter work dropped outside cache window audiobook=$audioBookId " +
                "chapter=$chapterIndex currentChapter=$currentChapter oldestKept=$oldestChapterToKeep",
        )
        return false
    }

    private data class AlignmentResult(
        val entity: ListenReadTranscriptEntity,
        val decision: ListenReadMatchDecision,
        val transcriptUsed: String,
        val usedNeighborContext: Boolean,
    )

    private fun align(
        segment: ListenReadTranscriptEntity,
        ebookId: Int,
        paragraphs: ListenReadPreparedParagraphs,
        preceding: List<ListenReadTranscriptEntity>,
    ): AlignmentResult {
        val previousSequence = previousSequenceBefore(segment.segmentStartMs, preceding, paragraphs)
        val direct = ListenReadMatcher.evaluate(
            segment.transcript,
            segment.confidence,
            paragraphs,
            previousSequence,
        )
        if (direct.match != null) {
            return AlignmentResult(
                applyMatch(segment, ebookId, direct.match),
                direct,
                segment.transcript,
                false,
            )
        }

        // Short silence-bounded turns often contain too little text alone. Join
        // them with the immediately preceding turn for matching, while retaining
        // the original audio boundaries used by playback lookup.
        val previous = preceding
            .filter { it.segmentStartMs < segment.segmentStartMs && it.transcript.isNotBlank() }
            .maxByOrNull { it.segmentStartMs }
        if (previous != null && segment.transcript.isNotBlank()) {
            val combined = "${previous.transcript} ${segment.transcript}".trim()
            val contextual = ListenReadMatcher.evaluate(
                combined,
                maxOf(previous.confidence, segment.confidence),
                paragraphs,
                previousSequenceBefore(previous.segmentStartMs, preceding, paragraphs),
            )
            if (contextual.match != null) {
                return AlignmentResult(
                    applyMatch(segment, ebookId, contextual.match),
                    contextual,
                    combined,
                    true,
                )
            }
        }
        return AlignmentResult(segment.clearAlignment(), direct, segment.transcript, false)
    }

    private fun applyMatch(
        segment: ListenReadTranscriptEntity,
        ebookId: Int,
        match: ParagraphMatch,
    ): ListenReadTranscriptEntity = segment.copy(
            alignedEbookRowId = ebookId,
            ebookChapterIndex = match.startParagraph.chapterIndex,
            paragraphStart = match.startParagraph.start,
            paragraphEnd = match.endParagraph.endExclusive,
            matchScore = match.score,
        )

    private fun ListenReadTranscriptEntity.clearAlignment() = copy(
        alignedEbookRowId = null,
        ebookChapterIndex = null,
        paragraphStart = null,
        paragraphEnd = null,
        matchScore = null,
    )

    private fun previousSequenceBefore(
        segmentStartMs: Long,
        segments: List<ListenReadTranscriptEntity>,
        paragraphs: ListenReadPreparedParagraphs,
    ): Int? = segments
        .filter { it.segmentStartMs < segmentStartMs && it.paragraphStart != null }
        .maxByOrNull { it.segmentStartMs }
        ?.let { previous ->
            paragraphs.sequenceIndexOf(previous.ebookChapterIndex, previous.paragraphStart)
        }

    private suspend fun repairPreviousGap(
        current: ListenReadTranscriptEntity,
        ebookId: Int,
        paragraphs: ListenReadPreparedParagraphs,
        cached: MutableList<ListenReadTranscriptEntity>,
    ): Boolean {
        val previous = cached
            .filter { it.segmentStartMs < current.segmentStartMs }
            .maxByOrNull { it.segmentStartMs }
            ?.takeIf { it.paragraphStart == null && it.transcript.isNotBlank() }
            ?: return false
        val combined = "${previous.transcript} ${current.transcript}".trim()
        val decision = ListenReadMatcher.evaluate(
            combined,
            maxOf(previous.confidence, current.confidence),
            paragraphs,
            previousSequenceBefore(previous.segmentStartMs, cached, paragraphs),
        )
        val match = decision.match ?: return false
        val repaired = applyMatch(previous, ebookId, match)
        dao.upsertTranscript(repaired)
        cached.removeAll { it.segmentStartMs == repaired.segmentStartMs }
        cached += repaired
        if (BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "gap repaired audio=${repaired.segmentStartMs}-${repaired.segmentEndMs} " +
                    "ebook=${repaired.ebookChapterIndex}:${repaired.paragraphStart}-${repaired.paragraphEnd} " +
                    "said=\"${logExcerpt(previous.transcript)}\" context=\"${logExcerpt(current.transcript)}\"",
            )
        }
        return true
    }

    /** Repairs only missing cached turns using the surrounding accepted anchors. */
    private suspend fun repairCachedGaps(
        audioBookId: Long,
        chapterIndex: Int,
        ebookId: Int,
        paragraphs: ListenReadPreparedParagraphs,
        cached: MutableList<ListenReadTranscriptEntity>,
    ) {
        var repairedCount = 0
        // Retry non-empty gaps in order so each turn gets the same preceding context
        // that a complete rebuild would use. Existing accepted segments are never
        // rewritten, avoiding both UI churn and the expensive full rebuild.
        cached.sortedBy(ListenReadTranscriptEntity::segmentStartMs).forEach { original ->
            val current = cached.firstOrNull { it.segmentStartMs == original.segmentStartMs } ?: return@forEach
            if (current.paragraphStart != null || current.transcript.isBlank()) return@forEach
            val result = align(current.clearAlignment(), ebookId, paragraphs, cached)
            if (result.decision.match == null) return@forEach
            dao.upsertTranscript(result.entity)
            cached.removeAll { it.segmentStartMs == result.entity.segmentStartMs }
            cached += result.entity
            repairedCount++
            logAlignmentDecision(chapterIndex, current, result, paragraphs)
        }

        // A following accepted turn can repair a remaining short segment whose text
        // belongs to the paragraph after it.
        cached.sortedBy(ListenReadTranscriptEntity::segmentStartMs)
            .filter { it.alignedEbookRowId == ebookId && it.paragraphStart != null }
            .forEach { current ->
                if (repairPreviousGap(current, ebookId, paragraphs, cached)) repairedCount++
            }
        Log.i(
            TAG,
            "cached gap repair audiobook=$audioBookId chapter=$chapterIndex " +
                "repaired=$repairedCount remaining=${cached.count { it.paragraphStart == null && it.transcript.isNotBlank() }}",
        )
    }

    private suspend fun realign(
        audioBookId: Long,
        chapterIndex: Int,
        ebookId: Int,
        paragraphs: ListenReadPreparedParagraphs,
    ) {
        val ordered = dao.getTranscripts(audioBookId, chapterIndex).sortedBy { it.segmentStartMs }
        val rebuilt = mutableListOf<ListenReadTranscriptEntity>()
        ordered.forEach { segment ->
            val raw = segment.clearAlignment()
            val result = align(raw, ebookId, paragraphs, rebuilt)
            dao.upsertTranscript(result.entity)
            rebuilt += result.entity
            repairPreviousGap(result.entity, ebookId, paragraphs, rebuilt)
            logAlignmentDecision(chapterIndex, raw, result, paragraphs)
        }
    }

    private fun logAlignmentDecision(
        audioChapterIndex: Int,
        raw: ListenReadTranscriptEntity,
        result: AlignmentResult,
        paragraphs: ListenReadPreparedParagraphs,
    ) {
        if (!BuildConfig.DEBUG) return
        val candidate = result.decision.match ?: result.decision.bestCandidate
        val expected = candidate?.let { match ->
            paragraphs.paragraphs.asSequence()
                .filter { it.sequenceIndex in match.startParagraph.sequenceIndex..match.endParagraph.sequenceIndex }
                .joinToString(" ") { it.text }
        }.orEmpty()
        val target = result.entity.takeIf { it.paragraphStart != null }?.let {
            "${it.ebookChapterIndex}:${it.paragraphStart}-${it.paragraphEnd}"
        } ?: "none"
        Log.d(
            TAG,
            "alignment audioChapter=$audioChapterIndex audio=${raw.segmentStartMs}-${raw.segmentEndMs} " +
                "target=$target accepted=${result.decision.match != null} scope=${result.decision.scope} " +
                "score=${candidate?.score?.let { "%.2f".format(it) } ?: "none"} " +
                "margin=${"%.2f".format(result.decision.margin)} context=${result.usedNeighborContext} " +
                "reason=\"${result.decision.reason}\" said=\"${logExcerpt(raw.transcript)}\" " +
                "matchingInput=\"${logExcerpt(result.transcriptUsed)}\" " +
                "matchedAgainst=\"${logExcerpt(expected)}\"",
        )
    }

    private fun logExcerpt(value: String): String = value
        .replace(Regex("\\s+"), " ")
        .replace('"', '\'')
        .trim()
        .take(LOG_EXCERPT_CHARS)

    private fun coveredUntil(segments: List<ListenReadTranscriptEntity>): Long {
        var end = 0L
        segments.sortedBy { it.segmentStartMs }.forEach { segment ->
            if (segment.segmentStartMs <= end + 250L) end = maxOf(end, segment.segmentEndMs)
        }
        return end
    }

    private fun FloatArray.hasSpeech(): Boolean {
        if (isEmpty()) return false
        var sum = 0.0
        for (sample in this) sum += sample * sample
        return kotlin.math.sqrt(sum / size) >= MIN_SPEECH_RMS
    }

    private suspend fun updateState(
        audioBookId: Long,
        chapterIndex: Int,
        chapter: AudioBookFileEntity,
        status: ListenReadChapterStatus,
        processedUntilMs: Long = 0L,
    ) {
        dao.upsertChapterState(
            ListenReadChapterStateEntity(
                audioBookId,
                chapterIndex,
                ListenReadChapterFingerprint.create(chapter),
                ListenReadConfig.MODEL_REVISION,
                status.name,
                processedUntilMs,
            ),
        )
    }

    private suspend fun markFailed(audioBookId: Long, chapterIndex: Int, message: String) {
        val book = db.getAudioBookDao().getAudioBookSync(audioBookId) ?: return
        val chapter = book.bookFiles.sortedBy { it.index ?: Int.MAX_VALUE }.getOrNull(chapterIndex) ?: return
        dao.upsertChapterState(
            ListenReadChapterStateEntity(
                audioBookId, chapterIndex, ListenReadChapterFingerprint.create(chapter), ListenReadConfig.MODEL_REVISION,
                ListenReadChapterStatus.FAILED.name, lastError = message,
            ),
        )
    }

    private suspend fun ensureSpeechModelsReady(
        audioBookId: Long,
        chapterIndex: Int,
        chapter: AudioBookFileEntity,
        transcriber: SpeechTranscriber,
    ) {
        if (speechModelsReady) return
        updateState(audioBookId, chapterIndex, chapter, ListenReadChapterStatus.DOWNLOADING_MODELS)
        var lastModelProgressPercent = -1
        var lastModelProgressAtMs = 0L
        transcriber.prepare { downloaded, total ->
            val percent = if (total > 0) (downloaded * 100 / total).toInt().coerceIn(0, 100) else null
            val now = SystemClock.elapsedRealtime()
            val progressValue = percent ?: -1
            if (
                lastModelProgressAtMs == 0L ||
                progressValue == 100 && lastModelProgressPercent != 100 ||
                progressValue != lastModelProgressPercent && now - lastModelProgressAtMs >= MODEL_PROGRESS_THROTTLE_MS
            ) {
                lastModelProgressPercent = progressValue
                lastModelProgressAtMs = now
                setProgressAsync(Data.Builder().putInt(PROGRESS_PERCENT, percent ?: -1).build())
                setForegroundAsync(foregroundInfo("Downloading speech model", percent))
            }
        }
        speechModelsReady = true
        Log.i(TAG, "speech models ready audiobook=$audioBookId")
    }

    private fun foregroundInfo(title: String, percent: Int?): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Listen & Read", NotificationManager.IMPORTANCE_LOW),
        )
        val intent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_book)
            .setContentTitle(title)
            .setContentText("On-device audiobook transcription")
            .setContentIntent(intent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent ?: 0, percent == null)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private companion object {
        const val CHANNEL_ID = "listen_read_transcription"
        const val NOTIFICATION_ID = 7301
        const val TAG = "ListenRead"
        const val PROGRESS_PERCENT = "progress_percent"
        const val SAMPLE_RATE = 16_000L
        const val BOUNDARY_CONTEXT_SAMPLES = 3_200
        const val MIN_SPEECH_RMS = 0.003
        const val MIN_ONSET_TRIM_MS = 300L
        const val MIN_ONSET_TAIL_SAMPLES = 16_000
        const val MODEL_PROGRESS_THROTTLE_MS = 500L
        const val LOG_EXCERPT_CHARS = 180
        val PIPELINE_MUTEX = Mutex()
    }
}
