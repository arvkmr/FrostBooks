package com.krossreg.frostbooksplayer.ui.reader

import androidx.lifecycle.*
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale

class EbookShelfViewModel(private val ebookDao: EbookDao) : ViewModel() {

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
            SortOrder.NAME -> filtered.sortedBy { it.name.lowercase(Locale.getDefault()) }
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
}

class EbookShelfViewModelFactory(private val ebookDao: EbookDao) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(EbookShelfViewModel::class.java)) {
            return EbookShelfViewModel(ebookDao) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
