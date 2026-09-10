package com.krossreg.frostbooksplayer.ui

import android.content.Context
import android.net.Uri
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.krossreg.frostbooksplayer.R

/** How many file names to list before collapsing the rest into "…and N more". */
private const val MAX_FILES_SHOWN = 10

/**
 * Shows the two-step delete confirmation used by both the audiobook and ebook shelves.
 *
 * **First dialog** confirms removing [itemName] from the library and offers a red, opt-in checkbox
 * to *also* permanently delete the underlying files. Ticking the box reveals the list of files that
 * would be removed (in red). Leaving it unticked and pressing Delete runs [onDeleteLibraryOnly]
 * (the existing exclude-from-library behaviour, files untouched).
 *
 * **Second dialog** only appears when the box is ticked: it forces an explicit
 * "this cannot be undone" confirmation before [onDeleteWithFiles] runs.
 *
 * [onDismissNoAction] fires whenever the flow ends without deleting (cancel/back) so the caller can
 * reset swipe state. The action callbacks are responsible for their own swipe reset.
 */
fun showDeleteWithFilesDialog(
    context: Context,
    itemName: String,
    typeLabel: String,
    fileUris: List<String>,
    onDeleteLibraryOnly: () -> Unit,
    onDeleteWithFiles: () -> Unit,
    onDismissNoAction: () -> Unit
) {
    val distinctUris = fileUris.filter { it.isNotBlank() }.distinct()

    val view = View.inflate(context, R.layout.dialog_delete_with_files, null)
    val message = view.findViewById<TextView>(R.id.delete_message)
    val checkbox = view.findViewById<CheckBox>(R.id.delete_files_checkbox)
    val warning = view.findViewById<TextView>(R.id.delete_files_warning)
    val fileList = view.findViewById<TextView>(R.id.delete_files_list)

    message.text = "Remove '$itemName' from your library? By default the files stay on your device."
    fileList.text = buildFileListText(distinctUris)

    // Nothing to delete on disk → keep the opt-in disabled rather than offering a no-op.
    checkbox.isEnabled = distinctUris.isNotEmpty()
    checkbox.setOnCheckedChangeListener { _, checked ->
        val vis = if (checked) View.VISIBLE else View.GONE
        warning.visibility = vis
        fileList.visibility = vis
    }

    MaterialAlertDialogBuilder(context)
        .setTitle("Delete $typeLabel")
        .setView(view)
        .setPositiveButton(R.string.msg_delete) { _, _ ->
            if (checkbox.isChecked && distinctUris.isNotEmpty()) {
                confirmFileDeletion(context, itemName, distinctUris.size, onDeleteWithFiles, onDismissNoAction)
            } else {
                onDeleteLibraryOnly()
            }
        }
        .setNegativeButton(R.string.msg_cancel) { dialog, _ ->
            dialog.dismiss()
            onDismissNoAction()
        }
        .setOnCancelListener { onDismissNoAction() }
        .show()
}

/** Second-stage, hard-to-miss confirmation gating the irreversible file deletion. */
private fun confirmFileDeletion(
    context: Context,
    itemName: String,
    fileCount: Int,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    val files = if (fileCount == 1) "1 file" else "$fileCount files"
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.msg_permanently_delete_files)
        .setMessage(
            "This will permanently delete $files for '$itemName' from your device. " +
                "This action cannot be undone."
        )
        .setPositiveButton(R.string.msg_delete_files) { _, _ -> onConfirm() }
        .setNegativeButton(R.string.msg_cancel) { dialog, _ ->
            dialog.dismiss()
            onCancel()
        }
        .setOnCancelListener { onCancel() }
        .show()
}

private fun buildFileListText(uris: List<String>): String {
    val names = uris.map { displayNameOf(it) }
    val shown = names.take(MAX_FILES_SHOWN).joinToString("\n") { "•  $it" }
    val remaining = names.size - MAX_FILES_SHOWN
    return if (remaining > 0) "$shown\n•  …and $remaining more" else shown
}

/** Best-effort human-readable file name from a SAF document URI (or the raw string on failure). */
private fun displayNameOf(uriString: String): String = try {
    val last = Uri.parse(uriString).lastPathSegment ?: uriString
    last.substringAfterLast('/').ifBlank { last }
} catch (e: Exception) {
    uriString
}
