package com.krossreg.frostbooksplayer.ui.reader

import android.app.Activity
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import java.io.File
import java.util.concurrent.Executors

class EbookRecyclerAdapter : RecyclerView.Adapter<EbookRecyclerAdapter.EbookViewHolder>() {

    private var ebooks: List<EbookEntity> = emptyList()
    private var listener: OnItemClickListener? = null
    private var deleteClickListener: OnDeleteClickListener? = null
    private var swipedPosition: Int = -1
    private val ioExecutor = Executors.newFixedThreadPool(4)

    interface OnItemClickListener {
        fun onItemClick(ebook: EbookEntity)
    }

    interface OnDeleteClickListener {
        fun onDeleteClick(ebook: EbookEntity)
    }

    fun setOnItemClickListener(listener: OnItemClickListener) {
        this.listener = listener
    }

    fun setOnDeleteClickListener(listener: OnDeleteClickListener) {
        this.deleteClickListener = listener
    }

    fun setEbooks(ebooks: List<EbookEntity>) {
        this.ebooks = ebooks
        notifyDataSetChanged()
    }

    fun getEbookAt(position: Int): EbookEntity? {
        if (position in ebooks.indices) {
            return ebooks[position]
        }
        return null
    }

    fun setSwipedPosition(position: Int) {
        val oldPos = swipedPosition
        swipedPosition = position
        if (oldPos != -1) notifyItemChanged(oldPos)
        if (swipedPosition != -1) notifyItemChanged(swipedPosition)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EbookViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.bookshelf_item, parent, false)
        return EbookViewHolder(view)
    }

    override fun onBindViewHolder(holder: EbookViewHolder, position: Int) {
        val ebook = ebooks[position]
        val isSwiped = position == swipedPosition
        val density = holder.itemView.context.resources.displayMetrics.density
        holder.foregroundView.translationX = if (isSwiped) -80 * density else 0f
        holder.bind(ebook, isSwiped)
    }

    override fun getItemCount(): Int = ebooks.size

    inner class EbookViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val img: ImageView = itemView.findViewById(R.id.audioImg)
        private val title: TextView = itemView.findViewById(R.id.audioTitle)
        private val author: TextView = itemView.findViewById(R.id.audioAuthor)
        val foregroundView: View = itemView.findViewById(R.id.foreground_view) ?: itemView
        val deleteBackground: View? = itemView.findViewById(R.id.delete_background)

        fun bind(ebook: EbookEntity, isSwiped: Boolean = false) {
            title.text = ebook.name
            author.text = ebook.author
            
            itemView.tag = ebook
            img.setImageResource(R.drawable.book_default)

            foregroundView.setOnClickListener {
                if (isSwiped) {
                    setSwipedPosition(-1)
                } else {
                    listener?.onItemClick(ebook)
                }
            }

            deleteBackground?.setOnClickListener {
                deleteClickListener?.onDeleteClick(ebook)
            }

            if (ebook.coverPath.isNotEmpty()) {
                ioExecutor.execute {
                    val file = File(ebook.coverPath)
                    if (file.exists()) {
                        val bitmap = BitmapFactory.decodeFile(ebook.coverPath)
                        if (bitmap != null) {
                            (itemView.context as? Activity)?.runOnUiThread {
                                if (itemView.tag == ebook) {
                                    img.setImageBitmap(bitmap)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
