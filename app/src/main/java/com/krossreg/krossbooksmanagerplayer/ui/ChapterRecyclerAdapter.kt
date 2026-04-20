package com.krossreg.krossbooksmanagerplayer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioFile

class ChapterRecyclerAdapter: RecyclerView.Adapter<ChapterRecyclerAdapter.ViewHolder>() {
    
    private var chapters: List<AudioFile> = emptyList()
    private var onItemClick: ((AudioFile) -> Unit)? = null

    fun setChapters(newChapters: List<AudioFile>) {
        this.chapters = newChapters
        notifyDataSetChanged()
    }

    fun setOnItemClick(listener: (AudioFile) -> Unit) {
        onItemClick = listener
    }

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int
    ): ChapterRecyclerAdapter.ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.chapter_item,parent,false)
        return ChapterRecyclerAdapter.ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ChapterRecyclerAdapter.ViewHolder, position: Int) {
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
        
        holder.percCompleted.text = "$percent %"
        
        val remainingSecs = (chapter.durationinSecs - chapter.elapsedSeconds).toInt()
        val remainingMins = remainingSecs / 60
        holder.timeLeft.text = "$remainingMins mins left"
        
        holder.chapProgress.max = chapter.durationinSecs.toInt()
        holder.chapProgress.progress = chapter.elapsedSeconds.toInt()

        holder.itemView.setOnClickListener {
            onItemClick?.invoke(chapter)
        }
    }

    override fun getItemCount(): Int {
        return chapters.size
    }

    class ViewHolder(itemView: View):RecyclerView.ViewHolder(itemView){
       var chapterNo:TextView = itemView.findViewById(R.id.chapterNo)
       var percCompleted:TextView = itemView.findViewById(R.id.percCompleted)
        var timeLeft :TextView = itemView.findViewById(R.id.timeLeft)
        var chapProgress :ProgressBar = itemView.findViewById(R.id.chapProgress)
    }
}