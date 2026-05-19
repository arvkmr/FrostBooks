package com.krossreg.frostbooksplayer.ui.reader

import android.app.Activity
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

class EbookRecyclerAdapter : RecyclerView.Adapter<EbookRecyclerAdapter.EbookViewHolder>() {

    private var ebooks: List<EbookEntity> = emptyList()
    private var listener: OnItemClickListener? = null
    private var deleteClickListener: OnDeleteClickListener? = null
    private var swipedPosition: Int = -1
    private val ioExecutor = Executors.newFixedThreadPool(4)

    interface OnItemClickListener { fun onItemClick(ebook: EbookEntity) }
    interface OnDeleteClickListener { fun onDeleteClick(ebook: EbookEntity) }

    fun setOnItemClickListener(listener: OnItemClickListener) { this.listener = listener }
    fun setOnDeleteClickListener(listener: OnDeleteClickListener) { this.deleteClickListener = listener }

    fun setEbooks(newEbooks: List<EbookEntity>) {
        ebooks = newEbooks
        swipedPosition = -1
        notifyDataSetChanged()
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

    override fun getItemCount(): Int = ebooks.size

    companion object {
        private const val PAYLOAD_SWIPE = "SWIPE_STATE_CHANGED"
        private const val SWIPE_ANIM_DURATION = 200L
    }

    inner class EbookViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val img: ImageView = itemView.findViewById(R.id.audioImg)
        private val title: TextView = itemView.findViewById(R.id.audioTitle)
        private val author: TextView = itemView.findViewById(R.id.audioAuthor)
        private val rightArrow: ImageView? = itemView.findViewById(R.id.rightArrow)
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
                    return false // Let View handle click detection
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY

                    if (!isDragging && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        isDragging = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        // Cancel the pending click in the View so it doesn't fire on UP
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
                    if (!isDragging) return false // tap — let View fire OnClickListener
                    isDragging = false
                    settleDrag()
                    return true // consume — don't fire click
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
            // Close any previously-swiped row
            if (oldSwiped != -1 && oldSwiped != pos && shouldBeSwiped) {
                notifyItemChanged(oldSwiped, PAYLOAD_SWIPE)
            }
        }

        fun bind(ebook: EbookEntity) {
            title.text = ebook.name
            author.text = ebook.author

            if (ebook.isFinished) {
                rightArrow?.visibility = View.VISIBLE
                rightArrow?.setImageResource(R.drawable.ic_check)
            } else {
                rightArrow?.visibility = View.GONE
            }

            val previousEbook = itemView.tag as? EbookEntity
            itemView.tag = ebook

            if (previousEbook?.id != ebook.id) {
                img.setImageResource(R.drawable.book_default)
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