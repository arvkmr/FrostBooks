package com.krossreg.frostbooksplayer.ui.playback

import android.animation.ValueAnimator
import android.graphics.drawable.Animatable
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageButton
import androidx.annotation.DrawableRes
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.utils.DeviceUtils

/**
 * Keeps a transport button in sync with playback while giving state changes a small,
 * tactile transition. STALLED is rendered as a real, continuously animated loading ring;
 * E-ink devices and users who disable system animations get the same ring as a static icon.
 */
class PlaybackButtonAnimator(
    private val button: ImageButton,
    @param:DrawableRes private val playDrawable: Int,
    @param:DrawableRes private val pauseDrawable: Int,
    @param:DrawableRes private val loadingDrawable: Int,
) {
    private enum class VisualState { PLAY, LOADING, PAUSE }

    private var visualState: VisualState? = null
    private var transitionGeneration = 0

    fun render(playbackState: State) {
        val target = when (playbackState) {
            State.PLAYING -> VisualState.PAUSE
            State.STALLED -> VisualState.LOADING
            else -> VisualState.PLAY
        }
        render(target)
    }

    /** Gives immediate feedback while the playback engine is still accepting the request. */
    fun renderLoadingRequest() {
        render(VisualState.LOADING)
    }

    private fun render(target: VisualState) {
        if (target == visualState) {
            if (target == VisualState.LOADING) startLoadingDrawable()
            return
        }

        visualState = target
        updateContentDescription(target)
        val generation = ++transitionGeneration
        stopLoadingDrawable()
        button.animate().cancel()

        if (!shouldAnimateTransition()) {
            applyDrawable(target)
            resetTransforms()
            return
        }

        button.animate()
            .alpha(0.35f)
            .scaleX(0.82f)
            .scaleY(0.82f)
            .setDuration(90L)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                if (generation != transitionGeneration) return@withEndAction
                applyDrawable(target)
                button.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(190L)
                    .setInterpolator(OvershootInterpolator(1.35f))
                    .start()
            }
            .start()
    }

    fun dispose() {
        transitionGeneration++
        button.animate().cancel()
        stopLoadingDrawable()
        resetTransforms()
    }

    private fun applyDrawable(state: VisualState) {
        button.setImageResource(
            when (state) {
                VisualState.PLAY -> playDrawable
                VisualState.LOADING -> loadingDrawable
                VisualState.PAUSE -> pauseDrawable
            }
        )
        if (state == VisualState.LOADING && shouldAnimateMotion()) startLoadingDrawable()
    }

    private fun updateContentDescription(state: VisualState) {
        button.contentDescription = button.context.getString(
            when (state) {
                VisualState.PLAY -> R.string.play_button_desc
                VisualState.LOADING -> R.string.playback_loading_desc
                VisualState.PAUSE -> R.string.pause_button_desc
            }
        )
    }

    private fun startLoadingDrawable() {
        if (shouldAnimateMotion()) (button.drawable as? Animatable)?.start()
    }

    private fun stopLoadingDrawable() {
        (button.drawable as? Animatable)?.stop()
    }

    private fun shouldAnimateTransition(): Boolean =
        button.isLaidOut && shouldAnimateMotion()

    private fun shouldAnimateMotion(): Boolean =
        ValueAnimator.areAnimatorsEnabled() && !DeviceUtils.isEinkDevice()

    private fun resetTransforms() {
        button.alpha = 1f
        button.scaleX = 1f
        button.scaleY = 1f
    }
}
