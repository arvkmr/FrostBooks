package com.krossreg.frostbooksplayer.ui.fragments

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.SearchView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.ui.PullToRescanLayout
import com.krossreg.frostbooksplayer.ui.adapters.AudioRecyclerAdapter
import com.krossreg.frostbooksplayer.ui.viewmodels.BookShelfViewModel
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.ui.LibrarySourceFilter
import com.krossreg.frostbooksplayer.ui.SelectionActionsBottomSheet
import com.krossreg.frostbooksplayer.ui.viewmodels.ViewMode
import com.krossreg.frostbooksplayer.ui.showAudiobookOptionsDialog
import com.krossreg.frostbooksplayer.ui.showCollectionOptionsDialog
import com.krossreg.frostbooksplayer.ui.showDeleteWithFilesDialog
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.launch
import com.krossreg.frostbooksplayer.audiobookshelf.download.AbsDownloadSelection
import com.krossreg.frostbooksplayer.audiobookshelf.download.AudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import android.widget.Toast
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.ui.withAudiobookshelfMeteredPermission
import com.krossreg.frostbooksplayer.ui.audiobookshelfGroupingOrNull
import com.krossreg.frostbooksplayer.audiobookshelf.progress.AudiobookshelfProgressSynchronizer
import com.krossreg.frostbooksplayer.audiobookshelf.upload.AbsUploadDestination
import com.krossreg.frostbooksplayer.audiobookshelf.upload.AbsBatchUploadBook
import com.krossreg.frostbooksplayer.audiobookshelf.upload.AbsBatchUploadCandidate
import com.krossreg.frostbooksplayer.audiobookshelf.upload.AbsBatchUploadHandle
import com.krossreg.frostbooksplayer.audiobookshelf.upload.AudiobookshelfUploadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.upload.AudiobookshelfUploadWorker
import com.krossreg.frostbooksplayer.audiobookshelf.upload.resolveAbsBatchUploadBooks
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.ui.openOrDownloadAudiobookshelfEbook
import com.krossreg.frostbooksplayer.ui.showAudiobookshelfAudioRemovalConfirmationDialog
import com.krossreg.frostbooksplayer.ui.showAudiobookshelfHideConfirmationDialog

@AndroidEntryPoint
class BookShelfFragment : Fragment(), AudioRecyclerAdapter.OnItemClickListener, AudioRecyclerAdapter.OnCollectionClickListener, AudioRecyclerAdapter.OnDeleteClickListener, AudioRecyclerAdapter.OnItemLongClickListener, SelectionActionsBottomSheet.SelectionActionsListener {

    companion object {
        fun newInstance() = BookShelfFragment()
    }

    private val viewModel: BookShelfViewModel by viewModels()
    @Inject lateinit var repository: AudioRepository
    @Inject lateinit var audiobookshelfDownloads: AudiobookshelfDownloadCoordinator
    @Inject lateinit var audiobookshelfProgress: AudiobookshelfProgressSynchronizer
    @Inject lateinit var audiobookshelfConnection: AudiobookshelfConnectionRepository
    @Inject lateinit var audiobookshelfCatalog: AudiobookshelfCatalogRepository
    @Inject lateinit var audiobookshelfUploads: AudiobookshelfUploadCoordinator
    @Inject lateinit var ebookDao: EbookDao
    private lateinit var adapter: AudioRecyclerAdapter

