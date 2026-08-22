package com.krossreg.frostbooksplayer.audiobookshelf.catalog

import android.content.Context
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AudiobookshelfCoverCache(
    context: Context,
    private val connection: AudiobookshelfConnectionRepository,
    private val api: AudiobookshelfApi,
) {
    private val directory = File(context.cacheDir, "audiobookshelf/covers")

    suspend fun cover(profileId: String, itemId: String): String? = withContext(Dispatchers.IO) {
        val target = File(directory, "${digest("$profileId:$itemId")}.cover")
        if (target.isFile && target.length() > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return@withContext target.absolutePath
        }
        runCatching {
            val response = connection.authorized { config ->
                api.bytes(config, "api/items/$itemId/cover?raw=1")
            }
            if (response.bytes.isEmpty()) return@runCatching null
            directory.mkdirs()
            val part = File(directory, "${target.name}.part")
            part.writeBytes(response.bytes)
            if (!part.renameTo(target)) {
                target.writeBytes(response.bytes)
                part.delete()
            }
            prune()
            target.absolutePath
        }.getOrNull()
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        directory.listFiles()?.forEach(File::delete)
    }

    private fun prune() {
        val files = directory.listFiles()?.filter(File::isFile)?.sortedByDescending(File::lastModified) ?: return
        var retained = 0L
        files.forEach { file ->
            retained += file.length()
            if (retained > MAX_CACHE_BYTES) file.delete()
        }
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX_CACHE_BYTES = 200L * 1024L * 1024L
    }
}
