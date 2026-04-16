package com.krossreg.krossbooksmanagerplayer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.Bookmark

class BookmarksRecyclerAdapter : RecyclerView.Adapter<BookmarksRecyclerAdapter.ViewHolder>() {
    private var bookmarks: List<Bookmark> = emptyList()
    private var onItemClick: ((Bookmark) -> Unit)? = null
    private var onDeleteClick: ((Bookmark) -> Unit)? = null
    private var onEditClick: ((Bookmark) -> Unit)? = null

    fun submitList(bookmarks: List<Bookmark>) {
        this.bookmarks = bookmarks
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

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int
    ): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.bookmark_item, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val bookmark = bookmarks[position]
        holder.bind(bookmark, onItemClick, onDeleteClick, onEditClick)
    }

    override fun getItemCount(): Int {
        return bookmarks.size
    }

    class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val bookmarkTitle: TextView = itemView.findViewById(R.id.bookmarkTitle)
        val bookmarkNote: TextView = itemView.findViewById(R.id.bookmarkNote)
        val bookmarkChap: TextView = itemView.findViewById(R.id.bookmarkChap)
        val editBookmark: ImageButton = itemView.findViewById(R.id.bookmarkEdit)
        val delBookmark: ImageButton = itemView.findViewById(R.id.bookmarkDel)

        fun bind(
            bookmark: Bookmark,
            onItemClick: ((Bookmark) -> Unit)?,
            onDeleteClick: ((Bookmark) -> Unit)?,
            onEditClick: ((Bookmark) -> Unit)?
        ) {
            bookmarkNote.text = bookmark.note.ifEmpty { "No note" }
            bookmarkChap.text = "Chapter ${bookmark.chapterIndex + 1}"
            
            val timeFormatted = formatTime(bookmark.timestamp)
            bookmarkTitle.text = "Saved at $timeFormatted"
            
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
                String.format("%d:%02d:%02d", hours, minutes, secs)
            } else {
                String.format("%d:%02d", minutes, secs)
            }
        }
    }
}