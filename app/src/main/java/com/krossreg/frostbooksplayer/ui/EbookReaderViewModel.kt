package com.krossreg.frostbooksplayer.ui

import android.net.Uri
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.Chapter
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class EbookReaderViewModel(private val ebookDao: EbookDao) : ViewModel() {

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

    private val _appendContent = MutableLiveData<String?>()
    val appendContent: LiveData<String?> = _appendContent

    private val _currentParagraphIndex = MutableLiveData<Int>(0)
    val currentParagraphIndex: LiveData<Int> = _currentParagraphIndex

    private val _prependContent = MutableLiveData<String?>()
    val prependContent: LiveData<String?> = _prependContent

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
        val current = _currentChapterIndex.value ?: 0
        val next = current + 1
        val chapterList = _chapters.value ?: return
        if (next in chapterList.indices) {
            viewModelScope.launch {
                val title = chapterList[next].title
                val newContent = getChapterContent(next)
                val formattedContent = "\n\n$title\n\n$newContent"

                if (append) {
                    _appendContent.value = formattedContent

                    // OFF-LOAD HEAVY REGEX TO BACKGROUND THREAD
                    launch(Dispatchers.Default) {
                        val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()
                        val newPs = splitToSentences(formattedContent)
                        currentPs.addAll(newPs)
                        _paragraphs.postValue(currentPs)
                    }
                } else {
                    loadChapter(next)
                }
            }
        }
    }

    fun prevChapter(prepend: Boolean = false) {
        val current = _currentChapterIndex.value ?: 0
        val prev = current - 1
        val chapterList = _chapters.value ?: return
        if (prev in chapterList.indices) {
            viewModelScope.launch {
                val title = chapterList[prev].title
                val newContent = getChapterContent(prev)
                val formattedContent = "$title\n\n$newContent\n\n"

                if (prepend) {
                    _prependContent.value = formattedContent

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
    }

    // NEW METHOD: Saves position accurately during TTS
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
    private var bookUri: Uri? = null
    private var applicationContext: android.content.Context? = null

    fun setChapters(
        chapters: List<Chapter>,
        startIndex: Int = 0,
        startPosition: Int = 0,
        uri: Uri? = null,
        context: android.content.Context? = null
    ) {
        _chapters.value = chapters
        bookUri = uri
        applicationContext = context

        if (chapters.isNotEmpty()) {
            loadChapter(startIndex, startPosition)
        }
    }

    fun loadChapter(index: Int, initialScroll: Int = 0) {
        val chapterList = _chapters.value ?: return
        if (index in chapterList.indices) {
            _currentChapterIndex.value = index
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
            val text = com.krossreg.frostbooksplayer.core.EpubParser.getChapterText(context, uri, index)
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
        
        val allSentences = mutableListOf<String>()
        for (block in blocks) {
            val sentences = block.split(sentenceRegex).filter { it.isNotBlank() }
            allSentences.addAll(sentences)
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
