package com.krossreg.frostbooksplayer.ui.history

import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asLiveData
import com.krossreg.frostbooksplayer.core.db.ActivityEventDao
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.EbookDao
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import javax.inject.Inject

@HiltViewModel
class HistoryViewModel @Inject constructor(
    activityEventDao: ActivityEventDao,
    audiobookDao: AudiobookDao,
    ebookDao: EbookDao
) : ViewModel() {
    val days: LiveData<List<HistoryDay>> = combine(
        activityEventDao.observeAll(),
        audiobookDao.observeLibraryBooksFlow(),
        ebookDao.getAllEbooks()
    ) { events, audiobooks, ebooks ->
        val audiobookMetadata = audiobooks.associate { bookAndFiles ->
            bookAndFiles.book.audioBookId to HistoryContentMetadata(
                title = bookAndFiles.book.name,
                author = bookAndFiles.book.author
            )
        }
        val ebookMetadata = ebooks.associate { ebook ->
            ebook.id.toLong() to HistoryContentMetadata(
                title = ebook.name,
                author = ebook.author
            )
        }
        HistoryDayMapper.map(
            HistorySessionMapper.map(events, audiobookMetadata, ebookMetadata)
        )
    }.flowOn(Dispatchers.Default).asLiveData()
}
