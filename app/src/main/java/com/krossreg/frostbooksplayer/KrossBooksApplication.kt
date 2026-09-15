package com.krossreg.frostbooksplayer

import android.app.Application
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat
import com.krossreg.frostbooksplayer.core.AudioOutputDisconnectReceiver
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import com.krossreg.frostbooksplayer.core.objects.CoverArtBackfill
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.voice.TtsLanguageAvailability
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import com.krossreg.frostbooksplayer.ui.theme.AppThemeMode
import dagger.hilt.android.HiltAndroidApp
import com.krossreg.frostbooksplayer.audiobookshelf.sync.AudiobookshelfSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private const val TAG = "KrossBooksApplication"

/** Two years: long enough that no realistic user loses history they would notice. */
private const val ACTIVITY_LOG_RETENTION_MS = 730L * 24 * 60 * 60 * 1000

@HiltAndroidApp
class KrossBooksApplication : Application() {

    /** Process-lifetime scope for startup work that must not run on the main thread. */
    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this,
            AudioOutputDisconnectReceiver(),
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Apply the app-wide preference before any activity can inflate a view.
        // Applying it only from MainActivity permits secondary activities or a
        // just-created fragment to resolve a different night configuration.
        val prefs = getSharedPreferences(getString(R.string.preferences_open_books), MODE_PRIVATE)
        AppCompatDelegate.setDefaultNightMode(
            AppThemeMode.nightMode(prefs.getString("app_theme", AppThemeMode.AUTOMATIC_PREFERENCE))
        )
        enforceEnglishTtsSelection()
        // Warm the Room database so the first Flow query doesn't pay the ~100-300ms
        // file-open + WAL recovery cost -- but do it on IO. Application.onCreate() *is*
        // the main thread of process creation, so opening the database here did not
        // overlap anything: it blocked every cold start, and on the first launch after a
        // schema bump it ran the migrations on the main thread with the window blank.
        // Anything that needs the database sooner blocks on Room's own open, which is
        // exactly the behaviour this warm-up is meant to avoid, never a partial state.
        startupScope.launch {
            val database = AudioDatabase.getDatabase(this@KrossBooksApplication)
            database.openHelper.readableDatabase
            pruneActivityLog(database)
            purgeFinishedBookTranscripts(database)
            CoverArtBackfill.start(this@KrossBooksApplication, database)
        }
        PremiumEntitlementManager.get(this).refresh()
        // AndroidX Startup initializes WorkManager before Application.onCreate on devices.
        // Some test hosts deliberately omit that initializer, so scheduling remains best-effort;
        // connection and foreground entry points schedule the same unique work as well.
        runCatching { AudiobookshelfSyncScheduler.schedule(this) }
    }

    /**
     * Keeps the activity log from growing for the life of the install. The window is far longer
     * than the statistics and history screens meaningfully show, so this is a bound rather than
     * a trim: at a few rows per listening day it never fires for a real user.
     */
    private suspend fun pruneActivityLog(database: AudioDatabase) {
        runCatching {
            val cutoff = System.currentTimeMillis() - ACTIVITY_LOG_RETENTION_MS
            val removed = database.getActivityEventDao().deleteClosedEventsBefore(cutoff)
            if (removed > 0) Log.i(TAG, "Pruned $removed activity events older than two years")
        }.onFailure { error ->
            Log.w(TAG, "Could not prune the activity log", error)
        }
    }

    /**
     * Discards Listen & Read transcripts for books that are already finished. Finishing a book
     * clears them as it happens; this catches the ones finished before that behaviour existed,
     * or marked finished by a source that does not go through the app's own write path.
     */
    private suspend fun purgeFinishedBookTranscripts(database: AudioDatabase) {
        runCatching {
            val removed = database.getAudioBookDao().purgeTranscriptsForFinishedBooks()
            if (removed > 0) Log.i(TAG, "Discarded $removed transcript rows for finished books")
        }.onFailure { error ->
            Log.w(TAG, "Could not purge transcripts for finished books", error)
        }
    }

    private fun enforceEnglishTtsSelection() {
        val prefs = getSharedPreferences(getString(R.string.preferences_open_books), MODE_PRIVATE)
        val savedLanguage = prefs.getString("tts_language", "en") ?: "en"
        val savedVoice = prefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        val normalized = TtsLanguageAvailability.normalizeSelection(savedLanguage)
        val catalogVoice = VoiceCatalog[savedVoice]
        val resetVoice = !TtsLanguageAvailability.isSelectable(savedLanguage) ||
            (catalogVoice != null && catalogVoice.languageCode != normalized.code)
        if (savedLanguage == normalized.code && !resetVoice) return

        prefs.edit().apply {
            putString("tts_language", normalized.code)
            if (resetVoice) putString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
        }.apply()
    }
}
