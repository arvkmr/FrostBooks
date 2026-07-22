package com.krossreg.frostbooksplayer.cloning

import android.content.Context
import android.view.LayoutInflater
import android.widget.CheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.krossreg.frostbooksplayer.R

/** One-time, versioned consent gate for every voice-cloning workflow. */
object VoiceCloningConsent {
    private const val PREFS_NAME = "voice_cloning_consent"
    private const val KEY_TERMS_ACCEPTED_V1 = "terms_accepted_v1"

    fun hasAccepted(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TERMS_ACCEPTED_V1, false)

    fun recordAcceptance(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TERMS_ACCEPTED_V1, true)
            .apply()
    }

    fun requestAcceptance(
        context: Context,
        onAccepted: () -> Unit,
        onDeclined: () -> Unit = {},
    ) {
        if (hasAccepted(context)) {
            onAccepted()
            return
        }

        val content = LayoutInflater.from(context)
            .inflate(R.layout.dialog_voice_cloning_terms, null)
        val confirmation = content.findViewById<CheckBox>(R.id.voice_cloning_terms_confirmation)
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.voice_cloning_terms_title)
            .setView(content)
            .setNegativeButton(R.string.btn_cancel) { _, _ -> onDeclined() }
            .setPositiveButton(R.string.voice_cloning_terms_agree, null)
            .create()

        dialog.setOnShowListener {
            val agreeButton = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            agreeButton.isEnabled = confirmation.isChecked
            confirmation.setOnCheckedChangeListener { _, checked ->
                agreeButton.isEnabled = checked
            }
            agreeButton.setOnClickListener {
                if (!confirmation.isChecked) return@setOnClickListener
                recordAcceptance(context)
                dialog.dismiss()
                onAccepted()
            }
        }
        dialog.setOnCancelListener { onDeclined() }
        dialog.show()
    }
}
