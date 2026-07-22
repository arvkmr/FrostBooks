package com.krossreg.frostbooksplayer.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.voice.TtsPreparationListener

/** Shared progress dialog for lazy TTS downloads and on-device processing. */
class TtsPreparationDialog(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val content = LayoutInflater.from(context).inflate(R.layout.dialog_download_progress, null)
    private val progressBar = content.findViewById<LinearProgressIndicator>(R.id.download_progress)
    private val statusText = content.findViewById<TextView>(R.id.download_status)
    private val fileInfoText = content.findViewById<TextView>(R.id.file_info)
    private val dialog = AlertDialog.Builder(context)
        .setTitle(R.string.tts_preparing_assets_title)
        .setView(content)
        .setCancelable(false)
        .create()

    val listener: TtsPreparationListener = object : TtsPreparationListener {
        override fun onProgress(message: String) {
            updateProcessing(message)
        }

        override fun onAssetProgress(
            fileName: String,
            progress: Int,
            totalFiles: Int,
            currentFileIndex: Int,
        ) {
            updateDownload(fileName, progress, totalFiles, currentFileIndex)
        }
    }

    fun show() = onMain {
        updateProcessingViews(context.getString(R.string.tts_preparing_assets))
        if (!dialog.isShowing) dialog.show()
    }

    fun updateProcessing(message: String) = onMain {
        updateProcessingViews(message)
    }

    fun dismiss() = onMain {
        if (dialog.isShowing) dialog.dismiss()
    }

    private fun updateDownload(
        fileName: String,
        progress: Int,
        totalFiles: Int,
        currentFileIndex: Int,
    ) = onMain {
        progressBar.isIndeterminate = false
        progressBar.setProgressCompat(progress.coerceIn(0, 100), true)
        statusText.text = context.getString(
            R.string.tts_downloading_asset_count,
            currentFileIndex,
            totalFiles,
        )
        fileInfoText.visibility = View.VISIBLE
        fileInfoText.text = context.getString(
            R.string.tts_downloading_asset_detail,
            fileName,
            progress.coerceIn(0, 100),
        )
    }

    private fun updateProcessingViews(message: String) {
        progressBar.isIndeterminate = true
        statusText.text = message
        fileInfoText.text = ""
        fileInfoText.visibility = View.GONE
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }
}
