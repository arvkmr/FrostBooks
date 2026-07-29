package com.krossreg.frostbooksplayer.discovery

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.R

data class DiscoveryDownloadState(
    val status: Status,
    val progress: Int? = null,
    val chapterCount: Int? = null,
    val error: String? = null,
) {
    enum class Status { QUEUED, DOWNLOADING, DOWNLOADED, FAILED }
}

class DiscoverBooksAdapter(
    private val onDownload: (DiscoverBook) -> Unit,
    private val onCoverNeeded: (DiscoverBook) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<DiscoverRow> = emptyList()
    private val states = mutableMapOf<String, DiscoveryDownloadState>()
    private val covers = mutableMapOf<String, Bitmap>()

    init {
        setHasStableIds(true)
    }

    fun submitRows(newRows: List<DiscoverRow>) {
        val oldRows = rows
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldRows.size
            override fun getNewListSize(): Int = newRows.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                rowKey(oldRows[oldItemPosition]) == rowKey(newRows[newItemPosition])

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldRows[oldItemPosition] == newRows[newItemPosition]
        })
        rows = newRows
        diff.dispatchUpdatesTo(this)
    }

    fun updateDownloadStates(newStates: Map<String, DiscoveryDownloadState>) {
        val changed = (states.keys + newStates.keys).filter { states[it] != newStates[it] }.toSet()
        states.clear()
        states.putAll(newStates)
        rows.forEachIndexed { index, row ->
            if (row is DiscoverRow.Book && row.book.stableId in changed) notifyItemChanged(index, PAYLOAD_STATE)
        }
    }

    fun updateCover(stableId: String, bitmap: Bitmap) {
        covers[stableId] = bitmap
        val index = rows.indexOfFirst { it is DiscoverRow.Book && it.book.stableId == stableId }
        if (index >= 0) notifyItemChanged(index, PAYLOAD_COVER)
    }

    override fun getItemId(position: Int): Long = when (val row = rows[position]) {
        is DiscoverRow.Header -> "header:${row.title}".hashCode().toLong()
        is DiscoverRow.Book -> row.book.stableId.hashCode().toLong()
        DiscoverRow.Loading -> Long.MIN_VALUE
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is DiscoverRow.Header -> VIEW_HEADER
        is DiscoverRow.Book -> VIEW_BOOK
        DiscoverRow.Loading -> VIEW_LOADING
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_HEADER -> HeaderViewHolder(inflater.inflate(R.layout.item_discover_header, parent, false))
            VIEW_LOADING -> LoadingViewHolder(inflater.inflate(R.layout.item_discover_loading, parent, false))
            else -> BookViewHolder(inflater.inflate(R.layout.item_discover_book, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is DiscoverRow.Header -> (holder as HeaderViewHolder).bind(row.title)
            is DiscoverRow.Book -> (holder as BookViewHolder).bind(row.book, covers[row.book.stableId], states[row.book.stableId])
            DiscoverRow.Loading -> Unit
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty() || holder !is BookViewHolder) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        val row = rows[position] as? DiscoverRow.Book ?: return
        holder.bind(row.book, covers[row.book.stableId], states[row.book.stableId])
    }

    override fun getItemCount(): Int = rows.size

    private inner class BookViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cover: ImageView = itemView.findViewById(R.id.discover_cover)
        private val title: TextView = itemView.findViewById(R.id.discover_book_title)
        private val author: TextView = itemView.findViewById(R.id.discover_book_author)
        private val metadata: TextView = itemView.findViewById(R.id.discover_book_metadata)
        private val button: MaterialButton = itemView.findViewById(R.id.discover_download_button)
        private val progress: LinearProgressIndicator = itemView.findViewById(R.id.discover_download_progress)
        private val error: TextView = itemView.findViewById(R.id.discover_download_error)

        fun bind(book: DiscoverBook, bitmap: Bitmap?, state: DiscoveryDownloadState?) {
            itemView.tag = book.stableId
            title.text = book.title
            author.text = book.author
            metadata.text = itemView.context.getString(
                R.string.discover_book_metadata,
                book.source,
                book.details,
            )
            if (bitmap != null) {
                cover.setImageBitmap(bitmap)
            } else {
                cover.setImageResource(R.drawable.book_default)
                onCoverNeeded(book)
            }

            error.visibility = if (state?.status == DiscoveryDownloadState.Status.FAILED) View.VISIBLE else View.GONE
            error.text = state?.error.orEmpty()
            progress.visibility = when (state?.status) {
                DiscoveryDownloadState.Status.QUEUED,
                DiscoveryDownloadState.Status.DOWNLOADING -> View.VISIBLE
                else -> View.INVISIBLE
            }
            val percent = state?.progress
            progress.isIndeterminate = percent == null || percent < 0
            if (!progress.isIndeterminate) progress.setProgressCompat(percent ?: 0, true)

            when (state?.status) {
                DiscoveryDownloadState.Status.QUEUED -> {
                    button.isEnabled = false
                    button.text = itemView.context.getString(R.string.discover_queued)
                    button.setIconResource(R.drawable.ic_download_cloud)
                }
                DiscoveryDownloadState.Status.DOWNLOADING -> {
                    button.isEnabled = false
                    button.text = when {
                        percent != null && percent >= 0 -> itemView.context.getString(R.string.discover_percent_short, percent)
                        state.chapterCount != null -> itemView.context.getString(R.string.discover_chapter_short, state.chapterCount)
                        else -> itemView.context.getString(R.string.discover_downloading)
                    }
                    button.icon = null
                }
                DiscoveryDownloadState.Status.DOWNLOADED -> {
                    button.isEnabled = false
                    button.text = itemView.context.getString(R.string.discover_downloaded)
                    button.setIconResource(R.drawable.ic_check)
                }
                DiscoveryDownloadState.Status.FAILED,
                null -> {
                    button.isEnabled = true
                    button.text = itemView.context.getString(
                        if (state?.status == DiscoveryDownloadState.Status.FAILED) R.string.discover_retry else R.string.discover_download,
                    )
                    button.setIconResource(R.drawable.ic_download)
                }
            }
            button.setOnClickListener { onDownload(book) }
        }
    }

    private class HeaderViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        fun bind(title: String) {
            itemView.findViewById<TextView>(R.id.discover_section_title).text = title
        }
    }

    private class LoadingViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView)

    private companion object {
        fun rowKey(row: DiscoverRow): String = when (row) {
            is DiscoverRow.Header -> "header:${row.title}"
            is DiscoverRow.Book -> row.book.stableId
            DiscoverRow.Loading -> "loading"
        }

        const val VIEW_HEADER = 0
        const val VIEW_BOOK = 1
        const val VIEW_LOADING = 2
        const val PAYLOAD_STATE = "state"
        const val PAYLOAD_COVER = "cover"
    }
}
