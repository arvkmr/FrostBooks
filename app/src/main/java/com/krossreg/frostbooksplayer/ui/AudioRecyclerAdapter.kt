package com.krossreg.frostbooksplayer.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.CoverApi
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.ArrayList
import java.util.concurrent.Executors


class AudioRecyclerAdapter(private val repository: com.krossreg.frostbooksplayer.core.db.AudioRepository? = null) : RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>() {

    private val defaultImage = R.drawable.book_default

    interface OnItemClickListener {
        fun onItemClick(book: AudioBook)
    }

    interface OnCollectionClickListener {
        fun onCollectionClick(collection: CollectionEntity)
    }

    private var listener: OnItemClickListener? = null
    private var collectionListener: OnCollectionClickListener? = null
    private var audiobooks: MutableList<AudioBook> = ArrayList()
    private var collections: MutableList<CollectionEntity> = ArrayList()
    private var viewType: ViewType = ViewType.MIXED
    private var useListLayout: Boolean = false
    private var showProgress: Boolean = false

    enum class ViewType {
        MIXED, BOOKS_ONLY, COLLECTIONS_ONLY
    }

    fun setShowProgress(show: Boolean) {
        if (this.showProgress != show) {
            this.showProgress = show
            notifyDataSetChanged()
        }
    }

    fun setViewType(viewType: ViewType) {
        if (this.viewType != viewType) {
            this.viewType = viewType
            notifyDataSetChanged()
        }
    }

    fun setUseListLayout(useListLayout: Boolean) {
        if (this.useListLayout != useListLayout) {
            this.useListLayout = useListLayout
            notifyDataSetChanged()
        }
    }

    fun addOnClickListener(listener: OnItemClickListener?) {
        this.listener = listener
    }

    fun addOnCollectionClickListener(listener: OnCollectionClickListener?) {
        this.collectionListener = listener
    }

    fun addAudioBook(book:AudioBook) {
        audiobooks.add(book)
        if (viewType != ViewType.COLLECTIONS_ONLY) {
            val offset = if (viewType == ViewType.MIXED) collections.size else 0
            notifyItemInserted(offset + audiobooks.size - 1)
        }
    }
    
