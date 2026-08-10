package com.krossreg.frostbooksplayer.core.objects

import android.content.Context
import androidx.core.content.edit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small persistent, structured audit trail for unofficial reading-service syncs. */
object ReadingSyncLog {
    enum class Provider(val storageKey: String, val displayName: String) {
        STORYGRAPH("storygraph", "StoryGraph"),
        GOODREADS("goodreads", "Goodreads")
    }

    private const val PREFS = "reading_sync_activity_log"
    private const val MAX_ENTRIES = 500

    @Synchronized
    fun append(
        context: Context,
        provider: Provider,
        event: String,
        title: String? = null,
        author: String? = null,
        status: String? = null,
        detail: String? = null
    ) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val parts = buildList {
            add(timestamp)
            add("[${event.clean()}]")
            status?.takeIf(String::isNotBlank)?.let { add(it.clean().uppercase(Locale.US)) }
            title?.takeIf(String::isNotBlank)?.let {
                add(buildString {
                    append('“').append(it.clean()).append('”')
                    author?.takeIf(String::isNotBlank)?.let { name -> append(" — ").append(name.clean()) }
                })
            }
            detail?.takeIf(String::isNotBlank)?.let { add(it.clean()) }
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val entries = prefs.getString(provider.storageKey, null).orEmpty().lineSequence()
            .filter(String::isNotBlank).toMutableList()
        entries += parts.joinToString("  ")
        prefs.edit { putString(provider.storageKey, entries.takeLast(MAX_ENTRIES).joinToString("\n")) }
    }

    @Synchronized
    fun read(context: Context, provider: Provider): String = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(provider.storageKey, null)
        ?.takeIf(String::isNotBlank)
        ?: "No ${provider.displayName} sync activity recorded yet."

    @Synchronized
    fun clear(context: Context, provider: Provider) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { remove(provider.storageKey) }
    }

    private fun String.clean(): String = replace(Regex("\\s+"), " ").trim().take(500)
}
