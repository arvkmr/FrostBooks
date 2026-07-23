package com.krossreg.emotion

data class LiteraryCalibrationCase(
    val expected: NarrationEmotion,
    val contextContrast: Boolean,
    val contextBefore: String,
    val target: String,
    val contextAfter: String,
)

data class CalibrationScores(
    val fixture: LiteraryCalibrationCase,
    val targetProbabilities: FloatArray,
    val contextProbabilities: FloatArray?,
)

data class CalibrationMetrics(
    val calibration: EmotionCalibration,
    val macroF1: Double,
    val neutralPrecision: Double,
    val contextContrastAccuracy: Double,
)

object EmotionCalibrationSearch {
    fun parseFixture(lines: Sequence<String>): List<LiteraryCalibrationCase> = lines
        .filter { it.isNotBlank() && !it.startsWith('#') }
        .mapIndexed { index, line ->
            val fields = line.split('|', limit = 5)
            require(fields.size == 5) { "Malformed calibration fixture line ${index + 1}" }
            LiteraryCalibrationCase(
                expected = NarrationEmotion.valueOf(fields[0]),
                contextContrast = fields[1].toBooleanStrict(),
                contextBefore = fields[2],
                target = fields[3],
                contextAfter = fields[4],
            )
        }
        .toList()

    fun select(scores: List<CalibrationScores>): CalibrationMetrics? {
        require(scores.isNotEmpty())
        val candidates = mutableListOf<CalibrationMetrics>()
        for (weightStep in 0..6) {
            for (confidenceStep in 40..85 step 5) {
                for (marginStep in 0..30 step 5) {
                    val calibration = EmotionCalibration(
                        contextWeight = weightStep * 0.05f,
                        confidenceThreshold = confidenceStep / 100f,
                        marginThreshold = marginStep / 100f,
                        calibrated = true,
                    )
                    val metrics = evaluate(scores, calibration)
                    if (metrics.neutralPrecision >= 0.85 && metrics.contextContrastAccuracy >= 0.70) candidates += metrics
                }
            }
        }
        return candidates.sortedWith(
            compareByDescending<CalibrationMetrics> { it.macroF1 }
                .thenBy { it.calibration.contextWeight }
                .thenByDescending { it.calibration.confidenceThreshold }
                .thenByDescending { it.calibration.marginThreshold },
        ).firstOrNull()
    }

    fun evaluate(scores: List<CalibrationScores>, calibration: EmotionCalibration): CalibrationMetrics {
        val predicted = scores.map { score ->
            val blended = FloatArray(MODEL_LABELS.size) { index ->
                val context = score.contextProbabilities?.get(index) ?: score.targetProbabilities[index]
                score.targetProbabilities[index] * (1f - calibration.contextWeight) + context * calibration.contextWeight
            }
            val order = blended.indices.sortedByDescending { blended[it] }
            val winner = MODEL_LABELS[order[0]]
            val confidence = blended[order[0]]
            val margin = confidence - blended[order[1]]
            if (winner == NarrationEmotion.NEUTRAL ||
                (confidence >= calibration.confidenceThreshold && margin >= calibration.marginThreshold)
            ) winner else NarrationEmotion.NEUTRAL
        }
        val macroF1 = MODEL_LABELS.map { label ->
            val truePositive = scores.indices.count { scores[it].fixture.expected == label && predicted[it] == label }.toDouble()
            val falsePositive = scores.indices.count { scores[it].fixture.expected != label && predicted[it] == label }.toDouble()
            val falseNegative = scores.indices.count { scores[it].fixture.expected == label && predicted[it] != label }.toDouble()
            if (truePositive == 0.0) 0.0 else 2.0 * truePositive / (2.0 * truePositive + falsePositive + falseNegative)
        }.average()
        val predictedNeutral = predicted.indices.filter { predicted[it] == NarrationEmotion.NEUTRAL }
        val neutralPrecision = if (predictedNeutral.isEmpty()) 1.0 else
            predictedNeutral.count { scores[it].fixture.expected == NarrationEmotion.NEUTRAL }.toDouble() / predictedNeutral.size
        val contrast = scores.indices.filter { scores[it].fixture.contextContrast }
        val contrastAccuracy = contrast.count { predicted[it] == scores[it].fixture.expected }.toDouble() / contrast.size
        return CalibrationMetrics(calibration, macroF1, neutralPrecision, contrastAccuracy)
    }
}
