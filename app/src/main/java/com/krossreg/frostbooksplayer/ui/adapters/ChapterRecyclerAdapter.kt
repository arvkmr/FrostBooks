package com.krossreg.frostbooksplayer.ui.adapters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile

class ChapterRecyclerAdapter: RecyclerView.Adapter<ChapterRecyclerAdapter.ViewHolder>() {

    private var chapters: List<AudioFile> = emptyList()
    private var books: List<AudioBook> = emptyList()
    private var isShowingBooks: Boolean = false
    private var onItemClick: ((AudioFile) -> Unit)? = null
    private var onBookClick: ((AudioBook) -> Unit)? = null

    fun setChapters(newChapters: List<AudioFile>) {
        this.chapters = newChapters
        this.isShowingBooks = false
        notifyDataSetChanged()
    }

    fun setBooks(newBooks: List<AudioBook>) {
        this.books = newBooks
        this.isShowingBooks = true
        notifyDataSetChanged()
    }

    fun setOnItemClick(listener: (AudioFile) -> Unit) {
        onItemClick = listener
    }

    fun setOnBookClick(listener: (AudioBook) -> Unit) {
        onBookClick = listener
    }

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int
    ): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.chapter_item,parent,false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        if (isShowingBooks) {
            val book = books[position]
            holder.chapterNo.text = book.name

            val totalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
            val totalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()

            val percent = if (totalDuration > 0) {
                ((totalElapsed / totalDuration) * 100).toInt()
            } else 0

            holder.percCompleted?.text = "$percent %"

            val remainingSecs = (totalDuration - totalElapsed).toInt()
            val remainingMins = remainingSecs / 60
            holder.timeLeft?.text = if (remainingMins > 60) "${remainingMins/60}h ${remainingMins%60}m left" else "$remainingMins mins left"

            holder.chapProgress?.max = totalDuration.toInt()
            holder.chapProgress?.progress = totalElapsed.toInt()
            holder.chapProgress?.visibility = if (totalElapsed > 0) View.VISIBLE else View.GONE

            holder.itemView.setOnClickListener {
                onBookClick?.invoke(book)
            }
        } else {
            val chapter = chapters[position]
            holder.chapterNo.text = chapter.name

            var percent = if (chapter.durationinSecs > 0) {
                (chapter.elapsedSeconds / chapter.durationinSecs * 100).toInt()
            } else 0

            if (percent >= 99 && chapter.elapsedSeconds < chapter.durationinSecs) {
                // Check if it's really close, e.g., within 2 seconds of the end
                if (chapter.durationinSecs - chapter.elapsedSeconds < 2) {
                    percent = 100
                }
            } else if (chapter.elapsedSeconds >= chapter.durationinSecs && chapter.durationinSecs > 0) {
                percent = 100
            }

            holder.percCompleted?.text = "$percent %"

            val remainingSecs = (chapter.durationinSecs - chapter.elapsedSeconds).toInt()
            val remainingMins = remainingSecs / 60
            holder.timeLeft?.text = "$remainingMins mins left"

            holder.chapProgress?.max = chapter.durationinSecs.toInt()
            holder.chapProgress?.progress = chapter.elapsedSeconds.toInt()
            holder.chapProgress?.visibility = if (chapter.elapsedSeconds > 0) View.VISIBLE else View.GONE

            holder.itemView.setOnClickListener {
                onItemClick?.invoke(chapter)
            }
        }
    }

    override fun getItemCount(): Int {
        return if (isShowingBooks) books.size else chapters.size
    }

    class ViewHolder(itemView: View): RecyclerView.ViewHolder(itemView){
       var chapterNo: TextView = itemView.findViewById(R.id.ab_chapter_title)
       var percCompleted: TextView? = itemView.findViewById(R.id.percCompleted)
       var timeLeft : TextView? = itemView.findViewById(R.id.timeLeft)
       var chapProgress : ProgressBar? = itemView.findViewById(R.id.chapProgress)
    }
}