package com.krossreg.frostbooksplayer.ui.adapters

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import androidx.constraintlayout.widget.ConstraintLayout
import com.krossreg.frostbooksplayer.ui.ShelfCoverSize
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.CoverApi
import com.krossreg.frostbooksplayer.core.CoverRef
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import com.krossreg.frostbooksplayer.core.db.RemoteDownloadState
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.utils.ImageUtils
import com.krossreg.frostbooksplayer.utils.SquareCoverArt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayList
import java.util.concurrent.Executors
import kotlin.math.abs


class AudioRecyclerAdapter(private val repository: AudioRepository? = null) : RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>() {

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

    interface OnItemLongClickListener {
        fun onItemLongClick(item: HomeItem, anchor: View)
    }

    private var listener: OnItemClickListener? = null
    private var deleteClickListener: OnDeleteClickListener? = null
    private var collectionListener: OnCollectionClickListener? = null
    private var longClickListener: OnItemLongClickListener? = null
    private var swipedPosition: Int = -1
    private var audiobooks: MutableList<HomeItem> = ArrayList()
    private var collections: MutableList<CollectionEntity> = ArrayList()
    private var viewType: ViewType = ViewType.MIXED
    private var useListLayout: Boolean = false
    private var coverSizePercent = ShelfCoverSize.DEFAULT_PERCENT
    private var showProgress: Boolean = false
    // collectionId -> completion percent (0..100), precomputed by the ViewModel.
    private var collectionProgress: Map<Long, Int> = emptyMap()
    // collectionId -> up to 4 book covers, precomputed by the ViewModel (for the grid style).
    private var collectionGridCovers: Map<Long, List<CoverRef>> = emptyMap()
    // Author tiles always use portraits; this preference applies to real collections.
    private var useGridCovers: Boolean = true
    private var authorPortraitNeededListener: ((String) -> Unit)? = null

    // Selection mode state
    private var isSelectionMode: Boolean = false
    private var selectedBookIds: Set<Long> = emptySet()
    private var onSelectionToggleListener: ((HomeItem, Boolean) -> Unit)? = null

    private val adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var diffJob: Job? = null

    enum class ViewType {
        MIXED, BOOKS_ONLY, COLLECTIONS_ONLY
    }

