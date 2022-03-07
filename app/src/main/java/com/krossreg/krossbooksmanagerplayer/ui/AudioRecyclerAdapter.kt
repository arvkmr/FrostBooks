package com.krossreg.krossbooksmanagerplayer.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import java.io.File


class AudioRecyclerAdapter:RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>( ) {



    private val defaultImage = R.drawable.book_default

    interface OnItemClickListener {
        fun onItemClick(book: AudioBook)
    }

    private var listener: OnItemClickListener? = null
    private var audiobooks:MutableList<AudioBook> = ArrayList()


    fun addOnClickListener(listener: OnItemClickListener?) {
        this.listener = listener
    }

    fun addAudioBook(book:AudioBook) {
        audiobooks.add(book)
        notifyItemInserted(audiobooks.indexOf(book))
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.audio_item,parent,false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bookAuthor.text = audiobooks[position].author
        holder.bookTitle.text = audiobooks[position].name
        holder.bookImage.setImageResource(defaultImage)
        if(audiobooks[position].albumArt?.size != 0) {
            audiobooks[position].albumArt?.let {

                val bitmap = byteArrayToBitmap(it)
                holder.bookImage.setImageBitmap(bitmap)
            }
        } else if(audiobooks[position].albumArtURL.isNotEmpty()){

            if (File(audiobooks[position].albumArtURL).exists()) {
                val myBitmap = BitmapFactory.decodeFile(audiobooks[position].albumArtURL)
                holder.bookImage.setImageBitmap(myBitmap)
            }
        }

        holder.bookImage.setOnClickListener { listener?.onItemClick(audiobooks[position]) }
    }

    private fun byteArrayToBitmap(data: ByteArray): Bitmap {
        return BitmapFactory.decodeByteArray(data, 0, data.size)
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