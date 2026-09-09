package com.krossreg.frostbooksplayer.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue

class LibraryOrganizerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Queue the request first so a start that arrives while the worker is running is picked
        // up by the loop below rather than dropped.
        when (intent?.action) {
            ACTION_SCAN -> intent.getStringExtra(EXTRA_ROOT_URI)?.let { root ->
                val request = ScanRequest(root, intent.getBooleanExtra(EXTRA_REINDEX_SINGLE_FILE, false))
                // Re-triggering the same root (a rescan tap, a returning screen) should not
                // queue a second full crawl behind the one already running.
                if (pendingScans.none { it == request }) pendingScans.add(request)
            }
            else -> pendingOrganize = true
        }

        // Claim the worker under the lock the finally block releases it under, so a start that
        // arrives as the current run is winding down either lands in a queue the loop still
        // drains, or starts a fresh worker -- never falls between the two.
        val shouldStart = synchronized(workLock) {
            latestStartId = startId
            if (isRunning) false else { isRunning = true; true }
        }
        if (!shouldStart) return START_NOT_STICKY

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        scope.launch {
            try {
                while (true) {
                    val db = AudioDatabase.getDatabase(applicationContext)
                    val repository = AudioRepository(
                        db.getAudioBookDao(),
                        db.getAudioFileDao(),
                        db.getBookmarkDao(),
                        db.getCollectionDao(),
                        db.getEbookDao()
                    )
                    if (pendingOrganize) {
                        pendingOrganize = false
                        LibraryFileOrganizer(applicationContext, repository).organize()
                    }
                    var request = pendingScans.poll()
                    while (request != null) {
                        try {
                            LibraryBuilderSAF(
                                Uri.parse(request.rootUri),
                                applicationContext,
                                repository,
                                request.reindexSingleFileBooks,
                            ).scan()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // One unreadable tree must not abandon the rest of the queue.
                            Log.e(TAG, "Library scan failed for ${request.rootUri}", e)
                        }
                        request = pendingScans.poll()
                    }
                    val moreWork = synchronized(workLock) {
                        if (pendingOrganize || pendingScans.isNotEmpty()) {
                            true
                        } else {
                            isRunning = false
                            false
                        }
                    }
                    if (!moreWork) break
                }
            } catch (e: CancellationException) {
                synchronized(workLock) { isRunning = false }
                Log.d(TAG, "Library work cancelled")
            } catch (e: Exception) {
                synchronized(workLock) { isRunning = false }
                Log.e(TAG, "Library organization failed", e)
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                // The most recent start id, so a request that raced in is not stopped out from
                // under the queue it was just added to.
                stopSelf(synchronized(workLock) { latestStartId })
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_folder)
            .setContentTitle(getString(R.string.organizer_notification_title))
            .setContentText(getString(R.string.organizer_notification_text))
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.organizer_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "LibraryOrganizer"
        private const val CHANNEL_ID = "library_organizer"
        private const val NOTIFICATION_ID = 2104
        private const val ACTION_ORGANIZE = "com.krossreg.frostbooksplayer.action.ORGANIZE_LIBRARY"
        private const val ACTION_SCAN = "com.krossreg.frostbooksplayer.action.SCAN_LIBRARY"
        private const val EXTRA_ROOT_URI = "root_uri"
        private const val EXTRA_REINDEX_SINGLE_FILE = "reindex_single_file_books"

        private data class ScanRequest(val rootUri: String, val reindexSingleFileBooks: Boolean)

        private val workLock = Any()
        private var isRunning = false
        private var latestStartId = 0
        @Volatile private var pendingOrganize = false
        private val pendingScans = ConcurrentLinkedQueue<ScanRequest>()

        fun start(context: Context) {
            val intent = Intent(context, LibraryOrganizerService::class.java).setAction(ACTION_ORGANIZE)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start organizer service", e)
            }
        }

        /**
         * Runs a library scan here instead of in a detached coroutine, so it survives the screen
         * that started it and stops when the service is stopped.
         *
         * @return false when Android refused the foreground-service start, leaving the caller to
         *   decide whether to fall back.
         */
        fun scan(context: Context, rootUri: Uri, reindexSingleFileBooks: Boolean): Boolean {
            val intent = Intent(context.applicationContext, LibraryOrganizerService::class.java)
                .setAction(ACTION_SCAN)
                .putExtra(EXTRA_ROOT_URI, rootUri.toString())
                .putExtra(EXTRA_REINDEX_SINGLE_FILE, reindexSingleFileBooks)
            return try {
                ContextCompat.startForegroundService(context.applicationContext, intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start scan service", e)
                false
            }
        }

        /** Reconcile pending or interrupted moves before a library scan prunes stale URIs. */
        suspend fun reconcile(context: Context, repository: AudioRepository) {
            LibraryFileOrganizer(context.applicationContext, repository).organize()
        }
    }
}

