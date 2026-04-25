package com.krossreg.frostbooksplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.navigation.fragment.findNavController
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity

class BookShelfFragment : Fragment(), AudioRecyclerAdapter.OnItemClickListener, AudioRecyclerAdapter.OnCollectionClickListener {

    companion object {
        fun newInstance() = BookShelfFragment()
    }

    private lateinit var viewModel: BookShelfViewModel
    private lateinit var adapter: AudioRecyclerAdapter
    
    private var backButton: ImageButton? = null
    private var btnToggleLayout: ImageButton? = null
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
        btnToggleLayout = view.findViewById(R.id.btn_toggle_layout)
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
            
            // Handle system back button
            requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (viewModel.currentViewMode.value != ViewMode.ROOT) {
                        viewModel.navigateBack()
                    } else {
                        isEnabled = false
                        requireActivity().onBackPressedDispatcher.onBackPressed()
                    }
                }
            })

            // Setup back button
            backButton?.setOnClickListener { onBackClicked() }
            
            // Setup RecyclerView
            val sharedPrefs = requireContext().getSharedPreferences("shelf_prefs", android.content.Context.MODE_PRIVATE)
            val isGrid = sharedPrefs.getBoolean("audio_shelf_grid", false)
            
            updateLayoutManager(isGrid)
            adapter = AudioRecyclerAdapter(repository)
            adapter.setUseListLayout(!isGrid)
            recyclerView?.adapter = adapter
            adapter.addOnClickListener(this)
            adapter.addOnCollectionClickListener(this)
            
            btnToggleLayout?.setImageResource(if (isGrid) R.drawable.ic_list else R.drawable.ic_grid)
            btnToggleLayout?.setOnClickListener {
                val currentGrid = sharedPrefs.getBoolean("audio_shelf_grid", false)
                val newGrid = !currentGrid
                sharedPrefs.edit().putBoolean("audio_shelf_grid", newGrid).apply()
                
                updateLayoutManager(newGrid)
                adapter.setUseListLayout(!newGrid)
                btnToggleLayout?.setImageResource(if (newGrid) R.drawable.ic_list else R.drawable.ic_grid)
            }
            
            // Observe view mode changes
            viewModel.currentViewMode.observe(viewLifecycleOwner) { viewMode ->
                updateUIForViewMode(viewMode)
                if (viewMode == ViewMode.ROOT) {
                    // Update collections
                    viewModel.rootCollections.value?.let {
                        adapter.setCollections(it)
                    }
                    // Update books - use setAudioBooks instead of notifyDataSetChanged for smooth updates
                    viewModel.rootLevelBooks.value?.let {
                        adapter.setAudioBooks(viewModel.getAudioBooksAsDomainModels(it))
                    }
                }
            }
            
            // Observe breadcrumb trail
            viewModel.breadcrumbTrail.observe(viewLifecycleOwner) { trail ->
                updateBreadcrumbUI(trail)
            }
            
            // Observe filtered books - use setAudioBooks for smooth updates
            viewModel.filteredBooks.observe(viewLifecycleOwner) { books ->
                if (viewModel.currentViewMode.value == ViewMode.COLLECTION) {
                    if (books != null) {
                        adapter.setAudioBooks(books)
                    }
                }
            }
            
            // Observe filtered collections
            viewModel.filteredCollections.observe(viewLifecycleOwner) { collections ->
                if (viewModel.currentViewMode.value == ViewMode.COLLECTION) {
                    if (collections != null) {
                        adapter.setCollections(collections)
                    }
                }
            }
            
            // Observe root collections - use setAudioBooks for smooth updates
            viewModel.rootCollections.observe(viewLifecycleOwner) { collections ->
                if (viewModel.currentViewMode.value == ViewMode.ROOT && collections != null) {
                    adapter.setCollections(collections)
                }
            }
            
            // Observe books from ViewModel - use setAudioBooks instead of notifyDataSetChanged
            viewModel.rootLevelBooks.observe(viewLifecycleOwner) { audioBookAndFiles ->
                if (viewModel.currentViewMode.value == ViewMode.ROOT && audioBookAndFiles != null) {
                    val audioBooks = viewModel.getAudioBooksAsDomainModels(audioBookAndFiles)
                    adapter.setAudioBooks(audioBooks)
                }
            }
        }
    }
    
    private fun updateLayoutManager(isGrid: Boolean) {
        recyclerView?.layoutManager = if (isGrid) {
            androidx.recyclerview.widget.GridLayoutManager(context, 3)
        } else {
            LinearLayoutManager(context)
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
