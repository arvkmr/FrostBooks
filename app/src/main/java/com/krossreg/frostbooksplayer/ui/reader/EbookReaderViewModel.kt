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

class EbookReaderViewModel(private val ebookDao: EbookDao) : ViewModel() {

    /**
     * Wrapper used by [appendContent] / [prependContent] so observers always know
     * exactly which chapter index a piece of content belongs to. This avoids races
     * with [currentChapterIndex] which is updated asynchronously via postValue from
     * the scroll listener and would otherwise be stale at the moment a new chapter
     * needs to be loaded.
     */
    data class ChapterContent(val content: String, val chapterIndex: Int)

    private val _ebook = MutableLiveData<EbookEntity?>()
    val ebook: LiveData<EbookEntity?> = _ebook

    private val _chapters = MutableLiveData<List<Chapter>>()
    val chapters: LiveData<List<Chapter>> = _chapters

    private val _currentChapterIndex = MutableLiveData<Int>(0)
    val currentChapterIndex: LiveData<Int> = _currentChapterIndex

    private val _content = MutableLiveData<String>()
    val content: LiveData<String> = _content

    private val _paragraphs = MutableLiveData<List<String>>()
    val paragraphs: LiveData<List<String>> = _paragraphs

    private val _newParagraphs = MutableLiveData<List<String>>()
    val newParagraphs: LiveData<List<String>> = _newParagraphs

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

    fun loadEbook(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val book = ebookDao.getEbookById(id)
            _ebook.postValue(book)
        }
    }

    fun setContent(text: String) {
        val chapterList = _chapters.value
        val index = _currentChapterIndex.value ?: 0
        val title = if (chapterList != null && index in chapterList.indices) chapterList[index].title else ""

        val displayContent = if (title.isNotEmpty()) "$title\n\n$text" else text

        _content.value = displayContent
        _appendContent.value = null
        _prependContent.value = null

        // OFF-LOAD HEAVY REGEX TO BACKGROUND THREAD
        viewModelScope.launch(Dispatchers.Default) {
            val sentences = splitToSentences(displayContent)
            _paragraphs.postValue(sentences)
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
            val title = chapterList[next].title
            val newContent = getChapterContent(next)
            val formattedContent = "\n\n$title\n\n$newContent"

            if (append) {
                _appendContent.value = ChapterContent(formattedContent, next)

                // OFF-LOAD HEAVY REGEX TO BACKGROUND THREAD
                launch(Dispatchers.Default) {
                    val newPs = splitToSentences(formattedContent)
                    
                    // Update the full list safely
                    val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()
                    currentPs.addAll(newPs)
                    _paragraphs.postValue(currentPs)
                    
                    // Notify about just the new ones for seamless TTS enqueueing
                    _newParagraphs.postValue(newPs)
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

                // OFF-LOAD HEAVY REGEX TO BACKGROUND THREAD
                launch(Dispatchers.Default) {
                    val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()
                    val newPs = splitToSentences(formattedContent)
                    currentPs.addAll(0, newPs)
                    _paragraphs.postValue(currentPs)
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

    // Saves position accurately during TTS
    fun saveCurrentPosition(charOffset: Int) {
        val currentBook = _ebook.value ?: return
        val currentChapter = _currentChapterIndex.value ?: return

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

    fun loadChapter(index: Int, initialScroll: Int = 0) {
        val chapterList = _chapters.value ?: return
        if (index in chapterList.indices) {
            _currentChapterIndex.value = index
            // Re-anchor the loaded range to this chapter; the previously
            // appended/prepended content is fully replaced by setContent().
            highestLoadedChapter = index
            lowestLoadedChapter = index
            viewModelScope.launch {
                val content = getChapterContent(index)
                setContent(content)
                updateChapterProgress(index, initialScroll)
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

    private fun updateChapterProgress(chapterIndex: Int, scrollY: Int = 0) {
        val currentBook = _ebook.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            ebookDao.updateEbook(currentBook.copy(
                lastReadChapter = chapterIndex,
                lastReadPosition = scrollY
            ))
            _ebook.postValue(ebookDao.getEbookById(currentBook.id))
        }
    }

    private fun splitToSentences(text: String): List<String> {
        // Split by paragraph first, then by sentence within paragraphs
        val blocks = text.split(Regex("\\n\\s*\\n|\\n")).filter { it.isNotBlank() }
        val sentenceRegex = Regex("(?<=[.!?\\u3002\\uff01\\uff1f;:])\\s*")

        // Minimum chunk length for TTS. Sentences shorter than this are merged
        // with the next sentence in the SAME paragraph block. We never fuse
        // across block boundaries — a paragraph break is a meaningful pause and
        // gluing across it produces awkward narration.
        val minChunkLength = 60

        val allSentences = mutableListOf<String>()
        for (block in blocks) {
            val rawSentences = block.split(sentenceRegex).filter { it.isNotBlank() }

            // Greedy merge within this block: accumulate until we cross the
            // threshold, then emit. Trailing fragment (if any) is appended to
            // the previous emitted chunk so we don't leave a tiny tail behind.
            val merged = mutableListOf<String>()
            val buffer = StringBuilder()
            for (s in rawSentences) {
                if (buffer.isNotEmpty()) buffer.append(' ')
                buffer.append(s.trim())
                if (buffer.length >= minChunkLength) {
                    merged.add(buffer.toString())
                    buffer.setLength(0)
                }
            }
            if (buffer.isNotEmpty()) {
                if (merged.isNotEmpty()) {
                    merged[merged.size - 1] = merged.last() + " " + buffer.toString()
                } else {
                    merged.add(buffer.toString())
                }
            }
            allSentences.addAll(merged)
        }
        return allSentences
    }

    fun updateProgress(bookPercent: Float, charOffset: Int, chapterIndex: Int) {
        val currentBook = _ebook.value ?: return

        // Update current chapter index if it changed during scroll
        if (_currentChapterIndex.value != chapterIndex) {
            _currentChapterIndex.postValue(chapterIndex)
        }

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