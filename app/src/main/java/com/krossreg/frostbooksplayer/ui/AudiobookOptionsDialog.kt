package com.krossreg.frostbooksplayer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity

private data class BookOption(
    val label: String,
    @param:DrawableRes val icon: Int,
    val action: () -> Unit
)

fun showAudiobookOptionsDialog(
    context: Context,
    book: AudioBook,
    onToggleFavorite: () -> Unit,
    onToggleCompleted: () -> Unit,
    onClearProgress: () -> Unit,
    onDelete: () -> Unit,
    onUpload: (() -> Unit)? = null,
) {
    val options = mutableListOf(
        BookOption(
            label = if (book.isLiked) "Remove from favorites" else "Mark as favorite",
            icon = R.drawable.ic_like,
            action = onToggleFavorite
        ),
        BookOption(
            label = if (book.isFinished) "Mark as not completed" else "Mark completed",
            icon = R.drawable.ic_check,
            action = onToggleCompleted
        )
    )

    val hasProgress = book.isFinished || book.currentIndex > 0 ||
        book.audioFileList.any { it.elapsedSeconds > 0f }
    if (hasProgress) {
        options += BookOption(
            label = "Clear progress",
            icon = R.drawable.ic_rotation_left,
            action = onClearProgress
        )
    }

    onUpload?.let { upload ->
        options += BookOption(
            label = "Upload to Audiobookshelf",
            icon = R.drawable.ic_upload_cloud,
            action = upload,
        )
    }

    options += BookOption(
        label = "Delete",
        icon = R.drawable.ic_delete_2,
        action = onDelete
    )

    showBookOptionsDialog(context, book.name, options)
}

fun showCollectionOptionsDialog(
    context: Context,
    collection: CollectionEntity,
    onUpload: () -> Unit,
) {
    showBookOptionsDialog(
        context = context,
        title = collection.name,
        options = listOf(
            BookOption(
                label = "Upload collection to Audiobookshelf",
                icon = R.drawable.ic_upload_cloud,
                action = onUpload,
            ),
        ),
    )
}

fun showEbookOptionsDialog(
    context: Context,
    ebook: EbookEntity,
    onToggleFavorite: () -> Unit,
    onToggleCompleted: () -> Unit,
    onClearProgress: () -> Unit,
    onDelete: () -> Unit
) {
    val options = mutableListOf(
        BookOption(
            label = if (ebook.isLiked) "Remove from favorites" else "Mark as favorite",
            icon = R.drawable.ic_like,
            action = onToggleFavorite
        ),
        BookOption(
            label = if (ebook.isFinished) "Mark as not completed" else "Mark completed",
            icon = R.drawable.ic_check,
            action = onToggleCompleted
        )
    )

    val hasProgress = ebook.isFinished || ebook.progressPercent > 0f ||
        ebook.lastReadPosition > 0 || ebook.lastReadChapter > 0
    if (hasProgress) {
        options += BookOption(
            label = "Clear progress",
            icon = R.drawable.ic_rotation_left,
            action = onClearProgress
        )
    }

    options += BookOption(
        label = "Delete",
        icon = R.drawable.ic_delete_2,
        action = onDelete
    )

    showBookOptionsDialog(context, ebook.name, options)
}

private fun showBookOptionsDialog(
    context: Context,
    title: String,
    options: List<BookOption>
) {
    val dialog = BottomSheetDialog(context)
    val content = LayoutInflater.from(context)
        .inflate(R.layout.dialog_audiobook_options, null, false)
    content.findViewById<TextView>(R.id.bookOptionsTitle).text = title

    val container = content.findViewById<LinearLayout>(R.id.bookOptionsContainer)
    options.forEachIndexed { index, option ->
        val row = LayoutInflater.from(context)
            .inflate(R.layout.dialog_audiobook_option_item, container, false)
        row.findViewById<ImageView>(R.id.bookOptionIcon).setImageResource(option.icon)
        row.findViewById<TextView>(R.id.bookOptionLabel).text = option.label
        row.findViewById<View>(R.id.bookOptionDivider).visibility =
            if (index == options.lastIndex) View.GONE else View.VISIBLE
        row.setOnClickListener {
            dialog.dismiss()
            option.action()
        }
        container.addView(row)
    }

    dialog.setContentView(content)
    dialog.setOnShowListener {
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.background = ColorDrawable(Color.TRANSPARENT)
    }
    dialog.show()
}
