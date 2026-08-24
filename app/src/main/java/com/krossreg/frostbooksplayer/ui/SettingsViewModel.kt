package com.krossreg.frostbooksplayer.ui

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.tts.TtsEngineId
import com.krossreg.frostbooksplayer.core.voice.TtsLanguageAvailability
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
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

    private val _ttsEngine = MutableLiveData<TtsEngineId>()
    val ttsEngine: LiveData<TtsEngineId> = _ttsEngine


    init {
        updateBookCount()
        _folderPath.value = sharedPreferences.getString("books_directory", "Not selected") ?: "Not selected"
        _ebooksFolderPath.value = sharedPreferences.getString("ebooks_directory", "Not selected") ?: "Not selected"
        _ttsTemperature.value = sharedPreferences.getFloat("tts_temperature", 0.7f)
        _ttsVoice.value = sharedPreferences.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        _ttsLanguage.value = normalizedTtsLanguage()
        _ttsEngine.value =
            TtsEngineId.fromPreference(sharedPreferences.getString(TtsEngineId.PREFERENCE_KEY, null))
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
        val normalized = TtsLanguageAvailability.normalizeSelection(language).code
        sharedPreferences.edit().putString("tts_language", normalized).apply()
        _ttsLanguage.value = normalized
    }

    fun setTtsEngine(engine: TtsEngineId) {
        sharedPreferences.edit().putString(TtsEngineId.PREFERENCE_KEY, engine.preferenceValue).apply()
        _ttsEngine.value = engine
    }

    fun refreshTtsSettings() {
        _ttsTemperature.value = sharedPreferences.getFloat("tts_temperature", 0.7f)
        _ttsVoice.value = sharedPreferences.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        _ttsLanguage.value = normalizedTtsLanguage()
        _ttsEngine.value =
            TtsEngineId.fromPreference(sharedPreferences.getString(TtsEngineId.PREFERENCE_KEY, null))
    }

    private fun normalizedTtsLanguage(): String {
        val saved = sharedPreferences.getString("tts_language", "en") ?: "en"
        val normalized = TtsLanguageAvailability.normalizeSelection(saved).code
        if (saved != normalized) {
            sharedPreferences.edit().putString("tts_language", normalized).apply()
        }
        return normalized
    }

    fun updateBookCount() {
        viewModelScope.launch {
            val books = repository.getAllAudioBooksSync()
            _bookCount.postValue(books.size)
        }
    }

    /**
     * Requests Android's own clear-data operation. Android stops the package and clears Room,
     * preferences, files/no-backup/cache storage, WebView data and persisted URI grants as one
     * operation. Documents selected through SAF live outside the app sandbox and are not deleted.
     */
    fun resetAllData(context: Context): Boolean {
        return try {
            val activityManager = context.applicationContext
                .getSystemService(ActivityManager::class.java)
                ?: return false
            activityManager.clearApplicationUserData()
        } catch (error: Exception) {
            android.util.Log.e("SettingsViewModel", "Android rejected the clear-data request", error)
            false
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
