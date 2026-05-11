package com.krossreg.frostbooksplayer.ui.reader

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import android.graphics.Canvas
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.PopupMenu
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import android.net.Uri
import com.krossreg.frostbooksplayer.core.EbookScanner
import android.content.Context

class EbookShelfFragment : Fragment(), EbookRecyclerAdapter.OnItemClickListener, EbookRecyclerAdapter.OnDeleteClickListener {

    private lateinit var viewModel: EbookShelfViewModel
    private lateinit var adapter: EbookRecyclerAdapter
    private var recyclerView: RecyclerView? = null
    private var titleText: TextView? = null
    private var btnSort: ImageButton? = null
    private var searchView: SearchView? = null
    private var btnSearch: ImageButton? = null
    private var swipeRefresh: SwipeRefreshLayout? = null
    private var syncProgress: LinearProgressIndicator? = null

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
        
        btnSort = view.findViewById(R.id.btn_sort)
        searchView = view.findViewById(R.id.search_view)
        btnSearch = view.findViewById(R.id.search)
        swipeRefresh = view.findViewById(R.id.swipe_refresh)
        syncProgress = view.findViewById(R.id.sync_progress)

        recyclerView = view.findViewById(R.id.bookshelfrecyclerview)
        recyclerView?.layoutManager = LinearLayoutManager(context)
        
        adapter = EbookRecyclerAdapter()
        adapter.setOnItemClickListener(this)
        adapter.setOnDeleteClickListener(this)
        recyclerView?.adapter = adapter

        setupSwipeToDelete()
        setupSearch()
        setupSort()
        setupSwipeRefresh()

        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val ebookDao = database.getEbookDao()
            viewModel = ViewModelProvider(this, EbookShelfViewModelFactory(ebookDao))[EbookShelfViewModel::class.java]

            viewModel.allEbooks.observe(viewLifecycleOwner) { ebooks ->
                adapter.setEbooks(ebooks)
            }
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
                    1 -> viewModel.setSortOrder(EbookShelfViewModel.SortOrder.NAME)
                    2 -> viewModel.setSortOrder(EbookShelfViewModel.SortOrder.DATE_ADDED)
                }
                true
            }
            popup.show()
        }
    }

    private fun setupSwipeRefresh() {
        swipeRefresh?.setOnRefreshListener {
            triggerEbookSync()
        }
    }

    private fun triggerEbookSync() {
        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val path = sharedPref.getString("ebooks_directory", "")
            if (!path.isNullOrEmpty()) {
                syncProgress?.visibility = View.VISIBLE
                EbookScanner(Uri.parse(path), requireContext().applicationContext, database.getEbookDao())
                
                view?.postDelayed({
                    swipeRefresh?.isRefreshing = false
                    syncProgress?.visibility = View.GONE
                }, 2000)
            } else {
                swipeRefresh?.isRefreshing = false
            }
        }
    }

    override fun onItemClick(ebook: EbookEntity) {
        val bundle = Bundle().apply {
            putInt("ebook_id", ebook.id)
        }
        findNavController().navigate(R.id.action_ebooks_to_reader, bundle)
    }

    override fun onDeleteClick(ebook: EbookEntity) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete Ebook")
            .setMessage("Are you sure you want to delete '${ebook.name}'? It will be removed from your library but the file will remain on your device.")
            .setPositiveButton("Delete") { _, _ ->
                adapter.setSwipedPosition(-1)
                viewModel.deleteEbook(ebook)
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                dialog.dismiss()
                adapter.setSwipedPosition(-1)
            }
            .show()
    }

    private fun setupSwipeToDelete() {
        val swipeHandler = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT) {
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean = false
            
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                adapter.setSwipedPosition(viewHolder.bindingAdapterPosition)
            }

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                if (viewHolder is EbookRecyclerAdapter.EbookViewHolder) {
                    val foregroundView = viewHolder.foregroundView
                    val limit = -resources.displayMetrics.density * 80 
                    val newDX = if (dX < limit) limit else dX
                    getDefaultUIUtil().onDraw(c, recyclerView, foregroundView, newDX, dY, actionState, isCurrentlyActive)
                } else {
                    super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                if (viewHolder is EbookRecyclerAdapter.EbookViewHolder) {
                    getDefaultUIUtil().clearView(viewHolder.foregroundView)
                }
                super.clearView(recyclerView, viewHolder)
            }
        }
        val itemTouchHelper = ItemTouchHelper(swipeHandler)
        itemTouchHelper.attachToRecyclerView(recyclerView)
    }
}
