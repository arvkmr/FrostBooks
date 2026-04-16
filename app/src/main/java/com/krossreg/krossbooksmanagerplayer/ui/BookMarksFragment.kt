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
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.Bookmark

class BookmarksFragment : Fragment() {

    companion object {
        fun newInstance() = BookmarksFragment()
    }

    private lateinit var viewModel: BookmarksViewModel
    private lateinit var adapter: BookmarksRecyclerAdapter

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.bookmarks_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val repository = AudioRepository(
                database.getAudioBookDao(),
                database.getAudioFileDao(),
                database.getBookmarkDao(),
                database.getCollectionDao()
            )
            viewModel = ViewModelProvider(this, BookmarksViewModelFactory(repository))[BookmarksViewModel::class.java]
            
            val recyclerView: RecyclerView = view.findViewById(R.id.bookmarkrecyclerview)
            recyclerView.layoutManager = LinearLayoutManager(context)
            adapter = BookmarksRecyclerAdapter()
            recyclerView.adapter = adapter
            
            viewModel.bookmarks.observe(viewLifecycleOwner) { bookmarkEntities ->
                adapter.submitList(bookmarkEntities.map { Bookmark.fromEntity(it) })
            }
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
