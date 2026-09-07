package com.krossreg.frostbooksplayer.ui

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Confirms removing an Audiobookshelf catalog entry from this device without affecting the server. */
fun showAudiobookshelfHideConfirmationDialog(
    context: Context,
    itemName: String,
    onConfirm: () -> Unit,
) {
    MaterialAlertDialogBuilder(context)
        .setTitle("Hide audiobook?")
        .setMessage(
            "Hide '$itemName' from FrostBooks on this device? " +
                "The audiobook will remain available on your Audiobookshelf server.",
        )
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Hide locally") { _, _ -> onConfirm() }
        .show()
}

/** Confirms the destructive removal of downloaded Audiobookshelf audio files. */
fun showAudiobookshelfAudioRemovalConfirmationDialog(
    context: Context,
    itemName: String,
    onConfirm: () -> Unit,
) {
    MaterialAlertDialogBuilder(context)
        .setTitle("Remove downloaded audio?")
        .setMessage(
            "Permanently remove the downloaded audio for '$itemName' from this device? " +
                "The audiobook will remain in FrostBooks and can still be streamed or downloaded again.",
        )
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Remove audio") { _, _ -> onConfirm() }
        .show()
}
