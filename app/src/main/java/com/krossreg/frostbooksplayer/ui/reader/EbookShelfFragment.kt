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
import com.krossreg.frostbooksplayer.ui.ShelfCoverSize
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
import com.krossreg.frostbooksplayer.audiobookshelf.download.AbsDownloadSelection
import com.krossreg.frostbooksplayer.audiobookshelf.download.AudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.download.DefaultAudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import androidx.work.WorkInfo
import androidx.work.WorkManager
import android.widget.Toast
import com.krossreg.frostbooksplayer.ui.LibrarySourceFilter
import com.krossreg.frostbooksplayer.audiobookshelf.sync.AudiobookshelfSyncScheduler
import com.krossreg.frostbooksplayer.ui.withAudiobookshelfMeteredPermission
import com.google.android.material.dialog.MaterialAlertDialogBuilder

@AndroidEntryPoint
class EbookShelfFragment : Fragment(), EbookRecyclerAdapter.OnItemClickListener, EbookRecyclerAdapter.OnDeleteClickListener, EbookRecyclerAdapter.OnItemLongClickListener {

    private val viewModel: EbookShelfViewModel by viewModels()
    @javax.inject.Inject lateinit var ebookDao: com.krossreg.frostbooksplayer.core.db.EbookDao
    @javax.inject.Inject lateinit var audiobookDao: com.krossreg.frostbooksplayer.core.db.AudiobookDao
    @javax.inject.Inject lateinit var listenReadRepository: ListenReadRepository
    @javax.inject.Inject lateinit var audiobookshelfDownloads: AudiobookshelfDownloadCoordinator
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
        val sourceFilterButton = view.findViewById<ImageButton>(R.id.btn_source_filter)
        sourceFilterButton?.apply {
            setOnClickListener { showSourceFilter(this) }
        }
        viewModel.isAudiobookshelfConnected.observe(viewLifecycleOwner) { connected ->
            sourceFilterButton?.visibility = if (connected && !isListenReadSelection) View.VISIBLE else View.GONE
            if (!connected) viewModel.setSourceFilter(LibrarySourceFilter.All)
        }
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
        // Must precede the first bind, or cached LiveData delivers items during onStart
        // at the default size and covers visibly jump when onResume resizes them.
        adapter.setCoverSize(ShelfCoverSize.read(shelfPreferences()))

        setupSearch()
        setupSort()
        setupPullToRescan()


        // Restore saved sort order
        val sortPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val savedSort = sortPref.getString("ebooks_sort_order", "date_added")
        val initialSort = if (savedSort == "name") EbookShelfViewModel.SortOrder.NAME else EbookShelfViewModel.SortOrder.DATE_ADDED
        viewModel.setSortOrder(initialSort)

