package com.krossreg.frostbooksplayer.ui

import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.Bookmark
import kotlinx.coroutines.launch
import java.io.File

class BookmarksFragment : Fragment() {

    companion object {
        fun newInstance() = BookmarksFragment()
    }

    private lateinit var viewModel: BookmarksViewModel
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

        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val repository = AudioRepository(
                database.getAudioBookDao(),
                database.getAudioFileDao(),
                database.getBookmarkDao(),
                database.getCollectionDao(),
                database.getEbookDao()
            )
            viewModel = ViewModelProvider(this, BookmarksViewModelFactory(repository))[BookmarksViewModel::class.java]
            
            val recyclerView: RecyclerView = view.findViewById(R.id.bookmarkrecyclerview)
            recyclerView.layoutManager = LinearLayoutManager(context)
            adapter = BookmarksRecyclerAdapter()
            recyclerView.adapter = adapter
            
            val audioBookId = arguments?.getLong("audioBookId", -1L) ?: -1L
            if (audioBookId != -1L) {
                // Load specific book details
                viewLifecycleOwner.lifecycleScope.launch {
                    val bookWithFiles = repository.getAudioBookById(audioBookId)
                    bookWithFiles?.let {
                        bookTitle.text = it.book.name
                        author.text = it.book.author
                        loadCover(it.book.imageURL)
                    }
                }

                viewModel.getBookmarksForBook(audioBookId).observe(viewLifecycleOwner) { bookmarkEntities ->
                    adapter.submitList(bookmarkEntities.map { Bookmark.fromEntity(it) })
                }
            } else {
                // Load all bookmarks if no book ID is provided
                bookTitle.text = "All Bookmarks"
                author.text = ""
                viewModel.bookmarks.observe(viewLifecycleOwner) { bookmarkEntities ->
                    adapter.submitList(bookmarkEntities.map { Bookmark.fromEntity(it) })
                }
            }
        }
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
                    val bitmap = BitmapFactory.decodeFile(albumArtURL)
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

class BookmarksViewModelFactory(private val repository: AudioRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(BookmarksViewModel::class.java)) {
            return BookmarksViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
