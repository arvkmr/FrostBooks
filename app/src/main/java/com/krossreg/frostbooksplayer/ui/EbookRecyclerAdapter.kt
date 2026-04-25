package com.krossreg.frostbooksplayer.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import java.io.File
import java.util.concurrent.Executors

class EbookRecyclerAdapter : RecyclerView.Adapter<EbookRecyclerAdapter.EbookViewHolder>() {

    private var ebooks: List<EbookEntity> = emptyList()
    private var listener: OnItemClickListener? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()

    interface OnItemClickListener {
        fun onItemClick(ebook: EbookEntity)
    }

    fun setOnItemClickListener(listener: OnItemClickListener) {
        this.listener = listener
    }

    fun setEbooks(ebooks: List<EbookEntity>) {
        this.ebooks = ebooks
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EbookViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.ebook_item, parent, false)
        return EbookViewHolder(view)
    }

    override fun onBindViewHolder(holder: EbookViewHolder, position: Int) {
        val ebook = ebooks[position]
        holder.bind(ebook)
    }

    override fun getItemCount(): Int = ebooks.size

    inner class EbookViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val img: ImageView = itemView.findViewById(R.id.ebookImg)
        private val title: TextView = itemView.findViewById(R.id.ebookTitle)
        private val author: TextView = itemView.findViewById(R.id.ebookAuthor)
        private val progress: LinearProgressIndicator = itemView.findViewById(R.id.ebookProgress)

        fun bind(ebook: EbookEntity) {
            title.text = ebook.name
            author.text = ebook.author
            progress.progress = (ebook.progressPercent * 100).toInt()
            
            itemView.tag = ebook
            img.setImageResource(R.drawable.book_default)

            itemView.setOnClickListener {
                listener?.onItemClick(ebook)
            }

            if (ebook.coverPath.isNotEmpty()) {
                ioExecutor.execute {
                    val file = File(ebook.coverPath)
                    if (file.exists()) {
                        val bitmap = BitmapFactory.decodeFile(ebook.coverPath)
                        if (bitmap != null) {
                            (itemView.context as? android.app.Activity)?.runOnUiThread {
                                if (itemView.tag == ebook) {
                                    img.setImageBitmap(bitmap)
                                }
                            }
                        }
                    }
                }
            }

            itemView.setOnClickListener {
                listener?.onItemClick(ebook)
            }
        }
    }
}
