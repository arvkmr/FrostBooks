package com.krossreg.krossbooksmanagerplayer.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.db.CollectionEntity
import java.util.ArrayList
import java.io.File


class AudioRecyclerAdapter: RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>() {

    private val defaultImage = R.drawable.book_default

    interface OnItemClickListener {
        fun onItemClick(book: AudioBook)
    }

    interface OnCollectionClickListener {
        fun onCollectionClick(collection: CollectionEntity)
    }

    private var listener: OnItemClickListener? = null
    private var collectionListener: OnCollectionClickListener? = null
    var audiobooks: MutableList<AudioBook> = ArrayList()
    var collections: MutableList<CollectionEntity> = ArrayList()
    private var viewType: ViewType = ViewType.MIXED
    private var useListLayout: Boolean = false
    private var showProgress: Boolean = false

    enum class ViewType {
        MIXED, BOOKS_ONLY, COLLECTIONS_ONLY
    }

    fun setShowProgress(show: Boolean) {
        this.showProgress = show
    }

    fun setViewType(viewType: ViewType) {
        this.viewType = viewType
    }

    fun setUseListLayout(useListLayout: Boolean) {
        this.useListLayout = useListLayout
    }

    fun addOnClickListener(listener: OnItemClickListener?) {
        this.listener = listener
    }

    fun addOnCollectionClickListener(listener: OnCollectionClickListener?) {
        this.collectionListener = listener
    }

    fun addAudioBook(book:AudioBook) {
        audiobooks.add(book)
        notifyItemInserted(audiobooks.indexOf(book))
    }
    
    fun setAudioBooks(books: List<AudioBook>) {
        this.audiobooks.clear()
        this.audiobooks.addAll(books)
        notifyDataSetChanged()
    }
    
    override fun getItemViewType(position: Int): Int {
        return when (viewType) {
            ViewType.MIXED -> {
                if (position < collections.size) {
                    VIEW_TYPE_COLLECTION
                } else {
                    VIEW_TYPE_BOOK
                }
            }
            ViewType.BOOKS_ONLY -> VIEW_TYPE_BOOK
            ViewType.COLLECTIONS_ONLY -> VIEW_TYPE_COLLECTION
        }
    }
    
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val layoutId = if (useListLayout) {
            R.layout.bookshelf_item
        } else {
            when (viewType) {
                VIEW_TYPE_COLLECTION -> R.layout.collection_item
                else -> R.layout.audio_item
            }
        }
        val view = LayoutInflater.from(parent.context).inflate(layoutId, parent, false)
        return ViewHolder(view, viewType)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        when (getItemViewType(position)) {
            VIEW_TYPE_COLLECTION -> {
                val collection = collections[position]
                holder.bindCollection(collection, defaultImage, collectionListener)
            }
            else -> {
                val bookPosition = when (viewType) {
                    ViewType.MIXED -> position - collections.size
                    ViewType.BOOKS_ONLY -> position
                    ViewType.COLLECTIONS_ONLY -> return
                }
                if (bookPosition in audiobooks.indices) {
                    val book = audiobooks[bookPosition]
                    holder.bindBook(book, defaultImage, listener, showProgress)
                }
            }
        }
    }

    private fun byteArrayToBitmap(data: ByteArray): Bitmap {
        return BitmapFactory.decodeByteArray(data, 0, data.size)
    }

    override fun getItemCount(): Int {
        return when (viewType) {
            ViewType.MIXED -> collections.size + audiobooks.size
            ViewType.BOOKS_ONLY -> audiobooks.size
            ViewType.COLLECTIONS_ONLY -> collections.size
        }
    }

    companion object {
        private const val VIEW_TYPE_BOOK = 0
        private const val VIEW_TYPE_COLLECTION = 1
    }

    class ViewHolder(itemView: View, val viewType: Int): RecyclerView.ViewHolder(itemView) {
        var bookImage: ImageView = itemView.findViewById(R.id.audioImg)
        var bookTitle: TextView = itemView.findViewById(R.id.audioTitle)
        var bookAuthor: TextView = itemView.findViewById(R.id.audioAuthor)
        var bookProgress: com.google.android.material.progressindicator.LinearProgressIndicator? = itemView.findViewById(R.id.bookProgress)
        var collectionBookCount: TextView? = itemView.findViewById(R.id.collectionBookCount)

        fun bindBook(book: AudioBook, defaultImage: Int, listener: OnItemClickListener?, showProgress: Boolean = false) {
            bookAuthor.text = book.author
            bookTitle.text = book.name
            bookImage.setImageResource(defaultImage)
            
            if (showProgress) {
                bookProgress?.visibility = View.VISIBLE
                val totalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                val totalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                if (totalDuration > 0) {
                    bookProgress?.progress = ((totalElapsed / totalDuration) * 100).toInt()
                } else {
                    bookProgress?.progress = 0
                }
            } else {
                bookProgress?.visibility = View.GONE
            }

            if (book.albumArt?.size != 0) {
                book.albumArt?.let {
                    val bitmap = byteArrayToBitmap(it)
                    bookImage.setImageBitmap(bitmap)
                }
            } else if (book.albumArtURL.isNotEmpty()) {
                if (File(book.albumArtURL).exists()) {
                    val myBitmap = BitmapFactory.decodeFile(book.albumArtURL)
                    bookImage.setImageBitmap(myBitmap)
                }
            }
            itemView.setOnClickListener { listener?.onItemClick(book) }
        }

        fun bindCollection(collection: CollectionEntity, defaultImage: Int, listener: OnCollectionClickListener?) {
            bookTitle.text = collection.name
            bookAuthor.text = "${collection.bookCount} books"
            collectionBookCount?.text = "${collection.bookCount} books"
            bookImage.setImageResource(defaultImage)
            collection.coverArt?.let {
                if (it.size > 0) {
                    val bitmap = byteArrayToBitmap(it)
                    bookImage.setImageBitmap(bitmap)
                }
            }
            itemView.setOnClickListener { listener?.onCollectionClick(collection) }
        }

        private fun byteArrayToBitmap(data: ByteArray): Bitmap {
            return BitmapFactory.decodeByteArray(data, 0, data.size)
        }
    }
}