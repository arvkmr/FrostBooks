package com.krossreg.frostbooksplayer.ui.history

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.krossreg.frostbooksplayer.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

class HistoryAdapter(
    private val onSessionClick: (HistorySession) -> Unit
) : ListAdapter<HistorySession, HistoryAdapter.HistoryViewHolder>(DiffCallback) {
    private val zoneId = ZoneId.systemDefault()
    private val timeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    private val dateFormatter = DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.getDefault())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.history_item, parent, false)
        return HistoryViewHolder(view)
    }

    override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) {
        val session = getItem(position)
        val date = session.localDate()
        val previousDate = currentList.getOrNull(position - 1)?.localDate()
        holder.bind(session, showDate = date != previousDate, date = date)
    }

    private fun HistorySession.localDate(): LocalDate = Instant.ofEpochMilli(startedAtEpochMs)
        .atZone(zoneId)
        .toLocalDate()

    inner class HistoryViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val dateView = view.findViewById<TextView>(R.id.history_item_date)
        private val card = view.findViewById<MaterialCardView>(R.id.history_item_card)
        private val icon = view.findViewById<ImageView>(R.id.history_item_icon)
        private val title = view.findViewById<TextView>(R.id.history_item_title)
        private val author = view.findViewById<TextView>(R.id.history_item_author)
        private val metadata = view.findViewById<TextView>(R.id.history_item_metadata)

        fun bind(session: HistorySession, showDate: Boolean, date: LocalDate) {
            val context = itemView.context
            dateView.isVisible = showDate
            if (showDate) {
                val today = LocalDate.now(zoneId)
                dateView.text = when (date) {
                    today -> context.getString(R.string.history_today)
                    today.minusDays(1) -> context.getString(R.string.history_yesterday)
                    else -> date.format(dateFormatter)
                }
            }

            title.text = session.title ?: context.getString(
                if (session.kind == HistoryActivityKind.AUDIOBOOK) {
                    R.string.history_unavailable_audiobook
                } else {
                    R.string.history_unavailable_ebook
                }
            )
            author.text = session.author.orEmpty()
            author.isVisible = !session.author.isNullOrBlank()

            val activityLabel = context.getString(
                when (session.kind) {
                    HistoryActivityKind.AUDIOBOOK -> R.string.history_listening
                    HistoryActivityKind.EBOOK_TTS -> R.string.history_read_aloud
                    HistoryActivityKind.EBOOK_READING -> R.string.history_reading
                }
            )
            val time = Instant.ofEpochMilli(session.startedAtEpochMs)
                .atZone(zoneId)
                .format(timeFormatter)
            val duration = if (session.isOpen) {
                context.getString(R.string.history_in_progress)
            } else {
                formatDuration(session.activeDurationMs)
            }
            metadata.text = context.getString(
                R.string.history_session_metadata,
                activityLabel,
                time,
                duration
            )
            icon.setImageResource(
                if (session.kind == HistoryActivityKind.AUDIOBOOK) {
                    R.drawable.ic_audiobooks
                } else {
                    R.drawable.ic_book
                }
            )

            card.isEnabled = session.isAvailable
            card.isClickable = session.isAvailable
            card.alpha = if (session.isAvailable) 1f else 0.62f
            card.setOnClickListener {
                if (session.isAvailable) onSessionClick(session)
            }
        }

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

    private object DiffCallback : DiffUtil.ItemCallback<HistorySession>() {
        override fun areItemsTheSame(oldItem: HistorySession, newItem: HistorySession): Boolean =
            oldItem.sessionId == newItem.sessionId &&
                oldItem.kind == newItem.kind &&
                oldItem.contentId == newItem.contentId

        override fun areContentsTheSame(oldItem: HistorySession, newItem: HistorySession): Boolean =
            oldItem == newItem
    }
}
