package com.krossreg.krossbooksmanagerplayer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.View.inflate
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.R

class AudioRecyclerAdapter:RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>() {

    //dummy data
   private val authors = arrayOf("Jane Austen","Brandon Snaderson","Robert Jordon","Dan Brown")
   private val titles = arrayOf("Pride and Prejudice","Way of Kings","Wheel of Time","Get it Done")
   private val images = intArrayOf(R.drawable.audible,R.drawable.audible,R.drawable.audible,R.drawable.audible)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AudioRecyclerAdapter.ViewHolder {
       val view = LayoutInflater.from(parent.context).inflate(R.layout.audio_item,parent,false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: AudioRecyclerAdapter.ViewHolder, position: Int) {
        holder.bookAuthor.text = authors[position]
        holder.bookTitle.text = titles[position]
        holder.bookImage.setImageResource(images[position])
    }

    override fun getItemCount(): Int {
       return titles.size
    }


    class ViewHolder(itemView: View):RecyclerView.ViewHolder(itemView){
        var bookImage: ImageView = itemView.findViewById(R.id.audioImg)
        var bookTitle : TextView =itemView.findViewById(R.id.audioTitle)
        var bookAuthor : TextView =itemView.findViewById(R.id.audioAuthor)
    }
}