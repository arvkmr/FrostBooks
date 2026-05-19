package com.krossreg.frostbooksplayer.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import kotlinx.coroutines.launch

class SettingsViewModel(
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

    private val _ttsQuality = MutableLiveData<String>()
    val ttsQuality: LiveData<String> = _ttsQuality

    private val _ttsVoice = MutableLiveData<String>()
    val ttsVoice: LiveData<String> = _ttsVoice

    private val _ttsLanguage = MutableLiveData<String>()
    val ttsLanguage: LiveData<String> = _ttsLanguage


    init {
        updateBookCount()
        _folderPath.value = sharedPreferences.getString("books_directory", "Not selected") ?: "Not selected"
        _ebooksFolderPath.value = sharedPreferences.getString("ebooks_directory", "Not selected") ?: "Not selected"
        _ttsTemperature.value = sharedPreferences.getFloat("tts_temperature", 0.7f)
        _ttsQuality.value = sharedPreferences.getString("tts_quality", "medium") ?: "medium"
        _ttsVoice.value = sharedPreferences.getString("tts_voice", "alba") ?: "alba"
        _ttsLanguage.value = sharedPreferences.getString("tts_language", "en") ?: "en"
    }

    fun setTtsTemperature(temp: Float) {
        sharedPreferences.edit().putFloat("tts_temperature", temp).apply()
        _ttsTemperature.value = temp
    }


    fun setTtsQuality(quality: String) {
        sharedPreferences.edit().putString("tts_quality", quality).apply()
        _ttsQuality.value = quality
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
        _ttsQuality.value = sharedPreferences.getString("tts_quality", "medium") ?: "medium"
        _ttsVoice.value = sharedPreferences.getString("tts_voice", "alba") ?: "alba"
        _ttsLanguage.value = sharedPreferences.getString("tts_language", "en") ?: "en"
    }

    fun updateBookCount() {
        viewModelScope.launch {
            val books = repository.getAllAudioBooksSync()
            _bookCount.postValue(books.size)
        }
    }

    fun resetAllData(context: Context, onComplete: () -> Unit) {
        viewModelScope.launch {
            // Clear Database
            repository.deleteAllData()
            
            // Clear SharedPreferences
            sharedPreferences.edit().clear().apply()

            // Clear Image Caches
            try {
                val authorCache = java.io.File(context.cacheDir, "author_portraits")
                if (authorCache.exists()) {
                    authorCache.deleteRecursively()
                }
                val coverCache = java.io.File(context.cacheDir, "web_covers")
                if (coverCache.exists()) {
                    coverCache.deleteRecursively()
                }
            } catch (e: Exception) {
                android.util.Log.e("SettingsViewModel", "Failed to clear image caches", e)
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
