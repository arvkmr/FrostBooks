package com.krossreg.frostbooksplayer.ui.reader

import android.content.Context
import androidx.lifecycle.*
import com.krossreg.frostbooksplayer.core.objects.FileDeleter
import com.krossreg.frostbooksplayer.core.objects.NaturalOrder
import com.krossreg.frostbooksplayer.core.objects.ScanState
import com.krossreg.frostbooksplayer.core.TtsPlayer
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject
import com.krossreg.frostbooksplayer.ui.LibrarySourceFilter
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.progress.AudiobookshelfProgressSynchronizer

@HiltViewModel
class EbookShelfViewModel @Inject constructor(
    private val ebookDao: EbookDao,
    private val repository: AudioRepository,
    private val ttsPlayer: TtsPlayer,
    private val audiobookshelfDao: AudiobookshelfDao,
    private val audiobookshelfProgress: AudiobookshelfProgressSynchronizer,
    @ApplicationContext private val appContext: Context
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    private val _sortOrder = MutableStateFlow(SortOrder.DATE_ADDED)
    private val _sourceFilter = MutableStateFlow(
        LibrarySourceFilter.fromPreference(
            appContext.getSharedPreferences(appContext.getString(com.krossreg.frostbooksplayer.R.string.preferences_open_books), Context.MODE_PRIVATE)
                .getString(LibrarySourceFilter.PREFERENCE_KEY, LibrarySourceFilter.All.preferenceValue),
        ),
    )
    val audiobookshelfLibraries = audiobookshelfDao.observeEnabledBookLibraries().asLiveData()
    val isAudiobookshelfConnected = audiobookshelfDao.observeActiveProfile()
        .map { profile -> profile != null }
        .asLiveData()

    val isScanning: LiveData<Boolean> = ScanState.isScanning.asLiveData()

    enum class SortOrder {
        NAME, DATE_ADDED
    }

    val allEbooks: LiveData<List<EbookEntity>> = combine(
        ebookDao.getAllEbooks(),
        _searchQuery,
        _sortOrder,
        _sourceFilter,
    ) { ebooks, query, sort, sourceFilter ->
        var filtered = ebooks.filter { sourceFilter.matches(HomeItem.EbookItem(it)) }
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

    fun setSourceFilter(filter: LibrarySourceFilter) {
        _sourceFilter.value = filter
        appContext.getSharedPreferences(appContext.getString(com.krossreg.frostbooksplayer.R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit().putString(LibrarySourceFilter.PREFERENCE_KEY, filter.preferenceValue).apply()
    }

    fun deleteEbook(ebook: EbookEntity) {
        viewModelScope.launch {
            repository.excludeEbook(ebook.id)
        }
    }

    /**
     * Permanently delete the ebook's file from the device (via SAF) plus its extracted cover, then
     * remove it from the library.
     */
    fun deleteEbookWithFiles(ebook: EbookEntity) {
        viewModelScope.launch {
            // Stop narration first so TTS isn't left reading a file that's about to be deleted.
            ttsPlayer.stopIfCurrent(ebook.id)
            withContext(Dispatchers.IO) {
                FileDeleter.deleteDocuments(appContext, listOf(ebook.path))
                FileDeleter.deleteLocalFile(ebook.coverPath)
            }
            repository.excludeEbook(ebook.id)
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
            repository.updateEbookFinishedStatus(ebook, !ebook.isFinished)
        }
    }

    /** Reset all reading progress (percent, position, chapter, finished status). */
    fun clearProgress(ebook: EbookEntity) {
        viewModelScope.launch {
            ebookDao.clearProgress(ebook.id)
            audiobookshelfProgress.ebookProgress(ebook.copy(progressPercent = 0f, lastReadPosition = 0, lastReadChapter = 0, isFinished = false), explicitReset = true)
        }
    }
}
