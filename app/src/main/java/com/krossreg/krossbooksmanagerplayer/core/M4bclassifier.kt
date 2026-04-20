package com.krossreg.krossbooksmanagerplayer.core

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log

/**
 * Classifies an M4B (or any audio file) as either a standalone whole book
 * or a part/disc file that belongs to a larger multi-file audiobook.
 *
 * Uses a weighted scoring system. Score > 0 means "likely a part".
 * Each signal contributes independently so that no single weak signal
 * (like a short duration or a numeric filename) can dominate the result.
 */
object M4bClassifier {

    private const val TAG = "KROSS_M4B_CLASSIFIER"
    private const val PART_THRESHOLD = 15 // score above this = PART

    // --- Filename patterns ---

    /** Strong indicators the file is one part of many. */
    private val partFilenamePatterns = listOf(
        Regex("""(?i)\b(part|pt)[\s._\-]?\d{1,3}\b"""),               // Part 1, pt.2, pt-3
        Regex("""(?i)\b(cd|disc|disk)[\s._\-]?\d{1,3}\b"""),           // CD1, Disc 2, disk_3
        Regex("""(?i)\b(volume|vol)[\s._\-]?\d{1,3}\b"""),             // Vol 1, Volume.2
        Regex("""(?i)\b\d{1,3}[\s._\-]?of[\s._\-]?\d{1,3}\b"""),       // 1 of 3, 2of4
        Regex("""(?i)\b(book)[\s._\-]?\d{1,3}\b"""),                   // Book 1, Book_2
        Regex("""(?i)\[?(disc|cd|disk|vol|part)[\s._\-]?\d{1,3}\]?"""),// [Disc 1], [CD2]
    )

    /** Indicators the file is intentionally a single complete work. */
    private val wholeFilenamePatterns = listOf(
        Regex("""(?i)\b(unabridged)\b"""),
        Regex("""(?i)\b(complete[\s._\-]?(edition|version|audiobook)?)\b"""),
        Regex("""(?i)\b(omnibus)\b"""),
        Regex("""(?i)\b(full[\s._\-]?(book|audiobook|version))\b"""),
    )

    // ---

    data class ClassificationResult(
        val isPart: Boolean,
        val score: Int,
        val confidence: Float,
        val signals: List<String>,
    )

