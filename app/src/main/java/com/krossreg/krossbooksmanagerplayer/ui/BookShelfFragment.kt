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
            }
            
            // Observe breadcrumb trail
            viewModel.breadcrumbTrail.observe(viewLifecycleOwner) { trail ->
                updateBreadcrumbUI(trail)
            }
            
            // Observe filtered books
            viewModel.filteredBooks.observe(viewLifecycleOwner) { books ->
                books?.let {
                    adapter.audiobooks.clear()
                    adapter.audiobooks.addAll(it)
                    adapter.notifyDataSetChanged()
                }
            }
            
            // Observe filtered collections
            viewModel.filteredCollections.observe(viewLifecycleOwner) { collections ->
                collections?.let {
                    adapter.collections.clear()
                    adapter.collections.addAll(it)
                    adapter.notifyDataSetChanged()
                }
            }
            
            // Observe root collections
            viewModel.rootCollections.observe(viewLifecycleOwner) { collections ->
                if (viewModel.currentViewMode.value == ViewMode.ROOT) {
                    adapter.collections.clear()
                    adapter.collections.addAll(collections)
                    adapter.notifyDataSetChanged()
                }
            }
            
            // Observe books from ViewModel
            viewModel.rootLevelBooks.observe(viewLifecycleOwner) { audioBookAndFiles ->
                if (viewModel.currentViewMode.value == ViewMode.ROOT) {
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
            }
            is ViewMode.COLLECTION -> {
                val hasCollections = adapter.collections.isNotEmpty()
                val hasBooks = adapter.audiobooks.isNotEmpty()
                when {
                    hasCollections && hasBooks -> adapter.setViewType(AudioRecyclerAdapter.ViewType.MIXED)
                    hasCollections -> adapter.setViewType(AudioRecyclerAdapter.ViewType.COLLECTIONS_ONLY)
                    else -> adapter.setViewType(AudioRecyclerAdapter.ViewType.BOOKS_ONLY)
                }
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
        // Play the selected book
        val player = PlayerInstance.getInstance()
        player.play(book)
        
        // Navigate to player fragment using Navigation Component
        try {
            findNavController().navigate(R.id.navigation_player)
        } catch (e: Exception) {
            // Fallback or log if needed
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
