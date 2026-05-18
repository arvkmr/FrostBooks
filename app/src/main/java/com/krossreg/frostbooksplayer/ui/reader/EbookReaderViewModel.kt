package com.krossreg.frostbooksplayer.ui.reader

import android.content.Context
import android.net.Uri
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.Chapter
import com.krossreg.frostbooksplayer.core.EpubParser
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class EbookReaderViewModel(private val ebookDao: EbookDao) : ViewModel() {

    /**
     * Wrapper used by [appendContent] / [prependContent] so observers always know
     * exactly which chapter index a piece of content belongs to. This avoids races
     * with [currentChapterIndex] which is updated asynchronously via postValue from
     * the scroll listener and would otherwise be stale at the moment a new chapter
     * needs to be loaded.
     */
    data class ChapterContent(val content: String, val chapterIndex: Int)

    /**
     * Represents a sentence's text and its exact location in the displayed TextView.
     */
    data class SentenceOffset(val text: String, val start: Int, val end: Int)

    private val _ebook = MutableLiveData<EbookEntity?>()
    val ebook: LiveData<EbookEntity?> = _ebook

    private val _chapters = MutableLiveData<List<Chapter>>()
    val chapters: LiveData<List<Chapter>> = _chapters

    private val _currentChapterIndex = MutableLiveData<Int>(0)
    val currentChapterIndex: LiveData<Int> = _currentChapterIndex

    private val _content = MutableLiveData<String>()
    val content: LiveData<String> = _content

    private val _paragraphs = MutableLiveData<List<SentenceOffset>>()
    val paragraphs: LiveData<List<SentenceOffset>> = _paragraphs

    private val _newParagraphs = MutableLiveData<List<SentenceOffset>?>()
    val newParagraphs: LiveData<List<SentenceOffset>?> = _newParagraphs

    private val _appendContent = MutableLiveData<ChapterContent?>()
    val appendContent: LiveData<ChapterContent?> = _appendContent

    private val _prependContent = MutableLiveData<ChapterContent?>()
    val prependContent: LiveData<ChapterContent?> = _prependContent

    private val _currentParagraphIndex = MutableLiveData<Int>(0)
    val currentParagraphIndex: LiveData<Int> = _currentParagraphIndex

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

    fun loadEbook(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val book = ebookDao.getEbookById(id)
            _ebook.postValue(book)
        }
    }

    fun setContent(text: String) {
        viewModelScope.launch {
            contentMutex.withLock {
                val chapterList = _chapters.value
                val index = _currentChapterIndex.value ?: 0
                val title = if (chapterList != null && index in chapterList.indices) chapterList[index].title else ""

                val displayContent = if (title.isNotEmpty()) "$title\n\n$text" else text

                _content.value = displayContent
                _appendContent.value = null
                _prependContent.value = null

                // OFF-LOAD HEAVY REGEX TO BACKGROUND THREAD
                val sentenceOffsets = withContext(Dispatchers.Default) {
                    splitToSentences(displayContent)
                }
                _paragraphs.value = sentenceOffsets
            }
        }
    }

    fun nextChapter(append: Boolean = false) {
        val chapterList = _chapters.value ?: return
        // BUG FIX: When appending, advance from the last appended chapter (not the
        // currently *visible* one). The scroll-listener updates currentChapterIndex
        // via postValue, so by the time this method runs inside a single
        // onScrollChange callback, currentChapterIndex.value is still stale and the
        // same "next" chapter would be requested every time, causing duplicate
        // appends and breaking TTS.
        val baseIndex = if (append) highestLoadedChapter else (_currentChapterIndex.value ?: 0)
        val next = baseIndex + 1
        if (next !in chapterList.indices) return

        // BUG FIX (race): reserve the slot SYNCHRONOUSLY at the call site, before
        // launching the coroutine. viewModelScope.launch dispatches via Main.immediate,
        // but getChapterContent may suspend (Uri/EpubParser I/O), at which point a
        // second nextChapter(true) from a queued scroll callback would observe the
        // pre-launch highestLoadedChapter and request the same chapter again. Moving
        // the assignment ahead of launch closes that window.
        if (append) {
            highestLoadedChapter = next
        }

        viewModelScope.launch {
            if (append) {
                // BUG FIX (concurrent append ordering): wrap the ENTIRE append path
                // (IO + _appendContent set + paragraphs + _newParagraphs set) in the
                // mutex. Two nextChapter(append=true) calls can be in flight at the
                // same time — one from updateProgress (when the active chapter
                // advances) and one from the scroll listener (when scrollY hits
                // maxScroll-50 because the next chapter isn't rendered yet). The
                // synchronous `highestLoadedChapter` reservation prevents both calls
                // from requesting the SAME chapter, but it doesn't enforce the ORDER
                // in which their coroutines complete their IO and write state. With
                // _appendContent.value being set OUTSIDE the mutex (as it was), the
                // coroutine whose getChapterContent resumed first would push its
                // chapter to the fragment AND fire _newParagraphs first, regardless
                // of which chapter was reserved first. That caused later-numbered
                // chapters to be enqueued to the TTS engine BEFORE earlier ones, so
                // the engine played them in receive-order rather than chapter-order
                // — which the user perceives as chapters being read in the wrong
                // order / interleaved. Kotlin's Mutex is FIFO-fair, so wrapping the
                // whole body forces the earlier-reserved chapter to complete (render
                // + enqueue) before the later one starts. The cost is loss of
                // parallelism between IO calls, which is fine — sequential is what
                // we actually want here.
                contentMutex.withLock {
                    val title = chapterList[next].title
                    val newContent = getChapterContent(next)
                    val formattedContent = "\n\n$title\n\n$newContent"

                    _appendContent.value = ChapterContent(formattedContent, next)

                    // Derive the base offset from the *cumulative* loaded content
                    // (i.e. the end of the last known paragraph), NOT from
                    // _content.length. _content only ever holds the chapter that was
                    // last passed to setContent(); it is never updated by prepend or
                    // append. Reading the last paragraph's end is always correct
                    // because splitToSentences tiles the full text (its trailing-
                    // merge guarantees last.end == baseOffset + length).
                    val baseOffset = _paragraphs.value?.lastOrNull()?.end ?: 0

                    // OFF-LOAD HEAVY REGEX TO BACKGROUND THREAD
                    val newPs = withContext(Dispatchers.Default) {
                        splitToSentences(formattedContent, baseOffset)
                    }

                    val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()
                    currentPs.addAll(newPs)
                    _paragraphs.value = currentPs

                    // Notify about just the new ones for seamless TTS enqueueing
                    _newParagraphs.value = newPs
                }
            } else {
                loadChapter(next)
            }
        }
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
            val formattedContent = "$title\n\n$newContent\n\n"

            if (prepend) {
                _prependContent.value = ChapterContent(formattedContent, prev)

                contentMutex.withLock {
                    val addedLength = formattedContent.length

                    // OFF-LOAD HEAVY REGEX TO BACKGROUND THREAD
                    val newPs = withContext(Dispatchers.Default) {
                        splitToSentences(formattedContent, 0)
                    }
                    val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()

                    // Shift existing sentence offsets
                    val shiftedPs = currentPs.map { it.copy(start = it.start + addedLength, end = it.end + addedLength) }

                    val combined = mutableListOf<SentenceOffset>()
                    combined.addAll(newPs)
                    combined.addAll(shiftedPs)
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
    fun saveCurrentPosition(charOffset: Int) {
        val currentBook = _ebook.value ?: return
        val currentChapter = _currentChapterIndex.value ?: return

        val now = System.currentTimeMillis()
        if (now - lastSaveTime < SAVE_THROTTLE_MS) return
        lastSaveTime = now

        viewModelScope.launch(Dispatchers.IO) {
            val updatedBook = currentBook.copy(
                lastReadPosition = charOffset,
                lastReadChapter = currentChapter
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

    fun loadChapter(index: Int, initialCharOffset: Int = 0) {
        val chapterList = _chapters.value ?: return
        if (index in chapterList.indices) {
            // Re-anchor the loaded range to this chapter synchronously
            _currentChapterIndex.value = index
            highestLoadedChapter = index
            lowestLoadedChapter = index

            viewModelScope.launch {
                // Load Current - this replaces the full content and clears appends/prepends
                val content = getChapterContent(index)
                setContent(content)

                // Sliding Window: Load Prev and Next in the background
                if (index > 0) {
                    prevChapter(true)
                }
                if (index < chapterList.size - 1) {
                    nextChapter(true)
                }

                updateChapterProgress(index, initialCharOffset)
            }
        }
    }

    private suspend fun getChapterContent(index: Int): String {
        val chapterList = _chapters.value ?: return ""
        if (index !in chapterList.indices) return ""

        val cachedContent = chapterList[index].content
        if (cachedContent.isNotEmpty()) return cachedContent

        val uri = bookUri
        val context = applicationContext
        if (uri != null && context != null) {
            val text = EpubParser.getChapterText(context, uri, index)
            // Update the list so we don't fetch it again
            val updatedChapters = chapterList.toMutableList()
            updatedChapters[index] = updatedChapters[index].copy(content = text)
            _chapters.postValue(updatedChapters)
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

    private fun splitToSentences(text: String, baseOffset: Int = 0): List<SentenceOffset> {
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
                    baseOffset + bufferStart,
                    baseOffset + splitPoint
                ))
                bufferStart = splitPoint
            }
        }

        if (bufferStart < text.length) {
            if (results.isNotEmpty()) {
                // Merge trailing text into the last sentence to avoid tiny chunks
                val last = results.removeAt(results.size - 1)
                results.add(SentenceOffset(
                    text.substring(last.start - baseOffset, text.length),
                    last.start,
                    baseOffset + text.length
                ))
            } else {
                results.add(SentenceOffset(
                    text.substring(bufferStart, text.length),
                    baseOffset + bufferStart,
                    baseOffset + text.length
                ))
            }
        }
        return results
    }

    private var lastSaveTime = 0L
    private val SAVE_THROTTLE_MS = 1000L

    fun updateProgress(bookPercent: Float, charOffset: Int, chapterIndex: Int) {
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
                    nextChapter(append = true)
                }
                // If N-1 is not yet in the 'lowestLoaded' range, prepend it.
                if (chapterIndex - 1 in chapterList.indices && chapterIndex - 1 < lowestLoadedChapter) {
                    prevChapter(prepend = true)
                }
            }
        }

        val now = System.currentTimeMillis()
        if (now - lastSaveTime < SAVE_THROTTLE_MS) return
        lastSaveTime = now

        viewModelScope.launch(Dispatchers.IO) {
            ebookDao.updateEbook(currentBook.copy(
                progressPercent = bookPercent,
                lastReadPosition = charOffset,
                lastReadChapter = chapterIndex
            ))
            _ebook.postValue(ebookDao.getEbookById(currentBook.id))
        }
    }

    fun setCurrentParagraph(index: Int) {
        _currentParagraphIndex.value = index
    }
}