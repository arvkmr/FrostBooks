package com.krossreg.frostbooksplayer.ui.reader

import android.graphics.Bitmap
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
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import com.krossreg.frostbooksplayer.core.db.RemoteDownloadState
import com.krossreg.frostbooksplayer.ui.adapters.AudioRecyclerAdapter
import com.krossreg.frostbooksplayer.ui.ShelfCoverSize
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EbookRecyclerAdapter : RecyclerView.Adapter<EbookRecyclerAdapter.EbookViewHolder>() {

    private var ebooks: List<EbookEntity> = emptyList()
    private var listener: OnItemClickListener? = null
    private var deleteClickListener: OnDeleteClickListener? = null
    private var longClickListener: OnItemLongClickListener? = null
    private var swipedPosition: Int = -1
    private var coverSizePercent = ShelfCoverSize.DEFAULT_PERCENT

    fun setCoverSize(percent: Int) {
        if (coverSizePercent == percent) return
        coverSizePercent = percent
        notifyItemRangeChanged(0, itemCount)
    }

    private val adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var diffJob: Job? = null

    interface OnItemClickListener { fun onItemClick(ebook: EbookEntity) }
    interface OnDeleteClickListener { fun onDeleteClick(ebook: EbookEntity) }
    interface OnItemLongClickListener { fun onItemLongClick(ebook: EbookEntity, anchor: View) }

    fun setOnItemClickListener(listener: OnItemClickListener) { this.listener = listener }
    fun setOnDeleteClickListener(listener: OnDeleteClickListener) { this.deleteClickListener = listener }
    fun setOnLongClickListener(listener: OnItemLongClickListener) { this.longClickListener = listener }

    fun setEbooks(newEbooks: List<EbookEntity>) {
        val oldEbooks = ebooks
        swipedPosition = -1
        diffJob?.cancel()
        diffJob = adapterScope.launch {
            val newList = ArrayList(newEbooks)
            val diffResult = withContext(Dispatchers.Default) {
                DiffUtil.calculateDiff(EbookDiffCallback(oldEbooks, newList))
            }
            ebooks = newList
            diffResult.dispatchUpdatesTo(this@EbookRecyclerAdapter)
        }
    }

    fun getEbookAt(position: Int): EbookEntity? = ebooks.getOrNull(position)
    fun getSwipedPosition() = swipedPosition

    fun setSwipedPosition(position: Int) {
        val oldPos = swipedPosition
        if (oldPos == position) return
        swipedPosition = position
        if (oldPos != -1) notifyItemChanged(oldPos, PAYLOAD_SWIPE)
        if (swipedPosition != -1) notifyItemChanged(swipedPosition, PAYLOAD_SWIPE)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EbookViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.bookshelf_item, parent, false)
        return EbookViewHolder(view)
    }

    override fun onBindViewHolder(holder: EbookViewHolder, position: Int) {
        holder.applyCoverSize(coverSizePercent)
        holder.applySwipeState(position == swipedPosition, animate = false)
        holder.bind(ebooks[position])
    }

    override fun onBindViewHolder(holder: EbookViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SWIPE)) {
            holder.applySwipeState(position == swipedPosition, animate = true)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    override fun onViewRecycled(holder: EbookViewHolder) {
        super.onViewRecycled(holder)
        holder.cancelSwipeAnimation()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        adapterScope.cancel()
    }

    override fun getItemCount(): Int = ebooks.size

    companion object {
        private const val PAYLOAD_SWIPE = "SWIPE_STATE_CHANGED"
        private const val SWIPE_ANIM_DURATION = 200L
        private val ioExecutor = Executors.newFixedThreadPool(2)
        // See AudioRecyclerAdapter.mainHandler — under Hilt the Fragment Context is not an
        // Activity, so post UI updates via the main looper instead of `context as? Activity`.
        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    }

    inner class EbookViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        fun applyCoverSize(percent: Int) = ShelfCoverSize.apply(img, percent)

        private val img: ImageView = itemView.findViewById(R.id.audioImg)
        private val title: TextView = itemView.findViewById(R.id.audioTitle)
        private val author: TextView = itemView.findViewById(R.id.audioAuthor)
        private val circularProgress: CircularProgressIndicator? = itemView.findViewById(R.id.itemCircularProgress)
        private val checkIcon: ImageView? = itemView.findViewById(R.id.itemCheck)
        private val sourceBadge: ImageView? = itemView.findViewById(R.id.sourceBadge)
        val foregroundView: View = itemView.findViewById(R.id.foreground_view) ?: itemView
        val deleteBackground: View? = itemView.findViewById(R.id.delete_background)

        private val density = itemView.context.resources.displayMetrics.density
        private val swipeWidthPx = 80f * density
        private val openThreshold = swipeWidthPx / 2f
        private val touchSlop = ViewConfiguration.get(itemView.context).scaledTouchSlop

        private var downX = 0f
        private var downY = 0f
        private var startTranslation = 0f
        private var isDragging = false

        init {
            foregroundView.setOnTouchListener { v, event -> handleForegroundTouch(v, event) }
            foregroundView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                val ebook = ebooks.getOrNull(pos) ?: return@setOnClickListener
                when {
                    pos == swipedPosition -> setSwipedPosition(-1)
                    swipedPosition != -1 -> setSwipedPosition(-1)
                    else -> listener?.onItemClick(ebook)
                }
            }
            foregroundView.setOnLongClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                val ebook = ebooks.getOrNull(pos) ?: return@setOnLongClickListener false
                if (swipedPosition != -1) setSwipedPosition(-1)
                longClickListener?.onItemLongClick(ebook, foregroundView)
                true
            }
            deleteBackground?.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION && pos == swipedPosition) {
                    ebooks.getOrNull(pos)?.let { deleteClickListener?.onDeleteClick(it) }
                }
            }
        }

        fun cancelSwipeAnimation() {
            foregroundView.animate().cancel()
        }

        fun applySwipeState(isSwiped: Boolean, animate: Boolean) {
            if (isDragging) return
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

        fun bind(ebook: EbookEntity) {
            title.text = ebook.name
            author.text = ebook.author
            sourceBadge?.apply {
                visibility = if (ebook.origin == MediaOrigin.AUDIOBOOKSHELF) View.VISIBLE else View.GONE
                if (visibility == View.VISIBLE) {
                    setImageResource(
                        if (ebook.availability == MediaAvailability.ON_DEVICE || ebook.downloadState == RemoteDownloadState.DOWNLOADING) {
                            R.drawable.ic_download
                        } else R.drawable.ic_download_cloud,
                    )
                    alpha = if (ebook.availability == MediaAvailability.UNAVAILABLE) 0.45f else 1f
                }
            }

            val pv = if (ebook.isFinished) 100 else (ebook.progressPercent * 100).toInt()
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

            val previousEbook = itemView.tag as? EbookEntity
            itemView.tag = ebook

            if (previousEbook?.id != ebook.id) {
                img.setImageResource(R.drawable.book_default)
            }

            if (previousEbook != null && previousEbook.id == ebook.id && previousEbook.coverPath == ebook.coverPath) return
            if (ebook.coverPath.isEmpty()) return

            val cacheKey = "ebook_${ebook.id}"
            AudioRecyclerAdapter.getCached(cacheKey)?.let {
                img.setImageBitmap(it)
                return
            }

            ioExecutor.execute {
                val file = File(ebook.coverPath)
                val bitmap: Bitmap? = if (file.exists()) AudioRecyclerAdapter.decodeSampledBitmapFromFile(file) else null
                if (bitmap != null) {
                    AudioRecyclerAdapter.putCached(cacheKey, bitmap)
                    mainHandler.post {
                        if (itemView.tag == ebook) {
                            img.setImageBitmap(bitmap)
                        }
                    }
                }
            }
        }
    }
}

class EbookDiffCallback(
    private val oldList: List<EbookEntity>,
    private val newList: List<EbookEntity>
) : DiffUtil.Callback() {
    override fun getOldListSize() = oldList.size
    override fun getNewListSize() = newList.size
    override fun areItemsTheSame(oldPos: Int, newPos: Int) = oldList[oldPos].id == newList[newPos].id
    override fun areContentsTheSame(oldPos: Int, newPos: Int) = oldList[oldPos] == newList[newPos]
}
