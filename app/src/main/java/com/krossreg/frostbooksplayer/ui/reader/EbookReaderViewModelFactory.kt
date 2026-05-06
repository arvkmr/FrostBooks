package com.krossreg.frostbooksplayer.ui.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.krossreg.frostbooksplayer.core.db.EbookDao

class EbookReaderViewModelFactory(private val ebookDao: EbookDao) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(EbookReaderViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return EbookReaderViewModel(ebookDao) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
