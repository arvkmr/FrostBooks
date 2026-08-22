package com.krossreg.frostbooksplayer.ui.reader

import android.content.Context
import android.net.Uri
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.Chapter
import com.krossreg.frostbooksplayer.core.objects.EpubParser
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.ReadingActivitySyncCoordinator
import com.krossreg.frostbooksplayer.core.listenread.formatListenReadChapter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.krossreg.frostbooksplayer.audiobookshelf.progress.AudiobookshelfProgressSynchronizer

/**
 * Produces the one canonical chapter-local string used by rendering, sentence
 * splitting, appending, prepending, and restoration. Inter-chapter whitespace
 * lives at the end so it never shifts the first sentence's local offsets.
 */
internal fun formatReaderChapter(title: String, text: String): String =
    formatListenReadChapter(title, text)

internal fun EbookEntity.withReaderPosition(
    charOffset: Int,
    chapterIndex: Int,
    now: Long,
    markAsCurrentBook: Boolean,
): EbookEntity = copy(
    lastReadPosition = charOffset,
    lastReadChapter = chapterIndex,
    lastActivity = if (markAsCurrentBook) now else lastActivity,
)

internal fun EbookEntity.withReaderProgress(
    bookPercent: Float,
    charOffset: Int,
    chapterIndex: Int,
    now: Long,
    markAsCurrentBook: Boolean,
    reachedEnd: Boolean,
): EbookEntity = copy(
    progressPercent = bookPercent.coerceAtMost(1f),
    lastReadPosition = charOffset,
    lastReadChapter = chapterIndex,
    lastActivity = if (markAsCurrentBook) now else lastActivity,
    // Listen & Read follows audiobook playback. Reaching the end through an
    // automatic highlight must not finish the ebook as a separate reading.
    isFinished = isFinished || (markAsCurrentBook && reachedEnd),
)

