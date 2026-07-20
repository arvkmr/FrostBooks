package com.krossreg.frostbooksplayer.ui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.statistics.ActivityTracker
import com.krossreg.frostbooksplayer.widget.WidgetUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repository: AudioRepository,
    private val sharedPreferences: SharedPreferences
) : ViewModel() {

    private val _bookCount = MutableLiveData<Int>()
    val bookCount: LiveData<Int> = _bookCount

    private val _folderPath = MutableLiveData<String>()
    val folderPath: LiveData<String> = _folderPath

    private val _ebooksFolderPath = MutableLiveData<String>()
    val ebooksFolderPath: LiveData<String> = _ebooksFolderPath

    private val _ttsTemperature = MutableLiveData<Float>()
    val ttsTemperature: LiveData<Float> = _ttsTemperature

    private val _ttsVoice = MutableLiveData<String>()
    val ttsVoice: LiveData<String> = _ttsVoice

    private val _ttsLanguage = MutableLiveData<String>()
    val ttsLanguage: LiveData<String> = _ttsLanguage


    init {
        updateBookCount()
        _folderPath.value = sharedPreferences.getString("books_directory", "Not selected") ?: "Not selected"
        _ebooksFolderPath.value = sharedPreferences.getString("ebooks_directory", "Not selected") ?: "Not selected"
        _ttsTemperature.value = sharedPreferences.getFloat("tts_temperature", 0.7f)
        _ttsVoice.value = sharedPreferences.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        _ttsLanguage.value = sharedPreferences.getString("tts_language", "en") ?: "en"
    }

    fun setTtsTemperature(temp: Float) {
        sharedPreferences.edit().putFloat("tts_temperature", temp).apply()
        _ttsTemperature.value = temp
    }


    fun setTtsVoice(voice: String) {
        sharedPreferences.edit().putString("tts_voice", voice).apply()
        _ttsVoice.value = voice
    }

    fun setTtsLanguage(language: String) {
        sharedPreferences.edit().putString("tts_language", language).apply()
        _ttsLanguage.value = language
    }

    fun refreshTtsSettings() {
        _ttsTemperature.value = sharedPreferences.getFloat("tts_temperature", 0.7f)
        _ttsVoice.value = sharedPreferences.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        _ttsLanguage.value = sharedPreferences.getString("tts_language", "en") ?: "en"
    }

    fun updateBookCount() {
        viewModelScope.launch {
            val books = repository.getAllAudioBooksSync()
            _bookCount.postValue(books.size)
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    fun resetAllData(context: Context, onComplete: () -> Unit) {
        viewModelScope.launch {
            // Stop any in-progress playback first. The player/service singletons
            // outlive the activity restart below, so without this a now-deleted
            // book keeps playing (and its notification lingers) after the reset.
            try {
                if (PlayerInstance.isInitialized()) {
                    PlayerInstance.getInstance().stop()
                }
                PlayerInstance.peekTtsPlayer()?.stop()
            } catch (e: Exception) {
                android.util.Log.e("SettingsViewModel", "Failed to stop playback during reset", e)
            }
            ActivityTracker.get(context.applicationContext).stopAllAndWait()

            // Clear Database (books, files, bookmarks, collections, ebooks)
            repository.deleteAllData()

            // Clear every SharedPreferences file, not just the injected one. Reader
            // settings ("reader_prefs") and the walkthrough-completed flag
            // ("walkthrough_prefs") live in their own files and were surviving resets.
            sharedPreferences.edit().clear().apply()
            try {
                val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
                prefsDir.listFiles { _, name -> name.endsWith(".xml") }?.forEach { file ->
                    val prefName = file.name.removeSuffix(".xml")
                    context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
                        .edit().clear().apply()
                }
            } catch (e: Exception) {
                android.util.Log.e("SettingsViewModel", "Failed to clear preference files", e)
            }

            // Release persisted SAF folder grants so the library starts empty.
            // This does not delete the underlying audio files.
            try {
                context.contentResolver.persistedUriPermissions.forEach { perm ->
                    val flags = (if (perm.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                            (if (perm.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                    if (flags != 0) {
                        context.contentResolver.releasePersistableUriPermission(perm.uri, flags)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("SettingsViewModel", "Failed to release SAF permissions", e)
            }

            // Clear all cached images (author portraits, web covers, grid covers, ...).
            try {
                context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            } catch (e: Exception) {
                android.util.Log.e("SettingsViewModel", "Failed to clear image caches", e)
            }

            // Re-render any placed home-screen widgets to the now-empty state.
            try {
                WidgetUpdater.pushPlayingState(context)
            } catch (e: Exception) {
                android.util.Log.e("SettingsViewModel", "Failed to refresh widget after reset", e)
            }

            onComplete()
        }
    }
    
    fun setFolderPath(path: String) {
        sharedPreferences.edit().putString("books_directory", path).apply()
        _folderPath.value = path
    }

    fun setEbooksFolderPath(path: String) {
        sharedPreferences.edit().putString("ebooks_directory", path).apply()
        _ebooksFolderPath.value = path
    }
}
