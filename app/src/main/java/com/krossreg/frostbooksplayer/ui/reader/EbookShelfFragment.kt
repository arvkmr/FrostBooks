package com.krossreg.frostbooksplayer.ui.reader

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.recyclerview.widget.RecyclerView
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import android.graphics.Canvas
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.PopupMenu
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.ui.showDeleteWithFilesDialog
import android.net.Uri
import com.krossreg.frostbooksplayer.core.EbookScanner
import android.content.Context
import android.view.MotionEvent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.lifecycleScope

@AndroidEntryPoint
class EbookShelfFragment : Fragment(), EbookRecyclerAdapter.OnItemClickListener, EbookRecyclerAdapter.OnDeleteClickListener, EbookRecyclerAdapter.OnItemLongClickListener {

    private val viewModel: EbookShelfViewModel by viewModels()
    @javax.inject.Inject lateinit var ebookDao: com.krossreg.frostbooksplayer.core.db.EbookDao
    private lateinit var adapter: EbookRecyclerAdapter
    private var recyclerView: RecyclerView? = null
    private var titleText: TextView? = null
    private var btnSort: ImageButton? = null
    private var searchView: SearchView? = null
    private var btnSearch: ImageButton? = null
    private var swipeRefresh: SwipeRefreshLayout? = null
    //private var syncProgress: LinearProgressIndicator? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_shelf_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        titleText = view.findViewById(R.id.breadcrumb_trail)
        titleText?.text = getString(R.string.title_ebooks)
        
        // Hide back button for root shelf
        view.findViewById<ImageButton>(R.id.back_button)?.visibility = View.GONE

        // Hide selection-mode views (shared layout with audiobook shelf)
        view.findViewById<View>(R.id.btn_select)?.visibility = View.GONE
        view.findViewById<View>(R.id.fab_selection_actions)?.visibility = View.GONE
        view.findViewById<View>(R.id.selection_count)?.visibility = View.GONE
        
        btnSort = view.findViewById(R.id.btn_sort)
        searchView = view.findViewById(R.id.search_view)
        btnSearch = view.findViewById(R.id.search)
        swipeRefresh = view.findViewById(R.id.swipe_refresh)
        //syncProgress = view.findViewById(R.id.sync_progress)

        recyclerView = view.findViewById(R.id.bookshelfrecyclerview)
        recyclerView?.layoutManager = LinearLayoutManager(context)
        
        adapter = EbookRecyclerAdapter()
        adapter.setOnItemClickListener(this)
        adapter.setOnDeleteClickListener(this)
        adapter.setOnLongClickListener(this)
        recyclerView?.adapter = adapter

        setupSearch()
        setupSort()
        setupSwipeRefresh()


        // Restore saved sort order
        val sortPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val savedSort = sortPref.getString("ebooks_sort_order", "date_added")
        val initialSort = if (savedSort == "name") EbookShelfViewModel.SortOrder.NAME else EbookShelfViewModel.SortOrder.DATE_ADDED
        viewModel.setSortOrder(initialSort)

            viewModel.allEbooks.observe(viewLifecycleOwner) { ebooks ->
                adapter.setEbooks(ebooks)
            }
    }

    private fun setupSearch() {
        btnSearch?.setOnClickListener {
            if (searchView?.visibility == View.GONE) {
                searchView?.visibility = View.VISIBLE
                searchView?.isIconified = false
                searchView?.requestFocus()
                titleText?.visibility = View.GONE
            } else {
                closeSearch()
            }
        }

        searchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                return false
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                viewModel.setSearchQuery(newText ?: "")
                return true
            }
        })

        searchView?.setOnCloseListener {
            closeSearch()
            true
        }
    }

    private fun closeSearch() {
        searchView?.setQuery("", false)
        searchView?.visibility = View.GONE
        titleText?.visibility = View.VISIBLE
        viewModel.setSearchQuery("")
    }

    private fun setupSort() {
        btnSort?.setOnClickListener {
            val popup = PopupMenu(requireContext(), it)
            popup.menu.add(0, 1, 0, "Sort by Name")
            popup.menu.add(0, 2, 1, "Sort by Date Added")
            
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        viewModel.setSortOrder(EbookShelfViewModel.SortOrder.NAME)
                        saveSortPreference("name")
                    }
                    2 -> {
                        viewModel.setSortOrder(EbookShelfViewModel.SortOrder.DATE_ADDED)
                        saveSortPreference("date_added")
                    }
                }
                true
            }
            popup.show()
        }
    }

    private fun saveSortPreference(value: String) {
        requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit().putString("ebooks_sort_order", value).apply()
    }

    private fun setupSwipeRefresh() {
        swipeRefresh?.setOnRefreshListener {
            triggerEbookSync()
        }
    }

    private fun triggerEbookSync() {
        val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val path = sharedPref.getString("ebooks_directory", "")
        if (!path.isNullOrEmpty()) {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                EbookScanner(Uri.parse(path), requireContext().applicationContext, ebookDao).scan()
                withContext(Dispatchers.Main) {
                    swipeRefresh?.isRefreshing = false
                }
            }
        } else {
            swipeRefresh?.isRefreshing = false
        }
    }

    override fun onItemClick(ebook: EbookEntity) {
        val bundle = Bundle().apply {
            putInt("ebook_id", ebook.id)
        }
        findNavController().navigate(R.id.action_ebooks_to_reader, bundle)
    }

    override fun onItemLongClick(ebook: EbookEntity, anchor: View) {
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        labels.add(if (ebook.isLiked) "Remove from favorites" else "Mark as favorite")
        actions.add { viewModel.toggleFavorite(ebook) }

        labels.add(if (ebook.isFinished) "Mark as not completed" else "Mark completed")
        actions.add { viewModel.toggleCompleted(ebook) }

        val hasProgress = ebook.isFinished || ebook.progressPercent > 0f ||
            ebook.lastReadPosition > 0 || ebook.lastReadChapter > 0
        if (hasProgress) {
            labels.add("Clear progress")
            actions.add { viewModel.clearProgress(ebook) }
        }

        labels.add("Delete")
        actions.add { onDeleteClick(ebook) }

        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(ebook.name)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    override fun onDeleteClick(ebook: EbookEntity) {
        showDeleteWithFilesDialog(
            context = requireContext(),
            itemName = ebook.name,
            typeLabel = "Ebook",
            fileUris = listOf(ebook.path),
            onDeleteLibraryOnly = {
                adapter.setSwipedPosition(-1)
                viewModel.deleteEbook(ebook)
            },
            onDeleteWithFiles = {
                adapter.setSwipedPosition(-1)
                viewModel.deleteEbookWithFiles(ebook)
            },
            onDismissNoAction = { adapter.setSwipedPosition(-1) }
        )
    }


}