@HiltViewModel
class EbookReaderViewModel @Inject constructor(
    private val ebookDao: EbookDao,
    private val readingActivitySyncCoordinator: ReadingActivitySyncCoordinator,
    private val audiobookshelfProgress: AudiobookshelfProgressSynchronizer,
) : ViewModel() {

    /**
     * Wrapper used by [appendContent] / [prependContent] so observers always know
     * exactly which chapter index a piece of content belongs to. This avoids races
     * with [currentChapterIndex] which is updated asynchronously via postValue from
     * the scroll listener and would otherwise be stale at the moment a new chapter
     * needs to be loaded.
     */
    data class ChapterContent(val content: String, val chapterIndex: Int)

    /**
     * A sentence's immutable location within one chapter. Offsets must stay local
     * to their chapter: the reader window can prepend and append asynchronously,
     * so global offsets have no stable coordinate system for TTS highlighting.
     */
    data class SentenceOffset(
        val text: String,
        val chapterIndex: Int,
        val start: Int,
        val end: Int
    )

    /**
     * Represents a group of sentences just appended to the book, allowing
     * the TTS engine to seamlessly continue narration.
     */
    data class NewSentences(val sentences: List<SentenceOffset>, val chapterIndex: Int)

    private val _ebook = MutableLiveData<EbookEntity?>()
    val ebook: LiveData<EbookEntity?> = _ebook

    private val _chapters = MutableLiveData<List<Chapter>>()
    val chapters: LiveData<List<Chapter>> = _chapters

    private val _currentChapterIndex = MutableLiveData<Int>(0)
    val currentChapterIndex: LiveData<Int> = _currentChapterIndex

    // Keep the rendered text and its chapter identity in one immutable value.
    // currentChapterIndex can advance independently when TTS enters a chapter
    // that was appended to the reader window, so it must never be used to infer
    // which chapter a retained content value belongs to after view recreation.
    private val _content = MutableLiveData<ChapterContent>()
    val content: LiveData<ChapterContent> = _content

    private val _paragraphs = MutableLiveData<List<SentenceOffset>>()
    val paragraphs: LiveData<List<SentenceOffset>> = _paragraphs

    private val _newParagraphs = MutableLiveData<NewSentences?>()
    val newParagraphs: LiveData<NewSentences?> = _newParagraphs

    private val _appendContent = MutableLiveData<ChapterContent?>()
    val appendContent: LiveData<ChapterContent?> = _appendContent

    private val _prependContent = MutableLiveData<ChapterContent?>()
    val prependContent: LiveData<ChapterContent?> = _prependContent

    private val _currentParagraphIndex = MutableLiveData<Int>(0)
    val currentParagraphIndex: LiveData<Int> = _currentParagraphIndex

    /**
     * The sentence queue belongs to the retained ViewModel rather than a Fragment
     * view. This preserves the engine-to-sentence mapping across rotations while
     * PocketTTS continues playing in the background.
     */
    private val narrationSentenceQueue = ArrayDeque<SentenceOffset>()
    private var activeNarrationSentence: SentenceOffset? = null

    /**
     * Highest chapter index currently appended into the visible text view. Used
     * by infinite scroll so successive append calls advance the target chapter
     * even before the scroll-listener has had a chance to push a new
     * currentChapterIndex through postValue. Updated synchronously.
     */
    private var highestLoadedChapter: Int = 0

    /** Mirror of [highestLoadedChapter] for upward infinite scroll. */
    private var lowestLoadedChapter: Int = 0

    private var bookUri: Uri? = null
    private var applicationContext: Context? = null
    private val contentMutex = Mutex()

    fun loadEbook(id: Int, markAsCurrentBook: Boolean = true) {
        val now = System.currentTimeMillis()
        viewModelScope.launch(Dispatchers.IO) {
            // A standalone ebook open becomes the most-recent item. Listen & Read
            // loads the same content without taking ownership from its audiobook.
            if (markAsCurrentBook) ebookDao.updateLastActivity(id, now)
            val book = ebookDao.getEbookById(id)
            _ebook.postValue(book)
        }
    }

    fun setContent(text: String, chapterIndex: Int? = null) {
        viewModelScope.launch {
            setContentInternal(text, chapterIndex)
        }
    }

    /**
     * Serializes replacement of the active chapter with its sentence model. The
     * initial chapter must be complete before preload events are emitted; otherwise
     * the fragment can render a different window from the TTS sentence list.
     */
    private suspend fun setContentInternal(text: String, chapterIndex: Int? = null) {
        contentMutex.withLock {
            val chapterList = _chapters.value
            val index = chapterIndex ?: _currentChapterIndex.value ?: 0
            val title = if (chapterList != null && index in chapterList.indices) chapterList[index].title else ""

            val displayContent = formatReaderChapter(title, text)

            if (chapterIndex != null) {
                _currentChapterIndex.value = chapterIndex
            }
            _content.value = ChapterContent(displayContent, index)
            _appendContent.value = null
            _prependContent.value = null

            val sentenceOffsets = withContext(Dispatchers.Default) {
                splitToSentences(displayContent, index)
            }
            _paragraphs.value = sentenceOffsets
        }
    }

    fun nextChapter(append: Boolean = false, tag: String = "unknown") {
        val chapterList = _chapters.value ?: return
        val baseIndex = if (append) highestLoadedChapter else (_currentChapterIndex.value ?: 0)
        val next = baseIndex + 1
        if (next !in chapterList.indices) return

        android.util.Log.d("EbookReaderVM", "nextChapter(append=$append, tag=$tag) requesting index $next. highestLoadedChapter was $highestLoadedChapter")

        if (append) {
            highestLoadedChapter = next
        }

        viewModelScope.launch {
            if (append) {
                contentMutex.withLock {
                    android.util.Log.d("EbookReaderVM", "nextChapter(append=true) processing index $next inside mutex")
                    val title = chapterList[next].title
                    val newContent = getChapterContent(next)
                    val formattedContent = formatReaderChapter(title, newContent)

                    _appendContent.value = ChapterContent(formattedContent, next)

                    val newPs = withContext(Dispatchers.Default) {
                        splitToSentences(formattedContent, next)
                    }

                    android.util.Log.d("EbookReaderVM", "nextChapter(append=true) index $next split into ${newPs.size} paragraphs")

                    val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()
                    currentPs.addAll(newPs)
                    _paragraphs.value = currentPs

                    _newParagraphs.value = NewSentences(newPs, next)
                }
            } else {
                loadChapter(next)
            }
        }
    }

    /**
     * Keep one chapter ahead of TTS playback. This is driven by narration rather
     * than scroll position, which can remain unchanged for a short chapter.
     */
    fun ensureChapterAfterForNarration(chapterIndex: Int) {
        if (highestLoadedChapter <= chapterIndex) {
            nextChapter(append = true, tag = "ttsLowWatermark")
        }
    }

    fun beginNarration(sentences: List<SentenceOffset>) {
        narrationSentenceQueue.clear()
        narrationSentenceQueue.addAll(sentences)
        activeNarrationSentence = null
    }

    fun appendNarrationSentences(sentences: List<SentenceOffset>) {
        narrationSentenceQueue.addAll(sentences)
    }

    /**
     * Resolves a PocketTTS callback to its immutable chapter-local location.
     * The fast path survives configuration changes because this queue is retained.
     * If callbacks were missed while no reader view was attached, rebuild the
     * pending tail from the current paragraph window and prefer the active chapter
     * when identical text appears more than once in the book.
     */
    fun consumeNarrationSentence(originalText: String): SentenceOffset? {
        val head = narrationSentenceQueue.firstOrNull()
        val sentence = if (head != null && head.text == originalText) {
            narrationSentenceQueue.removeFirst()
        } else {
            val currentParagraphs = _paragraphs.value ?: return null
            val preferredChapter = activeNarrationSentence?.chapterIndex
                ?: _currentChapterIndex.value
            val matchIndex = currentParagraphs.indexOfFirst {
                it.chapterIndex == preferredChapter && it.text == originalText
            }.takeIf { it >= 0 }
                ?: currentParagraphs.indexOfFirst { it.text == originalText }
                    .takeIf { it >= 0 }
                ?: return null

            narrationSentenceQueue.clear()
            if (matchIndex + 1 < currentParagraphs.size) {
                narrationSentenceQueue.addAll(
                    currentParagraphs.subList(matchIndex + 1, currentParagraphs.size)
                )
            }
            currentParagraphs[matchIndex]
        }

        activeNarrationSentence = sentence
        return sentence
    }

    fun consumeNextNarrationSentence(): SentenceOffset? =
        narrationSentenceQueue.removeFirstOrNull()?.also { activeNarrationSentence = it }

    fun activeNarrationSentence(): SentenceOffset? = activeNarrationSentence

    fun pendingNarrationSentences(): List<SentenceOffset> = narrationSentenceQueue.toList()

    fun clearNarration() {
        narrationSentenceQueue.clear()
        activeNarrationSentence = null
    }

    fun prevChapter(prepend: Boolean = false) {
        val chapterList = _chapters.value ?: return
        // BUG FIX (mirror of nextChapter): use lowestLoadedChapter when prepending.
        val baseIndex = if (prepend) lowestLoadedChapter else (_currentChapterIndex.value ?: 0)
        val prev = baseIndex - 1
        if (prev !in chapterList.indices) return

        // BUG FIX (race, mirror of nextChapter): reserve synchronously before launch
        // so a queued prev call cannot observe the stale lowestLoadedChapter while
        // getChapterContent is suspended.
        if (prepend) {
            lowestLoadedChapter = prev
        }

        viewModelScope.launch {
            val title = chapterList[prev].title
            val newContent = getChapterContent(prev)
            val formattedContent = formatReaderChapter(title, newContent)

            if (prepend) {
                _prependContent.value = ChapterContent(formattedContent, prev)

                contentMutex.withLock {
                    val newPs = withContext(Dispatchers.Default) {
                        splitToSentences(formattedContent, prev)
                    }
                    val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()

                    val combined = mutableListOf<SentenceOffset>()
                    combined.addAll(newPs)
                    combined.addAll(currentPs)
                    _paragraphs.value = combined
                }
            } else {
                loadChapter(prev)
            }
        }
    }

    /**
     * Called by the fragment after it has finished applying an append/prepend
     * event so the LiveData doesn't replay the same content on configuration
     * changes (rotation, theme switch, etc.) — which would otherwise duplicate
     * the chapter into the text view.
     */
    fun consumeAppendContent() {
        if (_appendContent.value != null) _appendContent.value = null
    }

    fun consumePrependContent() {
        if (_prependContent.value != null) _prependContent.value = null
    }

    fun consumeNewParagraphs() {
        if (_newParagraphs.value != null) _newParagraphs.value = null
    }

    // Saves position accurately during TTS
    fun saveCurrentPosition(
        charOffset: Int,
        chapterIndex: Int,
        markAsCurrentBook: Boolean = true,
    ) {
        val currentBook = _ebook.value ?: return

        // A TTS callback identifies its chapter directly. Scroll progress updates
        // lag behind the callback, so using currentChapterIndex here can persist a
        // next-chapter offset under the previous chapter.
        if (_currentChapterIndex.value != chapterIndex) {
            _currentChapterIndex.value = chapterIndex
        }

        val now = System.currentTimeMillis()
        if (now - lastSaveTime < SAVE_THROTTLE_MS) return
        lastSaveTime = now

        viewModelScope.launch(Dispatchers.IO) {
            val updatedBook = currentBook.withReaderPosition(
                charOffset = charOffset,
                chapterIndex = chapterIndex,
                now = now,
                markAsCurrentBook = markAsCurrentBook,
            )
            ebookDao.updateEbook(updatedBook)
            _ebook.postValue(updatedBook)
        }
    }

    fun setChapters(
        chapters: List<Chapter>,
        startIndex: Int = 0,
        startPosition: Int = 0,
        uri: Uri? = null,
        context: Context? = null
    ) {
        _chapters.value = chapters
        bookUri = uri
        applicationContext = context

        if (chapters.isNotEmpty()) {
            val safeIndex = startIndex.coerceIn(0, chapters.size - 1)
            loadChapter(safeIndex, startPosition)
        }
    }

    fun loadChapter(index: Int, initialCharOffset: Int = 0, preloadNeighbors: Boolean = true) {
        val chapterList = _chapters.value ?: return
        if (index in chapterList.indices) {
            // Re-anchor the loaded range to this chapter synchronously
            // We set the boundaries immediately to prevent infinite scroll races,
            // but we delay currentChapterIndex until content actually arrives 
            // to avoid title/content mismatch flicker.
            highestLoadedChapter = index
            lowestLoadedChapter = index

            viewModelScope.launch {
                // Load Current - this replaces the full content and clears appends/prepends
                val content = getChapterContent(index)
                setContentInternal(content, index)

                if (preloadNeighbors) preloadAdjacentChapters(index)

                updateChapterProgress(index, initialCharOffset)
            }
        }
    }

    /** Rebuilds the visual chapter window without treating recreation as navigation. */
    fun restoreChapterWindow(index: Int) {
        val chapterList = _chapters.value ?: return
        if (index !in chapterList.indices) return

        highestLoadedChapter = index
        lowestLoadedChapter = index
        viewModelScope.launch {
            val content = getChapterContent(index)
            setContentInternal(content, index)
            preloadAdjacentChapters(index)
        }
    }

    /** Preload only after an explicitly selected chapter has been laid out and positioned. */
    fun preloadAdjacentChapters(index: Int) {
        val chapterList = _chapters.value ?: return
        if (index > 0) prevChapter(true)
        if (index < chapterList.size - 1) nextChapter(true, tag = "preloadAdjacent")
    }

    private suspend fun getChapterContent(index: Int): String {
        val chapterList = _chapters.value ?: return ""
        if (index !in chapterList.indices) return ""

        val cachedContent = chapterList[index].content
        if (cachedContent.isNotEmpty()) return cachedContent

        val uri = bookUri
        val context = applicationContext
        if (uri != null && context != null) {
            val text = EpubParser.getChapterText(context, uri, chapterList[index])
            // Update the list so we don't fetch it again
            val currentList = _chapters.value?.toMutableList() ?: return ""
            currentList[index] = currentList[index].copy(content = text)
            _chapters.postValue(currentList)
            return text
        }
        return ""
    }

    private fun updateChapterProgress(chapterIndex: Int, charOffset: Int = 0) {
        val currentBook = _ebook.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            ebookDao.updateEbook(currentBook.copy(
                lastReadChapter = chapterIndex,
                lastReadPosition = charOffset
            ))
            _ebook.postValue(ebookDao.getEbookById(currentBook.id))
        }
    }

    private fun splitToSentences(text: String, chapterIndex: Int): List<SentenceOffset> {
        // Use a regex that splits after punctuation or at newlines
        val sentenceRegex = Regex("(?<=[.!?\\u3002\\uff01\\uff1f;:])\\s*|\\n")
        val minChunkLength = 60
        val results = mutableListOf<SentenceOffset>()

        var bufferStart = 0
        val matches = sentenceRegex.findAll(text)

        for (match in matches) {
            val splitPoint = match.range.last + 1
            if (splitPoint - bufferStart >= minChunkLength) {
                results.add(SentenceOffset(
                    text.substring(bufferStart, splitPoint),
                    chapterIndex,
                    bufferStart,
                    splitPoint
                ))
                bufferStart = splitPoint
            }
        }

        if (bufferStart < text.length) {
            if (results.isNotEmpty()) {
                // Merge trailing text into the last sentence to avoid tiny chunks
                val last = results.removeAt(results.size - 1)
                results.add(SentenceOffset(
                    text.substring(last.start, text.length),
                    chapterIndex,
                    last.start,
                    text.length
                ))
            } else {
                results.add(SentenceOffset(
                    text.substring(bufferStart, text.length),
                    chapterIndex,
                    bufferStart,
                    text.length
                ))
            }
        }
        return results
    }

    private var lastSaveTime = 0L
    private val SAVE_THROTTLE_MS = 1000L

    fun updateProgress(
        bookPercent: Float,
        charOffset: Int,
        chapterIndex: Int,
        markAsCurrentBook: Boolean = true,
    ) {
        val currentBook = _ebook.value ?: return

        // CRITICAL: Update current chapter index IMMEDIATELY so the heading/UI stays in sync
        if (_currentChapterIndex.value != chapterIndex) {
            _currentChapterIndex.value = chapterIndex

            // DYNAMIC SLIDING WINDOW:
            // When the active chapter changes via scroll, we ensure the neighbors are loaded.
            // If we just scrolled into Chapter N, we need N-1 and N+1 available.
            val chapterList = _chapters.value
            if (chapterList != null) {
                // If N+1 is not yet in the 'highestLoaded' range, append it.
                if (chapterIndex + 1 in chapterList.indices && chapterIndex + 1 > highestLoadedChapter) {
                    nextChapter(append = true, tag = "updateProgress")
                }
                // If N-1 is not yet in the 'lowestLoaded' range, prepend it.
                if (chapterIndex - 1 in chapterList.indices && chapterIndex - 1 < lowestLoadedChapter) {
                    prevChapter(prepend = true)
                }
            }
        }

        val finished = bookPercent >= 1f && chapterIndex >= ((_chapters.value?.size ?: 1) - 1)
        val now = System.currentTimeMillis()
        // Only a standalone-reading terminal update bypasses the normal throttle.
        // Listen & Read must not repeatedly persist a synthetic finished position.
        if (!(markAsCurrentBook && finished) && now - lastSaveTime < SAVE_THROTTLE_MS) return
        lastSaveTime = now

        viewModelScope.launch(Dispatchers.IO) {
            val updated = currentBook.withReaderProgress(
                bookPercent = bookPercent,
                charOffset = charOffset,
                chapterIndex = chapterIndex,
                now = now,
                markAsCurrentBook = markAsCurrentBook,
                reachedEnd = finished,
            )
            ebookDao.updateEbook(updated)
            audiobookshelfProgress.ebookProgress(updated)
            if (markAsCurrentBook && !currentBook.isFinished && finished) {
                readingActivitySyncCoordinator.recordFinished(updated)
            }
            _ebook.postValue(updated)
        }
    }

    /** Uploads only the already-persisted reading position; callers invoke this on pause. */
    fun recordPausedProgress(progress: Float? = null) {
        val book = _ebook.value ?: return
        if (book.isFinished) return
        readingActivitySyncCoordinator.recordProgress(book, progress ?: book.progressPercent)
        viewModelScope.launch(Dispatchers.IO) { audiobookshelfProgress.ebookProgress(book) }
    }

    fun recordReadingActivityStarted(channel: String) {
        _ebook.value?.let { readingActivitySyncCoordinator.recordActivityStarted(it, channel) }
    }

    fun recordReadingActivityStopped(channel: String) {
        _ebook.value?.let { readingActivitySyncCoordinator.recordActivityStopped(it, channel) }
    }

    fun setCurrentParagraph(index: Int) {
        _currentParagraphIndex.value = index
    }
}
