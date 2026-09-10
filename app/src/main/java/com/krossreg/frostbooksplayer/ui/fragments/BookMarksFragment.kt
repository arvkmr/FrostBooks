package com.krossreg.frostbooksplayer.ui.fragments

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.Bookmark
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.ui.adapters.BookmarksRecyclerAdapter
import com.krossreg.frostbooksplayer.ui.viewmodels.BookmarksViewModel
import com.krossreg.frostbooksplayer.utils.ImageUtils
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@AndroidEntryPoint
class BookmarksFragment : Fragment() {

    companion object {
        fun newInstance() = BookmarksFragment()
    }

    private val viewModel: BookmarksViewModel by viewModels()
    @Inject lateinit var repository: AudioRepository
    private lateinit var adapter: BookmarksRecyclerAdapter

    private lateinit var bookTitle: TextView
    private lateinit var author: TextView
    private lateinit var coverImg: ImageView

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.bookmarks_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        bookTitle = view.findViewById(R.id.bookTitle)
        author = view.findViewById(R.id.author)
        coverImg = view.findViewById(R.id.trackCover)
        val backBtn = view.findViewById<ImageButton>(R.id.previous)
        backBtn.setOnClickListener {
            findNavController().popBackStack()
        }

        val recyclerView: RecyclerView = view.findViewById(R.id.bookmarkrecyclerview)
        val emptyState: View = view.findViewById(R.id.bookmarksEmptyState)
        recyclerView.layoutManager = LinearLayoutManager(context)
        adapter = BookmarksRecyclerAdapter()
        recyclerView.adapter = adapter
        adapter.setOnItemClick(::seekToBookmark)
        adapter.setOnEditClick(::editBookmark)
        adapter.setOnDeleteClick(::deleteBookmark)

        val audioBookId = arguments?.getLong("audioBookId", -1L) ?: -1L
        if (audioBookId != -1L) {
            // Load specific book details
            viewLifecycleOwner.lifecycleScope.launch {
                val bookWithFiles = repository.getAudioBookById(audioBookId)
                if (bookWithFiles != null) {
                    bookTitle.text = bookWithFiles.book.name
                    author.text = bookWithFiles.book.author
                    loadCover(bookWithFiles.book.imageURL)
                } else {
                    bookTitle.setText(R.string.bookmarks_unknown_book)
                    author.text = ""
                    coverImg.setImageResource(R.drawable.book_default)
                }
            }

            viewModel.getBookmarksForBook(audioBookId).observe(viewLifecycleOwner) { bookmarkEntities ->
                adapter.submitList(bookmarkEntities.map { Bookmark.fromEntity(it) })
                showEmptyState(recyclerView, emptyState, bookmarkEntities.isEmpty())
            }
        } else {
            view.findViewById<TextView>(R.id.bookmarkScreenTitle).setText(R.string.bookmarks_all)
            view.findViewById<View>(R.id.bookmarkBookSummary).isVisible = false
            viewModel.bookmarkSections.observe(viewLifecycleOwner) { sections ->
                adapter.submitSections(sections)
                showEmptyState(recyclerView, emptyState, sections.isEmpty())
            }
        }
    }

    private fun showEmptyState(recyclerView: RecyclerView, emptyState: View, isEmpty: Boolean) {
        recyclerView.isVisible = !isEmpty
        emptyState.isVisible = isEmpty
    }

    private fun seekToBookmark(bookmark: Bookmark) {
        val player = PlayerInstance.getInstance()
        if (player.getCurrentBook()?.audioBookId != bookmark.audioBookId) {
            Toast.makeText(context, R.string.msg_open_the_book_to_resume_this_bookmark, Toast.LENGTH_SHORT).show()
            return
        }

        player.resumeFromBookmark(bookmark)
        Toast.makeText(context, R.string.msg_seeking_to_bookmark, Toast.LENGTH_SHORT).show()
        findNavController().popBackStack()
    }

    private fun deleteBookmark(bookmark: Bookmark) {
        viewModel.deleteBookmark(Bookmark.toEntity(bookmark))
        Toast.makeText(context, R.string.msg_bookmark_deleted, Toast.LENGTH_SHORT).show()
    }

    private fun editBookmark(bookmark: Bookmark) {
        val editText = EditText(requireContext()).apply {
            setText(bookmark.note)
            hint = "Edit note"
            inputType = InputType.TYPE_CLASS_TEXT
        }

        AlertDialog.Builder(requireContext())
            .setTitle(R.string.msg_edit_bookmark)
            .setView(editText)
            .setPositiveButton(R.string.msg_save) { _, _ ->
                viewModel.updateBookmark(Bookmark.toEntity(bookmark.copy(note = editText.text.toString())))
                Toast.makeText(context, R.string.msg_bookmark_updated, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.msg_cancel, null)
            .show()
    }

    private fun loadCover(albumArtURL: String) {
        if (albumArtURL.isEmpty()) {
            coverImg.setImageResource(R.drawable.book_default)
            return
        }

        try {
            val uri = Uri.parse(albumArtURL)
            if (albumArtURL.startsWith("content://") || albumArtURL.startsWith("file://")) {
                coverImg.setImageURI(uri)
            } else {
                val imgFile = File(albumArtURL)
                if (imgFile.exists()) {
                    val bitmap = ImageUtils.decodeSampledBitmapFromFile(albumArtURL, 512, 512)
                    coverImg.setImageBitmap(bitmap)
                } else {
                    coverImg.setImageResource(R.drawable.book_default)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            coverImg.setImageResource(R.drawable.book_default)
        }
    }
}
