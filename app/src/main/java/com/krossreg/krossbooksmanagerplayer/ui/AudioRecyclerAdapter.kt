package com.krossreg.krossbooksmanagerplayer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.View.inflate
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import java.util.ArrayList

class AudioRecyclerAdapter:RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>() {

    //dummy data

    //private val authors = arrayOf("Jane Austen","Brandon Snaderson","Robert Jordon","Dan Brown")
    //private val titles = arrayOf("Pride and Prejudice","Way of Kings","Wheel of Time","Get it Done")
    private val defaultImage = R.drawable.audible


    private var audiobooks:MutableList<AudioBook> = ArrayList()

    fun addAudioBook(book:AudioBook) {
        audiobooks.add(book)
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.audio_item,parent,false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bookAuthor.text = audiobooks[position].author
        holder.bookTitle.text = audiobooks[position].author
        holder.bookImage.setImageResource(defaultImage)
    }

    override fun getItemCount(): Int {
        return audiobooks.size
    }


    class ViewHolder(itemView: View):RecyclerView.ViewHolder(itemView){
        var bookImage: ImageView = itemView.findViewById(R.id.audioImg)
        var bookTitle : TextView =itemView.findViewById(R.id.audioTitle)
        var bookAuthor : TextView =itemView.findViewById(R.id.audioAuthor)
    }
}