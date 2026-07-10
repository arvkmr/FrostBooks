package com.krossreg.frostbooksplayer.core.voice

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.pocket_tts_engine.CloneListener
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Shared voice picker dialog used by both [com.krossreg.frostbooksplayer.ui.SettingsFragment]
 * and [com.krossreg.frostbooksplayer.ui.reader.ReaderSettingsBottomSheet].
 *
 * Shows voices for [languageCode] grouped by gender, with region sub-labels.
 * On first selection, generates safetensors from the downloaded WAV via [voiceManager].
 */
object VoicePickerDialog {

    private const val HEADER = 0
    private const val ITEM = 1

    fun show(
        context: android.content.Context,
        scope: LifecycleCoroutineScope,
        languageCode: String,
        voiceManager: VoiceManager,
        currentVoiceName: String,
        showDelete: Boolean,
        isPremium: Boolean,
        onPremiumRequired: () -> Unit,
        onVoiceSelected: (Voice) -> Unit
    ) {
        val language = PocketTtsLanguage.fromCode(languageCode)
        val catalogVoices = VoiceCatalog.byLanguage(languageCode)
        val voicesDir = File(context.filesDir, "pocket_tts/voices")
        val customVoices = VoiceCatalog.findCustomVoices(voicesDir)

        val femaleVoices = catalogVoices.filter { it.gender == Gender.FEMALE }
        val maleVoices = catalogVoices.filter { it.gender == Gender.MALE }

        val hasAnyVoices = customVoices.isNotEmpty() || femaleVoices.isNotEmpty() || maleVoices.isNotEmpty()
        if (!hasAnyVoices) {
            AlertDialog.Builder(context)
                .setTitle(R.string.tts_no_voices_title)
                .setMessage(R.string.tts_no_voices_message)
                .setPositiveButton(R.string.btn_ok, null)
                .show()
            return
        }

        val dialogView = LayoutInflater.from(context).inflate(R.layout.bottom_sheet_chapters, null)
        val recyclerView = dialogView.findViewById<RecyclerView>(R.id.chapters_recycler_view)
        recyclerView.layoutManager = LinearLayoutManager(context)

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.tts_choose_voice_title)
            .setView(dialogView)
            .create()

        val items = mutableListOf<Pair<Int, Any>>()
        if (customVoices.isNotEmpty()) {
            items.add(HEADER to (context.getString(R.string.tts_custom_voices) as Any))
            customVoices.forEach { items.add(ITEM to it) }
        }
        if (femaleVoices.isNotEmpty()) {
            items.add(HEADER to (context.getString(R.string.tts_female_voices) as Any))
            femaleVoices.forEach { items.add(ITEM to it) }
        }
        if (maleVoices.isNotEmpty()) {
            items.add(HEADER to (context.getString(R.string.tts_male_voices) as Any))
            maleVoices.forEach { items.add(ITEM to it) }
        }

        val adapter = VoiceAdapter(context, items, currentVoiceName, showDelete, isPremium,
            onItemClick = { voice ->
                if (voice.isPremium && !isPremium) {
                    dialog.dismiss()
                    onPremiumRequired()
                } else if (voice.gender == Gender.UNKNOWN || voiceManager.isSafetensorsGenerated(voice)) {
                    // Custom voices already have safetensors; catalog voices may need generation.
                    dialog.dismiss()
                    onVoiceSelected(voice)
                } else {
                    dialog.dismiss()
                    showGenerationProgress(context, scope, voice, language, voiceManager, onVoiceSelected)
                }
            },
            onDelete = { voice ->
                AlertDialog.Builder(context)
                    .setTitle(context.getString(R.string.tts_delete_voice_title))
                    .setMessage(context.getString(R.string.tts_delete_voice_message, voice.displayName))
                    .setPositiveButton(context.getString(R.string.btn_delete)) { _, _ ->
                        voiceManager.deleteVoice(voice)
                        dialog.dismiss()
                        show(context, scope, languageCode, voiceManager, currentVoiceName, showDelete, isPremium, onPremiumRequired, onVoiceSelected)
                    }
                    .setNegativeButton(context.getString(R.string.btn_cancel), null)
                    .show()
            }
        )

        recyclerView.adapter = adapter
        dialog.show()
    }

    private fun showGenerationProgress(
        context: android.content.Context,
        scope: LifecycleCoroutineScope,
        voice: Voice,
        language: PocketTtsLanguage,
        voiceManager: VoiceManager,
        onComplete: (Voice) -> Unit
    ) {
        val progressView = LayoutInflater.from(context).inflate(R.layout.dialog_download_progress, null)
        val progressBar = progressView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.download_progress)
        val statusText = progressView.findViewById<TextView>(R.id.download_status)
        val fileInfoText = progressView.findViewById<TextView>(R.id.file_info)

        progressBar.isIndeterminate = true
        statusText.text = context.getString(R.string.tts_generating_voice)
        fileInfoText.text = voice.displayName

        val progressDialog = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.tts_generating_voice_title))
            .setView(progressView)
            .setCancelable(false)
            .create()

        progressDialog.show()

        scope.launch {
            val success = voiceManager.generateSafetensors(voice, language, object : CloneListener {
                override fun onProgress(message: String) {
                    context.getString(R.string.tts_generating_voice) // unused, native progress is via message
                }
            })

            withContext(Dispatchers.Main) {
                progressDialog.dismiss()
                if (success) {
                    // Check if any safetensors were generated (at least _normal)
                    if (voiceManager.isSafetensorsGenerated(voice)) {
                        onComplete(voice)
                    } else {
                        Toast.makeText(context, R.string.tts_generation_failed, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(context, R.string.tts_generation_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private class VoiceAdapter(
        private val context: android.content.Context,
        private val items: List<Pair<Int, Any>>,
        private val currentVoiceName: String,
        private val showDelete: Boolean,
        private val isPremium: Boolean,
        private val onItemClick: (Voice) -> Unit,
        private val onDelete: (Voice) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(position: Int) = items[position].first

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == HEADER) {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chapter, parent, false)
                object : RecyclerView.ViewHolder(view) {}
            } else {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_voice, parent, false)
                object : RecyclerView.ViewHolder(view) {}
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val (type, value) = items[position]
            if (type == HEADER) {
                val tv = holder.itemView.findViewById<TextView>(R.id.chapter_title)
                tv.text = value as String
                tv.setTypeface(null, android.graphics.Typeface.BOLD)
                tv.setTextColor(context.getColor(R.color.colorNeutral60))
            } else {
                val voice = value as Voice
                val nameTv = holder.itemView.findViewById<TextView>(R.id.voice_name)
                val regionTv = holder.itemView.findViewById<TextView>(R.id.voice_region)
                val btnDelete = holder.itemView.findViewById<View>(R.id.btn_delete_voice)

                nameTv.text = voice.displayName
                regionTv.text = if (voice.isPremium && !isPremium) "${voice.region}  ·  Premium" else voice.region

                // Highlight current voice
                val isCurrent = voice.name == currentVoiceName
                nameTv.setTypeface(null, if (isCurrent) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)

                holder.itemView.alpha = if (voice.isPremium && !isPremium) 0.65f else 1f
                holder.itemView.setOnClickListener { onItemClick(voice) }

                btnDelete.visibility = if (showDelete) View.VISIBLE else View.GONE
                btnDelete.setOnClickListener { onDelete(voice) }
            }
        }
    }
}
