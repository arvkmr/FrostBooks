package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log

/**
 * Classifies an M4B (or any audio file) as either a standalone whole book
 * or a part/disc file that belongs to a larger multi-file audiobook.
 *
 * Uses a weighted scoring system. Score > PART_THRESHOLD means "likely a part".
 */
object M4bClassifier {

    private const val TAG = "KROSS_M4B_CLASSIFIER"

    // ── Tunable constants ────────────────────────────────────────────────────

    /** Score above this → file is a PART of a larger book. */
    const val PART_THRESHOLD = 15
    const val DURATION_NEUTRAL_HOURS = 2.0
    const val DURATION_SLOPE_PER_HOUR = 12.0
    const val DURATION_MAX_SCORE = 35

    // ── Filename patterns ────────────────────────────────────────────────────

    private val partFilenamePatterns = listOf(
        Regex("""(?i)\b(part|pt)[\s._\-]?\d{1,3}\b"""),
        Regex("""(?i)\b(cd|disc|disk)[\s._\-]?\d{1,3}\b"""),
        Regex("""(?i)\b(volume|vol)[\s._\-]?\d{1,3}\b"""),
        Regex("""(?i)\b\d{1,3}[\s._\-]?of[\s._\-]?\d{1,3}\b"""),
        Regex("""(?i)\[?(disc|cd|disk|vol|part)[\s._\-]?\d{1,3}\]?"""),
    )

    private val wholeFilenamePatterns = listOf(
        Regex("""(?i)\b(unabridged)\b"""),
        Regex("""(?i)\b(complete[\s._\-]?(edition|version|audiobook)?)\b"""),
        Regex("""(?i)\b(omnibus)\b"""),
        Regex("""(?i)\b(full[\s._\-]?(book|audiobook|version))\b"""),
    )

    // ── Public types ─────────────────────────────────────────────────────────

    data class ClassificationResult(
        val isPart: Boolean,
        val score: Int,
        val confidence: Float,
        val signals: List<String>,
    )

    /**
     * Pure data inputs for the scoring function — no Android dependencies.
     * All fields can be constructed from synthetic data for testing.
     */
    data class ScoreInput(
        val fileName: String,
        val siblingM4bCount: Int = 1,
        val durationHours: Double = 0.0,
        val discTag: String? = null,
        val trackTag: String? = null,
        val title: String? = null,
        val album: String? = null,
        val chapterCount: Int = 0,
    )

    // ── Pure scoring (Android-free, testable) ────────────────────────────────

    /**
     * Pure scoring function — operates entirely on the provided [input] data
     * without any Context, URI, or file I/O. Suitable for unit testing with
     * synthetic inputs.
     */
    fun score(input: ScoreInput): ClassificationResult {
        var score = 0
        val signals = mutableListOf<String>()
        val nameLower = input.fileName.lowercase()

        // Signal 1: filename
        for (pattern in partFilenamePatterns) {
            if (pattern.containsMatchIn(nameLower)) {
                score += 35; signals += "Filename part-pattern matched"; break
            }
        }
        for (pattern in wholeFilenamePatterns) {
            if (pattern.containsMatchIn(nameLower)) {
                score -= 25; signals += "Filename whole-book-pattern matched"; break
            }
        }

        // Signal 2: folder context
        when {
            input.siblingM4bCount > 3 -> { score += 40; signals += "Many M4B siblings (${input.siblingM4bCount})" }
            input.siblingM4bCount > 1 -> { score += 28; signals += "Multiple M4B siblings (${input.siblingM4bCount})" }
            input.siblingM4bCount == 1 -> { score -= 10; signals += "Sole M4B in folder" }
        }

        // Signal 3: duration (linear formula)
        val durationScore = ((DURATION_NEUTRAL_HOURS - input.durationHours) * DURATION_SLOPE_PER_HOUR)
            .toInt()
            .coerceIn(-DURATION_MAX_SCORE, DURATION_MAX_SCORE)
        score += durationScore
        val direction = when {
            durationScore > 0 -> "↑ part"
            durationScore < 0 -> "↓ whole"
            else              -> "neutral"
        }
        signals += "Duration %.1fh → score %+d (%s)".format(input.durationHours, durationScore, direction)

        // Signal 4: disc tag
        val discTag = input.discTag
        if (!discTag.isNullOrBlank()) {
            val parts      = discTag.split("/")
            val discNum    = parts.getOrNull(0)?.trim()?.toIntOrNull()
            val totalDiscs = parts.getOrNull(1)?.trim()?.toIntOrNull()
            when {
                totalDiscs != null && totalDiscs > 1 -> {
                    score += 45; signals += "Disc tag: $discTag (multi-disc set)"
                }
                discNum != null && discNum > 1 -> {
                    score += 40; signals += "Disc number > 1 ($discNum)"
                }
                discNum == 1 -> {
                    score += 15; signals += "Disc 1 (total unknown)"
                }
            }
        }

        // Signal 5: track tag
        val trackTag = input.trackTag
        if (!trackTag.isNullOrBlank()) {
            val totalTracks = trackTag.split("/").getOrNull(1)?.trim()?.toIntOrNull()
            if (totalTracks != null && totalTracks > 1) {
                score += 20; signals += "Track tag: $trackTag (multi-track)"
            }
        }

        // Signal 6: embedded title / album
        val title = input.title?.lowercase() ?: ""
        val album = input.album?.lowercase() ?: ""
        var metaPartHit  = false
        var metaWholeHit = false
        for (pattern in partFilenamePatterns) {
            if (!metaPartHit && (pattern.containsMatchIn(title) || pattern.containsMatchIn(album))) {
                score += 20; signals += "Metadata contains part indicator"; metaPartHit = true
            }
        }
        for (pattern in wholeFilenamePatterns) {
            if (!metaWholeHit && (pattern.containsMatchIn(title) || pattern.containsMatchIn(album))) {
                score -= 20; signals += "Metadata indicates complete work"; metaWholeHit = true
            }
        }

        // Signal 7: chapter count
        when {
            input.chapterCount >= 20 -> { score -= 30; signals += "Many embedded chapters (${input.chapterCount})" }
            input.chapterCount >= 8  -> { score -= 18; signals += "Several embedded chapters (${input.chapterCount})" }
            input.chapterCount >= 3  -> { score -=  8; signals += "A few embedded chapters (${input.chapterCount})" }
        }

        val isPart     = score > PART_THRESHOLD
        val confidence = (if (isPart) score else -score).toFloat()
            .div(80f).coerceIn(0.1f, 0.97f)

        return ClassificationResult(isPart, score, confidence, signals)
    }

