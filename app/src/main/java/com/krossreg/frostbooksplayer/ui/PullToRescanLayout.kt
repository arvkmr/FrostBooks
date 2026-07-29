package com.krossreg.frostbooksplayer.ui

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import com.krossreg.frostbooksplayer.R
import kotlin.math.abs

/**
 * A two-stage pull gesture for library shelves.
 *
 * The scrolling child first moves far enough to reveal the prompt behind it. A rescan is armed
 * only after the user keeps pulling through the larger trigger distance and then releases. This
 * intentionally avoids treating every ordinary downward swipe as a request to scan the library.
 */
class PullToRescanLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val triggerDistance = TRIGGER_DISTANCE_DP * density
    private val maximumPullDistance = MAXIMUM_PULL_DISTANCE_DP * density

    private var promptView: View? = null
    private var scrollingChild: View? = null
    private var onRescanListener: (() -> Boolean)? = null

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var initialDownX = 0f
    private var initialDownY = 0f
    private var initialMotionY = 0f
    private var rawDragDistance = 0f
    private var isBeingDragged = false
    private var rescanEnabled = true

    override fun onFinishInflate() {
        super.onFinishInflate()
        promptView = findViewById(R.id.rescan_prompt)
        scrollingChild = children().firstOrNull { it !== promptView }
        promptView?.visibility = View.INVISIBLE
    }

    fun setOnRescanListener(listener: (() -> Boolean)?) {
        onRescanListener = listener
    }

    fun setRescanEnabled(enabled: Boolean) {
        rescanEnabled = enabled
        if (!enabled) {
            resetPull(animate = true)
            clearTouchState()
        }
    }

    /** Clears any remaining pull offset after the scan finishes or cannot be started. */
    fun finishRescan() {
        resetPull(animate = true)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        val child = scrollingChild ?: return false
        if (!rescanEnabled || onRescanListener == null) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                child.animate().cancel()
                child.translationY = 0f
                promptView?.visibility = View.INVISIBLE
                activePointerId = event.getPointerId(0)
                initialDownX = event.x
                initialDownY = event.y
                isBeingDragged = false
                rawDragDistance = 0f
            }

            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = event.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return false

                val x = event.getX(pointerIndex)
                val y = event.getY(pointerIndex)

                // If the list is still scrolling toward its top, make the eventual overscroll
                // start from the point where it actually reaches the edge rather than jumping.
                if (child.canScrollVertically(-1)) {
                    initialDownX = x
                    initialDownY = y
                    return false
                }

                val verticalDistance = y - initialDownY
                val horizontalDistance = abs(x - initialDownX)
                if (verticalDistance > touchSlop && verticalDistance > horizontalDistance) {
                    initialMotionY = initialDownY + touchSlop
                    isBeingDragged = true
                    promptView?.apply {
                        alpha = 1f
                        visibility = View.VISIBLE
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }

            MotionEvent.ACTION_POINTER_UP -> handlePointerUp(event)
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> clearTouchState()
        }

        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!rescanEnabled || !isBeingDragged) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = event.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return false

                rawDragDistance = ((event.getY(pointerIndex) - initialMotionY) * DRAG_RATE)
                    .coerceAtLeast(0f)
                updatePullOffset(rawDragDistance)
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                handlePointerUp(event)
                return true
            }

            MotionEvent.ACTION_UP -> {
                val shouldRescan = rawDragDistance >= triggerDistance
                resetPull(animate = true)
                clearTouchState()
                if (shouldRescan && onRescanListener?.invoke() == true) {
                    performScanHapticFeedback()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                resetPull(animate = true)
                clearTouchState()
                return true
            }
        }

        return true
    }

    override fun onDetachedFromWindow() {
        scrollingChild?.animate()?.cancel()
        scrollingChild?.translationY = 0f
        promptView?.visibility = View.INVISIBLE
        clearTouchState()
        super.onDetachedFromWindow()
    }

    private fun updatePullOffset(distance: Float) {
        val resistedDistance = if (distance <= triggerDistance) {
            distance
        } else {
            triggerDistance + (distance - triggerDistance) * POST_TRIGGER_DRAG_RATE
        }
        scrollingChild?.translationY = resistedDistance.coerceAtMost(maximumPullDistance)
    }

    private fun resetPull(animate: Boolean) {
        val child = scrollingChild ?: return
        child.animate().cancel()
        if (!animate || child.translationY == 0f) {
            child.translationY = 0f
            promptView?.visibility = View.INVISIBLE
            return
        }

        child.animate()
            .translationY(0f)
            .setDuration(RESET_ANIMATION_DURATION_MS)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                promptView?.visibility = View.INVISIBLE
                promptView?.alpha = 0f
            }
            .start()
    }

    private fun handlePointerUp(event: MotionEvent) {
        val pointerIndex = event.actionIndex
        if (event.getPointerId(pointerIndex) != activePointerId) return

        val replacementIndex = if (pointerIndex == 0) 1 else 0
        if (replacementIndex >= event.pointerCount) {
            activePointerId = MotionEvent.INVALID_POINTER_ID
            return
        }

        activePointerId = event.getPointerId(replacementIndex)
        initialMotionY = event.getY(replacementIndex) - rawDragDistance / DRAG_RATE
    }

    private fun clearTouchState() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        isBeingDragged = false
        rawDragDistance = 0f
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun performScanHapticFeedback() {
        val feedbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        performHapticFeedback(feedbackType)
    }

    private fun children(): Sequence<View> = sequence {
        for (index in 0 until childCount) yield(getChildAt(index))
    }

    private companion object {
        const val DRAG_RATE = 0.5f
        const val POST_TRIGGER_DRAG_RATE = 0.25f
        const val TRIGGER_DISTANCE_DP = 144f
        const val MAXIMUM_PULL_DISTANCE_DP = 176f
        const val RESET_ANIMATION_DURATION_MS = 220L
    }
}
