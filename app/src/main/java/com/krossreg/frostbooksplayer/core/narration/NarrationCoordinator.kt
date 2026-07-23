package com.krossreg.frostbooksplayer.core.narration

import android.content.Context
import android.util.Log
import com.krossreg.emotion.EmotionAssetRepository
import com.krossreg.emotion.EmotionAssetState
import com.krossreg.emotion.EmotionCalibration
import com.krossreg.emotion.EmotionClassifier
import com.krossreg.emotion.EmotionPrediction
import com.krossreg.emotion.EmotionTargetKind
import com.krossreg.emotion.LiteraryNarrationSegmenter
import com.krossreg.emotion.NarrationEmotion
import com.krossreg.frostbooksplayer.ui.reader.EbookReaderViewModel
import com.neuphonic.neutts.NeuTtsEmotion
import kotlinx.coroutines.CancellationException
import java.util.LinkedHashMap

class NarrationCoordinator private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val assets = EmotionAssetRepository(appContext)
    private val classifier = EmotionClassifier(
        appContext,
        EmotionCalibration(
            contextWeight = 0.20f,
            confidenceThreshold = 0f,
            marginThreshold = 0f,
            calibrated = false,
        ),
    )

    @Volatile
    var lastDialogueTargetCount: Int = 0
        private set

    @Volatile
    var lastNarrationTargetCount: Int = 0
        private set

    suspend fun prepare(
        sentences: List<EbookReaderViewModel.SentenceOffset>,
        startAt: EbookReaderViewModel.SentenceOffset? = null,
        automaticDialogueEmotion: Boolean,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
    ): List<ReaderNarrationSegment> {
        lastDialogueTargetCount = 0
        lastNarrationTargetCount = 0
        if (sentences.isEmpty()) return emptyList()
        if (!automaticDialogueEmotion) {
            // Closing the ORT session releases its model mapping and worker resources before
            // NeuTTS starts. A disabled classifier must have zero reader-runtime overhead.
            classifier.unload()
        }
        val chapters = reconstructChapters(sentences)
        val chapterOrder = chapters.keys.withIndex().associate { it.value to it.index }
        val startOrder = startAt?.let { chapterOrder[it.chapterIndex] }
        val semantic = chapters.flatMap { (chapterIndex, text) ->
            LiteraryNarrationSegmenter.segment(chapterIndex, text)
        }.filter { segment ->
            startAt == null ||
                chapterOrder.getValue(segment.chapterIndex) > (startOrder ?: -1) ||
                (segment.chapterIndex == startAt.chapterIndex && segment.end > startAt.start)
        }
        if (semantic.isEmpty()) return emptyList()

        lastDialogueTargetCount = semantic.count { it.kind == EmotionTargetKind.DIALOGUE }
        lastNarrationTargetCount = semantic.count { it.kind == EmotionTargetKind.NARRATION }
        // Context strings and tokenizer targets are only materialized when the classifier is
        // actually enabled. This removes a second full chapter segmentation pass in neutral mode.
        val dialogue = if (automaticDialogueEmotion && lastDialogueTargetCount > 0) {
            val allTargets = chapters.flatMap { (chapterIndex, text) ->
                LiteraryNarrationSegmenter.targets(chapterIndex, text)
            }.associateBy { it.id }
            semantic.asSequence()
                .filter { it.kind == EmotionTargetKind.DIALOGUE }
                .mapNotNull { allTargets[it.id] }
                .toList()
        } else {
            emptyList()
        }
        val dialoguePredictions = mutableMapOf<String, EmotionPrediction>()
        if (automaticDialogueEmotion && dialogue.isNotEmpty()) {
            val ready = assets.verify() as? EmotionAssetState.Ready
            if (ready != null) {
                try {
                    classifier.load(ready.paths)
                    dialogue.chunked(EmotionClassifier.MAX_BATCH_SIZE).forEachIndexed { batchIndex, batch ->
                        classifier.classifyBatch(batch).forEachIndexed { index, prediction ->
                            dialoguePredictions[batch[index].id] = prediction
                            Log.d(
                                TAG,
                                "target=${batch[index].id} kind=DIALOGUE emotion=${prediction.emotion} " +
                                    "confidence=${prediction.confidence} margin=${prediction.margin} " +
                                    "fallback=${prediction.fallbackReason}",
                            )
                        }
                        onProgress(((batchIndex + 1) * EmotionClassifier.MAX_BATCH_SIZE).coerceAtMost(dialogue.size), dialogue.size)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "Dialogue emotion classification failed; using neutral fallback", error)
                }
            } else {
                Log.w(TAG, "Emotion assets are unavailable; using neutral for ${dialogue.size} dialogue targets")
            }
        }

        // Keep the segmenter's sentence-level units. Merging here used to create requests close
        // to 500 characters before ReaderNarrationBatcher could enforce its efficient size range.
        val prepared = semantic.map { segment ->
            ReaderNarrationSegment(
                id = segment.id,
                chapterIndex = segment.chapterIndex,
                start = segment.start,
                end = segment.end,
                text = segment.spokenText,
                emotion = emotionPredictionForKind(
                    kind = segment.kind,
                    dialoguePrediction = dialoguePredictions[segment.id],
                ).emotion.toNeuTts(),
                isDialogue = segment.kind == EmotionTargetKind.DIALOGUE,
                paragraphId = segment.paragraphId,
            )
        }
        val batched = ReaderNarrationBatcher.batch(
            segments = prepared,
            batchAll = !automaticDialogueEmotion,
        )
        Log.i(
            TAG,
            "prepared=${prepared.size} synthesisBatches=${batched.size} " +
                "dialogue=$lastDialogueTargetCount narration=$lastNarrationTargetCount " +
                "automaticDialogueEmotion=$automaticDialogueEmotion",
        )
        return batched
    }

    suspend fun unload() = classifier.unload()

    private fun reconstructChapters(sentences: List<EbookReaderViewModel.SentenceOffset>): LinkedHashMap<Int, String> {
        val grouped = LinkedHashMap<Int, MutableList<EbookReaderViewModel.SentenceOffset>>()
        sentences.forEach { grouped.getOrPut(it.chapterIndex) { mutableListOf() } += it }
        val result = LinkedHashMap<Int, String>()
        grouped.forEach { (chapter, chunks) ->
            val length = chunks.maxOfOrNull { it.end } ?: 0
            val text = CharArray(length) { ' ' }
            chunks.sortedBy { it.start }.forEach { chunk ->
                chunk.text.forEachIndexed { index, character ->
                    val target = chunk.start + index
                    if (target in text.indices) text[target] = character
                }
            }
            result[chapter] = String(text)
        }
        return result
    }

    private fun NarrationEmotion.toNeuTts(): NeuTtsEmotion = when (this) {
        NarrationEmotion.ANGRY -> NeuTtsEmotion.ANGRY
        NarrationEmotion.DISGUSTED -> NeuTtsEmotion.DISGUSTED
        NarrationEmotion.FEARFUL -> NeuTtsEmotion.FEARFUL
        NarrationEmotion.HAPPY -> NeuTtsEmotion.HAPPY
        NarrationEmotion.NEUTRAL -> NeuTtsEmotion.NEUTRAL
        NarrationEmotion.SAD -> NeuTtsEmotion.SAD
        NarrationEmotion.SURPRISED -> NeuTtsEmotion.SURPRISED
    }

    companion object {
        private const val TAG = "NarrationEmotion"
        @Volatile private var instance: NarrationCoordinator? = null
        fun getInstance(context: Context): NarrationCoordinator = instance ?: synchronized(this) {
            instance ?: NarrationCoordinator(context.applicationContext).also { instance = it }
        }
    }
}

/** Hard reader policy: prose narration is never eligible for automatic emotion tagging. */
internal fun emotionPredictionForKind(
    kind: EmotionTargetKind,
    dialoguePrediction: EmotionPrediction?,
): EmotionPrediction = if (kind == EmotionTargetKind.DIALOGUE && dialoguePrediction != null) {
    dialoguePrediction
} else {
    neutralNarrationPrediction()
}

private fun neutralNarrationPrediction() = EmotionPrediction(
    emotion = NarrationEmotion.NEUTRAL,
    confidence = 1f,
    margin = 1f,
    probabilities = NarrationEmotion.entries.associateWith { if (it == NarrationEmotion.NEUTRAL) 1f else 0f },
    tokenizationMs = 0.0,
    inferenceMs = 0.0,
)
