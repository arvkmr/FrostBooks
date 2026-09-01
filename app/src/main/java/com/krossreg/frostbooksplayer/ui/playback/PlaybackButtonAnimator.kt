package com.krossreg.frostbooksplayer.ui.playback

import android.animation.ValueAnimator
import android.graphics.drawable.Animatable
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageButton
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.utils.DeviceUtils

/**
 * Keeps a transport button in sync with playback while giving state changes a small,
 * tactile transition. STALLED morphs the play glyph into a rotating, wiggly loading loop;
 * E-ink devices and users who disable system animations get the final loop as a static icon.
 */
class PlaybackButtonAnimator(
    private val button: ImageButton,
    @param:DrawableRes private val playDrawable: Int,
    @param:DrawableRes private val pauseDrawable: Int,
    @param:ColorRes private val loadingBackgroundColor: Int,
    @param:ColorRes private val loadingForegroundColor: Int,
    private val loadingSizeDp: Int,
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

        // The loading drawable begins as the same play triangle, so install it without a
        // cross-fade and let the user see the geometry itself bend into the snake loop.
        if (target == VisualState.LOADING) {
            applyDrawable(target)
            button.alpha = 1f
            button.animate()
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(120L)
                .setInterpolator(AccelerateDecelerateInterpolator())
                .withEndAction {
                    if (generation != transitionGeneration) return@withEndAction
                    button.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(210L)
                        .setInterpolator(OvershootInterpolator(1.2f))
                        .start()
                }
                .start()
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
        when (state) {
            VisualState.PLAY -> button.setImageResource(playDrawable)
            VisualState.PAUSE -> button.setImageResource(pauseDrawable)
            VisualState.LOADING -> {
                button.setImageDrawable(
                    WigglyLoadingDrawable(
                        backgroundColor = ContextCompat.getColor(button.context, loadingBackgroundColor),
                        foregroundColor = ContextCompat.getColor(button.context, loadingForegroundColor),
                        density = button.resources.displayMetrics.density,
                        intrinsicSizeDp = loadingSizeDp,
                    )
                )
                startLoadingDrawable()
            }
        }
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
        val loading = button.drawable as? WigglyLoadingDrawable ?: return
        if (shouldAnimateMotion()) loading.start() else loading.showStaticLoading()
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
