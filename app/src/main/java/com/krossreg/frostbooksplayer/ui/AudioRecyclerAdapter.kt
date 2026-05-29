package com.krossreg.frostbooksplayer.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.util.Log
import android.util.LruCache
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayList
import java.util.concurrent.Executors
import kotlin.math.abs


class AudioRecyclerAdapter(private val repository: com.krossreg.frostbooksplayer.core.db.AudioRepository? = null) : RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>() {

    private val defaultImage = R.drawable.book_default

    interface OnItemClickListener {
        fun onItemClick(item: HomeItem)
    }

    interface OnDeleteClickListener {
        fun onDeleteClick(item: HomeItem)
    }

    interface OnCollectionClickListener {
        fun onCollectionClick(collection: CollectionEntity, position: Int)
    }

    private var listener: OnItemClickListener? = null
    private var deleteClickListener: OnDeleteClickListener? = null
    private var collectionListener: OnCollectionClickListener? = null
    private var swipedPosition: Int = -1
    private var audiobooks: MutableList<HomeItem> = ArrayList()
    private var collections: MutableList<CollectionEntity> = ArrayList()
    private var viewType: ViewType = ViewType.MIXED
    private var useListLayout: Boolean = false
    private var showProgress: Boolean = false
    // collectionId -> completion percent (0..100), precomputed by the ViewModel.
    private var collectionProgress: Map<Long, Int> = emptyMap()

    private val adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var diffJob: Job? = null

    enum class ViewType {
        MIXED, BOOKS_ONLY, COLLECTIONS_ONLY
    }

    fun setCollectionProgress(progress: Map<Long, Int>) {
        if (collectionProgress == progress) return
        collectionProgress = progress
        if (viewType != ViewType.BOOKS_ONLY && collections.isNotEmpty()) {
            notifyItemRangeChanged(0, collections.size, PAYLOAD_COLLECTION_PROGRESS)
        }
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

    fun setUseListLayout(useList: Boolean) {
        if (this.useListLayout != useList) {
            this.useListLayout = useList
            notifyDataSetChanged()
        }
    }

    fun setSwipedPosition(position: Int) {
        val oldPos = swipedPosition
        if (oldPos == position) return
        swipedPosition = position
        if (oldPos != -1) notifyItemChanged(oldPos, PAYLOAD_SWIPE)
        if (swipedPosition != -1) notifyItemChanged(swipedPosition, PAYLOAD_SWIPE)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
        } else {
            var handled = false
            if (payloads.contains(PAYLOAD_SWIPE)) {
                holder.applySwipeState(position == swipedPosition, animate = true)
                handled = true
            }
            if (payloads.contains(PAYLOAD_PROGRESS)) {
                val bookPosition = when (viewType) {
                    ViewType.MIXED -> position - collections.size
                    ViewType.BOOKS_ONLY -> position
                    else -> -1
                }
                if (bookPosition in audiobooks.indices) {
                    holder.updateProgressOnly(audiobooks[bookPosition])
                    handled = true
                }
            }
            if (payloads.contains(PAYLOAD_COLLECTION_PROGRESS)) {
                if (position in collections.indices) {
                    holder.updateCollectionProgressOnly(collections[position])
                    handled = true
                }
            }
            if (!handled) {
                onBindViewHolder(holder, position)
            }
        }
    }

    fun getSwipedPosition() = swipedPosition

    fun addOnClickListener(listener: OnItemClickListener?) {
        this.listener = listener
    }

    fun addOnDeleteClickListener(listener: OnDeleteClickListener?) {
        this.deleteClickListener = listener
    }

    fun addOnCollectionClickListener(listener: OnCollectionClickListener?) {
        this.collectionListener = listener
    }

    fun addAudioBook(item: HomeItem) {
        audiobooks.add(item)
        if (viewType != ViewType.COLLECTIONS_ONLY) {
            val offset = if (viewType == ViewType.MIXED) collections.size else 0
            notifyItemInserted(offset + audiobooks.size - 1)
        }
    }
    
