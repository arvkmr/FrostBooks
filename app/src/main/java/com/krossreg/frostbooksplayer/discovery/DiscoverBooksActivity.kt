package com.krossreg.frostbooksplayer.discovery

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.CoverApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class DiscoverBooksActivity : AppCompatActivity() {
    private lateinit var adapter: DiscoverBooksAdapter
    private lateinit var workManager: WorkManager
    private val allBooks = linkedMapOf<String, DiscoverBook>()
    private val coversInFlight = mutableSetOf<String>()
    private val coverSemaphore = Semaphore(2)
    private var ebooks: List<DiscoverBook>? = null
    private var pendingBookId: String? = null
    private var pendingDestinationUri: Uri? = null

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) {
            pendingBookId = null
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            val book = pendingBookId?.let(allBooks::get)
            if (book == null) {
                pendingDestinationUri = uri
            } else {
                completeFolderSelection(book, uri)
            }
        } catch (_: SecurityException) {
            pendingBookId = null
            Toast.makeText(this, R.string.discover_folder_permission_failed, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_discover_books)
        pendingBookId = savedInstanceState?.getString(STATE_PENDING_BOOK)
        pendingDestinationUri = savedInstanceState?.getString(STATE_PENDING_DESTINATION)?.toUri()
        workManager = WorkManager.getInstance(applicationContext)

        setupInsets()
        setupRecyclerView()
        findViewById<View>(R.id.discover_back_button).setOnClickListener { finish() }
        observeDownloads()
        loadCatalog()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingBookId?.let { outState.putString(STATE_PENDING_BOOK, it) }
        pendingDestinationUri?.let { outState.putString(STATE_PENDING_DESTINATION, it.toString()) }
        super.onSaveInstanceState(outState)
    }

    private fun setupInsets() {
        val root = findViewById<View>(R.id.discover_root)
        val initialBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(top = bars.top, bottom = initialBottom + bars.bottom)
            insets
        }
        val isDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
    }

    private fun setupRecyclerView() {
        adapter = DiscoverBooksAdapter(
            onDownload = ::startDownload,
            onCoverNeeded = ::loadCover,
        )
        findViewById<RecyclerView>(R.id.discover_recycler).apply {
            layoutManager = LinearLayoutManager(this@DiscoverBooksActivity)
            adapter = this@DiscoverBooksActivity.adapter
            itemAnimator = null
        }
    }

    private fun loadCatalog() {
        DiscoveryCatalog.audiobooks.forEach { allBooks[it.stableId] = it }
        continuePendingFolderSelection()
        submitRows()
        lifecycleScope.launch {
            val result = DiscoveryCatalog.loadTopEbooks()
            ebooks = result.books
            result.books.forEach { allBooks[it.stableId] = it }
            submitRows()
            continuePendingFolderSelection()
            if (result.usedFallback) {
                Toast.makeText(this@DiscoverBooksActivity, R.string.discover_top_fallback, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun submitRows() {
        adapter.submitRows(buildList {
            add(DiscoverRow.Header(getString(R.string.discover_audiobooks_heading)))
            addAll(DiscoveryCatalog.audiobooks.map(DiscoverRow::Book))
            add(DiscoverRow.Header(getString(R.string.discover_ebooks_heading)))
            val loadedEbooks = ebooks
            if (loadedEbooks == null) add(DiscoverRow.Loading) else addAll(loadedEbooks.map(DiscoverRow::Book))
        })
    }

    private fun startDownload(book: DiscoverBook) {
        val destination = preferences().getString(folderPreferenceKey(book.type), null)
            ?.toUri()
            ?.takeIf(::hasPersistedWriteAccess)
        if (destination != null) {
            enqueueDownload(book, destination)
        } else {
            pendingBookId = book.stableId
            pendingDestinationUri = null
            Toast.makeText(
                this,
                if (book.type == DiscoverBookType.AUDIOBOOK) {
                    R.string.discover_choose_audiobook_folder
                } else {
                    R.string.discover_choose_ebook_folder
                },
                Toast.LENGTH_LONG,
            ).show()
            folderPicker.launch(null)
        }
    }

    private fun enqueueDownload(book: DiscoverBook, destination: Uri) {
        val request = OneTimeWorkRequestBuilder<DiscoveryDownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(
                workDataOf(
                    DiscoveryDownloadWorker.KEY_STABLE_ID to book.stableId,
                    DiscoveryDownloadWorker.KEY_TITLE to book.title,
                    DiscoveryDownloadWorker.KEY_TYPE to book.type.name,
                    DiscoveryDownloadWorker.KEY_DOWNLOAD_URL to book.downloadUrl,
                    DiscoveryDownloadWorker.KEY_FILE_NAME to book.fileName,
                    DiscoveryDownloadWorker.KEY_DESTINATION_URI to destination.toString(),
                ),
            )
            .addTag(DiscoveryDownloadWorker.DOWNLOAD_TAG)
            .addTag(DiscoveryDownloadWorker.BOOK_TAG_PREFIX + book.stableId)
            .build()
        workManager.enqueueUniqueWork(
            "discover-download-${book.stableId.replace(':', '-')}",
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    private fun observeDownloads() {
        workManager.getWorkInfosByTagLiveData(DiscoveryDownloadWorker.DOWNLOAD_TAG).observe(this) { infos ->
            val states = buildMap<String, DiscoveryDownloadState> {
                infos.forEach { info ->
                    val stableId = info.tags.firstOrNull { it.startsWith(DiscoveryDownloadWorker.BOOK_TAG_PREFIX) }
                        ?.removePrefix(DiscoveryDownloadWorker.BOOK_TAG_PREFIX)
                        ?: return@forEach
                    val status = when (info.state) {
                        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> DiscoveryDownloadState.Status.QUEUED
                        WorkInfo.State.RUNNING -> DiscoveryDownloadState.Status.DOWNLOADING
                        WorkInfo.State.SUCCEEDED -> DiscoveryDownloadState.Status.DOWNLOADED
                        WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> DiscoveryDownloadState.Status.FAILED
                    }
                    val newState = DiscoveryDownloadState(
                        status = status,
                        progress = info.progress.getInt(DiscoveryDownloadWorker.KEY_PROGRESS, -1).takeIf { it >= 0 },
                        chapterCount = info.progress.getInt(DiscoveryDownloadWorker.KEY_CHAPTERS, 0).takeIf { it > 0 },
                        error = info.outputData.getString(DiscoveryDownloadWorker.KEY_ERROR),
                    )
                    val previous = get(stableId)
                    if (previous == null || statePriority(newState.status) >= statePriority(previous.status)) {
                        put(stableId, newState)
                    }
                }
            }
            adapter.updateDownloadStates(states)
        }
    }

    private fun loadCover(book: DiscoverBook) {
        if (!coversInFlight.add(book.stableId)) return
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = coverSemaphore.withPermit {
                CoverApi(applicationContext)
                    .getBookCoverImageBytes(book.title, book.author)
                    ?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            }
            withContext(Dispatchers.Main) {
                if (bitmap != null) {
                    adapter.updateCover(book.stableId, bitmap)
                } else {
                    coversInFlight.remove(book.stableId)
                }
            }
        }
    }

    private fun completeFolderSelection(book: DiscoverBook, uri: Uri) {
        preferences().edit {
            putString(folderPreferenceKey(book.type), uri.toString())
        }
        pendingBookId = null
        pendingDestinationUri = null
        enqueueDownload(book, uri)
    }

    private fun continuePendingFolderSelection() {
        val book = pendingBookId?.let(allBooks::get) ?: return
        val destination = pendingDestinationUri ?: return
        completeFolderSelection(book, destination)
    }

    private fun hasPersistedWriteAccess(uri: Uri): Boolean = contentResolver.persistedUriPermissions.any { permission ->
        permission.uri == uri && permission.isWritePermission
    }

    private fun preferences() = getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

    private fun folderPreferenceKey(type: DiscoverBookType): String = getString(
        if (type == DiscoverBookType.AUDIOBOOK) R.string.pref_key_books_directory else R.string.pref_key_ebooks_directory,
    )

    private fun statePriority(status: DiscoveryDownloadState.Status): Int = when (status) {
        DiscoveryDownloadState.Status.DOWNLOADING -> 4
        DiscoveryDownloadState.Status.QUEUED -> 3
        DiscoveryDownloadState.Status.DOWNLOADED -> 2
        DiscoveryDownloadState.Status.FAILED -> 1
    }

    companion object {
        private const val STATE_PENDING_BOOK = "pending_book"
        private const val STATE_PENDING_DESTINATION = "pending_destination"
    }
}