    /**
     * Main entry point. Call this for every M4B you need to classify.
     *
     * @param context       Android context
     * @param uri           URI of the file to classify
     * @param fileName      Display name of the file (e.g. "Book Part 1.m4b")
     * @param siblingM4bCount  How many M4B files share this folder (including this one).
     *                         Pass 1 if unknown/sole file.
     * @param existingRetriever  If you already have a MediaMetadataRetriever open for
     *                           this URI, pass it in to avoid opening a second one.
     *                           The caller is responsible for releasing it.
     */
    fun classify(
        context: Context,
        uri: Uri,
        fileName: String,
        siblingM4bCount: Int = 1,
        existingRetriever: MediaMetadataRetriever? = null,
    ): ClassificationResult {

        var score = 0
        val signals = mutableListOf<String>()

        // ── Signal 1: filename ──────────────────────────────────────────────
        val nameLower = fileName.lowercase()

        for (pattern in partFilenamePatterns) {
            if (pattern.containsMatchIn(nameLower)) {
                score += 35
                signals += "Filename part-pattern («${pattern.pattern}»)"
                break // one match is enough
            }
        }
        for (pattern in wholeFilenamePatterns) {
            if (pattern.containsMatchIn(nameLower)) {
                score -= 25
                signals += "Filename whole-book-pattern («${pattern.pattern}»)"
                break
            }
        }

        // ── Signal 2: folder context ────────────────────────────────────────
        when {
            siblingM4bCount > 3 -> { score += 40; signals += "Many M4B siblings ($siblingM4bCount)" }
            siblingM4bCount > 1 -> { score += 28; signals += "Multiple M4B siblings ($siblingM4bCount)" }
            siblingM4bCount == 1 -> { score -= 10; signals += "Sole M4B in folder" }
        }

        // ── Signals 3-5: file metadata ──────────────────────────────────────
        val ownRetriever = existingRetriever == null
        val mmr = existingRetriever ?: MediaMetadataRetriever()
        try {
            if (ownRetriever) mmr.setDataSource(context, uri)

            // Signal 3: duration
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            when {
                durationMs in 1..(20 * 60 * 1000)     -> { score += 22; signals += "Very short (<20 min)" }
                durationMs in 1..(45 * 60 * 1000)     -> { score += 10; signals += "Short (<45 min)" }
                durationMs > 8L * 60 * 60 * 1000      -> { score -= 30; signals += "Extremely long (>8 h)" }
                durationMs > 4L * 60 * 60 * 1000      -> { score -= 18; signals += "Very long (>4 h)" }
                durationMs > 2L * 60 * 60 * 1000      -> { score -=  8; signals += "Long (>2 h)" }
            }

            // Signal 4: disc / track number tags
            //   Android stores these as "discNumber/totalDiscs" or just "discNumber"
            val discTag = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)
            if (!discTag.isNullOrBlank()) {
                val parts = discTag.split("/")
                val discNum   = parts.getOrNull(0)?.trim()?.toIntOrNull()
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

            val trackTag = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
            if (!trackTag.isNullOrBlank()) {
                val parts      = trackTag.split("/")
                val totalTracks = parts.getOrNull(1)?.trim()?.toIntOrNull()
                if (totalTracks != null && totalTracks > 1) {
                    score += 20; signals += "Track tag: $trackTag (multi-track)"
                }
            }

            // Signal 5: title / album metadata contain part indicators
            val title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: ""
            val album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""

            var metaPartHit = false
            var metaWholeHit = false
            for (pattern in partFilenamePatterns) {
                if (!metaPartHit && (pattern.containsMatchIn(title.lowercase()) ||
                            pattern.containsMatchIn(album.lowercase()))) {
                    score += 20; signals += "Metadata title/album contains part indicator"
                    metaPartHit = true
                }
            }
            for (pattern in wholeFilenamePatterns) {
                if (!metaWholeHit && (pattern.containsMatchIn(title.lowercase()) ||
                            pattern.containsMatchIn(album.lowercase()))) {
                    score -= 20; signals += "Metadata title/album indicates complete work"
                    metaWholeHit = true
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to read metadata for $uri", e)
            signals += "Metadata read failed"
        } finally {
            if (ownRetriever) {
                try { mmr.release() } catch (_: Exception) {}
            }
        }

        // ── Signal 6: chapter track presence (cheap check via MediaExtractor) ──
        //   A file with many embedded chapters is almost certainly a complete book.
        val chapterCount = quickChapterCount(context, uri)
        when {
            chapterCount >= 20 -> { score -= 30; signals += "Many embedded chapters ($chapterCount)" }
            chapterCount >= 8  -> { score -= 18; signals += "Several embedded chapters ($chapterCount)" }
            chapterCount >= 3  -> { score -=  8; signals += "A few embedded chapters ($chapterCount)" }
            chapterCount == 0  -> { /* neutral */ }
        }

        val isPart = score > PART_THRESHOLD
        val confidence = (score.toFloat().let { if (isPart) it else -it } / 80f).coerceIn(0.1f, 0.97f)

        Log.d(TAG, "M4B classify «$fileName»: score=$score → ${if (isPart) "PART" else "WHOLE"} (${(confidence*100).toInt()}%)")
        signals.forEach { Log.d(TAG, "  · $it") }

        return ClassificationResult(isPart, score, confidence, signals)
    }

    /**
     * Quickly counts the number of chapter markers without doing a full
     * MediaExtractor read. Returns 0 if no chapter track exists.
     */
    private fun quickChapterCount(context: Context, uri: Uri): Int {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var chapterTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("text/") || mime.contains("quicktime") || mime.contains("tx3g")) {
                    chapterTrack = i
                    break
                }
            }
            if (chapterTrack < 0) return 0

            extractor.selectTrack(chapterTrack)
            var count = 0
            val buf = java.nio.ByteBuffer.allocate(256) // small — we just want the count
            while (true) {
                if (extractor.sampleTime < 0) break
                buf.clear()
                extractor.readSampleData(buf, 0)
                count++
                if (!extractor.advance()) break
            }
            count
        } catch (_: Exception) {
            0
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }
}