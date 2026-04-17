package com.krossreg.krossbooksmanagerplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.krossbooksmanagerplayer.core.Bookmark
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.db.BookmarkEntity
import kotlinx.coroutines.launch

class BookmarksViewModel(private val repository: AudioRepository) : ViewModel() {
    
    val bookmarks: LiveData<List<BookmarkEntity>> = repository.getAllBookmarks()
    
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
