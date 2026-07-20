package com.krossreg.frostbooksplayer.ui.viewmodels

import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.asLiveData
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.BookmarkEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

data class BookmarkSection(
    val audioBookId: Long,
    val bookTitle: String?,
    val author: String?,
    val bookmarks: List<BookmarkEntity>
)

@HiltViewModel
class BookmarksViewModel @Inject constructor(private val repository: AudioRepository) : ViewModel() {
    
    val bookmarks: LiveData<List<BookmarkEntity>> = repository.getAllBookmarks()

    /**
     * Library-wide bookmarks grouped by audiobook. The DAO already returns bookmarks newest
     * first, so both the section order and the rows within each section follow recent activity.
     */
    val bookmarkSections: LiveData<List<BookmarkSection>> = combine(
        bookmarks.asFlow(),
        repository.books.asFlow()
    ) { bookmarkEntities, books ->
        val booksById = books.associateBy { it.book.audioBookId }
        bookmarkEntities.groupBy { it.audioBookId }.map { (audioBookId, groupedBookmarks) ->
            val book = booksById[audioBookId]?.book
            BookmarkSection(
                audioBookId = audioBookId,
                bookTitle = book?.name,
                author = book?.author,
                bookmarks = groupedBookmarks
            )
        }
    }.asLiveData()
    
    fun insertBookmark(bookmark: BookmarkEntity) {
        viewModelScope.launch {
            repository.insertBookmark(bookmark)
        }
    }
    
    fun deleteBookmark(bookmark: BookmarkEntity) {
        viewModelScope.launch {
            repository.deleteBookmark(bookmark)
        }
    }
    
    fun updateBookmark(bookmark: BookmarkEntity) {
        viewModelScope.launch {
            repository.updateBookmark(bookmark)
        }
    }
    
    fun getBookmarksForBook(audioBookId: Long): LiveData<List<BookmarkEntity>> {
        return repository.getBookmarksForBook(audioBookId)
    }

    fun markBookAsFinished(audioBookId: Long, isFinished: Boolean) {
        viewModelScope.launch {
            repository.updateBookFinishedStatus(audioBookId, isFinished)
        }
    }
}
