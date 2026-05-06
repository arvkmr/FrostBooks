package com.krossreg.frostbooksplayer.ui.reader

import androidx.lifecycle.*
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import kotlinx.coroutines.launch

class EbookShelfViewModel(private val ebookDao: EbookDao) : ViewModel() {

    val allEbooks: LiveData<List<EbookEntity>> = ebookDao.getAllEbooks().asLiveData()

    fun deleteEbook(ebook: EbookEntity) {
        viewModelScope.launch {
            ebookDao.deleteEbook(ebook)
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
