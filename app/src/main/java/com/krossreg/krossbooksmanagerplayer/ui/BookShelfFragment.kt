package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.navigation.fragment.findNavController
import com.krossreg.krossbooksmanagerplayer.MainActivity
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.db.CollectionEntity

class BookShelfFragment : Fragment(), AudioRecyclerAdapter.OnItemClickListener, AudioRecyclerAdapter.OnCollectionClickListener {

    companion object {
        fun newInstance() = BookShelfFragment()
    }

    private lateinit var viewModel: BookShelfViewModel
    private lateinit var adapter: AudioRecyclerAdapter
    
    private var backButton: ImageButton? = null
    private var breadcrumbTrail: TextView? = null
    private var bookshelfTitle: TextView? = null
    private var recyclerView: RecyclerView? = null
    private var playlistStart: View? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_shelf_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        backButton = view.findViewById(R.id.back_button)
        breadcrumbTrail = view.findViewById(R.id.breadcrumb_trail)
        bookshelfTitle = view.findViewById(R.id.bookshelf_title)
        recyclerView = view.findViewById(R.id.bookshelfrecyclerview)
        playlistStart = view.findViewById(R.id.playlistStart)
        
        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val repository = AudioRepository(
                database.getAudioBookDao(), 
                database.getAudioFileDao(),
                database.getBookmarkDao(),
                database.getCollectionDao()
            )
            viewModel = ViewModelProvider(this, BookShelfViewModelFactory(repository))[BookShelfViewModel::class.java]
            
            // Setup back button
            backButton?.setOnClickListener { onBackClicked() }
            
            // Setup RecyclerView
            recyclerView?.layoutManager = LinearLayoutManager(context)
            adapter = AudioRecyclerAdapter()
            adapter.setUseListLayout(true)
            recyclerView?.adapter = adapter
            adapter.addOnClickListener(this)
            adapter.addOnCollectionClickListener(this)
            
            // Observe view mode changes
            viewModel.currentViewMode.observe(viewLifecycleOwner) { viewMode ->
                updateUIForViewMode(viewMode)
                if (viewMode == ViewMode.ROOT) {
                    // Update collections
                    viewModel.rootCollections.value?.let {
                        adapter.collections.clear()
                        adapter.collections.addAll(it)
                    }
                    // Update books
                    viewModel.rootLevelBooks.value?.let {
                        adapter.audiobooks.clear()
                        adapter.audiobooks.addAll(viewModel.getAudioBooksAsDomainModels(it))
                    }
                    adapter.notifyDataSetChanged()
                }
            }
            
            // Observe breadcrumb trail
            viewModel.breadcrumbTrail.observe(viewLifecycleOwner) { trail ->
                updateBreadcrumbUI(trail)
            }
            
            // Observe filtered books
            viewModel.filteredBooks.observe(viewLifecycleOwner) { books ->
                if (viewModel.currentViewMode.value == ViewMode.COLLECTION) {
                    adapter.audiobooks.clear()
                    if (books != null) {
                        adapter.audiobooks.addAll(books)
                    }
                    adapter.notifyDataSetChanged()
                }
            }
            
            // Observe filtered collections
            viewModel.filteredCollections.observe(viewLifecycleOwner) { collections ->
                if (viewModel.currentViewMode.value == ViewMode.COLLECTION) {
                    adapter.collections.clear()
                    if (collections != null) {
                        adapter.collections.addAll(collections)
                    }
                    adapter.notifyDataSetChanged()
                }
            }
            
            // Observe root collections
            viewModel.rootCollections.observe(viewLifecycleOwner) { collections ->
                if (viewModel.currentViewMode.value == ViewMode.ROOT && collections != null) {
                    adapter.collections.clear()
                    adapter.collections.addAll(collections)
                    adapter.notifyDataSetChanged()
                }
            }
            
            // Observe books from ViewModel
            viewModel.rootLevelBooks.observe(viewLifecycleOwner) { audioBookAndFiles ->
                if (viewModel.currentViewMode.value == ViewMode.ROOT && audioBookAndFiles != null) {
                    val audioBooks = viewModel.getAudioBooksAsDomainModels(audioBookAndFiles)
                    adapter.audiobooks.clear()
                    adapter.audiobooks.addAll(audioBooks)
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }
    
    private fun updateUIForViewMode(viewMode: ViewMode) {
        when (viewMode) {
            is ViewMode.ROOT -> {
                adapter.setViewType(AudioRecyclerAdapter.ViewType.MIXED)
                backButton?.visibility = View.GONE
                bookshelfTitle?.visibility = View.GONE
                playlistStart?.visibility = View.VISIBLE
            }
            is ViewMode.COLLECTION -> {
                adapter.setViewType(AudioRecyclerAdapter.ViewType.MIXED)
                backButton?.visibility = View.VISIBLE
                bookshelfTitle?.visibility = View.VISIBLE
                playlistStart?.visibility = View.VISIBLE
            }
        }
    }
    
    private fun updateBreadcrumbUI(trail: List<CollectionEntity>) {
        if (trail.isEmpty()) {
            backButton?.visibility = View.GONE
            breadcrumbTrail?.text = getString(R.string.bookshel_title)
            bookshelfTitle?.visibility = View.GONE
        } else {
            backButton?.visibility = View.VISIBLE
            val breadcrumbText = trail.joinToString(" > ") { it.name }
            breadcrumbTrail?.text = breadcrumbText
            bookshelfTitle?.visibility = View.VISIBLE
            bookshelfTitle?.text = "Collection"
        }
    }
    
    fun onBackClicked() {
        viewModel.navigateBack()
    }
    
    override fun onItemClick(book: AudioBook) {
        val player = PlayerInstance.getInstance()
        val currentBook = player.getCurrentBook()
        
        if (currentBook != null && currentBook.audioBookId == book.audioBookId) {
            player.play()
            findNavController().navigate(R.id.navigation_player)
        } else {
            player.setBook(book)
            // Navigate to chapters fragment with bookId
            val bundle = Bundle().apply {
                putLong("bookId", book.audioBookId)
            }
            try {
                findNavController().navigate(R.id.navigation_tracks, bundle)
            } catch (e: Exception) {
                // Fallback or log if needed
            }
        }
    }
    
    override fun onCollectionClick(collection: CollectionEntity) {
        viewModel.navigateToCollection(collection)
    }
}

// ViewModel Factory for BookShelfViewModel
class BookShelfViewModelFactory(private val repository: AudioRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(BookShelfViewModel::class.java)) {
            return BookShelfViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
