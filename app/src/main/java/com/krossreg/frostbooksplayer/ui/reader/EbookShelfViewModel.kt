package com.krossreg.frostbooksplayer.ui.reader

import androidx.lifecycle.*
import com.krossreg.frostbooksplayer.core.NaturalOrder
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class EbookShelfViewModel @Inject constructor(private val ebookDao: EbookDao) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    private val _sortOrder = MutableStateFlow(SortOrder.DATE_ADDED)

    enum class SortOrder {
        NAME, DATE_ADDED
    }

    val allEbooks: LiveData<List<EbookEntity>> = combine(
        ebookDao.getAllEbooks(),
        _searchQuery,
        _sortOrder
    ) { ebooks, query, sort ->
        var filtered = ebooks
        if (query.isNotBlank()) {
            val lowerQuery = query.lowercase(Locale.getDefault())
            filtered = filtered.filter { 
                it.name.lowercase(Locale.getDefault()).contains(lowerQuery) || 
                it.author.lowercase(Locale.getDefault()).contains(lowerQuery) 
            }
        }
        when (sort) {
            SortOrder.NAME -> filtered.sortedWith(compareBy(NaturalOrder.comparator) { it.name })
            SortOrder.DATE_ADDED -> filtered.sortedByDescending { it.addedOn }
        }
    }.asLiveData()

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOrder(order: SortOrder) {
        _sortOrder.value = order
    }

    fun deleteEbook(ebook: EbookEntity) {
        viewModelScope.launch {
            ebookDao.excludeEbook(ebook.id)
        }
    }

    fun updateEbook(ebook: EbookEntity) {
        viewModelScope.launch {
            ebookDao.updateEbook(ebook)
        }
    }

    /** Toggle the favorite (isLiked) flag for the given ebook. */
    fun toggleFavorite(ebook: EbookEntity) {
        viewModelScope.launch {
            ebookDao.updateLikedStatus(ebook.id, !ebook.isLiked)
        }
    }

    /** Toggle the completed (isFinished) flag for the given ebook. */
    fun toggleCompleted(ebook: EbookEntity) {
        viewModelScope.launch {
            ebookDao.updateFinishedStatus(ebook.id, !ebook.isFinished)
        }
    }

    /** Reset all reading progress (percent, position, chapter, finished status). */
    fun clearProgress(ebook: EbookEntity) {
        viewModelScope.launch {
            ebookDao.clearProgress(ebook.id)
        }
    }
}
