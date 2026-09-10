package com.krossreg.frostbooksplayer.ui

import android.content.Context
import android.net.ConnectivityManager
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.krossreg.frostbooksplayer.PocketTtsAssetManager
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.storage.StorageSpace

/** Confirms a missing core model download without prompting for voice-only downloads. */
object TtsCoreDownloadConfirmation {

    /** Head-room left free so the download cannot consume the last of the user's storage. */
    private const val STORAGE_HEADROOM_BYTES = 64L * 1024 * 1024
    private const val BYTES_PER_MB = 1024L * 1024L

    fun requestIfNeeded(
        context: Context,
        language: PocketTtsLanguage,
        onReady: (allowCoreModelDownload: Boolean) -> Unit,
        onCancelled: () -> Unit = {},
    ) {
        val assets = PocketTtsAssetManager(context.applicationContext)
        if (assets.areModelsDownloaded(language)) {
            onReady(false)
            return
        }

        // Refuse up front rather than failing part-way through a 150 MB download. The manager
        // repeats this check when the download actually starts; this one exists so the user is
        // told what is wrong while there is still a dialog in front of them.
        val requiredBytes = assets.modelDownloadBytes(language)
        val availableBytes = StorageSpace.availableBytes(
            context.applicationContext,
            context.applicationContext.filesDir,
        )
        if (availableBytes < requiredBytes + STORAGE_HEADROOM_BYTES) {
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.download_storage_title)
                .setMessage(
                    context.getString(
                        R.string.download_storage_message,
                        requiredBytes / BYTES_PER_MB,
                        availableBytes / BYTES_PER_MB,
                    )
                )
                .setPositiveButton(android.R.string.ok) { _, _ -> onCancelled() }
                .setOnCancelListener { onCancelled() }
                .show()
            return
        }

        val languageName = language.name.lowercase().replaceFirstChar { it.uppercase() }
        val message = buildString {
            append(
                context.getString(
                    R.string.tts_core_download_message,
                    languageName,
                    assets.modelDownloadSizeMb(language),
                )
            )
            // The size alone does not tell someone on cellular what it will cost them.
            if (isMetered(context)) {
                append("\n\n")
                append(context.getString(R.string.download_metered_warning))
            }
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.tts_core_download_title)
            .setMessage(message)
            .setNegativeButton(R.string.btn_cancel) { _, _ -> onCancelled() }
            .setPositiveButton(R.string.dialog_download) { _, _ -> onReady(true) }
            .setOnCancelListener { onCancelled() }
            .show()
    }

    fun isMetered(context: Context): Boolean =
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
}
