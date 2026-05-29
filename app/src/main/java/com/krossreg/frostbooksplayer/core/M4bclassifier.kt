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
 * Each signal contributes independently so no single weak signal dominates.
 *
 * Duration uses a LINEAR formula rather than stepped thresholds:
 *   durationScore = (DURATION_NEUTRAL_HOURS - actualHours) * DURATION_SLOPE_PER_HOUR
 *   capped at ±DURATION_MAX_SCORE
 *
 *   0.5 h → +18   (likely a CD rip / part)
 *   1.0 h → +12
 *   2.0 h →   0   (neutral – other signals decide)
 *   4.0 h → -24
 *   8.0 h → -35   (capped – clearly a whole book)
 */
object M4bClassifier {

    private const val TAG = "KROSS_M4B_CLASSIFIER"

    // ── Tunable constants ────────────────────────────────────────────────────

    /** Score above this → file is a PART of a larger book. */
    const val PART_THRESHOLD = 15

    /**
     * Crossover point for the duration signal.
     * Files shorter than this nudge the score toward PART; longer files nudge toward WHOLE.
     * 2 h sits between typical CD-rip lengths (~60-80 min) and full audiobooks (4-15 h).
     */
    const val DURATION_NEUTRAL_HOURS = 2.0

    /** Score change per hour of deviation from [DURATION_NEUTRAL_HOURS]. */
    const val DURATION_SLOPE_PER_HOUR = 12.0

    /** Maximum absolute contribution from the duration signal alone. */
    const val DURATION_MAX_SCORE = 35

    // ── Filename patterns ────────────────────────────────────────────────────

    private val partFilenamePatterns = listOf(
        Regex("""(?i)\b(part|pt)[\s._\-]?\d{1,3}\b"""),
        Regex("""(?i)\b(cd|disc|disk)[\s._\-]?\d{1,3}\b"""),
        Regex("""(?i)\b(volume|vol)[\s._\-]?\d{1,3}\b"""),
        Regex("""(?i)\b\d{1,3}[\s._\-]?of[\s._\-]?\d{1,3}\b"""),         // "1 of 3"
        Regex("""(?i)\[?(disc|cd|disk|vol|part)[\s._\-]?\d{1,3}\]?"""),   // [Disc 1]
    )

    private val wholeFilenamePatterns = listOf(
        Regex("""(?i)\b(unabridged)\b"""),
        Regex("""(?i)\b(complete[\s._\-]?(edition|version|audiobook)?)\b"""),
        Regex("""(?i)\b(omnibus)\b"""),
        Regex("""(?i)\b(full[\s._\-]?(book|audiobook|version))\b"""),
    )

    // ────────────────────────────────────────────────────────────────────────

    data class ClassificationResult(
        val isPart: Boolean,
        val score: Int,
        val confidence: Float,
        val signals: List<String>,
    )