        viewModel.allEbooks.observe(viewLifecycleOwner) { ebooks ->
            view.findViewById<View>(R.id.library_empty_message).visibility =
                if (ebooks.isEmpty()) View.VISIBLE else View.GONE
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

    override fun onResume() {
        super.onResume()
        // Re-read in case it was changed in Settings while we were away.
        adapter.setCoverSize(ShelfCoverSize.read(shelfPreferences()))
    }

    private fun shelfPreferences() = requireContext().getSharedPreferences(
        getString(R.string.preferences_open_books), Context.MODE_PRIVATE,
    )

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

    private fun showSourceFilter(anchor: View) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add(0, 1, 0, "All")
        popup.menu.add(0, 2, 1, "On device")
        popup.menu.add(0, 3, 2, "Audiobookshelf")
        viewModel.audiobookshelfLibraries.value.orEmpty().forEachIndexed { index, library ->
            popup.menu.add(1, 100 + index, 3 + index, library.name)
        }
        popup.setOnMenuItemClickListener { item ->
            viewModel.setSourceFilter(
                when (item.itemId) {
                    1 -> LibrarySourceFilter.All
                    2 -> LibrarySourceFilter.OnDevice
                    3 -> LibrarySourceFilter.Audiobookshelf
                    else -> viewModel.audiobookshelfLibraries.value.orEmpty().getOrNull(item.itemId - 100)
                        ?.let { LibrarySourceFilter.ServerLibrary(it.libraryId, it.name) }
                        ?: LibrarySourceFilter.All
                },
            )
            true
        }
        popup.show()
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
        // KEEP: replacing would cancel an in-flight reconciliation mid-crawl and restart
        // it from scratch every time the shelf is pulled.
        AudiobookshelfSyncScheduler.syncNow(requireContext().applicationContext)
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
            return true
        }
    }

    override fun onItemClick(ebook: EbookEntity) {
        if (isListenReadSelection) {
            viewLifecycleOwner.lifecycleScope.launch {
                val audiobook = audiobookDao.getAudioBookSync(selectionAudioBookId)?.book
                if (
                    ebook.availability != MediaAvailability.ON_DEVICE ||
                    (audiobook?.origin == MediaOrigin.AUDIOBOOKSHELF && audiobook.availability != MediaAvailability.ON_DEVICE)
                ) {
                    Toast.makeText(
                        requireContext(),
                        R.string.msg_download_both_the_audio_and_epub_before_using_listen_r,
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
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
            if (ebook.origin == MediaOrigin.AUDIOBOOKSHELF) {
                if (ebook.availability != MediaAvailability.ON_DEVICE) downloadAndOpen(ebook)
                else verifyAndOpenDownloadedEbook(ebook)
                return
            }
            val bundle = Bundle().apply {
                putInt("ebook_id", ebook.id)
            }
            findNavController().navigate(R.id.action_ebooks_to_reader, bundle)
        }
    }

    private fun verifyAndOpenDownloadedEbook(ebook: EbookEntity) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val readable = runCatching {
                requireContext().contentResolver.openFileDescriptor(Uri.parse(ebook.path), "r")
                    ?.use { true } ?: false
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (!readable) {
                    ebookDao.updateRemoteDownload(
                        ebook.remoteProfileId.orEmpty(),
                        ebook.remoteItemId.orEmpty(),
                        "",
                        MediaAvailability.UNAVAILABLE,
                        com.krossreg.frostbooksplayer.core.db.RemoteDownloadState.FAILED,
                    )
                    Toast.makeText(
                        requireContext(),
                        R.string.msg_the_download_folder_is_unavailable_choose_a_new_folder,
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    findNavController().navigate(
                        R.id.action_ebooks_to_reader,
                        Bundle().apply { putInt("ebook_id", ebook.id) },
                    )
                }
            }
        }
    }

    private fun downloadAndOpen(ebook: EbookEntity) {
        val profileId = ebook.remoteProfileId ?: return
        val itemId = ebook.remoteItemId ?: return
        val prefs = requireContext().getSharedPreferences(DefaultAudiobookshelfDownloadCoordinator.PREFERENCES, Context.MODE_PRIVATE)
        if (prefs.getString(DefaultAudiobookshelfDownloadCoordinator.DOWNLOAD_TREE_PREFERENCE, null).isNullOrBlank()) {
            Toast.makeText(requireContext(), R.string.msg_choose_an_audiobookshelf_download_folder_in_settings_f, Toast.LENGTH_LONG).show()
            return
        }
        withAudiobookshelfMeteredPermission(
            operation = "Downloading ${ebook.name}",
            preferenceKey = "metered_downloads",
        ) {
            enqueueEpubAndOpen(ebook, profileId, itemId)
        }
    }

    private fun enqueueEpubAndOpen(ebook: EbookEntity, profileId: String, itemId: String) {
        val workId = audiobookshelfDownloads.enqueue(profileId, itemId, AbsDownloadSelection.EPUB)
        Toast.makeText(requireContext(), "Downloading ${ebook.name}", Toast.LENGTH_SHORT).show()
        WorkManager.getInstance(requireContext()).getWorkInfoByIdLiveData(workId)
            .observe(viewLifecycleOwner) { info ->
                if (info?.state == WorkInfo.State.SUCCEEDED) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val downloaded = ebookDao.getEbookById(ebook.id) ?: return@launch
                        findNavController().navigate(
                            R.id.action_ebooks_to_reader,
                            Bundle().apply { putInt("ebook_id", downloaded.id) },
                        )
                    }
                } else if (info?.state == WorkInfo.State.FAILED) {
                    Toast.makeText(requireContext(), info.outputData.getString("error") ?: "EPUB download failed", Toast.LENGTH_LONG).show()
                }
            }
    }

    override fun onItemLongClick(ebook: EbookEntity, anchor: View) {
        if (ebook.origin == MediaOrigin.AUDIOBOOKSHELF) {
            val downloaded = ebook.availability == MediaAvailability.ON_DEVICE
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(ebook.name)
                .setItems(
                    arrayOf(
                        if (downloaded) "Remove download" else "Download EPUB",
                        if (ebook.isFinished) "Mark unfinished" else "Mark finished",
                        "Clear progress",
                        "Hide locally",
                    ),
                ) { _, which ->
                    when (which) {
                        0 -> {
                            val profileId = ebook.remoteProfileId ?: return@setItems
                            val itemId = ebook.remoteItemId ?: return@setItems
                            if (downloaded) {
                                viewLifecycleOwner.lifecycleScope.launch {
                                    audiobookshelfDownloads.remove(profileId, itemId, AbsDownloadSelection.EPUB)
                                }
                            } else {
                                withAudiobookshelfMeteredPermission(
                                    operation = "Downloading ${ebook.name}",
                                    preferenceKey = "metered_downloads",
                                ) {
                                    audiobookshelfDownloads.enqueue(profileId, itemId, AbsDownloadSelection.EPUB)
                                    Toast.makeText(requireContext(), "Downloading ${ebook.name}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        1 -> viewModel.toggleCompleted(ebook)
                        2 -> viewModel.clearProgress(ebook)
                        3 -> viewModel.deleteEbook(ebook)
                    }
                }
                .show()
            return
        }
        showEbookOptionsDialog(
            context = requireContext(),
            ebook = ebook,
            onToggleCompleted = { viewModel.toggleCompleted(ebook) },
            onClearProgress = { viewModel.clearProgress(ebook) },
            onDelete = { onDeleteClick(ebook) }
        )
    }

    override fun onDeleteClick(ebook: EbookEntity) {
        if (ebook.origin == MediaOrigin.AUDIOBOOKSHELF) {
            adapter.setSwipedPosition(-1)
            viewModel.deleteEbook(ebook)
            return
        }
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