    fun setAudioBooks(items: List<HomeItem>, sync: Boolean = false) {
        val oldItems = ArrayList(this.audiobooks)
        diffJob?.cancel()
        val newItems = ArrayList(items)

        fun applyDiff(diffResult: DiffUtil.DiffResult) {
            audiobooks.clear()
            audiobooks.addAll(newItems)
            if (viewType == ViewType.COLLECTIONS_ONLY) return
            val offset = if (viewType == ViewType.MIXED) collections.size else 0
            diffResult.dispatchUpdatesTo(object : androidx.recyclerview.widget.ListUpdateCallback {
                override fun onInserted(position: Int, count: Int) = notifyItemRangeInserted(position + offset, count)
                override fun onRemoved(position: Int, count: Int) = notifyItemRangeRemoved(position + offset, count)
                override fun onMoved(fromPosition: Int, toPosition: Int) = notifyItemMoved(fromPosition + offset, toPosition + offset)
                override fun onChanged(position: Int, count: Int, payload: Any?) = notifyItemRangeChanged(position + offset, count, payload)
            })
        }

        if (sync) {
            applyDiff(DiffUtil.calculateDiff(AudioBookDiffCallback(oldItems, newItems)))
        } else {
            diffJob = adapterScope.launch {
                val diffResult = withContext(Dispatchers.Default) {
                    DiffUtil.calculateDiff(AudioBookDiffCallback(oldItems, newItems))
                }
                applyDiff(diffResult)
            }
        }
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
            R.layout.audio_item
        }
        val view = LayoutInflater.from(parent.context).inflate(layoutId, parent, false)
        return ViewHolder(view, viewType)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        when (getItemViewType(position)) {
            VIEW_TYPE_COLLECTION -> {
                val collection = collections[position]
                holder.applySwipeState(false, animate = false)
                holder.bindCollection(collection, defaultImage)
            }
            else -> {
                val bookPosition = when (viewType) {
                    ViewType.MIXED -> position - collections.size
                    ViewType.BOOKS_ONLY -> position
                    else -> 0
                }
                if (bookPosition in audiobooks.indices) {
                    val book = audiobooks[bookPosition]
                    val isSwiped = position == swipedPosition
                    holder.bindBook(book, defaultImage, showProgress, isSwiped)
                }
            }
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        holder.cancelSwipeAnimation()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        adapterScope.cancel()
    }

