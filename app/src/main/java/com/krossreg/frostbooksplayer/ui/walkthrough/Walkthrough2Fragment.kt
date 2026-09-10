package com.krossreg.frostbooksplayer.ui.walkthrough

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.EbookScanner
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository

class Walkthrough2Fragment : Fragment() {

    private lateinit var selectAudiobooksBtn: Button
    private lateinit var selectEbooksBtn: Button
    private var isAudiobooksSelected = false
    private var isEbooksSelected = false

    private val audiobookFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                val contentResolver = requireContext().contentResolver
                val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, takeFlags)

                startAudiobookScanning(uri)

                val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                sharedPref.edit().putString(getString(R.string.pref_key_books_directory), uri.toString()).apply()

                isAudiobooksSelected = true
                updateUI()
            }
        }
    }

    private val ebookFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                val contentResolver = requireContext().contentResolver
                val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, takeFlags)

                startEbookScanning(uri)

                val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                sharedPref.edit().putString(getString(R.string.pref_key_ebooks_directory), uri.toString()).apply()

                isEbooksSelected = true
                updateUI()
            }
        }
    }

    companion object {
        fun newInstance(): Walkthrough2Fragment {
            return Walkthrough2Fragment()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflater.inflate(R.layout.walkthrough_2, container, false)

        // Setup skip button
        val skipBtn = view.findViewById<TextView>(R.id.skip2)
        skipBtn.setOnClickListener {
            (activity as? WalkthroughActivity)?.finishWalkthrough()
        }

        // TTS setup is deferred until narration is first requested. The final
        // walkthrough page only confirms that onboarding is complete.
        val nextBtn = view.findViewById<TextView>(R.id.next2)
        nextBtn.setOnClickListener {
            (activity as? WalkthroughActivity)?.navigateToFinalStep()
        }

        selectAudiobooksBtn = view.findViewById(R.id.select_audiobooks_btn)
        selectAudiobooksBtn.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            audiobookFolderPickerLauncher.launch(intent)
        }

        selectEbooksBtn = view.findViewById(R.id.select_ebooks_btn)
        selectEbooksBtn.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            ebookFolderPickerLauncher.launch(intent)
        }

        updateUI()

        return view
    }

    private fun startAudiobookScanning(uri: Uri) {
        val db = AudioDatabase.getDatabase(requireContext())
        val repository = AudioRepository(
            db.getAudioBookDao(),
            db.getAudioFileDao(),
            db.getBookmarkDao(),
            db.getCollectionDao(),
            db.getEbookDao()
        )

        LibraryBuilderSAF(uri, requireContext(), repository).scanAsync()
        Toast.makeText(requireContext(), R.string.msg_scanning_audiobooks, Toast.LENGTH_SHORT).show()
    }

    private fun startEbookScanning(uri: Uri) {
        val db = AudioDatabase.getDatabase(requireContext())
        EbookScanner(uri, requireContext(), db.getEbookDao()).scanAsync()
        Toast.makeText(requireContext(), R.string.msg_scanning_ebooks, Toast.LENGTH_SHORT).show()
    }

    private fun updateUI() {
        if (isAudiobooksSelected) {
            selectAudiobooksBtn.text = getString(R.string.audiobooks_selected)
            selectAudiobooksBtn.isEnabled = false
            selectAudiobooksBtn.alpha = 0.6f
        } else {
            selectAudiobooksBtn.text = getString(R.string.select_library_folder)
            selectAudiobooksBtn.isEnabled = true
            selectAudiobooksBtn.alpha = 1.0f
        }

        if (isEbooksSelected) {
            selectEbooksBtn.text = getString(R.string.ebooks_selected)
            selectEbooksBtn.isEnabled = false
            selectEbooksBtn.alpha = 0.6f
        } else {
            selectEbooksBtn.text = getString(R.string.select_ebooks_folder)
            selectEbooksBtn.isEnabled = true
            selectEbooksBtn.alpha = 1.0f
        }
    }
}