    private var backButton: ImageButton? = null
    private var btnSort: ImageButton? = null
    private var btnSelect: ImageButton? = null
    private var btnSourceFilter: ImageButton? = null
    private var fabSelectionActions: FloatingActionButton? = null
    private var selectionCount: TextView? = null
    private var breadcrumbTrail: TextView? = null
    private var bookshelfTitle: TextView? = null
    private var recyclerView: RecyclerView? = null
    private var searchView: SearchView? = null
    private var btnSearch: ImageButton? = null
    private var pullToRescan: PullToRescanLayout? = null
    private var currentItems: List<HomeItem> = emptyList()
    private var isAudiobookshelfSyncing = false

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_shelf_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        backButton = view.findViewById(R.id.back_button)
        btnSort = view.findViewById(R.id.btn_sort)
        btnSelect = view.findViewById(R.id.btn_select)
        btnSourceFilter = view.findViewById(R.id.btn_source_filter)
        viewModel.isAudiobookshelfConnected.observe(viewLifecycleOwner) { connected ->
            btnSourceFilter?.visibility = if (connected) View.VISIBLE else View.GONE
            if (!connected) viewModel.setSourceFilter(LibrarySourceFilter.All)
        }
        fabSelectionActions = view.findViewById(R.id.fab_selection_actions)
        selectionCount = view.findViewById(R.id.selection_count)
        breadcrumbTrail = view.findViewById(R.id.breadcrumb_trail)
        bookshelfTitle = view.findViewById(R.id.bookshelf_title)
        recyclerView = view.findViewById(R.id.bookshelfrecyclerview)
        searchView = view.findViewById(R.id.search_view)
        btnSearch = view.findViewById(R.id.search)
        pullToRescan = view.findViewById(R.id.pull_to_rescan)
        // Restore saved sort order
            val sortPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val savedSort = sortPref.getString("audiobooks_sort_order", "date_added")
            val initialSort = if (savedSort == "name") BookShelfViewModel.SortOrder.NAME else BookShelfViewModel.SortOrder.DATE_ADDED
            viewModel.setSortOrder(initialSort)

