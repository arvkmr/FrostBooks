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

/**
 * The most recently engaged item for Home's "currently listening" card.
 *
 * "Engaged" means the user has actually opened it since it was added, which is what separates a
 * book they are part-way through from one that was merely imported.
 *
 * Callers must pass the *unfiltered* item list. The library source filter describes what to browse,
 * not what is playing: filtering here hid a streamed Audiobookshelf book (availability
 * REMOTE_ONLY) while "On device" was selected, so the card silently reverted to the previously
 * played downloaded book as soon as playback paused.
 */
internal fun selectMostRecentItem(items: List<HomeItem>): HomeItem? = items
    .filter { !it.isFinished && it.lastActivity > it.addedOn }
    .maxByOrNull { it.lastActivity }
