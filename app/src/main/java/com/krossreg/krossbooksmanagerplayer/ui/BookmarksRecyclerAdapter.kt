package com.krossreg.krossbooksmanagerplayer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.R

class BookmarksRecyclerAdapter: RecyclerView.Adapter<ChapterRecyclerAdapter.ViewHolder>() {
    //dummy data
   private val bookmarks = arrayOf("hello1","hello1","hello1","hello1","hello1")


    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int
    ): ChapterRecyclerAdapter.ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.bookmark_item,parent,false)
        return ChapterRecyclerAdapter.ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ChapterRecyclerAdapter.ViewHolder, position: Int) {
        //Todo
    }

    override fun getItemCount(): Int {
        return bookmarks.size;
    }

    class ViewHolder(itemView: View): RecyclerView.ViewHolder(itemView){
        var bookmarkTitle: TextView = itemView.findViewById(R.id.bookmarkTitle)
        var bookmarkNote: TextView = itemView.findViewById(R.id.bookmarkNote)
        var bookmarkChap : TextView = itemView.findViewById(R.id.bookmarkChap)
        var editbookmark: ImageButton = itemView.findViewById(R.id.bookmarkEdit)
        var delbookmark: ImageButton = itemView.findViewById(R.id.bookmarkDel)
    }
}