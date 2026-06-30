package com.krossreg.frostbooksplayer.widget

import android.content.Context
import android.content.Intent
import androidx.glance.GlanceId
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.state.updateAppWidgetState
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.State
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Builds intents/actions that bring the app to the foreground from the widget.
 * Used for the "cold" case (player not loaded) and for tapping the widget body.
 */
object WidgetLauncher {

    fun openApp(context: Context, isEbook: Boolean) {
        openIntent(context, isEbook)?.let { context.startActivity(it) }
    }

    /** Like [openApp] but also signals that playback should start on arrival. */
    fun openAppForPlayback(context: Context, isEbook: Boolean) {
        openIntent(context, isEbook, startPlayback = true)?.let { context.startActivity(it) }
    }

    /** Glance [Action] for tapping the widget body — opens the app to the player. */
    fun openAppAction(context: Context, isEbook: Boolean): Action =
        actionStartActivity(openIntent(context, isEbook) ?: Intent())

    /** Glance [Action] for the play button when cold — opens the app and starts playback. */
    fun openAppForPlaybackAction(context: Context, isEbook: Boolean): Action =
        actionStartActivity(openIntent(context, isEbook, startPlayback = true) ?: Intent())

    private fun openIntent(context: Context, isEbook: Boolean, startPlayback: Boolean = false): Intent? =
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(PlayerGlanceWidget.EXTRA_OPEN_PLAYER, true)
            putExtra(PlayerGlanceWidget.EXTRA_OPEN_PLAYER_EBOOK, isEbook)
            if (startPlayback) putExtra(PlayerGlanceWidget.EXTRA_START_PLAYBACK, true)
        }
}

/**
 * Toggle play/pause on whichever player owns the last-active item. When warm we
 * drive it directly (same calls the notification path uses); when cold we open
 * the app to resume. The new state is written to the widget's DataStore so the
 * icon flips immediately (writing state + update is what reliably triggers a
 * Glance recomposition).
 */
class PlayPauseAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val snap = WidgetStateResolver.resolve(context)
        if (!snap.hasContent || !snap.isWarm) {
            WidgetLauncher.openAppForPlayback(context, isEbook = !snap.isAudiobook)
            return
        }

        val target = withContext(Dispatchers.Main) {
            if (snap.isAudiobook) {
                val p = PlayerInstance.getInstance()
                val nowPlaying = p.state == State.PLAYING
                if (nowPlaying) p.pause() else p.play()
                !nowPlaying
            } else {
                val tts = PlayerInstance.getTtsPlayer()
                val nowPlaying = tts.isPlaying
                if (nowPlaying) tts.pause() else tts.play()
                !nowPlaying
            }
        }

        updateAppWidgetState(context, glanceId) { prefs -> prefs[WidgetKeys.IS_PLAYING] = target }
        PlayerGlanceWidget().update(context, glanceId)
    }
}

/** Rewind 30s — audiobook only. Position isn't shown on the widget, so no re-render. */
class SeekBackAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val snap = WidgetStateResolver.resolve(context)
        when {
            snap.hasContent && snap.isAudiobook && snap.isWarm ->
                withContext(Dispatchers.Main) { PlayerInstance.getInstance().seekCurrentBookBy(-30f) }
            snap.hasContent -> WidgetLauncher.openApp(context, isEbook = !snap.isAudiobook)
        }
    }
}
