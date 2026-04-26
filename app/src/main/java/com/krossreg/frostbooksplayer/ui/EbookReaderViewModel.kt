package com.krossreg.frostbooksplayer.ui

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

    fun setChapters(chapters: List<Chapter>, startIndex: Int = 0, startPosition: Int = 0) {
        _chapters.value = chapters
        if (chapters.isNotEmpty()) {
            loadChapter(startIndex, startPosition)
        }
    }

    fun loadChapter(index: Int, initialScroll: Int = 0) {
        val chapterList = _chapters.value ?: return
        if (index in chapterList.indices) {
            _currentChapterIndex.value = index
            setContent(chapterList[index].content)
            updateChapterProgress(index, initialScroll)
        }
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

    fun nextChapter(append: Boolean = false) {
        val current = _currentChapterIndex.value ?: 0
        val next = current + 1
        val chapterList = _chapters.value ?: return
        if (next in chapterList.indices) {
            val title = chapterList[next].title
            val newContent = chapterList[next].content
            val formattedContent = "\n\n$title\n\n$newContent"
            
            if (append) {
                // In infinite scroll, we don't jump the index immediately.
                // The Fragment's scroll listener will update it when the chapter becomes visible.
                _appendContent.value = formattedContent
                // Also update sentences for TTS
                val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()
                val newPs = splitToSentences(formattedContent)
                currentPs.addAll(newPs)
                _paragraphs.value = currentPs
            } else {
                loadChapter(next)
            }
        }
    }

    fun prevChapter(prepend: Boolean = false) {
        val current = _currentChapterIndex.value ?: 0
        val prev = current - 1
        val chapterList = _chapters.value ?: return
        if (prev in chapterList.indices) {
            val title = chapterList[prev].title
            val newContent = chapterList[prev].content
            val formattedContent = "$title\n\n$newContent\n\n"
            
            if (prepend) {
                // Prepend doesn't change current index until user scrolls up
                _prependContent.value = formattedContent
                // Prepend sentences for TTS if needed
                val currentPs = _paragraphs.value?.toMutableList() ?: mutableListOf()
                val newPs = splitToSentences(formattedContent)
                currentPs.addAll(0, newPs)
                _paragraphs.value = currentPs
            } else {
                loadChapter(prev)
            }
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
        _paragraphs.value = splitToSentences(displayContent)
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
