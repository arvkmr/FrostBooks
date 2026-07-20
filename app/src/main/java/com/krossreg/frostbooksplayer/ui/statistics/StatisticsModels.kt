package com.krossreg.frostbooksplayer.ui.statistics

enum class StatisticsPeriod { TODAY, WEEK, MONTH, YEAR, ALL }

data class StatisticsChartBin(val label: String, val durationMs: Long)

data class StatisticsHeatmapCell(
    val dayIndex: Int,
    val hour: Int,
    val durationMs: Long,
    val intensity: Float
)

data class StatisticsSpeedBand(
    val label: String,
    val durationMs: Long,
    val percent: Int
)

data class StatisticsBookProgress(
    val title: String,
    val progressPercent: Int,
    val lastActivityEpochMs: Long
)

data class StatisticsUiState(
    val period: StatisticsPeriod = StatisticsPeriod.MONTH,
    val listeningDurationMs: Long = 0,
    val listeningSessions: Int = 0,
    val listeningBooks: Int = 0,
    val averageListeningSessionMs: Long = 0,
    val chartBins: List<StatisticsChartBin> = emptyList(),
    val heatmapCells: List<StatisticsHeatmapCell> = emptyList(),
    val speedBands: List<StatisticsSpeedBand> = emptyList(),
    val savedBySpeedMs: Long = 0,
    val readingDurationMs: Long = 0,
    val readingSessions: Int = 0,
    val readingBooks: Int = 0,
    val averageReadingSessionMs: Long = 0,
    val currentStreakDays: Int = 0,
    val bestStreakDays: Int = 0,
    val recentActivityDays: List<Boolean> = List(30) { false },
    val finishedBooks: Int = 0,
    val inProgressBooks: List<StatisticsBookProgress> = emptyList(),
    val longestListeningSessionMs: Long = 0,
    val longestListeningSessionEpochDay: Long? = null,
    val mostListeningInDayMs: Long = 0,
    val mostListeningEpochDay: Long? = null,
    val lifetimeListeningMs: Long = 0
)