    fun setAudioBooks(books: List<AudioBook>) {
        val oldBooks = ArrayList(this.audiobooks)
        this.audiobooks.clear()
        this.audiobooks.addAll(books)

        if (viewType == ViewType.COLLECTIONS_ONLY) return

        val diffCallback = AudioBookDiffCallback(oldBooks, books)
        val diffResult = DiffUtil.calculateDiff(diffCallback)
        
        val offset = if (viewType == ViewType.MIXED) collections.size else 0
        
        diffResult.dispatchUpdatesTo(object : androidx.recyclerview.widget.ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) {
                notifyItemRangeInserted(position + offset, count)
            }
            override fun onRemoved(position: Int, count: Int) {
                notifyItemRangeRemoved(position + offset, count)
            }
            override fun onMoved(fromPosition: Int, toPosition: Int) {
                notifyItemMoved(fromPosition + offset, toPosition + offset)
            }
            override fun onChanged(position: Int, count: Int, payload: Any?) {
                notifyItemRangeChanged(position + offset, count, payload)
            }
        })
    }

    fun setCollections(newCollections: List<CollectionEntity>) {
        val oldCollections = ArrayList(this.collections)
        this.collections.clear()
        this.collections.addAll(newCollections)

        if (viewType == ViewType.BOOKS_ONLY) return

        val diffCallback = CollectionDiffCallback(oldCollections, newCollections)
        val diffResult = DiffUtil.calculateDiff(diffCallback)
        
        diffResult.dispatchUpdatesTo(this)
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
                VIEW_TYPE_COLLECTION -> R.layout.audio_item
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

    private fun byteArrayToBitmap(data: ByteArray): Bitmap? {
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
        private val ioExecutor = Executors.newSingleThreadExecutor()
    }

    inner class ViewHolder(itemView: View, val viewType: Int): RecyclerView.ViewHolder(itemView) {
        var bookImage: ImageView = itemView.findViewById(R.id.audioImg)
        var bookTitle: TextView = itemView.findViewById(R.id.audioTitle)
        var bookAuthor: TextView = itemView.findViewById(R.id.audioAuthor)
        var bookProgress: com.google.android.material.progressindicator.LinearProgressIndicator? = itemView.findViewById(R.id.bookProgress)
        var collectionBookCount: TextView? = itemView.findViewById(R.id.collectionBookCount)

        fun bindBook(book: AudioBook, defaultImage: Int, listener: OnItemClickListener?, showProgress: Boolean = false) {
            bookAuthor.text = book.author
            bookTitle.text = book.name
            
            // Set the book as tag for view recycling check
            val previousBook = itemView.tag as? AudioBook
            itemView.tag = book
            
            // Only reset if this is a different book to prevent flickering
            if (previousBook?.audioBookId != book.audioBookId) {
                bookImage.setImageResource(defaultImage)
            }
            
            // Calculate and set progress from database values (not player state)
            // Progress bar is only updated when view is generated, not linked to player updates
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

            // Decode bitmap on background thread to avoid UI thread blocking
            if (book.albumArt != null && book.albumArt!!.isNotEmpty()) {
                val artData = book.albumArt
                Companion.ioExecutor?.execute {
                    val bitmap = byteArrayToBitmap(artData!!)
                    if (bitmap != null) {
                        val activity = itemView.context as? android.app.Activity
                        activity?.runOnUiThread {
                            if (itemView.tag == book) {
                                bookImage.setImageBitmap(bitmap)
                            }
                        }
                    }
                }
            } else if (book.albumArtURL.isNotEmpty()) {
                val filePath = book.albumArtURL
                Companion.ioExecutor?.execute {
                    val file = File(filePath)
                    var bitmap: Bitmap? = null
                    if (file.exists()) {
                        try {
                            bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                ImageDecoder.decodeBitmap(ImageDecoder.createSource(file))
                            } else {
                                BitmapFactory.decodeFile(filePath)
                            }
                        } catch (e: Exception) {
                            Log.e("AudioRecyclerAdapter", "Failed to load local cover: $filePath", e)
                        }
                    }
                    
                    if (bitmap != null) {
                        (itemView.context as? android.app.Activity)?.runOnUiThread {
                            if (itemView.tag == book) {
                                bookImage.setImageBitmap(bitmap)
                            }
                        }
                    } else {
                        // If file didn't exist or failed to decode, try web
                        fetchFromWeb(book)
                    }
                }
            } else {
                // No local art or URL, try web
                fetchFromWeb(book)
            }
            
            itemView.setOnClickListener { listener?.onItemClick(book) }
        }

        private fun fetchFromWeb(book: AudioBook) {
            val context = itemView.context.applicationContext
            val query = "${book.name} ${book.author}"
            Companion.ioExecutor?.execute {
                val coverApi = com.krossreg.frostbooksplayer.core.CoverApi(context)
                val artData = coverApi.getImageBytes(query, false)
                if (artData != null) {
                    val bitmap = BitmapFactory.decodeByteArray(artData, 0, artData.size)
                    if (bitmap != null) {
                        (itemView.context as? android.app.Activity)?.runOnUiThread {
                            if (itemView.tag == book) {
                                bookImage.setImageBitmap(bitmap)
                            }
                        }
                        
                        // Save to database if repository is available
                        repository?.let { repo ->
                            CoroutineScope(Dispatchers.IO).launch {
                                try {
                                    // Update book in DB. We save the bytes for persistence.
                                    repo.updateBookImage(book.audioBookId, artData, "")
                                    Log.d("AudioRecyclerAdapter", "Saved web cover to DB for: ${book.name}")
                                } catch (e: Exception) {
                                    Log.e("AudioRecyclerAdapter", "Error saving cover to DB", e)
                                }
                            }
                        }
                    }
                }
            }
        }

        fun bindCollection(collection: CollectionEntity, defaultImage: Int, listener: OnCollectionClickListener?) {
            bookTitle.text = collection.name
            bookAuthor.text = "${collection.bookCount} books"
            bookProgress?.visibility = View.GONE
            
            val previousPath = (itemView.tag as? CollectionEntity)?.path
            // Set the collection as tag for view recycling check
            itemView.tag = collection
            
            // Only reset to default if this is a different collection or didn't have a path before
            if (previousPath != collection.path) {
                bookImage.setImageResource(defaultImage)
            }

            if (collection.path.startsWith("author://")) {
                val authorName = collection.name
                val context = itemView.context.applicationContext
                Companion.ioExecutor?.execute {
                    val coverApi = com.krossreg.frostbooksplayer.core.CoverApi(context)
                    val artData = coverApi.getImageBytes(authorName, true)
                    if (artData != null) {
                        val bitmap = BitmapFactory.decodeByteArray(artData, 0, artData.size)
                        if (bitmap != null) {
                            (itemView.context as? android.app.Activity)?.runOnUiThread {
                                if ((itemView.tag as? CollectionEntity)?.path == collection.path) {
                                    bookImage.setImageBitmap(bitmap)
                                }
                            }
                        }
                    } else {
                        Log.d("AudioRecyclerAdapter", "No art data found for author: $authorName")
                    }
                }
            } else if (collection.coverArt != null && collection.coverArt.isNotEmpty()) {
                val bitmap = byteArrayToBitmap(collection.coverArt)
                bookImage.setImageBitmap(bitmap)
            }

            itemView.setOnClickListener { listener?.onCollectionClick(collection) }
        }

        private fun byteArrayToBitmap(data: ByteArray): Bitmap? {
            return BitmapFactory.decodeByteArray(data, 0, data.size)
        }
    }
}

