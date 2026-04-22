package com.krossreg.krossbooksmanagerplayer.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val repository: AudioRepository,
    private val sharedPreferences: SharedPreferences
) : ViewModel() {

    private val _bookCount = MutableLiveData<Int>()
    val bookCount: LiveData<Int> = _bookCount

    private val _folderPath = MutableLiveData<String>()
    val folderPath: LiveData<String> = _folderPath

    init {
        updateBookCount()
        _folderPath.value = sharedPreferences.getString("books_directory", "Not selected") ?: "Not selected"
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
}
