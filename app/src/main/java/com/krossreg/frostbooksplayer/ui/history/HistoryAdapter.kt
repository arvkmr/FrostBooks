package com.krossreg.frostbooksplayer.ui.history

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

class HistoryAdapter(
    private val onEntryClick: (HistoryDayEntry) -> Unit
) : ListAdapter<HistoryDay, HistoryAdapter.HistoryViewHolder>(DiffCallback) {
    private val zoneId = ZoneId.systemDefault()
    private val timeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    private val dateFormatter = DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.getDefault())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.history_item, parent, false)
        return HistoryViewHolder(view)
    }

    override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class HistoryViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val dateView = view.findViewById<TextView>(R.id.history_item_date)
        private val summary = view.findViewById<TextView>(R.id.history_day_summary)
        private val entries = view.findViewById<LinearLayout>(R.id.history_day_entries)

        fun bind(day: HistoryDay) {
            val context = itemView.context
            val today = LocalDate.now(zoneId)
            dateView.text = when (day.date) {
                today -> context.getString(R.string.history_today)
                today.minusDays(1) -> context.getString(R.string.history_yesterday)
                else -> day.date.format(dateFormatter)
            }

            val sessions = context.resources.getQuantityString(
                R.plurals.history_session_count,
                day.sessionCount,
                day.sessionCount
            )
            val books = context.resources.getQuantityString(
                R.plurals.history_book_count,
                day.bookCount,
                day.bookCount
            )
            summary.text = context.getString(
                R.string.history_day_summary,
                formatDuration(day.activeDurationMs),
                sessions,
                books
            )

            entries.removeAllViews()
            day.entries.forEachIndexed { index, entry ->
                val row = LayoutInflater.from(context)
                    .inflate(R.layout.history_day_entry, entries, false)
                bindEntry(row, entry, showDivider = index < day.entries.lastIndex)
                entries.addView(row)
            }
        }

        private fun bindEntry(row: View, entry: HistoryDayEntry, showDivider: Boolean) {
            val context = row.context
            val root = row.findViewById<View>(R.id.history_entry_root)
            val icon = row.findViewById<ImageView>(R.id.history_entry_icon)
            val title = row.findViewById<TextView>(R.id.history_entry_title)
            val author = row.findViewById<TextView>(R.id.history_entry_author)
            val metadata = row.findViewById<TextView>(R.id.history_entry_metadata)

            title.text = entry.title ?: context.getString(
                if (entry.kind == HistoryActivityKind.AUDIOBOOK) {
                    R.string.history_unavailable_audiobook
                } else {
                    R.string.history_unavailable_ebook
                }
            )
            author.text = entry.author.orEmpty()
            author.isVisible = !entry.author.isNullOrBlank()

            val activityLabel = context.getString(
                when (entry.kind) {
                    HistoryActivityKind.AUDIOBOOK -> R.string.history_listening
                    HistoryActivityKind.EBOOK_TTS -> R.string.history_read_aloud
                    HistoryActivityKind.EBOOK_READING -> R.string.history_reading
                }
            )
            val startTime = formatTime(entry.firstStartedAtEpochMs)
            val endTime = formatTime(entry.lastEndedAtEpochMs)
            val timeRange = if (startTime == endTime) {
                startTime
            } else {
                context.getString(R.string.history_time_range, startTime, endTime)
            }
            val baseDuration = formatDuration(entry.activeDurationMs)
            val duration = if (entry.isOpen) {
                context.getString(R.string.history_duration_in_progress, baseDuration)
            } else {
                baseDuration
            }
            val sessionCount = context.resources.getQuantityString(
                R.plurals.history_session_count,
                entry.sessionCount,
                entry.sessionCount
            )
            metadata.text = context.getString(
                R.string.history_day_entry_metadata,
                activityLabel,
                timeRange,
                duration,
                sessionCount
            )
            icon.setImageResource(
                if (entry.kind == HistoryActivityKind.AUDIOBOOK) {
                    R.drawable.ic_audiobooks
                } else {
                    R.drawable.ic_book
                }
            )

            root.isEnabled = entry.isAvailable
            root.isClickable = entry.isAvailable
            root.alpha = if (entry.isAvailable) 1f else 0.62f
            root.setOnClickListener {
                if (entry.isAvailable) onEntryClick(entry)
            }
            row.findViewById<View>(R.id.history_entry_divider).isVisible = showDivider
            root.contentDescription = listOfNotNull(
                title.text.toString(),
                entry.author?.takeIf { it.isNotBlank() },
                metadata.text.toString()
            ).joinToString(", ")
        }

        private fun formatTime(epochMs: Long): String = Instant.ofEpochMilli(epochMs)
            .atZone(zoneId)
            .format(timeFormatter)

        private fun formatDuration(durationMs: Long): String {
            val context = itemView.context
            val totalMinutes = durationMs.coerceAtLeast(0L) / 60_000L
            val hours = totalMinutes / 60L
            val minutes = totalMinutes % 60L
            return when {
                durationMs in 1 until 60_000L -> context.getString(
                    R.string.history_duration_less_than_minute
                )
                hours > 0L && minutes > 0L -> context.getString(
                    R.string.history_duration_hours_minutes,
                    hours,
                    minutes
                )
                hours > 0L -> context.getString(R.string.history_duration_hours, hours)
                else -> context.getString(R.string.history_duration_minutes, minutes)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<HistoryDay>() {
        override fun areItemsTheSame(oldItem: HistoryDay, newItem: HistoryDay): Boolean =
            oldItem.date == newItem.date

        override fun areContentsTheSame(oldItem: HistoryDay, newItem: HistoryDay): Boolean =
            oldItem == newItem
    }
}