/**
 * DiffUtil callback for efficient RecyclerView updates
 * Does NOT compare playback-related fields (currentIndex, elapsedSeconds) to avoid flickering during playback
 */
class AudioBookDiffCallback(
    private val oldList: List<AudioBook>,
    private val newList: List<AudioBook>
) : DiffUtil.Callback() {
    
    override fun getOldListSize(): Int = oldList.size
    
    override fun getNewListSize(): Int = newList.size
    
    override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
        return oldList[oldItemPosition].audioBookId == newList[newItemPosition].audioBookId
    }
    
    override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
        val oldBook = oldList[oldItemPosition]
        val newBook = newList[newItemPosition]
        
        // Only compare static content fields that don't change during playback
        // EXCLUDE currentIndex and elapsedSeconds - these change during playback and cause flickering
        // Also check albumArt presence
        return oldBook.audioBookId == newBook.audioBookId &&
               oldBook.name == newBook.name &&
               oldBook.author == newBook.author &&
               oldBook.narrator == newBook.narrator &&
               oldBook.isFinished == newBook.isFinished &&
               oldBook.albumArtURL == newBook.albumArtURL &&
               (oldBook.albumArt?.size ?: 0) == (newBook.albumArt?.size ?: 0)
    }
}

class CollectionDiffCallback(
    private val oldList: List<CollectionEntity>,
    private val newList: List<CollectionEntity>
) : DiffUtil.Callback() {

    override fun getOldListSize(): Int = oldList.size

    override fun getNewListSize(): Int = newList.size

    override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
        return oldList[oldItemPosition].path == newList[newItemPosition].path
    }

    override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
        val oldCol = oldList[oldItemPosition]
        val newCol = newList[newItemPosition]
        return oldCol.name == newCol.name &&
                oldCol.bookCount == newCol.bookCount &&
                (oldCol.coverArt?.size ?: 0) == (newCol.coverArt?.size ?: 0)
    }
}
