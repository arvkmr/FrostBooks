package com.krossreg.frostbooksplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.Bookmark
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.BookmarkEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class BookmarksViewModel @Inject constructor(private val repository: AudioRepository) : ViewModel() {
    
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