    fun setCollectionProgress(progress: Map<Long, Int>) {
        if (collectionProgress == progress) return
        collectionProgress = progress
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_COLLECTION_PROGRESS)
        }
    }

    /** Precomputed covers per collection id, used to render the grid style. */
    fun setCollectionGridCovers(covers: Map<Long, List<CoverRef>>) {
        // CoverRef equality is content-stable, so identical covers re-fetched from Room
        // compare equal and don't trigger needless rebinds.
        if (collectionGridCovers == covers) return
        collectionGridCovers = covers
        rebindCollections()
    }

    fun setSelectionMode(enabled: Boolean, selectedIds: Set<Long>) {
        if (this.isSelectionMode == enabled && this.selectedBookIds == selectedIds) return
        this.isSelectionMode = enabled
        this.selectedBookIds = selectedIds
        notifyDataSetChanged()
    }

    fun setOnSelectionToggleListener(listener: (HomeItem, Boolean) -> Unit) {
        this.onSelectionToggleListener = listener
    }

    fun setOnAuthorPortraitNeededListener(listener: (String) -> Unit) {
        authorPortraitNeededListener = listener
    }

    /** Choose between a single cover (false) and a cover grid (true) for collection tiles. */
    fun setCoverStyle(grid: Boolean) {
        if (useGridCovers == grid) return
        useGridCovers = grid
        rebindCollections()
    }

    private fun rebindCollections() {
        // COLLECTIONS_ONLY keeps its rows in `collections`, so `audiobooks.size` is zero.
        // This is especially important at startup: collection entities arrive before the
        // asynchronously derived cover map, and the already-visible holders must be rebound.
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_COLLECTION_COVERS)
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

    fun setCoverSize(percent: Int) {
        if (coverSizePercent == percent) return
        coverSizePercent = percent
        if (useListLayout) notifyItemRangeChanged(0, itemCount)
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
            val itemType = getItemViewType(position)
            var handled = false
            if (payloads.contains(PAYLOAD_SWIPE)) {
                holder.applySwipeState(position == swipedPosition, animate = true)
                handled = true
            }
            if (payloads.contains(PAYLOAD_PROGRESS) && itemType == VIEW_TYPE_BOOK) {
                audiobooks.getOrNull(position)?.let {
                    holder.updateProgressOnly(it)
                    handled = true
                }
            }
            if (payloads.contains(PAYLOAD_COLLECTION_PROGRESS)) {
                if (itemType == VIEW_TYPE_COLLECTION) {
                    collectionForPosition(position)?.let {
                        holder.updateCollectionProgressOnly(it)
                    }
                }
                handled = true
            }
            if (payloads.contains(PAYLOAD_COLLECTION_COVERS)) {
                if (itemType == VIEW_TYPE_COLLECTION) {
                    collectionForPosition(position)?.let { collection ->
                        holder.applySwipeState(false, animate = false)
                        holder.bindCollection(collection, defaultImage)
                    }
                }
                // Book rows can ignore a collection-cover update without a full rebind.
                handled = true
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

    fun addOnLongClickListener(listener: OnItemLongClickListener?) {
        this.longClickListener = listener
    }

    fun addAudioBook(item: HomeItem) {
        audiobooks.add(item)
        notifyItemInserted(audiobooks.size - 1)
    }
    
    fun setAudioBooks(items: List<HomeItem>, sync: Boolean = false) {
        val oldItems = ArrayList(this.audiobooks)
        diffJob?.cancel()
        val newItems = ArrayList(items)

        fun applyDiff(diffResult: DiffUtil.DiffResult) {
            audiobooks.clear()
            audiobooks.addAll(newItems)
            diffResult.dispatchUpdatesTo(this@AudioRecyclerAdapter)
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

    fun setCollections(newCollections: List<CollectionEntity>, sync: Boolean = false) {
        if (viewType == ViewType.BOOKS_ONLY) return
        val oldCollections = ArrayList(this.collections)
        diffJob?.cancel()
        fun applyDiff(diffResult: DiffUtil.DiffResult) {
            collections.clear()
            collections.addAll(newCollections)
            diffResult.dispatchUpdatesTo(this@AudioRecyclerAdapter)
        }

        if (sync) {
            applyDiff(DiffUtil.calculateDiff(CollectionDiffCallback(oldCollections, newCollections)))
        } else {
            diffJob = adapterScope.launch {
                val diffResult = withContext(Dispatchers.Default) {
                    DiffUtil.calculateDiff(CollectionDiffCallback(oldCollections, newCollections))
                }
                applyDiff(diffResult)
            }
        }
    }
    
    override fun getItemViewType(position: Int): Int {
        val item = audiobooks.getOrNull(position)
        return when {
            viewType == ViewType.BOOKS_ONLY -> VIEW_TYPE_BOOK
            viewType == ViewType.COLLECTIONS_ONLY -> VIEW_TYPE_COLLECTION
            item is HomeItem.CollectionItem -> VIEW_TYPE_COLLECTION
            else -> VIEW_TYPE_BOOK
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
        if (useListLayout) ShelfCoverSize.apply(holder.bookImage, coverSizePercent)
        when (getItemViewType(position)) {
            VIEW_TYPE_COLLECTION -> {
                val collection = collectionForPosition(position) ?: return
                holder.applySwipeState(false, animate = false)
                holder.bindCollection(collection, defaultImage)
            }
            else -> {
                val item = audiobooks.getOrNull(position) ?: return
                val isSwiped = position == swipedPosition
                holder.bindBook(item, defaultImage, showProgress, isSwiped)
            }
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        holder.cancelSwipeAnimation()
        holder.invalidateCoverRequests()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        adapterScope.cancel()
    }

    fun getAudioBookAt(position: Int): HomeItem? {
        if (viewType == ViewType.COLLECTIONS_ONLY) return null
        val item = audiobooks.getOrNull(position)
        return if (item is HomeItem.CollectionItem) null else item
    }

    private fun collectionForPosition(position: Int): CollectionEntity? {
        return when (viewType) {
            ViewType.COLLECTIONS_ONLY -> collections.getOrNull(position)
            ViewType.MIXED -> (audiobooks.getOrNull(position) as? HomeItem.CollectionItem)?.collection
            else -> null
        }
    }

    override fun getItemCount(): Int {
        return when (viewType) {
            ViewType.MIXED -> audiobooks.size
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
        const val PAYLOAD_COLLECTION_COVERS = "COLLECTION_COVERS_CHANGED"
        private const val SWIPE_ANIM_DURATION = 200L
        private val ioExecutor = Executors.newFixedThreadPool(4)
        // Post UI updates here rather than relying on the view's Context being an Activity.
        // Under Hilt @AndroidEntryPoint a Fragment's Context is a FragmentContextWrapper
        // (not an Activity), so `context as? Activity` is null and the update would be dropped.
        private val mainHandler = Handler(Looper.getMainLooper())

        private val bitmapCache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
            (Runtime.getRuntime().maxMemory() / 8L).coerceAtMost(64L * 1024 * 1024).toInt()
        ) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }

        fun decodeSampledBitmapFromBytes(data: ByteArray, targetSize: Int = 256): Bitmap? {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            opts.inSampleSize = ImageUtils.calculateInSampleSize(opts, targetSize, targetSize)
            opts.inJustDecodeBounds = false
            return BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        }

        fun getCached(key: String): Bitmap? = bitmapCache.get(key)
        fun putCached(key: String, bitmap: Bitmap) { bitmapCache.put(key, bitmap) }
        fun invalidateBookCover(audioBookId: Long) { bitmapCache.remove("book_$audioBookId") }

        /**
         * Decode a cover from inline bytes or its on-disk file. Pass [softwareOnly] = true
         * when the result will be drawn onto a software Canvas (the grid): ImageDecoder
         * otherwise returns a HARDWARE bitmap, which can't be drawn in software mode.
         */
        fun decodeCover(ref: CoverRef, softwareOnly: Boolean = false): Bitmap? = when (ref) {
            is CoverRef.Bytes -> decodeSampledBitmapFromBytes(ref.data) // BitmapFactory -> software bitmap
            is CoverRef.Path -> File(ref.path).takeIf { it.exists() }
                ?.let { decodeSampledBitmapFromFile(it, softwareOnly = softwareOnly) }
        }

        /**
         * Compose a collection/author tile from its book covers:
         *  - 1 cover      -> the cover itself
         *  - 2 or 3 covers -> 2-up (side by side)
         *  - 4+ covers    -> 2x2 grid
         * Each cell is center-cropped so portrait covers fill it without distortion.
         */
        fun composeCoverGrid(covers: List<Bitmap>, size: Int = 256): Bitmap? {
            if (covers.isEmpty()) return null
            if (covers.size == 1) return covers[0]

            val (cols, rows, use) = when {
                covers.size >= 4 -> Triple(2, 2, covers.take(4))
                else -> Triple(2, 1, covers.take(2))
            }

            val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            canvas.drawColor(Color.BLACK)
            val cellW = size / cols
            val cellH = size / rows
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            use.forEachIndexed { i, bmp ->
                val col = i % cols
                val row = i / cols
                val dst = Rect(col * cellW, row * cellH, (col + 1) * cellW, (row + 1) * cellH)
                drawCenterCrop(canvas, bmp, dst, paint)
            }
            return result
        }

        private fun drawCenterCrop(canvas: Canvas, bmp: Bitmap, dst: Rect, paint: Paint) {
            val srcW = bmp.width
            val srcH = bmp.height
            if (srcW <= 0 || srcH <= 0) return
            val dstRatio = dst.width().toFloat() / dst.height()
            val srcRatio = srcW.toFloat() / srcH
            val src = if (srcRatio > dstRatio) {
                // Source is wider than the cell: crop the sides.
                val newW = (srcH * dstRatio).toInt().coerceIn(1, srcW)
                val x = (srcW - newW) / 2
                Rect(x, 0, x + newW, srcH)
            } else {
                // Source is taller than the cell: crop top/bottom.
                val newH = (srcW / dstRatio).toInt().coerceIn(1, srcH)
                val y = (srcH - newH) / 2
                Rect(0, y, srcW, y + newH)
            }
            canvas.drawBitmap(bmp, src, dst, paint)
        }

        fun decodeSampledBitmapFromFile(file: File, targetSize: Int = 256, softwareOnly: Boolean = false): Bitmap? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                        // Software allocation is required when the bitmap will be composited
                        // onto a software Canvas (e.g. the cover grid).
                        if (softwareOnly) decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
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
                ImageUtils.decodeSampledBitmapFromFile(file.absolutePath, targetSize, targetSize)
            }
        }

        // ── Persistent disk cache for composed grid tiles ────────────────────────
        // Composing a grid (decode N covers + canvas draw) is wasteful to repeat across
        // app restarts or after the in-memory LruCache evicts. We persist each composed
        // grid as a PNG keyed by collection path + a content signature, so a tile is
        // created exactly once until its underlying covers change.
        const val GRID_CACHE_DIR = "grid_covers"

        private fun gridCacheDir(context: Context): File =
            File(context.cacheDir, GRID_CACHE_DIR).apply { if (!exists()) mkdirs() }

        // Path-stable prefix (one logical file per collection); the content signature is
        // appended so a covers change writes a new file and old ones are pruned on write.
        private fun gridFilePrefix(pathKey: String): String {
            val safe = pathKey.replace(Regex("[^A-Za-z0-9]"), "_").take(60)
            return safe + "_" + Integer.toHexString(pathKey.hashCode()) + "__"
        }

        fun readGridFromDisk(context: Context, pathKey: String, contentSig: String): Bitmap? {
            return try {
                val file = File(gridCacheDir(context), gridFilePrefix(pathKey) + contentSig + ".png")
                if (file.exists()) ImageUtils.decodeSampledBitmapFromFile(file.absolutePath, 512, 512) else null
            } catch (e: Exception) {
                null
            }
        }

        fun writeGridToDisk(context: Context, pathKey: String, contentSig: String, bitmap: Bitmap) {
            try {
                val dir = gridCacheDir(context)
                val prefix = gridFilePrefix(pathKey)
                // Drop any stale versions for this collection before writing the current one.
                dir.listFiles { _, name -> name.startsWith(prefix) }?.forEach { it.delete() }
                FileOutputStream(File(dir, prefix + contentSig + ".png")).use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            } catch (e: Exception) {
                Log.e("AudioRecyclerAdapter", "Failed to cache grid cover", e)
            }
        }
    }

    inner class ViewHolder(itemView: View, val itemType: Int): RecyclerView.ViewHolder(itemView) {

        /**
         * Bumped whenever this holder is re-bound or recycled, so work queued for the row it used
         * to show can be abandoned. Nothing cancelled in-flight decodes before: a fling decoded
         * every row it passed, and each miss also fired a cover lookup over the network. The
         * existing view-tag check only stopped the *result* being applied, after the cost was
         * already paid. Written from the main thread, read from the decode pool.
         */
        @Volatile private var coverGeneration = 0

        fun invalidateCoverRequests() { coverGeneration++ }

        /** Runs [work] on the shared decode pool unless this holder has moved on since. */
        private fun submitCoverWork(work: () -> Unit) {
            val token = coverGeneration
            ioExecutor.execute {
                if (coverGeneration != token) return@execute
                work()
            }
        }

        var bookImage: ImageView = itemView.findViewById(R.id.audioImg)
        var bookTitle: TextView = itemView.findViewById(R.id.audioTitle)
        var bookAuthor: TextView = itemView.findViewById(R.id.audioAuthor)
        var bookProgress: LinearProgressIndicator? = itemView.findViewById(R.id.bookProgress)
        var foregroundView: View = itemView.findViewById(R.id.foreground_view) ?: itemView
        var deleteBackground: View? = itemView.findViewById(R.id.delete_background)
        var typeIcon: ImageView? = itemView.findViewById(R.id.typeIcon)
        var sourceBadge: ImageView? = itemView.findViewById(R.id.sourceBadge)
        var circularProgress: CircularProgressIndicator? = itemView.findViewById(R.id.itemCircularProgress)
        var checkIcon: ImageView? = itemView.findViewById(R.id.itemCheck)

        private val density = itemView.context.resources.displayMetrics.density
        private val swipeWidthPx = 80f * density
        private val openThreshold = swipeWidthPx / 2f
        private val touchSlop = ViewConfiguration.get(itemView.context).scaledTouchSlop
        private val defaultCoverStartMarginPx = (35 * density).toInt()
        private val selectionCoverStartMarginPx = (72 * density).toInt()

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

                if (isSelectionMode) {
                    val item = audiobooks.getOrNull(pos) ?: return@setOnClickListener
                    if (item is HomeItem.AudioBookItem && item.book.collectionId == null) {
                        val isNowSelected = !selectedBookIds.contains(item.book.audioBookId)
                        onSelectionToggleListener?.invoke(item, isNowSelected)
                    }
                    return@setOnClickListener
                }

                when {
                    pos == swipedPosition -> setSwipedPosition(-1)
                    swipedPosition != -1 -> setSwipedPosition(-1)
                    getItemViewType(pos) == VIEW_TYPE_COLLECTION -> {
                        collectionForPosition(pos)?.let { collectionListener?.onCollectionClick(it, pos) }
                    }
                    else -> {
                        audiobooks.getOrNull(pos)?.let { listener?.onItemClick(it) }
                    }
                }
            }

            foregroundView.setOnLongClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                if (isSelectionMode) return@setOnLongClickListener false

                val item = audiobooks.getOrNull(pos) ?: return@setOnLongClickListener false
                if (swipedPosition != -1) setSwipedPosition(-1)
                longClickListener?.onItemLongClick(item, foregroundView)
                true
            }

            deleteBackground?.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION && pos == swipedPosition) {
                    val bookItem = getAudioBookAt(pos)
                    if (bookItem != null) {
                        deleteClickListener?.onDeleteClick(bookItem)
                    } else {
                        val collection = collectionForPosition(pos)
                        if (collection != null) {
                            deleteClickListener?.onDeleteClick(HomeItem.CollectionItem(collection, 0L))
                        }
                    }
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

        /**
         * The selection checkbox occupies the leading 48dp touch target. Move the cover past
         * that target while selecting so its left edge cannot obscure the checkbox.
         */
        private fun updateCoverStartMargin(selectionVisible: Boolean) {
            // Home uses the same adapter with audio_item, whose covers must retain their
            // grid-layout constraints. Only bookshelf_item contains this selection control.
            if (itemView.findViewById<CheckBox>(R.id.selection_check) == null) return
            val params = bookImage.layoutParams as? ConstraintLayout.LayoutParams ?: return
            val margin = if (selectionVisible) {
                selectionCoverStartMarginPx
            } else {
                defaultCoverStartMarginPx
            }
            if (params.marginStart != margin) {
                params.marginStart = margin
                bookImage.layoutParams = params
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
                    is HomeItem.CollectionItem -> 0
                }
            }
            applyProgressIndicator(pv)

            // Selection mode UI
            val selectionCheck = itemView.findViewById<CheckBox>(R.id.selection_check)
            val disabledOverlay = itemView.findViewById<View>(R.id.disabled_overlay)
            updateCoverStartMargin(isSelectionMode)
            if (isSelectionMode) {
                selectionCheck?.visibility = View.VISIBLE
                when (item) {
                    is HomeItem.AudioBookItem -> {
                        val alreadyInCollection = item.book.collectionId != null
                        selectionCheck?.isEnabled = !alreadyInCollection
                        selectionCheck?.isChecked = selectedBookIds.contains(item.book.audioBookId)
                        disabledOverlay?.visibility = if (alreadyInCollection) View.VISIBLE else View.GONE
                    }
                    else -> {
                        selectionCheck?.isEnabled = false
                        selectionCheck?.isChecked = false
                        disabledOverlay?.visibility = View.VISIBLE
                    }
                }
            } else {
                selectionCheck?.visibility = View.GONE
                disabledOverlay?.visibility = View.GONE
            }

            when (item) {
                is HomeItem.AudioBookItem -> {
                    bindRemoteBadge(item.book.origin, item.book.availability, item.book.downloadState)
                    typeIcon?.visibility = View.VISIBLE
                    typeIcon?.setImageResource(R.drawable.ic_audiobooks)
                    typeIcon?.setColorFilter(itemView.context.getColor(R.color.colorAccentGold))
                    typeIcon?.contentDescription = itemView.context.getString(R.string.media_type_audiobook)
                    bookImage.scaleType = ImageView.ScaleType.CENTER_CROP
                    bindAudioBook(item.book, defaultImage, showProgress)
                }
                is HomeItem.EbookItem -> {
                    bindRemoteBadge(item.ebook.origin, item.ebook.availability, item.ebook.downloadState)
                    typeIcon?.visibility = View.VISIBLE
                    typeIcon?.setImageResource(R.drawable.ic_book)
                    typeIcon?.setColorFilter(itemView.context.getColor(R.color.colorAccentGold))
                    typeIcon?.contentDescription = itemView.context.getString(R.string.media_type_ebook)
                    bookImage.scaleType = ImageView.ScaleType.CENTER_CROP
                    bindEbook(item.ebook, defaultImage, showProgress)
                }
                is HomeItem.CollectionItem -> { /* bound in bindCollection */ }
            }
        }

        private fun bindRemoteBadge(origin: String, availability: String, downloadState: String) {
            val badge = sourceBadge ?: return
            if (origin != MediaOrigin.AUDIOBOOKSHELF) {
                badge.visibility = View.GONE
                return
            }
            badge.visibility = View.VISIBLE
            badge.setImageResource(
                when {
                    downloadState == RemoteDownloadState.DOWNLOADING || downloadState == RemoteDownloadState.QUEUED -> R.drawable.ic_download
                    availability == MediaAvailability.ON_DEVICE -> R.drawable.ic_download
                    else -> R.drawable.ic_download_cloud
                },
            )
            badge.alpha = if (availability == MediaAvailability.UNAVAILABLE) 0.45f else 1f
            badge.contentDescription = when {
                availability == MediaAvailability.UNAVAILABLE -> "Audiobookshelf item unavailable"
                availability == MediaAvailability.ON_DEVICE -> "Downloaded from Audiobookshelf"
                downloadState == RemoteDownloadState.DOWNLOADING -> "Downloading from Audiobookshelf"
                else -> "Available from Audiobookshelf"
            }
        }

        private fun bindAudioBook(book: AudioBook, defaultImage: Int, showProgress: Boolean) {
            invalidateCoverRequests()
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
                submitCoverWork {
                    val bitmap = decodeSampledBitmapFromBytes(artData!!)
                    if (bitmap != null) bitmapCache.put(cacheKey, bitmap)
                    mainHandler.post {
                        if ((itemView.tag as? AudioBook)?.audioBookId == book.audioBookId) {
                            if (bitmap != null) bookImage.setImageBitmap(bitmap)
                            else bookImage.setImageResource(defaultImage)
                        }
                    }
                }
            } else if (book.albumArtURL.isNotEmpty()) {
                val filePath = book.albumArtURL
                submitCoverWork {
                    val file = File(filePath)
                    val bitmap = if (file.exists()) decodeSampledBitmapFromFile(file) else null
                    if (bitmap != null) {
                        bitmapCache.put(cacheKey, bitmap)
                        mainHandler.post {
                            if ((itemView.tag as? AudioBook)?.audioBookId == book.audioBookId) {
                                bookImage.setImageBitmap(bitmap)
                            }
                        }
                    } else {
                        fetchFromWeb(book)
                    }
                }
            } else {
                // No artwork data at all — show the default as a placeholder while
                // we attempt to fetch a cover from the web. fetchFromWeb() replaces
                // it if a cover is found, and leaves the default in place on failure.
                // On success the generated file path is persisted, so this only runs once
                // per book and future binds decode the small path-backed cover on demand.
                bookImage.setImageResource(defaultImage)
                fetchFromWeb(book)
            }
        }

        private fun bindEbook(ebook: EbookEntity, defaultImage: Int, showProgress: Boolean) {
            invalidateCoverRequests()
            val previousEbook = itemView.tag as? EbookEntity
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
            submitCoverWork {
                val file = File(filePath)
                val bitmap = if (file.exists()) decodeSampledBitmapFromFile(file) else null
                if (bitmap != null) bitmapCache.put(cacheKey, bitmap)
                mainHandler.post {
                    if ((itemView.tag as? EbookEntity)?.id == ebook.id) {
                        if (bitmap != null) bookImage.setImageBitmap(bitmap)
                        else bookImage.setImageResource(defaultImage)
                    }
                }
            }
        }

        private fun fetchFromWeb(book: AudioBook) {
            val context = itemView.context.applicationContext
            val cacheKey = "book_${book.audioBookId}"
            submitCoverWork {
                val coverApi = CoverApi(context)
                val artData = coverApi.getBookCoverImageBytes(book.name, book.author)
                val squareCover = artData?.let { data ->
                    val directory = File(context.filesDir, "square_covers")
                    val destination = File(
                        directory,
                        "audiobook_${book.audioBookId}_${SquareCoverArt.FILE_VERSION}.jpg",
                    )
                    val sourceArchive = File(
                        File(context.filesDir, "cover_sources"),
                        "audiobook_${book.audioBookId}.original",
                    )
                    SquareCoverArt.generateIfNeeded(data, destination, sourceArchive)
                }
                val persistedArt = squareCover?.bytes ?: artData
                val bitmap = if (persistedArt != null) decodeSampledBitmapFromBytes(persistedArt) else null
                if (bitmap != null) {
                    bitmapCache.put(cacheKey, bitmap)
                    repository?.let { repo ->
                        CoroutineScope(Dispatchers.IO).launch {
                            try {
                                repo.updateBookImage(
                                    book.audioBookId,
                                    persistedArt!!,
                                    squareCover?.file?.absolutePath.orEmpty(),
                                )
                            } catch (e: Exception) {
                                Log.e("AudioRecyclerAdapter", "Error saving cover to DB", e)
                            }
                        }
                    }
                }
                mainHandler.post {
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
            invalidateCoverRequests()
            sourceBadge?.visibility = View.GONE
            bookTitle.text = collection.name
            bookAuthor.text = "${collection.bookCount} books"
            bookProgress?.visibility = View.GONE
            typeIcon?.visibility = View.GONE

            // Hide selection UI for collection tiles
            itemView.findViewById<CheckBox>(R.id.selection_check)?.visibility = View.GONE
            itemView.findViewById<View>(R.id.disabled_overlay)?.visibility = View.GONE
            updateCoverStartMargin(selectionVisible = false)

            updateCollectionProgressOnly(collection)

            applySwipeState(false, animate = false)
            
            val previousPath = (itemView.tag as? CollectionEntity)?.path
            itemView.tag = collection
            
            if (previousPath != collection.path) {
                bookImage.setImageDrawable(null)
            }

            val isAuthor = collection.path.startsWith("author://")
            if (isAuthor) {
                bindAuthorPortrait(collection, defaultImage)
                return
            }

            // Real collection covers are composed from the books in that collection.
            val gridCovers = collectionGridCovers[collection.id] ?: emptyList()

            if (useGridCovers && gridCovers.size >= 2) {
                // GRID style: 2-up / 2x2 tile composed from the covers.
                val contentSig = Integer.toHexString(gridCovers.joinToString("|") { it.key }.hashCode())
                val cacheKey = "grid_${collection.path}_$contentSig"
                bitmapCache.get(cacheKey)?.let {
                    bookImage.setImageBitmap(it)
                    return
                }
                val context = itemView.context.applicationContext
                val path = collection.path
                val coversForGrid = gridCovers.take(4)
                submitCoverWork {
                    // Build (and persist) the grid only once: re-check the in-memory cache in
                    // case a concurrent bind just finished, then the on-disk cache, and only
                    // compose as a last resort.
                    var grid = bitmapCache.get(cacheKey) ?: readGridFromDisk(context, path, contentSig)
                    if (grid == null) {
                        val bitmaps = coversForGrid.mapNotNull { decodeCover(it, softwareOnly = true) }
                        grid = composeCoverGrid(bitmaps)
                        if (grid != null) writeGridToDisk(context, path, contentSig, grid)
                    }
                    if (grid != null) bitmapCache.put(cacheKey, grid)
                    mainHandler.post {
                        if ((itemView.tag as? CollectionEntity)?.path == collection.path) {
                            if (grid != null) bookImage.setImageBitmap(grid)
                            else bookImage.setImageResource(defaultImage)
                        }
                    }
                }
                return
            }

            // SINGLE style (or too few covers for a grid): one cover. Prefer the entity's
            // own coverArt; fall back to the first available grid cover.
            val single = collection.coverArt?.takeIf { it.isNotEmpty() }?.let { CoverRef.Bytes(it) }
                ?: gridCovers.firstOrNull()
            if (single != null) {
                val cacheKey = "single_${collection.path}_${single.key.hashCode()}"
                bitmapCache.get(cacheKey)?.let {
                    bookImage.setImageBitmap(it)
                    return
                }
                submitCoverWork {
                    val bitmap = decodeCover(single)
                    if (bitmap != null) bitmapCache.put(cacheKey, bitmap)
                    mainHandler.post {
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

        private fun bindAuthorPortrait(collection: CollectionEntity, defaultImage: Int) {
            val path = collection.path
            val portrait = collection.coverArt?.takeIf(ByteArray::isNotEmpty)
            if (portrait == null) {
                bookImage.setImageResource(defaultImage)
                authorPortraitNeededListener?.invoke(collection.name)
                return
            }

            val cacheKey = "author_portrait_${path}_${portrait.contentHashCode()}"
            bitmapCache.get(cacheKey)?.let {
                bookImage.setImageBitmap(it)
                return
            }

            bookImage.setImageResource(defaultImage)
            submitCoverWork {
                val bitmap = decodeSampledBitmapFromBytes(portrait)
                if (bitmap != null) bitmapCache.put(cacheKey, bitmap)

                mainHandler.post {
                    if ((itemView.tag as? CollectionEntity)?.path == path) {
                        if (bitmap != null) bookImage.setImageBitmap(bitmap)
                        else bookImage.setImageResource(defaultImage)
                    }
                }
            }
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
                is HomeItem.CollectionItem -> 0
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
                is HomeItem.CollectionItem -> { /* collection progress updated via collectionProgress map */ }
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
                (oldCol.coverArt?.size ?: 0) == (newCol.coverArt?.size ?: 0) &&
                oldCol.gridCovers == newCol.gridCovers
    }
}