    /**
     * Classify a single audio file as PART or WHOLE BOOK.
     *
     * @param context               Android context
     * @param uri                   URI of the file
     * @param fileName              Display name (e.g. "Book Part 1.m4b")
     * @param siblingM4bCount       Total M4B files sharing this folder (including this one).
     *                              Pass 1 if this is the only file.
     * @param existingRetriever     Optional already-open retriever for this URI.
     *                              Caller is responsible for releasing it.
     */
    fun classify(
        context: Context,
        uri: Uri,
        fileName: String,
        siblingM4bCount: Int = 1,
        existingRetriever: MediaMetadataRetriever? = null,
        existingMediaInfo: MediaInfo? = null,
    ): ClassificationResult {

        var score = 0
        val signals = mutableListOf<String>()
        val nameLower = fileName.lowercase()

        // ── Signal 1: filename ──────────────────────────────────────────────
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

        // ── Signal 2: folder context ────────────────────────────────────────
        // NOTE: this signal is intentionally kept small here. Series detection
        // in classifyFolder() handles the multi-M4B-but-different-albums case
        // before calling classify() at all, so by the time we reach this code
        // the siblings ARE expected to be parts of the same book.
        when {
            siblingM4bCount > 3 -> { score += 40; signals += "Many M4B siblings ($siblingM4bCount)" }
            siblingM4bCount > 1 -> { score += 28; signals += "Multiple M4B siblings ($siblingM4bCount)" }
            siblingM4bCount == 1 -> { score -= 10; signals += "Sole M4B in folder" }
        }

        // ── Signals 3–6: file metadata ──────────────────────────────────────
        if (existingMediaInfo != null) {
            // Signal 3: LINEAR duration score
            val durationHours = existingMediaInfo.durationUs / 1000.0 / 3_600_000.0
            val durationScore = ((DURATION_NEUTRAL_HOURS - durationHours) * DURATION_SLOPE_PER_HOUR)
                .toInt()
                .coerceIn(-DURATION_MAX_SCORE, DURATION_MAX_SCORE)
            score += durationScore
            val direction = when {
                durationScore > 0 -> "↑ part"
                durationScore < 0 -> "↓ whole"
                else              -> "neutral"
            }
            signals += "Duration %.1fh → score %+d (%s)".format(durationHours, durationScore, direction)

            // Signal 4: disc tag
            val discTag = existingMediaInfo.discNumber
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
            val trackTag = existingMediaInfo.trackNumber
            if (!trackTag.isNullOrBlank()) {
                val totalTracks = trackTag.split("/").getOrNull(1)?.trim()?.toIntOrNull()
                if (totalTracks != null && totalTracks > 1) {
                    score += 20; signals += "Track tag: $trackTag (multi-track)"
                }
            }

            // Signal 6: embedded title / album
            val title = existingMediaInfo.title?.lowercase() ?: ""
            val album = existingMediaInfo.album?.lowercase() ?: ""
            var metaPartHit  = false
            var metaWholeHit = false
            for (pattern in partFilenamePatterns) {
                if (!metaPartHit &&
                    (pattern.containsMatchIn(title) || pattern.containsMatchIn(album))
                ) {
                    score += 20; signals += "Metadata contains part indicator"; metaPartHit = true
                }
            }
            for (pattern in wholeFilenamePatterns) {
                if (!metaWholeHit &&
                    (pattern.containsMatchIn(title) || pattern.containsMatchIn(album))
                ) {
                    score -= 20; signals += "Metadata indicates complete work"; metaWholeHit = true
                }
            }
        } else {
            val ownRetriever = existingRetriever == null
            val mmr = existingRetriever ?: MediaMetadataRetriever()
            try {
                if (ownRetriever) mmr.setDataSource(context, uri)

                // Signal 3: LINEAR duration score
                val durationMs    = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                val durationHours = durationMs / 3_600_000.0
                val durationScore = ((DURATION_NEUTRAL_HOURS - durationHours) * DURATION_SLOPE_PER_HOUR)
                    .toInt()
                    .coerceIn(-DURATION_MAX_SCORE, DURATION_MAX_SCORE)
                score += durationScore
                val direction = when {
                    durationScore > 0 -> "↑ part"
                    durationScore < 0 -> "↓ whole"
                    else              -> "neutral"
                }
                signals += "Duration %.1fh → score %+d (%s)".format(durationHours, durationScore, direction)

                // Signal 4: disc tag  ("discNumber" or "discNumber/totalDiscs")
                val discTag = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)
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

                // Signal 5: track tag  ("trackNumber/totalTracks")
                val trackTag = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                if (!trackTag.isNullOrBlank()) {
                    val totalTracks = trackTag.split("/").getOrNull(1)?.trim()?.toIntOrNull()
                    if (totalTracks != null && totalTracks > 1) {
                        score += 20; signals += "Track tag: $trackTag (multi-track)"
                    }
                }

                // Signal 6: embedded title / album contain part or whole indicators
                val title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.lowercase() ?: ""
                val album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.lowercase() ?: ""
                var metaPartHit  = false
                var metaWholeHit = false
                for (pattern in partFilenamePatterns) {
                    if (!metaPartHit &&
                        (pattern.containsMatchIn(title) || pattern.containsMatchIn(album))
                    ) {
                        score += 20; signals += "Metadata contains part indicator"; metaPartHit = true
                    }
                }
                for (pattern in wholeFilenamePatterns) {
                    if (!metaWholeHit &&
                        (pattern.containsMatchIn(title) || pattern.containsMatchIn(album))
                    ) {
                        score -= 20; signals += "Metadata indicates complete work"; metaWholeHit = true
                    }
                }

            } catch (e: Exception) {
                Log.e(TAG, "Failed to read metadata for $uri", e)
                signals += "Metadata read failed"
            } finally {
                if (ownRetriever) try { mmr.release() } catch (_: Exception) {}
            }
        }

        // ── Signal 7: embedded chapter count ───────────────────────────────
        //   Many internal chapters → almost certainly a complete standalone book.
        val chapterCount = if (existingMediaInfo != null) existingMediaInfo.chapters.size else quickChapterCount(context, uri)
        when {
            chapterCount >= 20 -> { score -= 30; signals += "Many embedded chapters ($chapterCount)" }
            chapterCount >= 8  -> { score -= 18; signals += "Several embedded chapters ($chapterCount)" }
            chapterCount >= 3  -> { score -=  8; signals += "A few embedded chapters ($chapterCount)" }
        }

        val isPart     = score > PART_THRESHOLD
        val confidence = (if (isPart) score else -score).toFloat()
            .div(80f).coerceIn(0.1f, 0.97f)

        Log.d(TAG, "M4B classify «$fileName»: score=$score → ${if (isPart) "PART" else "WHOLE"} (${(confidence*100).toInt()}%)")
        signals.forEach { Log.d(TAG, "  · $it") }

        return ClassificationResult(isPart, score, confidence, signals)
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