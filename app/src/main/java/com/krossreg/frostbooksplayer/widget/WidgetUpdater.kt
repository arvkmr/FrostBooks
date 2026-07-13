package com.krossreg.frostbooksplayer.widget

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.appwidget.updateAll

/** Glance DataStore keys for the player widget. */
object WidgetKeys {
    /** Optimistic play/pause state. Writing this is what reliably triggers a
     *  Glance recomposition (the canonical pattern: change backing state, then
     *  call update). [PlayerGlanceWidget.provideGlance] prefers it over the live
     *  read so the icon flips instantly on tap rather than waiting for the
     *  asynchronous player-state transition. */
    val IS_PLAYING = booleanPreferencesKey("widget_is_playing")
}

object WidgetUpdater {

    /** Re-syncs every placed widget's stored play state to the live player and
     *  re-renders. Called by the service whenever playback state changes (so
     *  play/pause from the notification or app is reflected too). */
    suspend fun pushPlayingState(context: Context) {
        val snapshot = WidgetStateResolver.resolve(context)
        val manager = GlanceAppWidgetManager(context)
        manager.getGlanceIds(PlayerGlanceWidget::class.java).forEach { id ->
            updateAppWidgetState(context, id) { prefs ->
                prefs[WidgetKeys.IS_PLAYING] = snapshot.isPlaying
            }
        }
        PlayerGlanceWidget().updateAll(context)
    }
}