            // Handle system back button
            requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (viewModel.isSelectionMode.value == true) {
                        viewModel.exitSelectionMode()
                    } else if (searchView?.visibility == View.VISIBLE) {
                        closeSearch()
                    } else if (viewModel.currentViewMode.value != ViewMode.ROOT) {
                        viewModel.navigateBack()
                    } else {
                        isEnabled = false
                        requireActivity().onBackPressedDispatcher.onBackPressed()
                    }
                }
            })

            // Setup RecyclerView
            recyclerView?.layoutManager = LinearLayoutManager(context)
            // Disable change animations to prevent image flicker during playback
            // progress updates. The DefaultItemAnimator cross-fades items on every
            // DiffUtil change event, which fires each time elapsed time is persisted
            // (~every 5 s). Add/remove/move animations are preserved.
            recyclerView?.itemAnimator = object : DefaultItemAnimator() {
                override fun animateChange(
                    oldHolder: RecyclerView.ViewHolder,
                    newHolder: RecyclerView.ViewHolder,
                    from: ItemHolderInfo,
                    to: ItemHolderInfo
                ): Boolean {
                    dispatchChangeFinished(oldHolder, true)
                    if (newHolder !== oldHolder) dispatchChangeFinished(newHolder, false)
                    return false
                }
            }
            adapter = AudioRecyclerAdapter(repository)
            adapter.setUseListLayout(true)
            recyclerView?.adapter = adapter
            // Must precede the first bind, or cached LiveData delivers items during onStart
            // at the default size and covers visibly jump when onResume resizes them.
            applyCoverStyle()
            adapter.addOnClickListener(this)
            adapter.addOnDeleteClickListener(this)
            adapter.addOnCollectionClickListener(this)
            adapter.addOnLongClickListener(this)

            // Stop fling on first touch to allow immediate click
            recyclerView?.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
                override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                    if (e.action == MotionEvent.ACTION_DOWN && rv.scrollState == RecyclerView.SCROLL_STATE_SETTLING) {
                        rv.stopScroll()
                    }
                    return false
                }
            })

            setupSearch()
            setupSort()
            setupSourceFilter()
            setupPullToRescan()

            backButton?.setOnClickListener {
                onBackClicked()
            }

            // Observe view mode changes
            viewModel.currentViewMode.observe(viewLifecycleOwner) { viewMode ->
                updateUIForViewMode(viewMode)
            }

            // Observe breadcrumb trail
            viewModel.breadcrumbTrail.observe(viewLifecycleOwner) { trail ->
                updateBreadcrumbUI(trail)
            }

            // Observe filtered items
            viewModel.filteredItems.observe(viewLifecycleOwner) { items ->
                if (items != null) {
                    currentItems = items
                    view.findViewById<View>(R.id.library_empty_message).visibility =
                        if (items.isEmpty()) View.VISIBLE else View.GONE
                    applyItemsToAdapter()
                }
            }

            // Observe root collections — trigger refresh when they change
            viewModel.rootCollections.observe(viewLifecycleOwner) {
                if (viewModel.currentViewMode.value == ViewMode.ROOT) {
                    viewModel.refreshData()
                }
            }

            // Observe books from ViewModel
            viewModel.rootLevelBooks.observe(viewLifecycleOwner) {
                viewModel.refreshData()
            }

            viewModel.collectionProgress.observe(viewLifecycleOwner) { progress ->
                adapter.setCollectionProgress(progress)
            }

            // The app-wide scan bar lives in MainActivity. Disable another rescan gesture while
            // any scan is active, and clear any remaining pull offset when it finishes.
            viewModel.isScanning.observe(viewLifecycleOwner) { scanning ->
                updatePullToRescanEnabled()
                if (!scanning) pullToRescan?.finishRescan()
                if (scanning) viewModel.exitSelectionMode()
            }

            // ── Selection mode ───────────────────────────────────────────────
            btnSelect?.setOnClickListener {
                viewModel.toggleSelectionMode()
            }

            viewModel.isSelectionMode.observe(viewLifecycleOwner) { enabled ->
                btnSelect?.isSelected = enabled
                btnSort?.visibility = if (enabled) View.GONE else View.VISIBLE
                fabSelectionActions?.visibility = View.GONE
                selectionCount?.visibility = if (enabled) View.VISIBLE else View.GONE
                adapter.setSelectionMode(enabled, viewModel.selectedBookIds.value ?: emptySet())
                applyItemsToAdapter()
                if (!enabled) selectionCount?.text = ""
            }

            viewModel.selectedBookIds.observe(viewLifecycleOwner) { selectedIds ->
                val count = selectedIds.size
                selectionCount?.text = if (count > 0) "$count selected" else getString(R.string.select_books_collection)
                val showFab = count > 0 && (viewModel.isSelectionMode.value ?: false)
                fabSelectionActions?.visibility = if (showFab) View.VISIBLE else View.GONE
                adapter.setSelectionMode(viewModel.isSelectionMode.value ?: false, selectedIds)
            }

            adapter.setOnSelectionToggleListener { item, _ ->
                if (item is HomeItem.AudioBookItem) {
                    viewModel.toggleBookSelection(item.book.audioBookId)
                }
            }

            fabSelectionActions?.setOnClickListener {
                showSelectionActionsSheet()
            }

            applyCoverStyle()
            viewModel.collectionCovers.observe(viewLifecycleOwner) { covers ->
                adapter.setCollectionGridCovers(covers)
            }

            // Handle incoming arguments from HomeFragment
            if (savedInstanceState == null) {
                arguments?.let { args ->
                    val bookId = args.getLong("bookId", -1L)
                    val collectionId = args.getLong("collectionId", -1L)
                    val author = args.getString("author")

                    when {
                        bookId != -1L -> {
                            val bundle = Bundle().apply { putLong("bookId", bookId) }
                            findNavController().navigate(R.id.navigation_tracks, bundle)
                            arguments?.remove("bookId")
                        }
                        author != null -> {
                            val bundle = Bundle().apply { putString("author", author) }
                            findNavController().navigate(R.id.navigation_tracks, bundle)
                            arguments?.remove("author")
                        }
                        collectionId != -1L -> {
                            viewModel.navigateToCollectionById(collectionId)
                            arguments?.remove("collectionId")
                        }
                    }
                }
            }
    }

    override fun onResume() {
        super.onResume()
        // Re-read in case it was changed in Settings while we were away.
        applyCoverStyle()
        // A foreground Audiobookshelf sync in Settings can update an open server collection,
        // whose membership is queried on demand rather than observed as LiveData.
        viewModel.refreshData()
    }

    /** Apply the user's "single vs grid" cover preference to collection tiles. */
    private fun applyCoverStyle() {
        if (!::adapter.isInitialized) return
        val prefs = requireContext()
            .getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        adapter.setCoverStyle(prefs.getString("cover_style", "grid") != "single")
        adapter.setCoverSize(com.krossreg.frostbooksplayer.ui.ShelfCoverSize.read(prefs))
    }

    private fun setupSearch() {
        btnSearch?.setOnClickListener {
            if (searchView?.visibility == View.GONE) {
                searchView?.visibility = View.VISIBLE
                searchView?.isIconified = false
                searchView?.requestFocus()
                breadcrumbTrail?.visibility = View.GONE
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
        breadcrumbTrail?.visibility = View.VISIBLE
        viewModel.setSearchQuery("")
    }

    private fun setupSort() {
        btnSort?.setImageResource(R.drawable.ic_grid) // Using existing grid icon for now or a generic sort icon
        btnSort?.setOnClickListener {
            val popup = PopupMenu(requireContext(), it)
            popup.menu.add(0, 1, 0, "Sort by Name")
            popup.menu.add(0, 2, 1, "Sort by Date Added")

            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        viewModel.setSortOrder(BookShelfViewModel.SortOrder.NAME)
                        saveSortPreference("name")
                    }
                    2 -> {
                        viewModel.setSortOrder(BookShelfViewModel.SortOrder.DATE_ADDED)
                        saveSortPreference("date_added")
                    }
                }
                true
            }
            popup.show()
        }
    }

    private fun setupSourceFilter() {
        btnSourceFilter?.setOnClickListener { anchor ->
            val popup = PopupMenu(requireContext(), anchor)
            popup.menu.add(0, 1, 0, "All")
            popup.menu.add(0, 2, 1, "On device")
            popup.menu.add(0, 3, 2, "Audiobookshelf")
            viewModel.audiobookshelfLibraries.value.orEmpty().forEachIndexed { index, library ->
                popup.menu.add(1, 100 + index, 3 + index, library.name)
            }
            popup.setOnMenuItemClickListener { menuItem ->
                val filter = when (menuItem.itemId) {
                    1 -> LibrarySourceFilter.All
                    2 -> LibrarySourceFilter.OnDevice
                    3 -> LibrarySourceFilter.Audiobookshelf
                    else -> viewModel.audiobookshelfLibraries.value.orEmpty()
                        .getOrNull(menuItem.itemId - 100)
                        ?.let { LibrarySourceFilter.ServerLibrary(it.libraryId, it.name) }
                        ?: LibrarySourceFilter.All
                }
                viewModel.setSourceFilter(filter)
                true
            }
            popup.show()
        }
    }

    private fun prepareCollectionUpload(collection: CollectionEntity) {
        viewLifecycleOwner.lifecycleScope.launch {
            val selection = viewModel.uploadableLocalCollection(collection.id)
            if (!isAdded) return@launch
            if (selection == null) {
                Toast.makeText(
                    requireContext(),
                    R.string.abs_upload_no_local_books_in_collection,
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            val destinations = loadUploadDestinations() ?: return@launch
            val uploadBooks = resolveAbsBatchUploadBooks(
                candidates = selection.books.map { book ->
                    AbsBatchUploadCandidate(
                        audioBookId = book.audioBookId,
                        title = book.name,
                        author = selection.authorByBookId[book.audioBookId] ?: book.author,
                        sourcePaths = book.audioFileList.map { it.path },
                        series = selection.seriesByBookId[book.audioBookId].orEmpty(),
                    )
                },
                seriesName = selection.collection.name,
            )
            showUploadDetails(
                label = selection.collection.name,
                uploadBooks = uploadBooks,
                totalFiles = selection.books.sumOf { book ->
                    book.audioFileList.map { it.path }.distinct().size
                },
                destinations = destinations,
            )
        }
    }

    private fun prepareBookUpload(book: AudioBook) {
        viewLifecycleOwner.lifecycleScope.launch {
            val collectionSelection = book.collectionId?.let { collectionId ->
                viewModel.uploadableLocalCollection(collectionId)
            }
            val destinations = loadUploadDestinations() ?: return@launch
            val candidates = collectionSelection?.books?.map { sibling ->
                AbsBatchUploadCandidate(
                    audioBookId = sibling.audioBookId,
                    title = sibling.name,
                    author = collectionSelection.authorByBookId[sibling.audioBookId] ?: sibling.author,
                    sourcePaths = sibling.audioFileList.map { it.path },
                    series = collectionSelection.seriesByBookId[sibling.audioBookId].orEmpty(),
                )
            } ?: listOf(
                AbsBatchUploadCandidate(
                    audioBookId = book.audioBookId,
                    title = book.name,
                    author = book.author,
                    sourcePaths = book.audioFileList.map { it.path },
                ),
            )
            val uploadBook = resolveAbsBatchUploadBooks(
                candidates = candidates,
                seriesName = collectionSelection?.collection?.name.orEmpty(),
            ).single { it.audioBookId == book.audioBookId }
            showUploadDetails(
                label = book.name,
                uploadBooks = listOf(uploadBook),
                totalFiles = book.audioFileList.map { it.path }.distinct().size,
                destinations = destinations,
            )
        }
    }

    private suspend fun loadUploadDestinations(): List<AbsUploadDestination>? {
        val destinations = runCatching { audiobookshelfUploads.destinations() }
        if (!isAdded) return null
        return destinations.fold(
            onSuccess = { available ->
                available.takeIf { it.isNotEmpty() } ?: run {
                    Toast.makeText(
                        requireContext(),
                        R.string.msg_no_audiobookshelf_book_library_folders_are_available,
                        Toast.LENGTH_LONG,
                    ).show()
                    null
                }
            },
            onFailure = { error ->
                Toast.makeText(
                    requireContext(),
                    error.message ?: "Could not load Audiobookshelf destinations",
                    Toast.LENGTH_LONG,
                ).show()
                null
            },
        )
    }

    private fun showUploadDetails(
        label: String,
        uploadBooks: List<AbsBatchUploadBook>,
        totalFiles: Int,
        destinations: List<AbsUploadDestination>,
    ) {
        val content = layoutInflater.inflate(R.layout.dialog_audiobookshelf_batch_upload, null)
        content.findViewById<TextView>(R.id.upload_batch_summary).text = getString(
            R.string.abs_upload_collection_summary,
            uploadBooks.size,
            totalFiles,
        )
        val destinationSpinner = content.findViewById<Spinner>(R.id.upload_batch_destination)
        destinationSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            destinations.map { "${it.libraryName} — ${it.folderName}" },
        )
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.abs_upload_collection_title, label))
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.abs_upload_action, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val destination = destinations[destinationSpinner.selectedItemPosition]
                dialog.dismiss()
                withAudiobookshelfMeteredPermission(
                    operation = "Uploading ${uploadBooks.size} audiobooks",
                    preferenceKey = "metered_uploads",
                ) {
                    val batch = runCatching {
                        audiobookshelfUploads.enqueueBatch(
                            books = uploadBooks,
                            destination = destination,
                        )
                    }
                    batch.fold(
                        onSuccess = { handle ->
                            Toast.makeText(
                                requireContext(),
                                getString(
                                    R.string.abs_upload_collection_queued,
                                    uploadBooks.size,
                                    label,
                                ),
                                Toast.LENGTH_SHORT,
                            ).show()
                            observeBatchUpload(handle, label)
                        },
                        onFailure = { error ->
                            Toast.makeText(
                                requireContext(),
                                error.message ?: "Could not queue collection upload",
                                Toast.LENGTH_LONG,
                            ).show()
                        },
                    )
                }
            }
        }
        dialog.show()
    }

    private fun observeBatchUpload(handle: AbsBatchUploadHandle, collectionName: String) {
        val manager = WorkManager.getInstance(requireContext())
        val work = manager
            .getWorkInfosForUniqueWorkLiveData(handle.uniqueWorkName)
        val content = layoutInflater.inflate(R.layout.dialog_audiobookshelf_upload_progress, null)
        val currentTitle = content.findViewById<TextView>(R.id.upload_progress_title)
        val currentDetail = content.findViewById<TextView>(R.id.upload_progress_detail)
        val currentProgress = content.findViewById<ProgressBar>(R.id.upload_current_progress)
        val batchDetail = content.findViewById<TextView>(R.id.upload_batch_progress_detail)
        val batchProgress = content.findViewById<ProgressBar>(R.id.upload_batch_progress)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.abs_upload_progress_dialog_title, collectionName))
            .setView(content)
            .setNegativeButton(R.string.abs_upload_run_in_background, null)
            .setNeutralButton(R.string.abs_upload_cancel) { _, _ ->
                manager.cancelUniqueWork(handle.uniqueWorkName)
            }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        lateinit var observer: Observer<List<WorkInfo>?>
        observer = Observer { infos ->
            if (infos == null) return@Observer
            val infosById = infos.associateBy { it.id }
            val ordered = handle.workIds.mapNotNull(infosById::get)
            if (ordered.size != handle.workIds.size) return@Observer
            val activeIndex = ordered.indexOfFirst { it.state == WorkInfo.State.RUNNING }
                .takeIf { it >= 0 }
                ?: ordered.indexOfFirst { !it.state.isFinished }.takeIf { it >= 0 }
            val completed = ordered.count { it.state.isFinished }
            if (activeIndex != null) {
                val active = ordered[activeIndex]
                val progress = active.progress
                val title = progress.getString(AudiobookshelfUploadWorker.PROGRESS_TITLE)
                    ?: handle.bookTitles.getOrNull(activeIndex)
                    ?: getString(R.string.abs_upload_preparing)
                val percent = progress.getInt(AudiobookshelfUploadWorker.PROGRESS_PERCENT, 0).coerceIn(0, 100)
                val uploadedBytes = progress.getLong(AudiobookshelfUploadWorker.PROGRESS_BYTES, 0L)
                val totalBytes = progress.getLong(AudiobookshelfUploadWorker.PROGRESS_TOTAL_BYTES, 0L)
                currentTitle.text = title
                currentProgress.isIndeterminate = false
                currentProgress.progress = percent
                currentDetail.text = if (totalBytes > 0L) {
                    getString(
                        R.string.abs_upload_book_bytes_progress,
                        percent,
                        Formatter.formatShortFileSize(requireContext(), uploadedBytes),
                        Formatter.formatShortFileSize(requireContext(), totalBytes),
                    )
                } else {
                    getString(R.string.abs_upload_book_percent_progress, percent)
                }
                val overallPercent = ((completed * 100) + percent) / handle.workIds.size
                batchProgress.progress = overallPercent
                batchDetail.text = getString(
                    R.string.abs_upload_batch_progress,
                    activeIndex + 1,
                    handle.workIds.size,
                    overallPercent,
                )
            }
            if (ordered.any { !it.state.isFinished }) return@Observer
            work.removeObserver(observer)
            if (dialog.isShowing) dialog.dismiss()
            val failures = ordered.mapNotNull { info ->
                info.outputData.getString("error")?.let { error ->
                    // Batch failures succeed the WorkSpec, so the failing book is
                    // identified by its output title.
                    info.outputData.getString(AudiobookshelfUploadWorker.OUT_TITLE)
                        ?.let { title -> "$title: $error" }
                        ?: error
                }
                    ?: if (info.state == WorkInfo.State.SUCCEEDED) null else "Upload was cancelled"
            }
            val uploaded = ordered.size - failures.size
            Toast.makeText(
                requireContext(),
                if (failures.isEmpty()) {
                    getString(
                        R.string.abs_upload_collection_complete,
                        uploaded,
                        ordered.size,
                        collectionName,
                    )
                } else {
                    getString(
                        R.string.abs_upload_collection_failed,
                        uploaded,
                        ordered.size,
                        failures.size,
                        failures.first(),
                    )
                },
                Toast.LENGTH_LONG,
            ).show()
            viewModel.refreshData()
        }
        work.observe(viewLifecycleOwner, observer)
    }

    private fun saveSortPreference(value: String) {
        requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit().putString("audiobooks_sort_order", value).apply()
    }

    private fun setupPullToRescan() {
        pullToRescan?.setOnRescanListener {
            triggerLibrarySync()
        }
    }

    private fun triggerLibrarySync(): Boolean {
        if (isAudiobookshelfSyncing) return false

        val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val baseUri = sharedPref.getString(getString(R.string.pref_key_books_directory), "")
        if (!baseUri.isNullOrEmpty()) {
            // The app-wide scan bar (MainActivity) + ScanState handle progress and the
            // completion snackbar. The pull offset has already closed on release.
            LibraryBuilderSAF(Uri.parse(baseUri), requireContext().applicationContext, repository).scanAsync()
        }

        isAudiobookshelfSyncing = true
        updatePullToRescanEnabled()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = runCatching {
                    if (audiobookshelfConnection.activeProfile() == null) null
                    else audiobookshelfCatalog.sync()
                }
                result.getOrNull()?.let { viewModel.refreshData() }
                result.exceptionOrNull()?.let { error ->
                    if (isAdded) {
                        Toast.makeText(
                            requireContext(),
                            error.message ?: "Audiobookshelf sync failed",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            } finally {
                isAudiobookshelfSyncing = false
                updatePullToRescanEnabled()
                if (viewModel.isScanning.value != true) pullToRescan?.finishRescan()
            }
        }
        return true
    }

    private fun updatePullToRescanEnabled() {
        pullToRescan?.setRescanEnabled(
            viewModel.isScanning.value != true && !isAudiobookshelfSyncing,
        )
    }

    private fun updateLayoutManager(isGrid: Boolean) {
        recyclerView?.layoutManager = if (isGrid) {
            GridLayoutManager(context, 3)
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
            }
            is ViewMode.COLLECTION -> {
                adapter.setViewType(AudioRecyclerAdapter.ViewType.MIXED)
                backButton?.visibility = View.VISIBLE
                bookshelfTitle?.visibility = View.VISIBLE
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
        if (viewModel.isSelectionMode.value == true) {
            viewModel.exitSelectionMode()
        } else if (searchView?.visibility == View.VISIBLE) {
            closeSearch()
        } else {
            viewModel.navigateBack()
        }
    }

    override fun onItemClick(item: HomeItem) {
        when (item) {
            is HomeItem.AudioBookItem -> {
                val bundle = Bundle().apply {
                    putLong("bookId", item.book.audioBookId)
                }
                try {
                    findNavController().navigate(R.id.navigation_tracks, bundle)
                } catch (e: Exception) {
                    // Fallback or log if needed
                }
            }
            is HomeItem.EbookItem -> {
                openOrDownloadAudiobookshelfEbook(item.ebook, audiobookshelfDownloads, ebookDao) { ebook ->
                    val bundle = Bundle().apply {
                        putInt("ebook_id", ebook.id)
                    }
                    findNavController().navigate(R.id.navigation_ebook_reader, bundle)
                }
            }
            is HomeItem.CollectionItem -> { /* handled by onCollectionClick */ }
        }
    }

    override fun onCollectionClick(collection: CollectionEntity, position: Int) {
        viewModel.navigateToCollection(collection)
    }

    override fun onItemLongClick(item: HomeItem, anchor: View) {
        when (item) {
            is HomeItem.AudioBookItem -> showBookContextMenu(item)
            is HomeItem.CollectionItem -> {
                if (item.collection.path.audiobookshelfGroupingOrNull() != null) return
                showCollectionOptionsDialog(requireContext(), item.collection) {
                    prepareCollectionUpload(item.collection)
                }
            }
            is HomeItem.EbookItem -> Unit
        }
    }

    private fun showBookContextMenu(item: HomeItem.AudioBookItem) {
        val book = item.book
        if (book.origin == MediaOrigin.AUDIOBOOKSHELF) {
            val downloaded = book.availability == MediaAvailability.ON_DEVICE
            val labels = arrayOf(
                if (downloaded) "Remove download" else "Download audio",
                if (downloaded) "Download EPUB too" else "Download audio and EPUB",
                if (book.isFinished) "Mark unfinished" else "Mark finished",
                "Clear progress",
                "Restore previous synced position",
                "Hide locally",
            )
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(book.name)
                .setItems(labels) { _, which ->
                    when (which) {
                        0 -> {
                            val profileId = book.remoteProfileId ?: return@setItems
                            val itemId = book.remoteItemId ?: return@setItems
                            if (downloaded) {
                                showAudiobookshelfAudioRemovalConfirmationDialog(requireContext(), book.name) {
                                    viewLifecycleOwner.lifecycleScope.launch {
                                        audiobookshelfDownloads.remove(profileId, itemId, AbsDownloadSelection.AUDIO)
                                        viewModel.refreshData()
                                    }
                                }
                            } else {
                                withAudiobookshelfMeteredPermission(
                                    operation = "Downloading ${book.name}",
                                    preferenceKey = "metered_downloads",
                                ) {
                                    audiobookshelfDownloads.enqueue(profileId, itemId, AbsDownloadSelection.AUDIO)
                                    Toast.makeText(requireContext(), "Downloading ${book.name}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        1 -> {
                            val profileId = book.remoteProfileId ?: return@setItems
                            val itemId = book.remoteItemId ?: return@setItems
                            withAudiobookshelfMeteredPermission(
                                operation = "Downloading ${book.name}",
                                preferenceKey = "metered_downloads",
                            ) {
                                audiobookshelfDownloads.enqueue(
                                    profileId,
                                    itemId,
                                    if (downloaded) AbsDownloadSelection.EPUB else AbsDownloadSelection.BOTH,
                                )
                                Toast.makeText(requireContext(), R.string.msg_download_queued, Toast.LENGTH_SHORT).show()
                            }
                        }
                        2 -> viewModel.toggleCompleted(item)
                        3 -> viewModel.clearProgress(item)
                        4 -> viewLifecycleOwner.lifecycleScope.launch {
                            val restored = audiobookshelfProgress.restoreRewindCheckpoint(book.audioBookId)
                            Toast.makeText(
                                requireContext(),
                                if (restored) "Previous position restored" else "No previous position is available",
                                Toast.LENGTH_SHORT,
                            ).show()
                            if (restored) viewModel.refreshData()
                        }
                        5 -> showAudiobookshelfHideConfirmationDialog(requireContext(), book.name) {
                            viewModel.deleteItem(item)
                        }
                    }
                }
                .show()
            return
        }
        showAudiobookOptionsDialog(
            context = requireContext(),
            book = book,
            onToggleCompleted = { viewModel.toggleCompleted(item) },
            onClearProgress = { viewModel.clearProgress(item) },
            onDelete = { onDeleteClick(item) },
            onUpload = { prepareBookUpload(book) },
        )
    }

    private fun applyItemsToAdapter() {
        val inSelection = viewModel.isSelectionMode.value ?: false
        val items = if (inSelection) {
            currentItems.filter { it !is HomeItem.CollectionItem }
        } else {
            currentItems
        }
        adapter.setAudioBooks(items, sync = true)
    }

    private fun showSelectionActionsSheet() {
        val selectedIds = viewModel.selectedBookIds.value ?: return
        if (selectedIds.isEmpty()) return
        val sheet = SelectionActionsBottomSheet.Companion.newInstance(selectedIds)
        sheet.show(childFragmentManager, "SelectionActionsBottomSheet")
    }

    private fun showCreateCollectionDialog(selectedBookIds: Set<Long>) {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.create_collection_hint)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.create_collection_title))
            .setView(input)
            .setPositiveButton(R.string.msg_create) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotBlank()) {
                    viewModel.createNewCollection(name, selectedBookIds) {}
                }
            }
            .setNegativeButton(R.string.msg_cancel, null)
            .show()
    }

    private fun showSelectExistingCollectionDialog(selectedBookIds: Set<Long>) {
        val collections = viewModel.allCollectionsForSelection.value ?: return
        if (collections.isEmpty()) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.msg_no_collections)
                .setMessage(getString(R.string.no_collections_message))
                .setPositiveButton(R.string.msg_ok, null)
                .show()
            return
        }
        val names = collections.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.add_to_collection_title))
            .setItems(names) { _, which ->
                viewModel.addBooksToCollection(collections[which].id, selectedBookIds) {}
            }
            .setNegativeButton(R.string.msg_cancel, null)
            .show()
    }

    override fun onCreateNewCollection(selectedBookIds: Set<Long>) {
        showCreateCollectionDialog(selectedBookIds)
    }

    override fun onAddToExistingCollection(selectedBookIds: Set<Long>) {
        showSelectExistingCollectionDialog(selectedBookIds)
    }

    override fun onDeleteClick(item: HomeItem) {
        if (item is HomeItem.CollectionItem) {
            adapter.setSwipedPosition(-1)
            viewModel.deleteUserCollection(item.collection)
            return
        }
        if (item is HomeItem.AudioBookItem && item.book.origin == MediaOrigin.AUDIOBOOKSHELF) {
            adapter.setSwipedPosition(-1)
            if (item.book.availability == MediaAvailability.ON_DEVICE) showBookContextMenu(item)
            else showAudiobookshelfHideConfirmationDialog(requireContext(), item.book.name) {
                viewModel.deleteItem(item)
            }
            return
        }
        val typeLabel = if (item is HomeItem.AudioBookItem) "Book" else "Ebook"
        val fileUris = when (item) {
            is HomeItem.AudioBookItem -> item.book.audioFileList.map { it.path }
            is HomeItem.EbookItem -> listOf(item.ebook.path)
            is HomeItem.CollectionItem -> emptyList()
        }
        showDeleteWithFilesDialog(
            context = requireContext(),
            itemName = item.name,
            typeLabel = typeLabel,
            fileUris = fileUris,
            onDeleteLibraryOnly = {
                adapter.setSwipedPosition(-1)
                viewModel.deleteItem(item)
            },
            onDeleteWithFiles = {
                adapter.setSwipedPosition(-1)
                viewModel.deleteItemWithFiles(item, fileUris)
            },
            onDismissNoAction = { adapter.setSwipedPosition(-1) }
        )
    }

}
