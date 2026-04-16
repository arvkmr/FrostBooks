package com.krossreg.krossbooksmanagerplayer.ui

import android.app.AlertDialog
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import com.krossreg.krossbooksmanagerplayer.core.PlayListener
import com.krossreg.krossbooksmanagerplayer.core.State
import com.krossreg.krossbooksmanagerplayer.core.StateListener
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.Bookmark

/**
 * A simple [Fragment] subclass.
 * Use the [PlayerFragment.newInstance] factory method to
 * create an instance of this fragment.
 */
class PlayerFragment : Fragment(), PlayListener, StateListener {

    private lateinit var player: com.krossreg.krossbooksmanagerplayer.core.AudioBookPlayer
    private lateinit var viewModel: BookmarksViewModel
    private lateinit var adapter: BookmarksRecyclerAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = PlayerInstance.getInstance()
        player.addPlayListener(this)
        player.addStateListener(this)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.player_fragment, container, false)
    }

    private lateinit var stopBtn: ImageButton
    private lateinit var progressBar: ProgressBar
    private lateinit var trackStart: TextView
    private lateinit var trackEnd: TextView
    private lateinit var bookTitle: TextView
    private lateinit var author: TextView
    private lateinit var coverImg: ImageView

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        stopBtn = view.findViewById(R.id.stopBtn)
        progressBar = view.findViewById(R.id.progressBar)
        trackStart = view.findViewById(R.id.trackStart)
        trackEnd = view.findViewById(R.id.trackEnd)
        bookTitle = view.findViewById(R.id.bookTitle)
        author = view.findViewById(R.id.author)
        coverImg = view.findViewById(R.id.coverImg)

        val backBtn = view.findViewById<ImageButton>(R.id.backBtn)
        val forwardBtn = view.findViewById<ImageButton>(R.id.forwardBtn)
        val leftRotate = view.findViewById<ImageButton>(R.id.leftRotate)
        val rightRotate = view.findViewById<ImageButton>(R.id.rightRotate)
        val bookmarkBtn = view.findViewById<ImageButton>(R.id.bookmark)
        
        val database = AudioDatabase.getDatabase(requireContext())
        val repository = AudioRepository(
            database.getAudioBookDao(),
            database.getAudioFileDao(),
            database.getBookmarkDao(),
            database.getCollectionDao()
        )
        viewModel = ViewModelProvider(this, BookmarksViewModelFactory(repository))[BookmarksViewModel::class.java]
        
        adapter = BookmarksRecyclerAdapter()
        adapter.setOnItemClick { bookmark ->
            seekToBookmark(bookmark)
        }
        adapter.setOnDeleteClick { bookmark ->
            deleteBookmark(bookmark)
        }
        adapter.setOnEditClick { bookmark ->
            editBookmark(bookmark)
        }
        
        // Setup button click listeners
        stopBtn.setOnClickListener {
            if (player.state == State.PLAYING) {
                player.pause()
            } else {
                player.play()
            }
        }
        
        backBtn.setOnClickListener {
            player.seekCurrentBookBy(-15f)
        }
        
        forwardBtn.setOnClickListener {
            player.seekCurrentBookBy(15f)
        }
        
        // Skip button (leftRotate) is used for skipping
        leftRotate.setOnClickListener {
            player.skip()
        }
        
        rightRotate.setOnClickListener {
            // Previous track functionality
            player.previous()
        }
        
        bookmarkBtn.setOnClickListener {
            showBookmarkOptions()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        player.removePlayListener(this)
        player.removeStateListener(this)
    }

    private fun showBookmarkOptions() {
        val options = arrayOf("Add Bookmark", "View All Bookmarks", "Cancel")
        AlertDialog.Builder(context)
            .setTitle("Bookmarks")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAddBookmarkDialog()
                    1 -> showAllBookmarksDialog()
                }
            }
            .show()
    }

    private fun showAddBookmarkDialog() {
        val editText = EditText(context)
        editText.hint = "Add a note (optional)"
        editText.inputType = android.text.InputType.TYPE_CLASS_TEXT

        AlertDialog.Builder(context)
            .setTitle("Add Bookmark")
            .setView(editText)
            .setPositiveButton("Save") { _, _ ->
                val note = editText.text.toString()
                addBookmark(note)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addBookmark(note: String) {
        val currentBook = player.getCurrentBook() ?: return
        val currentFile = player.getCurrentFile() ?: return
        val currentPosition = player.getCurrentPosition()

        val bookmark = Bookmark(
            audioBookId = currentBook.audioBookId,
            audioFileId = currentFile.path,
            timestamp = currentPosition,
            note = note,
            chapterIndex = currentBook.audioFileList.indexOf(currentFile)
        )

        viewModel.insertBookmark(Bookmark.toEntity(bookmark))

        Toast.makeText(
            context,
            "Bookmark saved at ${formatTime(currentPosition)}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showAllBookmarksDialog() {
        val currentBook = player.getCurrentBook() ?: return
        val bookmarksLiveData = viewModel.getBookmarksForBook(currentBook.audioBookId)

        val dialogView = layoutInflater.inflate(R.layout.dialog_bookmark_list, null)
        val recyclerView = dialogView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.bookmarksRecyclerView)
        recyclerView.layoutManager = LinearLayoutManager(context)
        recyclerView.adapter = adapter

        val dialog = AlertDialog.Builder(context)
            .setTitle("Bookmarks")
            .setView(dialogView)
            .setPositiveButton("Close", null)
            .create()

        dialog.show()

        bookmarksLiveData.observe(viewLifecycleOwner) { bookmarkEntities ->
            adapter.submitList(bookmarkEntities.map { Bookmark.fromEntity(it) })
        }
    }

    private fun seekToBookmark(bookmark: Bookmark) {
        val currentBook = player.getCurrentBook() ?: return
        val targetFile = currentBook.audioFileList.find { it.path == bookmark.audioFileId }
        
        if (targetFile != null) {
            player.resumeFromBookmark(bookmark)
            Toast.makeText(context, "Seeking to bookmark", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteBookmark(bookmark: Bookmark) {
        viewModel.deleteBookmark(Bookmark.toEntity(bookmark))
        Toast.makeText(context, "Bookmark deleted", Toast.LENGTH_SHORT).show()
    }

    private fun editBookmark(bookmark: Bookmark) {
        val editText = EditText(context)
        editText.setText(bookmark.note)
        editText.hint = "Edit note"
        editText.inputType = android.text.InputType.TYPE_CLASS_TEXT

        AlertDialog.Builder(context)
            .setTitle("Edit Bookmark")
            .setView(editText)
            .setPositiveButton("Save") { _, _ ->
                val updatedNote = editText.text.toString()
                val updatedBookmark = bookmark.copy(note = updatedNote)
                viewModel.updateBookmark(Bookmark.toEntity(updatedBookmark))
                Toast.makeText(context, "Bookmark updated", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    companion object {
        @JvmStatic
        fun newInstance() = PlayerFragment()
    }

    class BookmarksViewModelFactory(private val repository: AudioRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(BookmarksViewModel::class.java)) {
                return BookmarksViewModel(repository) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float
    ) {
        progressBar.progress = elapsedTime.toInt()
        progressBar.max = duration.toInt()
        
        // Update time display
        trackStart.text = formatTime(elapsedTime)
        trackEnd.text = formatTime(duration)
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        bookTitle.text = book.name
        author.text = book.author
        
        if (book.albumArtURL.isNotEmpty()) {
            val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ImageDecoder.decodeBitmap(
                    ImageDecoder.createSource(
                        requireContext().contentResolver,
                        Uri.parse(book.albumArtURL)
                    )
                )
            } else {
                MediaStore.Images.Media.getBitmap(
                    requireContext().contentResolver,
                    Uri.parse(book.albumArtURL)
                )
            }
            coverImg.setImageBitmap(bitmap)
        }
    }

    override fun onStateChanged(state: State) {
        // Update play/pause button based on state
        stopBtn.setImageResource(
            if (state == State.PLAYING) R.drawable.ic_btn_stop else R.drawable.ic_btn_play
        )
    }

    private fun formatTime(seconds: Float): String {
        val totalSeconds = seconds.toInt()
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60
        
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format("%d:%02d", minutes, secs)
        }
    }
}