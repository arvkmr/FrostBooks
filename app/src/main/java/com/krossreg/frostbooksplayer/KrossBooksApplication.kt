package com.krossreg.frostbooksplayer

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.krossreg.frostbooksplayer.core.objects.CoverArtBackfill
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.voice.TtsLanguageAvailability
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import com.krossreg.frostbooksplayer.ui.theme.AppThemeMode
import dagger.hilt.android.HiltAndroidApp
import com.krossreg.frostbooksplayer.audiobookshelf.sync.AudiobookshelfSyncScheduler

@HiltAndroidApp
class KrossBooksApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Apply the app-wide preference before any activity can inflate a view.
        // Applying it only from MainActivity permits secondary activities or a
        // just-created fragment to resolve a different night configuration.
        val prefs = getSharedPreferences(getString(R.string.preferences_open_books), MODE_PRIVATE)
        AppCompatDelegate.setDefaultNightMode(
            AppThemeMode.nightMode(prefs.getString("app_theme", AppThemeMode.AUTOMATIC_PREFERENCE))
        )
        enforceEnglishTtsSelection()
        // Eagerly open the Room database so the first Flow query doesn't pay the
        // ~100-300ms cost of file-open + WAL recovery. This overlaps DB setup with
        // process creation and Activity initialization.
        val database = AudioDatabase.getDatabase(this)
        database.openHelper.readableDatabase
        CoverArtBackfill.start(this, database)
        PremiumEntitlementManager.get(this).refresh()
        // AndroidX Startup initializes WorkManager before Application.onCreate on devices.
        // Some test hosts deliberately omit that initializer, so scheduling remains best-effort;
        // connection and foreground entry points schedule the same unique work as well.
        runCatching { AudiobookshelfSyncScheduler.schedule(this) }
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
