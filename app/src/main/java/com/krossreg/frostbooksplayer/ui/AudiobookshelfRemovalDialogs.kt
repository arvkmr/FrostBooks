package com.krossreg.frostbooksplayer.ui

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.krossreg.frostbooksplayer.R

/** Confirms removing an Audiobookshelf catalog entry from this device without affecting the server. */
fun showAudiobookshelfHideConfirmationDialog(
    context: Context,
    itemName: String,
    onConfirm: () -> Unit,
) {
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.msg_hide_audiobook)
        .setMessage(
            "Hide '$itemName' from FrostBooks on this device? " +
                "The audiobook will remain available on your Audiobookshelf server.",
        )
        .setNegativeButton(R.string.msg_cancel, null)
        .setPositiveButton(R.string.msg_hide_locally) { _, _ -> onConfirm() }
        .show()
}

/** Confirms the destructive removal of downloaded Audiobookshelf audio files. */
fun showAudiobookshelfAudioRemovalConfirmationDialog(
    context: Context,
    itemName: String,
    onConfirm: () -> Unit,
) {
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.msg_remove_downloaded_audio)
        .setMessage(
            "Permanently remove the downloaded audio for '$itemName' from this device? " +
                "The audiobook will remain in FrostBooks and can still be streamed or downloaded again.",
        )
        .setNegativeButton(R.string.msg_cancel, null)
        .setPositiveButton(R.string.msg_remove_audio) { _, _ -> onConfirm() }
        .show()
}
