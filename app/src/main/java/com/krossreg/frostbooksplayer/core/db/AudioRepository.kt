package com.krossreg.frostbooksplayer.core.db

import androidx.lifecycle.LiveData
import androidx.lifecycle.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.ReadingActivitySyncCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.progress.AudiobookshelfProgressSynchronizer

class AudioRepository(
    private val audioBookDao: AudiobookDao,
    private val audioFileDao: AudioFileDao,
    private val bookmarkDao: BookmarkDao,
    private val collectionDao: CollectionDao,
    private val ebookDao: EbookDao,
    private val readingActivitySyncCoordinator: ReadingActivitySyncCoordinator? = null,
    private val activityEventDao: ActivityEventDao? = null,
    private val listenReadDao: ListenReadDao? = null,
    private val audiobookshelfProgress: AudiobookshelfProgressSynchronizer? = null,
) {


    val books: LiveData<List<AudioBookAndFiles>> = audioBookDao.observeLibraryBooks().map { books ->
        books.map(AudioBookLibraryAndFiles::toAudioBookAndFiles)
    }
    val booksFlow: Flow<List<AudioBookAndFiles>> = audioBookDao.observeLibraryBooksFlow().map { books ->
        books.map(AudioBookLibraryAndFiles::toAudioBookAndFiles)
    }
    val rootLevelBooks: LiveData<List<AudioBookAndFiles>> =
        audioBookDao.observeRootLibraryBooks().map { books ->
            books.map(AudioBookLibraryAndFiles::toAudioBookAndFiles)
        }
    val rootCollections: LiveData<List<CollectionEntity>> = collectionDao.getRootCollections()
    val rootCollectionsFlow: Flow<List<CollectionEntity>> = collectionDao.getRootCollectionsFlow()
    val allCollections: LiveData<List<CollectionEntity>> = collectionDao.getAllCollections()

    suspend fun getRootCollectionsSync(): List<CollectionEntity> = collectionDao.getRootCollectionsSync()
    suspend fun getAllCollectionsSync(): List<CollectionEntity> = collectionDao.getAllCollectionsSync()

    suspend fun getCollectionById(collectionId: Long): CollectionEntity? {
        return collectionDao.getCollectionById(collectionId)
    }

    suspend fun getCollectionByPathSync(path: String): CollectionEntity? {
        return collectionDao.getCollectionByPath(path)
    }

    fun getCollectionsInCollection(parentCollectionId: Long): LiveData<List<CollectionEntity>> {
        return collectionDao.getCollectionsInCollection(parentCollectionId)
    }

    suspend fun insertCollection(collection: CollectionEntity): Long {
        return collectionDao.insert(collection)
    }

    suspend fun updateCollection(collection: CollectionEntity) {
        collectionDao.update(collection)
    }

    suspend fun adjustCollectionBookCount(collectionId: Long, delta: Int) {
        collectionDao.adjustBookCount(collectionId, delta)
    }

    suspend fun deleteCollection(collection: CollectionEntity) {
        collectionDao.delete(collection)
    }

    suspend fun suppressAutoCollectionPath(path: String) {
        collectionDao.insertSuppression(AutoCollectionSuppressionEntity(path = path))
    }

    suspend fun isAutoCollectionPathSuppressed(path: String): Boolean {
        return collectionDao.isAutoCollectionSuppressed(path)
    }

    suspend fun clearAutoCollectionSuppression(path: String) {
        collectionDao.deleteSuppression(path)
    }

    suspend fun getBooksInCollection(collectionId: Long): List<AudioBookAndFiles> {
        return audioBookDao.getLibraryBooksInCollectionSync(collectionId)
            .map(AudioBookLibraryAndFiles::toAudioBookAndFiles)
    }

    suspend fun getRootLevelBooksSync(): List<AudioBookAndFiles> {
        return audioBookDao.getRootLibraryBooksSync()
            .map(AudioBookLibraryAndFiles::toAudioBookAndFiles)
    }

    suspend fun getMaxAddedOnPerCollection(): Map<Long, Long> {
        return audioBookDao.getMaxAddedOnPerCollection()
            .associate { it.collectionId to it.maxAddedOn }
    }

    // Get all sub-collection IDs (including the collection itself)
    suspend fun getAllSubCollectionIds(collectionId: Long): List<Long> {
        return collectionDao.getAllSubCollectionIds(collectionId)
    }

    suspend fun getAudioBookById(bookId: Long): AudioBookAndFiles? {
        return audioBookDao.getAudioBookSync(bookId)
    }

    suspend fun insertAudioBook(audioBookEntity: AudioBookEntity)
    {
        audioBookDao.insert(audioBookEntity)
    }

    suspend fun insertAudioBookAndFiles(
        audioBookEntity: AudioBookEntity,
        files: List<AudioBookFileEntity>
    ) {
        audioBookDao.insertBookAndFiles(audioBookEntity, files)
    }

    suspend fun updateAudioBook(audioBookEntity: AudioBookEntity) {
        audioBookDao.update(audioBookEntity)
    }

    suspend fun updateAudioFiles(files: List<AudioBookFileEntity>) {
        audioFileDao.updateAll(files)
    }

    suspend fun updateAudioBookAndFiles(
        book: AudioBookEntity,
        files: List<AudioBookFileEntity>
    ) {
        audioBookDao.updateBookAndFiles(book, files)
    }

    suspend fun replaceAudioBookMetadataAndFiles(
        book: AudioBookEntity,
        files: List<AudioBookFileEntity>
    ) {
        audioBookDao.replaceBookMetadataAndFiles(book, files)
    }

    suspend fun replaceAudioBookMetadataFilesAndBookmarks(
        book: AudioBookEntity,
        files: List<AudioBookFileEntity>,
        bookmarks: List<BookmarkEntity>,
    ) {
        audioBookDao.replaceBookMetadataFilesAndBookmarks(book, files, bookmarks)
    }

    suspend fun getAllAudioBooksSync(): List<AudioBookAndFiles> {
        return audioBookDao.getLibraryBooksSync()
            .map(AudioBookLibraryAndFiles::toAudioBookAndFiles)
    }

    suspend fun getBookCount(): Int {
        return audioBookDao.getBookCount()
    }

    suspend fun getAllSourcesSync(): List<String> {
        return audioBookDao.getAllSourcesSync()
    }

    suspend fun getAudioBookBySourceSync(source: String): AudioBookAndFiles? {
        return audioBookDao.getAudioBookBySourceSync(source)
    }

    suspend fun deleteAudioBook(audioBookEntity: AudioBookEntity)
    {
        audioBookDao.delete(audioBookEntity)
        if (audioBookDao.getAudioBookSync(audioBookEntity.audioBookId) == null) {
            listenReadDao?.deleteForAudiobook(audioBookEntity.audioBookId)
        }
    }

    suspend fun deleteDuplicateAudioBook(audioBookEntity: AudioBookEntity) {
        audioBookDao.deleteDuplicateBook(audioBookEntity)
    }

    suspend fun deleteAudioBookAndFiles(audioBookEntity: AudioBookEntity) {
        audioBookDao.deleteBookAndFiles(audioBookEntity)
        if (audioBookDao.getAudioBookSync(audioBookEntity.audioBookId) == null) {
            listenReadDao?.deleteForAudiobook(audioBookEntity.audioBookId)
        }
    }

    suspend fun excludeAudioBook(audioBookId: Long) {
        listenReadDao?.deleteForAudiobook(audioBookId)
        audioBookDao.excludeBook(audioBookId)
    }

    suspend fun updateBookFinishedStatus(audioBookId: Long, isFinished: Boolean) {
        // Also discards Listen & Read transcripts when finishing; see AudiobookDao.
        audioBookDao.setBookFinished(audioBookId, isFinished)
        if (isFinished) {
            audioFileDao.markAllChaptersComplete(audioBookId)
            audioBookDao.getAudioBookSync(audioBookId)?.book?.let { entity ->
                readingActivitySyncCoordinator?.recordFinished(
                    AudioBook(audioBookId = entity.audioBookId, name = entity.name, author = entity.author)
                )
            }
        }
        audiobookshelfProgress?.audiobookFinished(audioBookId, isFinished)
    }

    /** Wipe all per-chapter elapsed time, reset the resume index, and clear finished status. */
    suspend fun clearAudiobookProgress(audioBookId: Long) {
        audioFileDao.resetAllChapters(audioBookId)
        audioBookDao.updateCurrentIndex(audioBookId, 0)
        audioBookDao.setBookFinished(audioBookId, false)
        audiobookshelfProgress?.clearAudiobook(audioBookId)
    }

    suspend fun updateBookImage(audioBookId: Long, image: ByteArray, imageURL: String) {
        // Path-backed artwork is the canonical representation. Retain bytes only as a
        // last-resort fallback if a caller could not persist a file; the startup backfill
        // externalizes that exceptional case one row at a time.
        audioBookDao.updateImage(
            audioBookId = audioBookId,
            image = if (imageURL.isNotBlank()) ByteArray(0) else image,
            imageURL = imageURL,
        )
    }

    suspend fun updateAudioBookLastActivity(audioBookId: Long, timestamp: Long = System.currentTimeMillis()) {
        audioBookDao.updateLastActivity(audioBookId, timestamp)
    }

    suspend fun insertAudioFile(audioBookFileEntity: AudioBookFileEntity)
    {
        audioFileDao.insert(audioBookFileEntity)
    }

    suspend fun deleteAudioFile(fileID: String)
    {
        audioFileDao.deleteFileById(fileID)
    }

    suspend fun getAudioFilesFor(bookId: String): List<AudioBookFileEntity>
    {
        return audioFileDao.getAudioFilesSync(bookId)
    }

    suspend fun deleteAllData() {
        listenReadDao?.deleteAllLinks()
        listenReadDao?.deleteAllTranscripts()
        listenReadDao?.deleteAllChapterStates()
        audioBookDao.deleteAllBooks()
        audioFileDao.deleteAllFiles()
        bookmarkDao.deleteAllBookmarks()
        collectionDao.deleteAllCollections()
        collectionDao.deleteAllSuppressions()
        ebookDao.deleteAllEbooks()
        activityEventDao?.deleteAll()
    }

    // Bookmark operations
    suspend fun insertBookmark(bookmark: BookmarkEntity): Long {
        val id = bookmarkDao.insert(bookmark)
        audiobookshelfProgress?.bookmarkCreated(bookmark.copy(id = id))
        return id
    }

    suspend fun updateBookmark(bookmark: BookmarkEntity) {
        bookmarkDao.update(bookmark)
        audiobookshelfProgress?.bookmarkUpdated(bookmark)
    }

    suspend fun deleteBookmark(bookmark: BookmarkEntity) {
        bookmarkDao.delete(bookmark)
        audiobookshelfProgress?.bookmarkDeleted(bookmark)
    }

    suspend fun deleteBookmarkById(bookmarkId: Long) {
        bookmarkDao.deleteBookmarkById(bookmarkId)
    }

    fun getBookmarksForBook(audioBookId: Long): LiveData<List<BookmarkEntity>> {
        return bookmarkDao.getBookmarksForBook(audioBookId)
    }

    suspend fun getBookmarksForBookSync(audioBookId: Long): List<BookmarkEntity> {
        return bookmarkDao.getBookmarksForBookSync(audioBookId)
    }

    fun getAllBookmarks(): LiveData<List<BookmarkEntity>> {
        return bookmarkDao.getAllBookmarks()
    }

    suspend fun deleteBookmarksForBook(audioBookId: Long) {
        bookmarkDao.deleteBookmarksForBook(audioBookId)
    }

    // Ebook operations
    fun getAllEbooks(): kotlinx.coroutines.flow.Flow<List<EbookEntity>> {
        return ebookDao.getAllEbooks()
    }

    suspend fun getEbookById(id: Int): EbookEntity? {
        return ebookDao.getEbookById(id)
    }

    suspend fun updateEbook(ebook: EbookEntity) {
        ebookDao.updateEbook(ebook)
    }

    suspend fun updateEbookFinishedStatus(ebook: EbookEntity, isFinished: Boolean) {
        ebookDao.updateFinishedStatus(ebook.id, isFinished)
        if (isFinished) readingActivitySyncCoordinator?.recordFinished(ebook)
        audiobookshelfProgress?.ebookProgress(ebook.copy(isFinished = isFinished))
    }

    suspend fun deleteEbook(ebook: EbookEntity) {
        listenReadDao?.unlinkEbook(ebook.id)
        ebookDao.deleteEbook(ebook)
    }

    suspend fun excludeEbook(ebookId: Int) {
        listenReadDao?.unlinkEbook(ebookId)
        ebookDao.excludeEbook(ebookId)
    }

    suspend fun updateEbookLastActivity(id: Int, timestamp: Long = System.currentTimeMillis()) {
        ebookDao.updateLastActivity(id, timestamp)
    }

    suspend fun getEbooksByCollectionSync(collectionId: Long): List<EbookEntity> {
        return ebookDao.getEbooksByCollection(collectionId).first()
    }

    suspend fun batchUpdateBooksCollectionId(bookIds: List<Long>, collectionId: Long?) {
        audioBookDao.batchUpdateCollectionId(collectionId, bookIds)
    }

    suspend fun spillBooksFromCollections(collectionIds: List<Long>) {
        audioBookDao.spillBooksFromCollections(collectionIds)
        ebookDao.spillEbooksFromCollections(collectionIds)
    }

}
