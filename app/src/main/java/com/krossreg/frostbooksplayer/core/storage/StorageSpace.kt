package com.krossreg.frostbooksplayer.core.storage

import android.content.Context
import android.os.storage.StorageManager
import java.io.File

/**
 * How much room a download can actually expect to get.
 *
 * `File.usableSpace` under-reports: it ignores space the platform would reclaim from other apps'
 * caches on demand, so a device that could comfortably take a 150 MB model download can look
 * full. [StorageManager.getAllocatableBytes] accounts for that reclaimable space, which is the
 * figure the user experiences. It is queried per storage volume, so it also stays correct if the
 * app's files ever move to adopted storage.
 */
object StorageSpace {

    fun availableBytes(context: Context, directory: File): Long {
        val fallback = directory.usableSpace
        return runCatching {
            val manager = context.getSystemService(StorageManager::class.java) ?: return fallback
            val uuid = manager.getUuidForPath(directory)
            // Never report less than the plain filesystem figure: a provider that returns 0 here
            // would block a download the device can actually take.
            maxOf(manager.getAllocatableBytes(uuid), fallback)
        }.getOrDefault(fallback)
    }
}
