package com.krossreg.frostbooksplayer.core.playback

data class PlaybackAsset(
    val id: String,
    val uri: String,
    val startSeconds: Double,
    val durationSeconds: Double,
    val mimeType: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
) {
    val endSeconds: Double get() = startSeconds + durationSeconds
}

data class PlaybackChapter(
    val index: Int,
    val title: String,
    val startSeconds: Double,
    val endSeconds: Double,
    val logicalLocator: String,
)

data class PlaybackManifest(
    val assets: List<PlaybackAsset>,
    val chapters: List<PlaybackChapter>,
    val durationSeconds: Double,
) {
    init {
        require(assets.isNotEmpty()) { "A playback manifest needs at least one asset" }
        require(chapters.isNotEmpty()) { "A playback manifest needs at least one chapter" }
        require(assets.zipWithNext().all { (left, right) -> left.startSeconds <= right.startSeconds })
        require(chapters.zipWithNext().all { (left, right) -> left.startSeconds <= right.startSeconds })
    }

    fun assetFor(globalSeconds: Double): PlaybackAsset =
        assets.lastOrNull { globalSeconds >= it.startSeconds } ?: assets.first()

    fun chapterFor(globalSeconds: Double): PlaybackChapter =
        chapters.lastOrNull { globalSeconds >= it.startSeconds } ?: chapters.first()

    fun globalToAsset(globalSeconds: Double): Pair<Int, Double> {
        val asset = assetFor(globalSeconds.coerceIn(0.0, durationSeconds))
        return assets.indexOf(asset) to (globalSeconds - asset.startSeconds).coerceIn(0.0, asset.durationSeconds)
    }

    fun globalToChapter(globalSeconds: Double): Pair<Int, Double> {
        val chapter = chapterFor(globalSeconds.coerceIn(0.0, durationSeconds))
        return chapter.index to (globalSeconds - chapter.startSeconds).coerceIn(0.0, chapter.endSeconds - chapter.startSeconds)
    }
}
