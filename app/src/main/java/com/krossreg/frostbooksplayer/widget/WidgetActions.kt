package com.krossreg.frostbooksplayer.widget

import android.content.Context
import android.content.Intent
import androidx.glance.GlanceId
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.media3.common.util.UnstableApi
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfPlaybackCoordinator
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.ui.viewmodels.toAudioBook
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

    /** Glance [Action] for tapping the widget body — opens the app to the player. */
    fun openAppAction(context: Context, isEbook: Boolean): Action =
        actionStartActivity(openIntent(context, isEbook) ?: Intent())

    private fun openIntent(context: Context, isEbook: Boolean): Intent? =
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(PlayerGlanceWidget.EXTRA_OPEN_PLAYER, true)
            putExtra(PlayerGlanceWidget.EXTRA_OPEN_PLAYER_EBOOK, isEbook)
        }
}

/**
 * Toggle play/pause on whichever player owns the last-active item.
 *
 * When warm we drive the player in-process (same calls the notification path uses).
 * When cold and it's an audiobook we start playback directly in the background
 * (no activity launch) — the foreground service is auto-started by PlayerInstance
 * once the state reaches PLAYING. For ebooks we still open the app since TTS
 * narration needs the reader UI.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayPauseAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val snap = WidgetStateResolver.resolve(context)

        if (!snap.hasContent || !snap.isWarm) {
            if (snap.hasContent && snap.isAudiobook) {
                startAudiobookPlayback(context, glanceId)
            } else {
                WidgetLauncher.openApp(context, isEbook = !snap.isAudiobook)
            }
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

    /**
     * Cold-start an audiobook directly from the widget without opening the app.
     * Initializes [PlayerInstance] with the DAOs it needs, loads the most-recently-
     * active unfinished book, and starts playback. The foreground service is
     * auto-started by PlayerInstance's StateListener when the player reaches PLAYING.
     */
    private suspend fun startAudiobookPlayback(context: Context, glanceId: GlanceId) {
        val db = AudioDatabase.getDatabase(context)

        // Same query the widget display uses — the single source of truth for
        // "most recently active unfinished audiobook." Already filters isFinished=0,
        // isExcluded=0, and lastActivity>addedOn.
        val toPlay = withContext(Dispatchers.IO) {
            db.getAudioBookDao().getMostRecentlyActiveBook()?.let { entity ->
                db.getAudioBookDao().getAudioBookSync(entity.audioBookId)
            }
        }

        if (toPlay == null) {
            WidgetLauncher.openApp(context, isEbook = false)
            return
        }

        val book = toPlay.toAudioBook()
        withContext(Dispatchers.Main) {
            if (!PlayerInstance.isInitialized()) {
                PlayerInstance.initialize(
                    context = context,
                    bookmarkDao = db.getBookmarkDao(),
                    audioFileDao = db.getAudioFileDao(),
                    audiobookDao = db.getAudioBookDao()
                )
            }

        }

        val started = if (book.origin == MediaOrigin.AUDIOBOOKSHELF) {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                AudiobookshelfWidgetEntryPoint::class.java,
            ).playback().play(book)
        } else withContext(Dispatchers.Main) {
            val player = PlayerInstance.getInstance()
            player.activeBook = book
            val index = book.currentIndex.takeIf { it in book.audioFileList.indices } ?: 0
            val file = book.audioFileList.getOrNull(index) ?: return@withContext false
            player.resumeRestored(file, file.elapsedSeconds)
            player.play()
            true
        }

        if (!started) {
            WidgetLauncher.openApp(context, isEbook = false)
            return
        }

        updateAppWidgetState(context, glanceId) { prefs -> prefs[WidgetKeys.IS_PLAYING] = true }
        PlayerGlanceWidget().update(context, glanceId)
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AudiobookshelfWidgetEntryPoint {
    fun playback(): AudiobookshelfPlaybackCoordinator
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