private class LibraryFileOrganizer(
    private val context: Context,
    private val repository: AudioRepository
) {
    private val resolver = context.contentResolver

    suspend fun organize() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(
            context.getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE
        )
        val rootPath = prefs.getString(context.getString(R.string.pref_key_books_directory), "") ?: ""
        if (rootPath.isBlank()) return@withContext

        val rootUri = Uri.parse(rootPath)
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(rootUri) }.getOrNull()
            ?: return@withContext
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(rootUri, rootDocId)
        val collections = repository.getAllCollectionsSync()
        val collectionsById = collections.associateBy { it.id }
        val targetByCollection = mutableMapOf<Long, Uri>()

        for (bookAndFiles in repository.getAllAudioBooksSync()) {
            if (bookAndFiles.book.isExcluded) continue
            if (!bookAndFiles.book.source.startsWith(rootUri.toString())) continue

            val targetParent = targetParentFor(
                bookAndFiles.book.collectionId,
                collectionsById,
                targetByCollection,
                rootDocUri
            ) ?: continue

            organizeBook(rootUri, rootDocId, targetParent, bookAndFiles)
        }
    }

    private suspend fun targetParentFor(
        collectionId: Long?,
        collectionsById: Map<Long, CollectionEntity>,
        cache: MutableMap<Long, Uri>,
        rootDocUri: Uri
    ): Uri? {
        if (collectionId == null) return rootDocUri
        cache[collectionId]?.let { return it }

        val collection = collectionsById[collectionId] ?: return rootDocUri
        val parent = targetParentFor(collection.parentCollectionId, collectionsById, cache, rootDocUri)
            ?: return null
        val dir = ensureDirectory(parent, collection.name.toSafeFolderName()) ?: return null
        cache[collectionId] = dir

        if (collection.isUserCreated || collection.path.startsWith("user_collection://")) {
            repository.updateCollection(collection.copy(path = dir.toString()))
        }

        return dir
    }

    private suspend fun organizeBook(
        rootUri: Uri,
        rootDocId: String,
        targetParent: Uri,
        bookAndFiles: AudioBookAndFiles
    ) {
        val source = Uri.parse(bookAndFiles.book.source)
        if (source.isChildrenUri()) {
            organizeFolderBook(rootUri, rootDocId, targetParent, bookAndFiles, source)
        } else {
            organizeSingleFileBook(rootUri, rootDocId, targetParent, bookAndFiles, source)
        }
    }

    private suspend fun organizeFolderBook(
        rootUri: Uri,
        rootDocId: String,
        targetParent: Uri,
        bookAndFiles: AudioBookAndFiles,
        sourceChildrenUri: Uri
    ) {
        val folderDocId = sourceChildrenUri.documentIdFromUri() ?: return
        val currentParent = folderDocId.parentDocId(rootDocId) ?: return
        val targetParentDocId = targetParent.documentIdFromUri() ?: return
        val folderDocUri = DocumentsContract.buildDocumentUriUsingTree(rootUri, folderDocId)

        // If the move completed but the app stopped before it saved the new URIs,
        // repair the existing database record rather than adding a duplicate book
        // (and losing its listening progress) on the next organization run.
        if (!documentExists(folderDocUri)) {
            val recoveredFolder = childrenByName(childDocumentsUri(targetParent))
                .values
                .firstOrNull { it.isDirectory && it.displayName == folderDocId.documentName() }
            if (recoveredFolder != null) {
                Log.w(TAG, "Repairing moved folder book ${bookAndFiles.book.name}")
                updateFolderBookUris(rootUri, bookAndFiles, recoveredFolder.uri)
            }
            return
        }
        if (currentParent == targetParentDocId) return

        val oldChildrenByName = childrenByName(sourceChildrenUri)
        val sourceParentUri = DocumentsContract.buildDocumentUriUsingTree(rootUri, currentParent)
        val movedFolderUri = runCatching {
            DocumentsContract.moveDocument(resolver, folderDocUri, sourceParentUri, targetParent)
        }.getOrElse {
            Log.e(TAG, "Failed to move folder book ${bookAndFiles.book.name}", it)
            null
        } ?: return

        // Query the destination instead of trusting a provider's returned URI. Some
        // document providers keep the old document ID in that return value after a move.
        val destinationFolder = childrenByName(childDocumentsUri(targetParent))
            .values
            .firstOrNull { it.isDirectory && it.displayName == folderDocId.documentName() }
            ?.uri ?: movedFolderUri
        updateFolderBookUris(rootUri, bookAndFiles, destinationFolder, oldChildrenByName)
    }

    private suspend fun organizeSingleFileBook(
        rootUri: Uri,
        rootDocId: String,
        targetParent: Uri,
        bookAndFiles: AudioBookAndFiles,
        sourceDocUri: Uri
    ) {
        val sourceDocId = sourceDocUri.documentIdFromUri() ?: return
        val currentParent = sourceDocId.parentDocId(rootDocId) ?: return
        val targetParentDocId = targetParent.documentIdFromUri() ?: return
        val sourceName = sourceDocId.documentName()

        // Recover an interrupted move before attempting another one. The document ID
        // retains the original filename even when the old URI no longer resolves.
        if (!documentExists(sourceDocUri)) {
            val recoveredAudio = childrenByName(childDocumentsUri(targetParent))[sourceName]
            if (recoveredAudio != null && !recoveredAudio.isDirectory) {
                Log.w(TAG, "Repairing moved single-file book ${bookAndFiles.book.name}")
                updateSingleFileBookUris(bookAndFiles, sourceDocUri, recoveredAudio.uri)
            }
            return
        }
        if (currentParent == targetParentDocId) return

        val sourceParentUri = DocumentsContract.buildDocumentUriUsingTree(rootUri, currentParent)
        val siblings = childrenByName(DocumentsContract.buildChildDocumentsUriUsingTree(rootUri, currentParent))
        val sourceBase = sourceName.substringBeforeLast('.', sourceName)

        var movedAudioUri: Uri? = null
        for (doc in siblings.values) {
            val base = doc.displayName.substringBeforeLast('.', doc.displayName)
            if (base != sourceBase) continue
            val movedUri = runCatching {
                DocumentsContract.moveDocument(resolver, doc.uri, sourceParentUri, targetParent)
            }.getOrElse {
                Log.e(TAG, "Failed to move ${doc.displayName}", it)
                null
            }
            if (doc.uri == sourceDocUri) movedAudioUri = movedUri
        }

        val newSource = childrenByName(childDocumentsUri(targetParent))[sourceName]?.uri
            ?: movedAudioUri
            ?: return
        updateSingleFileBookUris(bookAndFiles, sourceDocUri, newSource)
    }

    private suspend fun updateFolderBookUris(
        rootUri: Uri,
        bookAndFiles: AudioBookAndFiles,
        folderUri: Uri,
        oldChildrenByName: Map<String, DocumentInfo> = emptyMap()
    ) {
        val folderDocId = folderUri.documentIdFromUri() ?: return
        val newChildrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(rootUri, folderDocId)
        val newChildrenByName = childrenByName(newChildrenUri)
        val updatedFiles = bookAndFiles.bookFiles.map { file ->
            val oldName = oldChildrenByName[file.path]?.displayName
                ?: Uri.parse(file.path).documentIdFromUri()?.documentName()
            val newPath = oldName?.let { newChildrenByName[it]?.uri?.toString() }
                ?: return
            file.copy(path = newPath)
        }
        repository.updateAudioBookAndFiles(
            bookAndFiles.book.apply { source = newChildrenUri.toString() },
            updatedFiles
        )
    }

    private suspend fun updateSingleFileBookUris(
        bookAndFiles: AudioBookAndFiles,
        oldSource: Uri,
        newSource: Uri
    ) {
        val updatedFiles = bookAndFiles.bookFiles.map { file ->
            if (file.path == oldSource.toString()) file.copy(path = newSource.toString()) else file
        }
        repository.updateAudioBookAndFiles(
            bookAndFiles.book.apply { source = newSource.toString() },
            updatedFiles
        )
    }

    private fun childDocumentsUri(parent: Uri): Uri {
        val documentId = parent.documentIdFromUri() ?: return parent
        return DocumentsContract.buildChildDocumentsUriUsingTree(parent, documentId)
    }

    private fun documentExists(uri: Uri): Boolean = runCatching {
        resolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            null,
            null,
            null
        )?.use { it.moveToFirst() } ?: false
    }.getOrDefault(false)

    private fun ensureDirectory(parent: Uri, name: String): Uri? {
        childrenByName(DocumentsContract.buildChildDocumentsUriUsingTree(parent, parent.documentIdFromUri() ?: return null))
            .values
            .firstOrNull { it.isDirectory && it.displayName == name }
            ?.let { return it.uri }

        return runCatching {
            DocumentsContract.createDocument(
                resolver,
                parent,
                DocumentsContract.Document.MIME_TYPE_DIR,
                name
            )
        }.getOrElse {
            Log.e(TAG, "Failed to create collection folder $name", it)
            null
        }
    }

    private fun childrenByName(childrenUri: Uri): Map<String, DocumentInfo> {
        val result = linkedMapOf<String, DocumentInfo>()
        val cursor = resolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null,
            null,
            null
        )
        cursor?.use { c ->
            while (c.moveToNext()) {
                val docId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                val uri = DocumentsContract.buildDocumentUriUsingTree(childrenUri, docId)
                result[name] = DocumentInfo(
                    uri = uri,
                    displayName = name,
                    isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR
                )
            }
        }
        return result
    }

    private data class DocumentInfo(
        val uri: Uri,
        val displayName: String,
        val isDirectory: Boolean
    )

    companion object {
        private const val TAG = "LibraryOrganizer"
    }
}

private fun Uri.isChildrenUri(): Boolean =
    pathSegments.lastOrNull() == "children"

private fun Uri.documentIdFromUri(): String? {
    return runCatching { DocumentsContract.getDocumentId(this) }.getOrNull()
        ?: pathSegments.indexOf("document")
            .takeIf { it >= 0 && it + 1 < pathSegments.size }
            ?.let { pathSegments[it + 1] }
}

private fun String.parentDocId(rootDocId: String): String? {
    if (this == rootDocId) return null
    if (startsWith("$rootDocId/")) {
        val relative = removePrefix("$rootDocId/")
        return if ('/' in relative) {
            "$rootDocId/${relative.substringBeforeLast("/")}"
        } else {
            rootDocId
        }
    }
    val slash = lastIndexOf('/')
    if (slash > 0) return substring(0, slash)
    val colon = indexOf(':')
    return if (colon >= 0) substring(0, colon + 1) else rootDocId
}

private fun String.documentName(): String = substringAfterLast('/')

private fun String.toSafeFolderName(): String {
    return replace(Regex("""[\\/:*?"<>|]"""), "_")
        .trim()
        .ifBlank { "Collection" }
}
