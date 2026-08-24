package com.krossreg.frostbooksplayer.ui

import android.content.Context
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.TtsModel
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.krossreg.frostbooksplayer.PocketTtsAssetManager
import com.krossreg.frostbooksplayer.R

/** Confirms a missing core model download without prompting for voice-only downloads. */
object TtsCoreDownloadConfirmation {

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

        val languageName = language.name.lowercase().replaceFirstChar { it.uppercase() }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.tts_core_download_title)
            .setMessage(
                context.getString(
                    R.string.tts_core_download_message,
                    languageName,
                    PocketTtsAssetManager.APPROXIMATE_MODEL_DOWNLOAD_SIZE_MB,
                )
            )
            .setNegativeButton(R.string.btn_cancel) { _, _ -> onCancelled() }
            .setPositiveButton(R.string.dialog_download) { _, _ -> onReady(true) }
            .setOnCancelListener { onCancelled() }
            .show()
    }

    /** True when the full Supertonic-3 bundle is already on disk — no prompt needed. */
    fun areSupertonicModelsReady(context: Context): Boolean =
        ModelManager.areTtsModelsReady(context.applicationContext, ttsModel = TtsModel.SUPERTONIC)

    /**
     * Same one-time gate as [requestIfNeeded], for the Supertonic-3 download.
     * The bundle streams from HuggingFace through the SDK's ModelManager with
     * resume support; size is intentionally not quoted because the SDK does
     * not publish a stable total up front.
     */
    fun requestSupertonicIfNeeded(
        context: Context,
        onReady: (allowModelDownload: Boolean) -> Unit,
        onCancelled: () -> Unit = {},
    ) {
        if (areSupertonicModelsReady(context)) {
            onReady(false)
            return
        }

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.tts_supertonic_download_title)
            .setMessage(R.string.tts_supertonic_download_message)
            .setNegativeButton(R.string.btn_cancel) { _, _ -> onCancelled() }
            .setPositiveButton(R.string.dialog_download) { _, _ -> onReady(true) }
            .setOnCancelListener { onCancelled() }
            .show()
    }
}