    fun getAudioBookAt(position: Int): HomeItem? {
        val bookPosition = if (viewType == ViewType.MIXED) position - collections.size else position
        if (bookPosition in audiobooks.indices) {
            return audiobooks[bookPosition]
        }
        return null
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
        const val PAYLOAD_SWIPE = "SWIPE_STATE_CHANGED"
        const val PAYLOAD_PROGRESS = "PROGRESS_CHANGED"
        const val PAYLOAD_COLLECTION_PROGRESS = "COLLECTION_PROGRESS_CHANGED"
        private const val SWIPE_ANIM_DURATION = 200L
        private val ioExecutor = Executors.newFixedThreadPool(4)

        private val bitmapCache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
            (Runtime.getRuntime().maxMemory() / 8L).coerceAtMost(64L * 1024 * 1024).toInt()
        ) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }

        private fun calculateInSampleSize(width: Int, height: Int, targetSize: Int): Int {
            var inSampleSize = 1
            if (height > targetSize || width > targetSize) {
                val halfH = height / 2
                val halfW = width / 2
                while (halfH / inSampleSize >= targetSize && halfW / inSampleSize >= targetSize) {
                    inSampleSize *= 2
                }
            }
            return inSampleSize
        }

        fun decodeSampledBitmapFromBytes(data: ByteArray, targetSize: Int = 256): Bitmap? {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            opts.inSampleSize = calculateInSampleSize(opts.outWidth, opts.outHeight, targetSize)
            opts.inJustDecodeBounds = false
            return BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        }

        fun getCached(key: String): Bitmap? = bitmapCache.get(key)
        fun putCached(key: String, bitmap: Bitmap) { bitmapCache.put(key, bitmap) }

        fun decodeSampledBitmapFromFile(file: File, targetSize: Int = 256): Bitmap? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                        val w = info.size.width
                        val h = info.size.height
                        val scale = targetSize.toFloat() / maxOf(w, h).coerceAtLeast(1)
                        if (scale < 1f) {
                            decoder.setTargetSize(
                                (w * scale).toInt().coerceAtLeast(1),
                                (h * scale).toInt().coerceAtLeast(1)
                            )
                        }
                    }
                } catch (e: Exception) { null }
            } else {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, opts)
                opts.inSampleSize = calculateInSampleSize(opts.outWidth, opts.outHeight, targetSize)
                opts.inJustDecodeBounds = false
                try { BitmapFactory.decodeFile(file.absolutePath, opts) } catch (e: Exception) { null }
            }
        }
    }

    inner class ViewHolder(itemView: View, val itemType: Int): RecyclerView.ViewHolder(itemView) {
        var bookImage: ImageView = itemView.findViewById(R.id.audioImg)
        var bookTitle: TextView = itemView.findViewById(R.id.audioTitle)
        var bookAuthor: TextView = itemView.findViewById(R.id.audioAuthor)
        var bookProgress: com.google.android.material.progressindicator.LinearProgressIndicator? = itemView.findViewById(R.id.bookProgress)
        var foregroundView: View = itemView.findViewById(R.id.foreground_view) ?: itemView
        var deleteBackground: View? = itemView.findViewById(R.id.delete_background)
        var collectionBookCount: TextView? = itemView.findViewById(R.id.collectionBookCount)
        var typeIcon: ImageView? = itemView.findViewById(R.id.typeIcon)
        var circularProgress: CircularProgressIndicator? = itemView.findViewById(R.id.itemCircularProgress)
        var checkIcon: ImageView? = itemView.findViewById(R.id.itemCheck)

        private val density = itemView.context.resources.displayMetrics.density
        private val swipeWidthPx = 80f * density
        private val openThreshold = swipeWidthPx / 2f
        private val touchSlop = ViewConfiguration.get(itemView.context).scaledTouchSlop

        private var downX = 0f
        private var downY = 0f
        private var startTranslation = 0f
        private var isDragging = false

        init {
            if (deleteBackground != null) {
                foregroundView.setOnTouchListener { v, event -> handleForegroundTouch(v, event) }
            }
            
            foregroundView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                
                val book = getAudioBookAt(pos)
                val collection = when (this@AudioRecyclerAdapter.viewType) {
                    ViewType.MIXED -> if (pos < collections.size) collections[pos] else null
                    ViewType.COLLECTIONS_ONLY -> if (pos in collections.indices) collections[pos] else null
                    else -> null
                }
                
                when {
                    pos == swipedPosition -> setSwipedPosition(-1)
                    swipedPosition != -1 -> setSwipedPosition(-1)
                    book != null -> listener?.onItemClick(book)
                    collection != null -> collectionListener?.onCollectionClick(collection, pos)
                }
            }
            
            deleteBackground?.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION && pos == swipedPosition) {
                    getAudioBookAt(pos)?.let { deleteClickListener?.onDeleteClick(it) }
                }
            }
        }

        fun cancelSwipeAnimation() {
            foregroundView.animate().cancel()
        }

        fun applySwipeState(isSwiped: Boolean, animate: Boolean) {
            if (isDragging) return
            if (deleteBackground == null) return
            
            foregroundView.animate().cancel()
            val target = if (isSwiped) -swipeWidthPx else 0f
            deleteBackground?.isClickable = isSwiped
            deleteBackground?.isFocusable = isSwiped
            
            if (animate && foregroundView.translationX != target) {
                if (isSwiped) deleteBackground?.visibility = View.VISIBLE
                foregroundView.animate()
                    .translationX(target)
                    .setDuration(SWIPE_ANIM_DURATION)
                    .withEndAction {
                        if (!isSwiped) deleteBackground?.visibility = View.INVISIBLE
                    }
                    .start()
            } else {
                foregroundView.translationX = target
                deleteBackground?.visibility = if (isSwiped) View.VISIBLE else View.INVISIBLE
            }
        }

        private fun handleForegroundTouch(v: View, event: MotionEvent): Boolean {
            if (deleteBackground == null) return false
            
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startTranslation = foregroundView.translationX
                    isDragging = false
                    foregroundView.animate().cancel()
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY

                    if (!isDragging && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        isDragging = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        val cancel = MotionEvent.obtain(event).also { it.action = MotionEvent.ACTION_CANCEL }
                        v.onTouchEvent(cancel)
                        cancel.recycle()
                    }

                    if (isDragging) {
                        val newTx = (startTranslation + dx).coerceIn(-swipeWidthPx, 0f)
                        foregroundView.translationX = newTx
                        if (newTx < 0f && deleteBackground?.visibility != View.VISIBLE) {
                            deleteBackground?.visibility = View.VISIBLE
                        }
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) return false
                    isDragging = false
                    settleDrag()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        isDragging = false
                        settleDrag()
                    }
                    return false
                }
            }
            return false
        }

        private fun settleDrag() {
            val pos = bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return
            val shouldBeSwiped = foregroundView.translationX <= -openThreshold
            val oldSwiped = swipedPosition
            swipedPosition = when {
                shouldBeSwiped -> pos
                oldSwiped == pos -> -1
                else -> oldSwiped
            }
            applySwipeState(shouldBeSwiped, animate = true)
            if (oldSwiped != -1 && oldSwiped != pos && shouldBeSwiped) {
                notifyItemChanged(oldSwiped, PAYLOAD_SWIPE)
            }
        }

        // Shows a check mark when essentially complete (>99%), the ring when partially done,
        // and nothing when there is no progress at all.
        private fun applyProgressIndicator(pv: Int) {
            when {
                pv > 99 -> {
                    circularProgress?.visibility = View.GONE
                    checkIcon?.visibility = View.VISIBLE
                }
                pv > 0 -> {
                    checkIcon?.visibility = View.GONE
                    circularProgress?.setProgressCompat(pv, false)
                    circularProgress?.visibility = View.VISIBLE
                }
                else -> {
                    checkIcon?.visibility = View.GONE
                    circularProgress?.visibility = View.GONE
                }
            }
        }

        fun bindBook(item: HomeItem, defaultImage: Int, showProgress: Boolean = false, isSwiped: Boolean = false) {
            bookAuthor.text = item.author
            bookTitle.text = item.name

            applySwipeState(isSwiped, animate = false)

            val pv = if (item.isFinished) {
                100
            } else {
                when (item) {
                    is HomeItem.AudioBookItem -> {
                        val totalDuration = item.book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                        val totalElapsed = item.book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                        if (totalDuration > 0) ((totalElapsed / totalDuration) * 100).toInt() else 0
                    }
                    is HomeItem.EbookItem -> (item.ebook.progressPercent * 100).toInt()
                }
            }
            applyProgressIndicator(pv)

            when (item) {
                is HomeItem.AudioBookItem -> {
                    typeIcon?.setImageResource(R.drawable.ic_audiobooks)
                    bookImage.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    bindAudioBook(item.book, defaultImage, showProgress)
                }
                is HomeItem.EbookItem -> {
                    typeIcon?.setImageResource(R.drawable.ic_book)
                    bookImage.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    bindEbook(item.ebook, defaultImage, showProgress)
                }
            }
        }

        private fun bindAudioBook(book: AudioBook, defaultImage: Int, showProgress: Boolean) {
            val previousBook = itemView.tag as? AudioBook
            itemView.tag = book

            // Clear the image when switching to a different book; do NOT show the default
            // placeholder here — it will only be set below if the image is truly absent.
            if (previousBook?.audioBookId != book.audioBookId) {
                bookImage.setImageDrawable(null)
            }

            if (showProgress) {
                bookProgress?.visibility = View.VISIBLE
                val totalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                val totalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                bookProgress?.progress = if (totalDuration > 0) ((totalElapsed / totalDuration) * 100).toInt() else 0
            } else {
                bookProgress?.visibility = View.GONE
            }

            val shouldLoadArt = previousBook == null ||
                               previousBook.audioBookId != book.audioBookId ||
                               previousBook.albumArtURL != book.albumArtURL ||
                               (previousBook.albumArt == null && book.albumArt != null)

            if (!shouldLoadArt) return

            val cacheKey = "book_${book.audioBookId}"
            bitmapCache.get(cacheKey)?.let {
                bookImage.setImageBitmap(it)
                return
            }

            if (book.albumArt != null && book.albumArt!!.isNotEmpty()) {
                val artData = book.albumArt
                ioExecutor.execute {
                    val bitmap = decodeSampledBitmapFromBytes(artData!!)
                    if (bitmap != null) bitmapCache.put(cacheKey, bitmap)
                    (itemView.context as? android.app.Activity)?.runOnUiThread {
                        if ((itemView.tag as? AudioBook)?.audioBookId == book.audioBookId) {
                            if (bitmap != null) bookImage.setImageBitmap(bitmap)
                            else bookImage.setImageResource(defaultImage)
                        }
                    }
                }
            } else if (book.albumArtURL.isNotEmpty()) {
                val filePath = book.albumArtURL
                ioExecutor.execute {
                    val file = File(filePath)
                    val bitmap = if (file.exists()) decodeSampledBitmapFromFile(file) else null
                    if (bitmap != null) {
                        bitmapCache.put(cacheKey, bitmap)
                        (itemView.context as? android.app.Activity)?.runOnUiThread {
                            if ((itemView.tag as? AudioBook)?.audioBookId == book.audioBookId) {
                                bookImage.setImageBitmap(bitmap)
                            }
                        }
                    } else {
                        fetchFromWeb(book)
                    }
                }
            } else {
                // No artwork data at all — image is genuinely missing
                bookImage.setImageResource(defaultImage)
            }
        }

        private fun bindEbook(ebook: com.krossreg.frostbooksplayer.core.db.EbookEntity, defaultImage: Int, showProgress: Boolean) {
            val previousEbook = itemView.tag as? com.krossreg.frostbooksplayer.core.db.EbookEntity
            itemView.tag = ebook

            if (previousEbook?.id != ebook.id) {
                bookImage.setImageDrawable(null)
            }

            if (showProgress) {
                bookProgress?.visibility = View.VISIBLE
                bookProgress?.progress = (ebook.progressPercent * 100).toInt()
            } else {
                bookProgress?.visibility = View.GONE
            }

            if (previousEbook != null && previousEbook.id == ebook.id && previousEbook.coverPath == ebook.coverPath) {
                return
            }

            if (ebook.coverPath.isEmpty()) {
                bookImage.setImageResource(defaultImage)
                return
            }

            val cacheKey = "ebook_${ebook.id}"
            bitmapCache.get(cacheKey)?.let {
                bookImage.setImageBitmap(it)
                return
            }

            val filePath = ebook.coverPath
            ioExecutor.execute {
                val file = File(filePath)
                val bitmap = if (file.exists()) decodeSampledBitmapFromFile(file) else null
                if (bitmap != null) bitmapCache.put(cacheKey, bitmap)
                (itemView.context as? android.app.Activity)?.runOnUiThread {
                    if ((itemView.tag as? com.krossreg.frostbooksplayer.core.db.EbookEntity)?.id == ebook.id) {
                        if (bitmap != null) bookImage.setImageBitmap(bitmap)
                        else bookImage.setImageResource(defaultImage)
                    }
                }
            }
        }

        private fun fetchFromWeb(book: AudioBook) {
            val context = itemView.context.applicationContext
            val query = "${book.name} ${book.author}"
            val cacheKey = "book_${book.audioBookId}"
            ioExecutor.execute {
                val coverApi = com.krossreg.frostbooksplayer.core.CoverApi(context)
                val artData = coverApi.getImageBytes(query, false)
                val bitmap = if (artData != null) decodeSampledBitmapFromBytes(artData) else null
                if (bitmap != null) {
                    bitmapCache.put(cacheKey, bitmap)
                    repository?.let { repo ->
                        CoroutineScope(Dispatchers.IO).launch {
                            try {
                                repo.updateBookImage(book.audioBookId, artData!!, "")
                            } catch (e: Exception) {
                                Log.e("AudioRecyclerAdapter", "Error saving cover to DB", e)
                            }
                        }
                    }
                }
                (itemView.context as? android.app.Activity)?.runOnUiThread {
                    if (itemView.tag == book) {
                        if (bitmap != null) bookImage.setImageBitmap(bitmap)
                        else bookImage.setImageResource(defaultImage)
                    }
                }
            }
        }

        fun updateCollectionProgressOnly(collection: CollectionEntity) {
            applyProgressIndicator(collectionProgress[collection.id] ?: 0)
        }

        fun bindCollection(collection: CollectionEntity, defaultImage: Int) {
            bookTitle.text = collection.name
            bookAuthor.text = "${collection.bookCount} books"
            bookProgress?.visibility = View.GONE
            typeIcon?.visibility = View.GONE

            updateCollectionProgressOnly(collection)

            applySwipeState(false, animate = false)
            
            val previousPath = (itemView.tag as? CollectionEntity)?.path
            itemView.tag = collection
            
            if (previousPath != collection.path) {
                bookImage.setImageDrawable(null)
            }

            if (collection.path.startsWith("author://")) {
                val authorName = collection.name
                val context = itemView.context.applicationContext
                val cacheKey = "author_${authorName}"

                bitmapCache.get(cacheKey)?.let {
                    bookImage.setImageBitmap(it)
                    return
                }

                ioExecutor.execute {
                    val coverApi = com.krossreg.frostbooksplayer.core.CoverApi(context)
                    val artData = coverApi.getImageBytes(authorName, true)
                    val bitmap = if (artData != null) decodeSampledBitmapFromBytes(artData) else null
                    if (bitmap != null) bitmapCache.put(cacheKey, bitmap)
                    (itemView.context as? android.app.Activity)?.runOnUiThread {
                        if ((itemView.tag as? CollectionEntity)?.path == collection.path) {
                            if (bitmap != null) bookImage.setImageBitmap(bitmap)
                            else bookImage.setImageResource(defaultImage)
                        }
                    }
                }
            } else if (collection.coverArt != null && collection.coverArt.isNotEmpty()) {
                val coverData = collection.coverArt
                val cacheKey = "collection_${collection.path}"
                bitmapCache.get(cacheKey)?.let {
                    bookImage.setImageBitmap(it)
                    return
                }
                ioExecutor.execute {
                    val bitmap = decodeSampledBitmapFromBytes(coverData)
                    if (bitmap != null) bitmapCache.put(cacheKey, bitmap)
                    (itemView.context as? android.app.Activity)?.runOnUiThread {
                        if ((itemView.tag as? CollectionEntity)?.path == collection.path) {
                            if (bitmap != null) bookImage.setImageBitmap(bitmap)
                            else bookImage.setImageResource(defaultImage)
                        }
                    }
                }
            } else {
                bookImage.setImageResource(defaultImage)
            }

        // OnClickListener is now in init
        }

        fun updateProgressOnly(item: HomeItem) {
            val progressValue = if (item.isFinished) 100 else when (item) {
                is HomeItem.AudioBookItem -> {
                    val book = item.book
                    val totalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                    val totalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                    if (totalDuration > 0) ((totalElapsed / totalDuration) * 100).toInt() else 0
                }
                is HomeItem.EbookItem -> (item.ebook.progressPercent * 100).toInt()
            }
            applyProgressIndicator(progressValue)

            when (item) {
                is HomeItem.AudioBookItem -> {
                    val book = item.book
                    bookProgress?.visibility = View.VISIBLE
                    val totalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                    val totalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                    bookProgress?.progress = if (totalDuration > 0) ((totalElapsed / totalDuration) * 100).toInt() else 0
                }
                is HomeItem.EbookItem -> {
                    bookProgress?.visibility = View.VISIBLE
                    bookProgress?.progress = (item.ebook.progressPercent * 100).toInt()
                }
            }
        }

    }
}

