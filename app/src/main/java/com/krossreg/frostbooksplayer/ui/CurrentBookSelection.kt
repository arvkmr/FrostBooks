package com.krossreg.frostbooksplayer.ui

import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.State

/**
 * A playing audiobook owns the app's current-book surfaces even when the user opens an ebook.
 * STALLED is included because it is the observable state while requested playback buffers.
 */
internal fun shouldPreferActiveAudiobook(
    activeBook: AudioBook?,
    playbackState: State,
): Boolean = activeBook != null &&
    (playbackState == State.PLAYING || playbackState == State.STALLED)

internal fun selectCurrentHomeItem(
    mostRecentItem: HomeItem?,
    activeBook: AudioBook?,
    playbackState: State,
): HomeItem? = if (shouldPreferActiveAudiobook(activeBook, playbackState)) {
    HomeItem.AudioBookItem(requireNotNull(activeBook))
} else {
    mostRecentItem
}
