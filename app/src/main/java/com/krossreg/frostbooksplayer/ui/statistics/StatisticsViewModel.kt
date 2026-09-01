package com.krossreg.frostbooksplayer.ui.statistics

import androidx.lifecycle.LiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asLiveData
import com.krossreg.frostbooksplayer.core.db.ActivityEventDao
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.toAudioBookAndFiles
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import javax.inject.Inject

@HiltViewModel
class StatisticsViewModel @Inject constructor(
    activityEventDao: ActivityEventDao,
    audiobookDao: AudiobookDao,
    ebookDao: EbookDao,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {
    private val selectedPeriod = MutableStateFlow(
        savedStateHandle.get<String>(PERIOD_KEY)
            ?.let { value -> runCatching { StatisticsPeriod.valueOf(value) }.getOrNull() }
            ?: StatisticsPeriod.MONTH
    )

    val uiState: LiveData<StatisticsUiState> = combine(
        activityEventDao.observeAll(),
        audiobookDao.observeLibraryBooksFlow(),
        ebookDao.getAllEbooks(),
        selectedPeriod
    ) { events, audiobooks, ebooks, period ->
        StatisticsCalculator.calculate(
            events,
            audiobooks.map { it.toAudioBookAndFiles() },
            ebooks,
            period,
        )
    }.flowOn(Dispatchers.Default).asLiveData()

    fun selectPeriod(period: StatisticsPeriod) {
        if (selectedPeriod.value == period) return
        selectedPeriod.value = period
        savedStateHandle[PERIOD_KEY] = period.name
    }

    companion object {
        private const val PERIOD_KEY = "statistics_period"
    }
}
