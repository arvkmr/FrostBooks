package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.MainActivity
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.ui.PlayerFragment
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import kotlinx.android.synthetic.main.book_shelf_fragment.*

class BookShelfFragment : Fragment(), AudioRecyclerAdapter.OnItemClickListener {

    companion object {
        fun newInstance() = BookShelfFragment()
    }

    private lateinit var viewModel: BookShelfViewModel
    private lateinit var adapter: AudioRecyclerAdapter

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_shelf_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val repository = AudioRepository(
                database.getAudioBookDao(), 
                database.getAudioFileDao(),
                database.getBookmarkDao()
            )
            viewModel = ViewModelProvider(this, BookShelfViewModelFactory(repository))[BookShelfViewModel::class.java]
            
            // Setup RecyclerView
            bookShelfRecyclerView.layoutManager = LinearLayoutManager(context)
            adapter = AudioRecyclerAdapter()
            bookShelfRecyclerView.adapter = adapter
            adapter.addOnClickListener(this)
            
            // Observe books from ViewModel
            viewModel.books.observe(viewLifecycleOwner) { audioBookAndFiles ->
                val audioBooks = viewModel.getAudioBooksAsDomainModels(audioBookAndFiles)
                adapter.audiobooks.clear()
                adapter.audiobooks.addAll(audioBooks)
                adapter.notifyDataSetChanged()
            }
        }
    }
    
    override fun onItemClick(book: AudioBook) {
        // Play the selected book
        val player = PlayerInstance.getInstance()
        player.play(book)
        
        // Navigate to player fragment
        activity?.supportFragmentManager?.beginTransaction()
            ?.replace(R.id.nav_host_fragment, PlayerFragment.newInstance())
            ?.addToBackStack(null)
            ?.commit()
    }
}

// ViewModel Factory for BookShelfViewModel
class BookShelfViewModelFactory(private val repository: AudioRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModelProvider.Factory> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(BookShelfViewModel::class.java)) {
            return BookShelfViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}