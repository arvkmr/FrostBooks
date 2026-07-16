package com.krossreg.frostbooksplayer.core

/**
 * Process-local chapter ownership for the active reader narration.
 *
 * The TTS player outlives [com.krossreg.frostbooksplayer.ui.reader.EbookReaderFragment]
 * views, so the list of chapters already handed to the engine must have the same
 * lifetime. Keeping this state in a fragment allows an in-flight LiveData event to
 * enqueue the same chapter again after a configuration change or reader reopen.
 */
internal class ReaderNarrationQueue {
    private var ebookId: Int? = null
    private val enqueuedChapters = mutableSetOf<Int>()

    @Synchronized
    fun begin(ebookId: Int, chapterIndices: Iterable<Int>) {
        this.ebookId = ebookId
        enqueuedChapters.clear()
        enqueuedChapters.addAll(chapterIndices)
    }

    @Synchronized
    fun isActiveFor(ebookId: Int): Boolean = this.ebookId == ebookId

    /** Returns true exactly once for each chapter in the active ebook session. */
    @Synchronized
    fun claim(ebookId: Int, chapterIndex: Int): Boolean {
        if (this.ebookId != ebookId) return false
        return enqueuedChapters.add(chapterIndex)
    }

    @Synchronized
    fun clear(ebookId: Int? = null) {
        if (ebookId != null && this.ebookId != ebookId) return
        this.ebookId = null
        enqueuedChapters.clear()
    }
}
