package com.krossreg.frostbooksplayer.ui.adapters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.Bookmark
import com.krossreg.frostbooksplayer.ui.viewmodels.BookmarkSection
import java.util.Locale

class BookmarksRecyclerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private sealed interface Row {
        data class SectionHeader(val section: BookmarkSection) : Row
        data class BookmarkItem(val bookmark: Bookmark) : Row
    }

    private var rows: List<Row> = emptyList()
    private var onItemClick: ((Bookmark) -> Unit)? = null
    private var onDeleteClick: ((Bookmark) -> Unit)? = null
    private var onEditClick: ((Bookmark) -> Unit)? = null

    fun submitList(bookmarks: List<Bookmark>) {
        rows = bookmarks.map(Row::BookmarkItem)
        notifyDataSetChanged()
    }

    fun submitSections(sections: List<BookmarkSection>) {
        rows = buildList {
            sections.forEach { section ->
                add(Row.SectionHeader(section))
                addAll(section.bookmarks.map { Row.BookmarkItem(Bookmark.fromEntity(it)) })
            }
        }
        notifyDataSetChanged()
    }

    fun setOnItemClick(listener: (Bookmark) -> Unit) {
        onItemClick = listener
    }

    fun setOnDeleteClick(listener: (Bookmark) -> Unit) {
        onDeleteClick = listener
    }

    fun setOnEditClick(listener: (Bookmark) -> Unit) {
        onEditClick = listener
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is Row.SectionHeader -> VIEW_TYPE_SECTION
        is Row.BookmarkItem -> VIEW_TYPE_BOOKMARK
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_SECTION -> SectionViewHolder(
                inflater.inflate(R.layout.bookmark_section_header, parent, false)
            )
            else -> BookmarkViewHolder(inflater.inflate(R.layout.bookmark_item, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.SectionHeader -> (holder as SectionViewHolder).bind(row.section)
            is Row.BookmarkItem -> (holder as BookmarkViewHolder).bind(
                row.bookmark,
                onItemClick,
                onDeleteClick,
                onEditClick
            )
        }
    }

    override fun getItemCount(): Int = rows.size

    private class SectionViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val title: TextView = itemView.findViewById(R.id.bookmarkSectionTitle)
        private val author: TextView = itemView.findViewById(R.id.bookmarkSectionAuthor)
        private val count: TextView = itemView.findViewById(R.id.bookmarkSectionCount)

        fun bind(section: BookmarkSection) {
            title.text = section.bookTitle
                ?: itemView.context.getString(R.string.bookmarks_unknown_book)
            author.text = section.author
            author.isVisible = !section.author.isNullOrBlank()
            count.text = itemView.resources.getQuantityString(
                R.plurals.bookmark_count,
                section.bookmarks.size,
                section.bookmarks.size
            )
        }
    }

    private class BookmarkViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val bookmarkTitle: TextView = itemView.findViewById(R.id.bookmarkTitle)
        private val bookmarkNote: TextView = itemView.findViewById(R.id.bookmarkNote)
        private val bookmarkChap: TextView = itemView.findViewById(R.id.bookmarkChap)
        private val editBookmark: ImageButton = itemView.findViewById(R.id.bookmarkEdit)
        private val delBookmark: ImageButton = itemView.findViewById(R.id.bookmarkDel)

        fun bind(
            bookmark: Bookmark,
            onItemClick: ((Bookmark) -> Unit)?,
            onDeleteClick: ((Bookmark) -> Unit)?,
            onEditClick: ((Bookmark) -> Unit)?
        ) {
            bookmarkNote.text = bookmark.note.ifEmpty {
                itemView.context.getString(R.string.bookmark_no_note)
            }
            bookmarkChap.text = itemView.context.getString(
                R.string.bookmark_chapter,
                bookmark.chapterIndex + 1
            )
            
            val timeFormatted = formatTime(bookmark.timestamp)
            bookmarkTitle.text = itemView.context.getString(R.string.bookmark_saved_at, timeFormatted)
            
            itemView.setOnClickListener {
                onItemClick?.invoke(bookmark)
            }
            
            delBookmark.setOnClickListener {
                onDeleteClick?.invoke(bookmark)
            }
            
            editBookmark.setOnClickListener {
                onEditClick?.invoke(bookmark)
            }
        }

        private fun formatTime(seconds: Float): String {
            val totalSeconds = seconds.toInt()
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val secs = totalSeconds % 60
            
            return if (hours > 0) {
                String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, secs)
            } else {
                String.format(Locale.getDefault(), "%d:%02d", minutes, secs)
            }
        }
    }

    private companion object {
        const val VIEW_TYPE_SECTION = 0
        const val VIEW_TYPE_BOOKMARK = 1
    }
}
