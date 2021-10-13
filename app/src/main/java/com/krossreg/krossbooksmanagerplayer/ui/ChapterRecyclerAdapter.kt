package com.krossreg.krossbooksmanagerplayer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.R

class ChapterRecyclerAdapter: RecyclerView.Adapter<ChapterRecyclerAdapter.ViewHolder>() {
    //dummy data
    private val chapters = arrayOf(1,2,3,4,5,6,7)
    private val perCompleted = arrayOf(80,23,45,45,89,45,34)
    private val timeleft = arrayOf(80,23,45,45,89,45,34) //in mins
    private val chapprogress = arrayOf(80,23,45,45,89,45,34)


    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int
    ): ChapterRecyclerAdapter.ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.chapter_item,parent,false)
        return ChapterRecyclerAdapter.ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ChapterRecyclerAdapter.ViewHolder, position: Int) {
           holder.chapterNo.text = chapters[position].toString()
           holder.percCompleted.text = perCompleted[position].toString()
           holder.timeLeft.text = timeleft[position].toString()
           holder.chapProgress.progress =chapprogress[position]
    }

    override fun getItemCount(): Int {
        return chapters.size;
    }

    class ViewHolder(itemView: View):RecyclerView.ViewHolder(itemView){
       var chapterNo:TextView = itemView.findViewById(R.id.chapterNo)
       var percCompleted:TextView = itemView.findViewById(R.id.percCompleted)
        var timeLeft :TextView = itemView.findViewById(R.id.timeLeft)
        var chapProgress :ProgressBar = itemView.findViewById(R.id.chapProgress)
    }
}