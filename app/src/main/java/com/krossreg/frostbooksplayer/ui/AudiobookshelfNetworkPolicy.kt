package com.krossreg.frostbooksplayer.ui

import android.content.Context
import android.net.Uri
import android.net.ConnectivityManager
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.krossreg.frostbooksplayer.audiobookshelf.download.AbsDownloadSelection
import com.krossreg.frostbooksplayer.audiobookshelf.download.AudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.download.DefaultAudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import com.krossreg.frostbooksplayer.core.db.RemoteDownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.krossreg.frostbooksplayer.R

fun Fragment.withAudiobookshelfMeteredPermission(
    operation: String,
    preferenceKey: String,
    action: () -> Unit,
) {
    val context = requireContext()
    val metered = context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
    if (!metered) {
        action()
        return
    }
    val preferences = context.getSharedPreferences(
        DefaultAudiobookshelfDownloadCoordinator.PREFERENCES,
        Context.MODE_PRIVATE,
    )
    when (preferences.getString(preferenceKey, "ASK")) {
        "ALWAYS" -> action()
        "NEVER" -> Toast.makeText(
            context,
            "$operation is disabled on metered networks in Settings.",
            Toast.LENGTH_LONG,
        ).show()
        else -> MaterialAlertDialogBuilder(context)
            .setTitle(R.string.msg_use_metered_network)
            .setMessage("$operation may use a significant amount of mobile data.")
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.msg_always) { _, _ ->
                preferences.edit().putString(preferenceKey, "ALWAYS").apply()
                action()
            }
            .setPositiveButton(R.string.msg_once) { _, _ -> action() }
            .show()
    }
}

fun Fragment.openOrDownloadAudiobookshelfEbook(
    ebook: EbookEntity,
    downloads: AudiobookshelfDownloadCoordinator,
    ebookDao: EbookDao,
    open: (EbookEntity) -> Unit,
) {
    if (ebook.origin != MediaOrigin.AUDIOBOOKSHELF) {
        open(ebook)
        return
    }
    if (ebook.availability == MediaAvailability.ON_DEVICE) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val readable = runCatching {
                requireContext().contentResolver.openFileDescriptor(Uri.parse(ebook.path), "r")
                    ?.use { true } ?: false
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (readable) open(ebook)
                else {
                    ebookDao.updateRemoteDownload(
                        ebook.remoteProfileId.orEmpty(),
                        ebook.remoteItemId.orEmpty(),
                        "",
                        MediaAvailability.UNAVAILABLE,
                        RemoteDownloadState.FAILED,
                    )
                    Toast.makeText(
                        requireContext(),
                        R.string.msg_the_download_folder_is_unavailable_choose_a_new_folder,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
        return
    }
    val profileId = ebook.remoteProfileId ?: return
    val itemId = ebook.remoteItemId ?: return
    val preferences = requireContext().getSharedPreferences(
        DefaultAudiobookshelfDownloadCoordinator.PREFERENCES,
        Context.MODE_PRIVATE,
    )
    val tree = preferences.getString(DefaultAudiobookshelfDownloadCoordinator.DOWNLOAD_TREE_PREFERENCE, null)
        ?.let(Uri::parse)
    val hasPermission = tree != null && requireContext().contentResolver.persistedUriPermissions.any {
        it.uri == tree && it.isReadPermission && it.isWritePermission
    }
    if (!hasPermission) {
        Toast.makeText(
            requireContext(),
            R.string.msg_choose_an_audiobookshelf_download_folder_in_settings_f,
            Toast.LENGTH_LONG,
        ).show()
        return
    }
    withAudiobookshelfMeteredPermission(
        operation = "Downloading ${ebook.name}",
        preferenceKey = "metered_downloads",
    ) {
        val workId = downloads.enqueue(profileId, itemId, AbsDownloadSelection.EPUB)
        Toast.makeText(requireContext(), "Downloading ${ebook.name}", Toast.LENGTH_SHORT).show()
        WorkManager.getInstance(requireContext()).getWorkInfoByIdLiveData(workId)
            .observe(viewLifecycleOwner) { info ->
                when (info?.state) {
                    WorkInfo.State.SUCCEEDED -> viewLifecycleOwner.lifecycleScope.launch {
                        ebookDao.getEbookById(ebook.id)?.let(open)
                    }
                    WorkInfo.State.FAILED -> Toast.makeText(
                        requireContext(),
                        info.outputData.getString("error") ?: "EPUB download failed",
                        Toast.LENGTH_LONG,
                    ).show()
                    else -> Unit
                }
            }
    }
}