    // ── I/O layer (Android-dependent) ─────────────────────────────────────────

    /**
     * Classify a single audio file as PART or WHOLE BOOK.
     *
     * If [existingMediaInfo] is provided the function is purely computational;
     * otherwise a [MediaMetadataRetriever] is opened for the URI.
     */
    fun classify(
        context: Context,
        uri: Uri,
        fileName: String,
        siblingM4bCount: Int = 1,
        existingRetriever: MediaMetadataRetriever? = null,
        existingMediaInfo: MediaInfo? = null,
    ): ClassificationResult {

        val input: ScoreInput = if (existingMediaInfo != null) {
            ScoreInput(
                fileName        = fileName,
                siblingM4bCount = siblingM4bCount,
                durationHours   = existingMediaInfo.durationUs / 1000.0 / 3_600_000.0,
                discTag         = existingMediaInfo.discNumber,
                trackTag        = existingMediaInfo.trackNumber,
                title           = existingMediaInfo.title,
                album           = existingMediaInfo.album,
                chapterCount    = existingMediaInfo.chapters.size,
            )
        } else {
            val ownRetriever = existingRetriever == null
            val mmr = existingRetriever ?: MediaMetadataRetriever()
            try {
                if (ownRetriever) mmr.setDataSource(context, uri)

                val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                ScoreInput(
                    fileName        = fileName,
                    siblingM4bCount = siblingM4bCount,
                    durationHours   = durationMs / 3_600_000.0,
                    discTag         = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER),
                    trackTag        = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
                    title           = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                    album           = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                    chapterCount    = quickChapterCount(context, uri),
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read metadata for $uri", e)
                ScoreInput(fileName = fileName, siblingM4bCount = siblingM4bCount)
            } finally {
                if (ownRetriever) try { mmr.release() } catch (_: Exception) {}
            }
        }

        val result = score(input)
        Log.d(TAG, "M4B classify «$fileName»: score=${result.score} → ${if (result.isPart) "PART" else "WHOLE"} (${(result.confidence*100).toInt()}%)")
        result.signals.forEach { Log.d(TAG, "  · $it") }
        return result
    }

    /**
     * Batch-reads album tag + duration for a list of URIs.
     * Used by [classifyFolder] for series detection before running individual
     * classification — avoids opening separate retrievers per file.
     */
    fun readAlbumsAndDurations(
        context: Context,
        uris: List<Uri>,
    ): List<Pair<String?, Long>> = uris.map { uri ->
        try {
            val mmr      = MediaMetadataRetriever()
            mmr.setDataSource(context, uri)
            val album    = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            val duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            mmr.release()
            album to duration
        } catch (_: Exception) { null to 0L }
    }

    /** Fast chapter count — reads the chapter track only, not chapter content. */
    fun quickChapterCount(context: Context, uri: Uri): Int {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var chapterTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i)
                    .getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("text/") || mime.contains("quicktime") || mime.contains("tx3g")) {
                    chapterTrack = i; break
                }
            }
            if (chapterTrack < 0) return 0
            extractor.selectTrack(chapterTrack)
            val buf = java.nio.ByteBuffer.allocate(256)
            var count = 0
            while (true) {
                if (extractor.sampleTime < 0) break
                buf.clear(); extractor.readSampleData(buf, 0); count++
                if (!extractor.advance()) break
            }
            count
        } catch (_: Exception) { 0 }
        finally { try { extractor.release() } catch (_: Exception) {} }
    }
}
