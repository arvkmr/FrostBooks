package com.krossreg.frostbooksplayer.ui.statistics

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.utils.DeviceUtils
import dagger.hilt.android.AndroidEntryPoint
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@AndroidEntryPoint
class StatisticsFragment : Fragment() {
    private val viewModel: StatisticsViewModel by viewModels()
    private var applyingState = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.statistics_fragment, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val periods = view.findViewById<MaterialButtonToggleGroup>(R.id.statistics_period_group)
        periods.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || applyingState) return@addOnButtonCheckedListener
            periodForButton(checkedId)?.let(viewModel::selectPeriod)
        }
        viewModel.uiState.observe(viewLifecycleOwner) { render(view, periods, it) }
    }

    private fun render(
        view: View,
        periods: MaterialButtonToggleGroup,
        state: StatisticsUiState
    ) {
        val periodButton = buttonForPeriod(state.period)
        if (periods.checkedButtonId != periodButton) {
            applyingState = true
            periods.check(periodButton)
            applyingState = false
        }

        view.text(R.id.statistics_listening_total, formatDuration(state.listeningDurationMs))
        view.text(R.id.statistics_session_count, state.listeningSessions.toString())
        view.text(R.id.statistics_book_count, state.listeningBooks.toString())
        view.text(R.id.statistics_average_session, formatDuration(state.averageListeningSessionMs))
        view.text(
            R.id.statistics_current_streak,
            resources.getQuantityString(R.plurals.statistics_days, state.currentStreakDays, state.currentStreakDays)
        )
        view.text(
            R.id.statistics_best_streak,
            resources.getQuantityString(R.plurals.statistics_days, state.bestStreakDays, state.bestStreakDays)
        )
        view.findViewById<ActivityStreakView>(R.id.statistics_streak_view)
            .submitDays(state.recentActivityDays)
        view.findViewById<ListeningTimeChartView>(R.id.statistics_time_chart)
            .submitBins(state.chartBins)
        view.findViewById<ListeningHeatmapView>(R.id.statistics_heatmap)
            .submitCells(state.heatmapCells)

        view.text(
            R.id.statistics_speed_saved,
            getString(R.string.statistics_speed_saved, formatDuration(state.savedBySpeedMs))
        )
        bindSpeedBands(view, state.speedBands)

        view.text(R.id.statistics_reading_total, formatDuration(state.readingDurationMs))
        view.text(R.id.statistics_reading_sessions, state.readingSessions.toString())
        view.text(R.id.statistics_reading_books, state.readingBooks.toString())
        view.text(R.id.statistics_reading_average, formatDuration(state.averageReadingSessionMs))

        view.text(
            R.id.statistics_finished_books,
            resources.getQuantityString(
                R.plurals.statistics_finished_count,
                state.finishedBooks,
                state.finishedBooks
            )
        )
        view.text(
            R.id.statistics_in_progress_count,
            resources.getQuantityString(
                R.plurals.statistics_in_progress_count,
                state.inProgressBooks.size,
                state.inProgressBooks.size
            )
        )
        bindBooks(view, state.inProgressBooks)

        view.text(R.id.statistics_longest_session, formatDuration(state.longestListeningSessionMs))
        view.text(R.id.statistics_longest_session_date, formatDate(state.longestListeningSessionEpochDay))
        view.text(R.id.statistics_most_in_day, formatDuration(state.mostListeningInDayMs))
        view.text(R.id.statistics_most_in_day_date, formatDate(state.mostListeningEpochDay))
        view.text(
            R.id.statistics_record_finished,
            resources.getQuantityString(
                R.plurals.statistics_finished_count,
                state.finishedBooks,
                state.finishedBooks
            ).removeSuffix(" finished")
        )
        view.text(R.id.statistics_lifetime_total, formatDuration(state.lifetimeListeningMs))
    }

    private fun bindSpeedBands(view: View, bands: List<StatisticsSpeedBand>) {
        val container = view.findViewById<LinearLayout>(R.id.statistics_speed_container)
        container.removeAllViews()
        view.findViewById<View>(R.id.statistics_no_speed_data).isVisible = bands.isEmpty()
        val animate = !DeviceUtils.isEinkDevice()
        bands.forEach { band ->
            val row = layoutInflater.inflate(R.layout.statistics_speed_band_item, container, false)
            row.findViewById<TextView>(R.id.statistics_speed_label).text = band.label
            row.findViewById<TextView>(R.id.statistics_speed_detail).text =
                "${band.percent}% · ${formatDuration(band.durationMs)}"
            row.findViewById<LinearProgressIndicator>(R.id.statistics_speed_progress)
                .setProgressCompat(band.percent, animate)
            container.addView(row)
        }
    }

    private fun bindBooks(view: View, books: List<StatisticsBookProgress>) {
        val container = view.findViewById<LinearLayout>(R.id.statistics_books_container)
        container.removeAllViews()
        val animate = !DeviceUtils.isEinkDevice()
        books.forEach { book ->
            val row = layoutInflater.inflate(R.layout.statistics_book_progress_item, container, false)
            row.findViewById<TextView>(R.id.statistics_progress_title).text = book.title
            row.findViewById<TextView>(R.id.statistics_progress_percent).text = "${book.progressPercent}%"
            row.findViewById<CircularProgressIndicator>(R.id.statistics_progress_ring)
                .setProgressCompat(book.progressPercent, animate)
            row.contentDescription = "${book.title}, ${book.progressPercent}%"
            container.addView(row)
        }
    }

    private fun View.text(id: Int, value: String) {
        findViewById<TextView>(id).text = value
    }

    private fun formatDuration(durationMs: Long): String {
        val totalMinutes = (durationMs.coerceAtLeast(0L) / 60_000L)
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return when {
            hours > 0 && minutes > 0 -> "${hours}h ${minutes}m"
            hours > 0 -> "${hours}h"
            else -> "${minutes}m"
        }
    }

    private fun formatDate(epochDay: Long?): String = epochDay?.let {
        LocalDate.ofEpochDay(it).format(DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()))
    } ?: "—"

    private fun periodForButton(id: Int): StatisticsPeriod? = when (id) {
        R.id.stats_period_today -> StatisticsPeriod.TODAY
        R.id.stats_period_week -> StatisticsPeriod.WEEK
        R.id.stats_period_month -> StatisticsPeriod.MONTH
        R.id.stats_period_year -> StatisticsPeriod.YEAR
        R.id.stats_period_all -> StatisticsPeriod.ALL
        else -> null
    }

    private fun buttonForPeriod(period: StatisticsPeriod): Int = when (period) {
        StatisticsPeriod.TODAY -> R.id.stats_period_today
        StatisticsPeriod.WEEK -> R.id.stats_period_week
        StatisticsPeriod.MONTH -> R.id.stats_period_month
        StatisticsPeriod.YEAR -> R.id.stats_period_year
        StatisticsPeriod.ALL -> R.id.stats_period_all
    }
}