class AudioBookDiffCallback(
    private val oldList: List<HomeItem>,
    private val newList: List<HomeItem>
) : DiffUtil.Callback() {
    
    override fun getOldListSize(): Int = oldList.size
    
    override fun getNewListSize(): Int = newList.size
    
    override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
        return oldList[oldItemPosition].id == newList[newItemPosition].id
    }
    
    override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
        return oldList[oldItemPosition] == newList[newItemPosition]
    }

    override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? {
        val oldItem = oldList[oldItemPosition]
        val newItem = newList[newItemPosition]

        if (oldItem is HomeItem.AudioBookItem && newItem is HomeItem.AudioBookItem) {
            val oldBook = oldItem.book
            val newBook = newItem.book
            if (oldBook.audioBookId == newBook.audioBookId &&
                oldBook.name == newBook.name &&
                oldBook.author == newBook.author &&
                oldBook.albumArtURL == newBook.albumArtURL) {
                return AudioRecyclerAdapter.PAYLOAD_PROGRESS
            }
        } else if (oldItem is HomeItem.EbookItem && newItem is HomeItem.EbookItem) {
            val oldEbook = oldItem.ebook
            val newEbook = newItem.ebook
            if (oldEbook.id == newEbook.id &&
                oldEbook.name == newEbook.name &&
                oldEbook.coverPath == newEbook.coverPath) {
                return AudioRecyclerAdapter.PAYLOAD_PROGRESS
            }
        }

        return super.getChangePayload(oldItemPosition, newItemPosition)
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
