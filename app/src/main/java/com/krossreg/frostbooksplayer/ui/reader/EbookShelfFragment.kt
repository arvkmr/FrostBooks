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
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.listenread.ListenReadBookRanker
import com.krossreg.frostbooksplayer.core.listenread.ListenReadRepository
import com.krossreg.frostbooksplayer.ui.PullToRescanLayout
import com.krossreg.frostbooksplayer.ui.showDeleteWithFilesDialog
import com.krossreg.frostbooksplayer.ui.showEbookOptionsDialog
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
    @javax.inject.Inject lateinit var listenReadRepository: ListenReadRepository
    private lateinit var adapter: EbookRecyclerAdapter
    private var recyclerView: RecyclerView? = null
    private var titleText: TextView? = null
    private var btnSort: ImageButton? = null
    private var searchView: SearchView? = null
    private var btnSearch: ImageButton? = null
    private var pullToRescan: PullToRescanLayout? = null
    private val selectionAudioBookId: Long
        get() = arguments?.getLong("select_for_audio_book_id", -1L) ?: -1L
    private val isListenReadSelection: Boolean
        get() = selectionAudioBookId >= 0L

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_shelf_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        titleText = view.findViewById(R.id.breadcrumb_trail)
        titleText?.text = if (isListenReadSelection) {
            getString(R.string.listen_read_select_book)
        } else {
            getString(R.string.title_ebooks)
        }
        
        // Hide back button for root shelf
        view.findViewById<ImageButton>(R.id.back_button)?.apply {
            visibility = if (isListenReadSelection) View.VISIBLE else View.GONE
            setOnClickListener { findNavController().navigateUp() }
        }

        // Hide selection-mode views (shared layout with audiobook shelf)
        view.findViewById<View>(R.id.btn_select)?.visibility = View.GONE
        view.findViewById<View>(R.id.fab_selection_actions)?.visibility = View.GONE
        view.findViewById<View>(R.id.selection_count)?.visibility = View.GONE
        
        btnSort = view.findViewById(R.id.btn_sort)
        searchView = view.findViewById(R.id.search_view)
        btnSearch = view.findViewById(R.id.search)
        pullToRescan = view.findViewById(R.id.pull_to_rescan)

        recyclerView = view.findViewById(R.id.bookshelfrecyclerview)
        recyclerView?.layoutManager = LinearLayoutManager(context)
        
        adapter = EbookRecyclerAdapter()
        adapter.setOnItemClickListener(this)
        adapter.setOnDeleteClickListener(this)
        adapter.setOnLongClickListener(this)
        recyclerView?.adapter = adapter

        setupSearch()
        setupSort()
        setupPullToRescan()


        // Restore saved sort order
        val sortPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val savedSort = sortPref.getString("ebooks_sort_order", "date_added")
        val initialSort = if (savedSort == "name") EbookShelfViewModel.SortOrder.NAME else EbookShelfViewModel.SortOrder.DATE_ADDED
        viewModel.setSortOrder(initialSort)

        viewModel.allEbooks.observe(viewLifecycleOwner) { ebooks ->
            adapter.setEbooks(
                if (isListenReadSelection) {
                    ListenReadBookRanker.rank(
                        arguments?.getString("select_for_audio_book_title").orEmpty(),
                        arguments?.getString("select_for_audio_book_author").orEmpty(),
                        ebooks,
                    )
                } else {
                    ebooks
                },
            )
        }

        viewModel.isScanning.observe(viewLifecycleOwner) { scanning ->
            pullToRescan?.setRescanEnabled(!scanning)
            if (!scanning) pullToRescan?.finishRescan()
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

    private fun setupPullToRescan() {
        pullToRescan?.setOnRescanListener {
            triggerEbookSync()
        }
    }

    private fun triggerEbookSync(): Boolean {
        val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val path = sharedPref.getString("ebooks_directory", "")
        if (!path.isNullOrEmpty()) {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                EbookScanner(Uri.parse(path), requireContext().applicationContext, ebookDao).scan()
                withContext(Dispatchers.Main) {
                    pullToRescan?.finishRescan()
                }
            }
            return true
        } else {
            pullToRescan?.finishRescan()
            return false
        }
    }

    override fun onItemClick(ebook: EbookEntity) {
        if (isListenReadSelection) {
            viewLifecycleOwner.lifecycleScope.launch {
                listenReadRepository.setLink(selectionAudioBookId, ebook.id)
                findNavController().navigate(
                    R.id.action_ebooks_to_reader,
                    Bundle().apply {
                        putInt("ebook_id", ebook.id)
                        putLong("listen_read_audiobook_id", selectionAudioBookId)
                    },
                )
            }
        } else {
            val bundle = Bundle().apply {
                putInt("ebook_id", ebook.id)
            }
            findNavController().navigate(R.id.action_ebooks_to_reader, bundle)
        }
    }

    override fun onItemLongClick(ebook: EbookEntity, anchor: View) {
        showEbookOptionsDialog(
            context = requireContext(),
            ebook = ebook,
            onToggleFavorite = { viewModel.toggleFavorite(ebook) },
            onToggleCompleted = { viewModel.toggleCompleted(ebook) },
            onClearProgress = { viewModel.clearProgress(ebook) },
            onDelete = { onDeleteClick(ebook) }
        )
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
