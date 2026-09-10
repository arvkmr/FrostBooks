package com.krossreg.frostbooksplayer.core.db

import android.content.Context
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.migration.Migration
import com.krossreg.frostbooksplayer.audiobookshelf.db.*

// Database creation using the singleton pattern.
@Database(
    entities = [
        AudioBookEntity::class,
        AudioBookFileEntity::class,
        BookmarkEntity::class,
        CollectionEntity::class,
        AutoCollectionSuppressionEntity::class,
        EbookEntity::class,
        StoryGraphSyncState::class,
        GoodreadsSyncState::class,
        ActivityEventEntity::class,
        ListenReadLinkEntity::class,
        ListenReadTranscriptEntity::class,
        ListenReadChapterStateEntity::class,
        AbsProfileEntity::class,
        AbsLibraryEntity::class,
        AbsItemEntity::class,
        AbsItemLinkEntity::class,
        AbsAudioTrackEntity::class,
        AbsChapterEntity::class,
        AbsGroupingEntity::class,
        AbsGroupingItemEntity::class,
        AbsProgressEntity::class,
        AbsBookmarkEntity::class,
        AbsPendingMutationEntity::class,
        AbsPlaybackSessionEntity::class,
        AbsDownloadPartEntity::class,
    ],
    version = 7,
    exportSchema = true,
)
abstract  class AudioDatabase  :RoomDatabase(){

    abstract fun getAudioBookDao(): AudiobookDao

    abstract fun getAudioFileDao(): AudioFileDao

    abstract fun getBookmarkDao(): BookmarkDao

    abstract fun getCollectionDao(): CollectionDao

    abstract fun getEbookDao(): EbookDao

    abstract fun getStoryGraphSyncDao(): StoryGraphSyncDao

    abstract fun getGoodreadsSyncDao(): GoodreadsSyncDao

    abstract fun getActivityEventDao(): ActivityEventDao

    abstract fun getListenReadDao(): ListenReadDao

    abstract fun getAudiobookshelfDao(): AudiobookshelfDao

    companion object {
        // Singleton prevents multiple instances of database opening at the
        // same time.
        @Volatile
        private var INSTANCE: AudioDatabase? = null

        fun getDatabase(context: Context): AudioDatabase {
            // if the INSTANCE is not null, then return it,
            // if it is, then create the database
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AudioDatabase::class.java,
                    "audio_database"
                )
                    .addMigrations(
                        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4,
                        MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7,
                    )
                    // Keep users' local library when adding the StoryGraph queue.
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        // Handle database migrations here if needed
                    }
                })
                .build()
                INSTANCE = instance
                // return instance
                instance
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE storygraph_sync_state ADD COLUMN desiredProgressPercent INTEGER")
                db.execSQL("ALTER TABLE storygraph_sync_state ADD COLUMN syncedProgressPercent INTEGER")
                db.execSQL("ALTER TABLE goodreads_sync_state ADD COLUMN desiredProgressPercent INTEGER")
                db.execSQL("ALTER TABLE goodreads_sync_state ADD COLUMN syncedProgressPercent INTEGER")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `listen_read_links` (
                        `audioBookId` INTEGER NOT NULL,
                        `ebookRowId` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`audioBookId`))"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_listen_read_links_ebookRowId` ON `listen_read_links` (`ebookRowId`)")
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `listen_read_transcripts` (
                        `audioBookId` INTEGER NOT NULL,
                        `audioChapterIndex` INTEGER NOT NULL,
                        `segmentStartMs` INTEGER NOT NULL,
                        `segmentEndMs` INTEGER NOT NULL,
                        `chapterFingerprint` TEXT NOT NULL,
                        `modelRevision` TEXT NOT NULL,
                        `transcript` TEXT NOT NULL,
                        `confidence` REAL NOT NULL,
                        `alignedEbookRowId` INTEGER,
                        `ebookChapterIndex` INTEGER,
                        `paragraphStart` INTEGER,
                        `paragraphEnd` INTEGER,
                        `matchScore` REAL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`audioBookId`, `audioChapterIndex`, `segmentStartMs`))"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_listen_read_transcripts_audioBookId_audioChapterIndex_segmentEndMs` ON `listen_read_transcripts` (`audioBookId`, `audioChapterIndex`, `segmentEndMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_listen_read_transcripts_alignedEbookRowId` ON `listen_read_transcripts` (`alignedEbookRowId`)")
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `listen_read_chapter_state` (
                        `audioBookId` INTEGER NOT NULL,
                        `audioChapterIndex` INTEGER NOT NULL,
                        `chapterFingerprint` TEXT NOT NULL,
                        `modelRevision` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `processedUntilMs` INTEGER NOT NULL,
                        `lastError` TEXT,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`audioBookId`, `audioChapterIndex`))"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_listen_read_chapter_state_state` ON `listen_read_chapter_state` (`state`)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE audiobooks ADD COLUMN origin TEXT NOT NULL DEFAULT 'LOCAL'")
                db.execSQL("ALTER TABLE audiobooks ADD COLUMN remoteProfileId TEXT")
                db.execSQL("ALTER TABLE audiobooks ADD COLUMN remoteItemId TEXT")
                db.execSQL("ALTER TABLE audiobooks ADD COLUMN remoteLibraryId TEXT")
                db.execSQL("ALTER TABLE audiobooks ADD COLUMN availability TEXT NOT NULL DEFAULT 'ON_DEVICE'")
                db.execSQL("ALTER TABLE audiobooks ADD COLUMN downloadState TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_audiobooks_remoteProfileId_remoteItemId ON audiobooks(remoteProfileId, remoteItemId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_audiobooks_remoteLibraryId ON audiobooks(remoteLibraryId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_audiobooks_origin ON audiobooks(origin)")

                db.execSQL("ALTER TABLE ebooks ADD COLUMN origin TEXT NOT NULL DEFAULT 'LOCAL'")
                db.execSQL("ALTER TABLE ebooks ADD COLUMN remoteProfileId TEXT")
                db.execSQL("ALTER TABLE ebooks ADD COLUMN remoteItemId TEXT")
                db.execSQL("ALTER TABLE ebooks ADD COLUMN remoteLibraryId TEXT")
                db.execSQL("ALTER TABLE ebooks ADD COLUMN availability TEXT NOT NULL DEFAULT 'ON_DEVICE'")
                db.execSQL("ALTER TABLE ebooks ADD COLUMN downloadState TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_ebooks_remoteProfileId_remoteItemId ON ebooks(remoteProfileId, remoteItemId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_ebooks_remoteLibraryId ON ebooks(remoteLibraryId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_ebooks_origin ON ebooks(origin)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_profiles (
                    id TEXT NOT NULL, baseUrl TEXT NOT NULL, displayName TEXT NOT NULL,
                    serverVersion TEXT NOT NULL, authMode TEXT NOT NULL, active INTEGER NOT NULL,
                    allowCleartext INTEGER NOT NULL, customHeaderNamesJson TEXT NOT NULL,
                    createdAt INTEGER NOT NULL, lastSuccessfulSyncAt INTEGER NOT NULL,
                    PRIMARY KEY(id))""")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_abs_profiles_active ON abs_profiles(active)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_libraries (
                    profileId TEXT NOT NULL, libraryId TEXT NOT NULL, name TEXT NOT NULL,
                    mediaType TEXT NOT NULL, enabled INTEGER NOT NULL, displayOrder INTEGER NOT NULL,
                    lastSuccessfulSyncAt INTEGER NOT NULL, PRIMARY KEY(profileId, libraryId))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_libraries_profileId ON abs_libraries(profileId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_libraries_enabled ON abs_libraries(enabled)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_items (
                    profileId TEXT NOT NULL, itemId TEXT NOT NULL, libraryId TEXT NOT NULL,
                    title TEXT NOT NULL, subtitle TEXT NOT NULL, authorName TEXT NOT NULL,
                    narratorName TEXT NOT NULL, description TEXT NOT NULL, publishedYear TEXT NOT NULL,
                    genresJson TEXT NOT NULL, durationSeconds REAL NOT NULL, addedAt INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL, hasAudio INTEGER NOT NULL, hasEbook INTEGER NOT NULL,
                    ebookFileIno TEXT, ebookFilename TEXT, ebookMimeType TEXT, ebookSize INTEGER,
                    audioBookId INTEGER, ebookRowId INTEGER, hiddenLocally INTEGER NOT NULL,
                    lastSeenSyncId TEXT NOT NULL, PRIMARY KEY(profileId, itemId))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_items_libraryId ON abs_items(libraryId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_items_lastSeenSyncId ON abs_items(lastSeenSyncId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_items_audioBookId ON abs_items(audioBookId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_items_ebookRowId ON abs_items(ebookRowId)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_item_links (
                    profileId TEXT NOT NULL, itemId TEXT NOT NULL, audioBookId INTEGER,
                    ebookRowId INTEGER, PRIMARY KEY(profileId, itemId))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_item_links_audioBookId ON abs_item_links(audioBookId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_item_links_ebookRowId ON abs_item_links(ebookRowId)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_audio_tracks (
                    profileId TEXT NOT NULL, itemId TEXT NOT NULL, trackIndex INTEGER NOT NULL,
                    ino TEXT NOT NULL, filename TEXT NOT NULL, mimeType TEXT NOT NULL,
                    startOffsetSeconds REAL NOT NULL, durationSeconds REAL NOT NULL, size INTEGER NOT NULL,
                    contentUrl TEXT, localDocumentUri TEXT, PRIMARY KEY(profileId, itemId, trackIndex))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_audio_tracks_profileId_itemId ON abs_audio_tracks(profileId, itemId)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_chapters (
                    profileId TEXT NOT NULL, itemId TEXT NOT NULL, chapterIndex INTEGER NOT NULL,
                    audioBookId INTEGER NOT NULL, title TEXT NOT NULL, startSeconds REAL NOT NULL,
                    endSeconds REAL NOT NULL, logicalLocator TEXT NOT NULL,
                    PRIMARY KEY(profileId, itemId, chapterIndex))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_chapters_profileId_itemId ON abs_chapters(profileId, itemId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_chapters_audioBookId ON abs_chapters(audioBookId)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_groupings (
                    profileId TEXT NOT NULL, groupingType TEXT NOT NULL, groupingId TEXT NOT NULL,
                    libraryId TEXT NOT NULL, name TEXT NOT NULL, description TEXT NOT NULL, updatedAt INTEGER NOT NULL,
                    PRIMARY KEY(profileId, groupingType, groupingId))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_groupings_name ON abs_groupings(name)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_grouping_items (
                    profileId TEXT NOT NULL, groupingType TEXT NOT NULL, groupingId TEXT NOT NULL,
                    libraryId TEXT NOT NULL, itemId TEXT NOT NULL, sequence TEXT,
                    PRIMARY KEY(profileId, groupingType, groupingId, itemId))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_grouping_items_profileId_itemId ON abs_grouping_items(profileId, itemId)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_progress (
                    profileId TEXT NOT NULL, itemId TEXT NOT NULL, currentTimeSeconds REAL NOT NULL,
                    durationSeconds REAL NOT NULL, ebookProgress REAL, finished INTEGER NOT NULL,
                    serverLastUpdate INTEGER NOT NULL, localDirtyAt INTEGER NOT NULL,
                    undoCurrentTimeSeconds REAL, undoCapturedAt INTEGER,
                    PRIMARY KEY(profileId, itemId))""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_bookmarks (
                    profileId TEXT NOT NULL, itemId TEXT NOT NULL, bookmarkKey TEXT NOT NULL,
                    remoteTimeSeconds REAL NOT NULL, timeSeconds REAL NOT NULL, title TEXT NOT NULL,
                    localBookmarkId INTEGER, serverLastUpdate INTEGER NOT NULL,
                    PRIMARY KEY(profileId, itemId, bookmarkKey))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_bookmarks_profileId_itemId_timeSeconds ON abs_bookmarks(profileId, itemId, timeSeconds)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_pending_mutations (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, profileId TEXT NOT NULL,
                    itemId TEXT NOT NULL, mutationType TEXT NOT NULL, payloadJson TEXT NOT NULL,
                    createdAt INTEGER NOT NULL, attemptCount INTEGER NOT NULL, nextAttemptAt INTEGER NOT NULL)""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_pending_mutations_profileId_itemId ON abs_pending_mutations(profileId, itemId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_pending_mutations_nextAttemptAt ON abs_pending_mutations(nextAttemptAt)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_playback_sessions (
                    sessionId TEXT NOT NULL, profileId TEXT NOT NULL, itemId TEXT NOT NULL,
                    currentTimeSeconds REAL NOT NULL, timeListenedSeconds INTEGER NOT NULL,
                    durationSeconds REAL NOT NULL, playMethod TEXT NOT NULL, updatedAt INTEGER NOT NULL,
                    closeAfterSync INTEGER NOT NULL, PRIMARY KEY(sessionId))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_playback_sessions_profileId ON abs_playback_sessions(profileId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_playback_sessions_itemId ON abs_playback_sessions(itemId)")

                db.execSQL("""CREATE TABLE IF NOT EXISTS abs_download_parts (
                    profileId TEXT NOT NULL, itemId TEXT NOT NULL, partType TEXT NOT NULL,
                    partKey TEXT NOT NULL, ino TEXT, expectedSize INTEGER, downloadedBytes INTEGER NOT NULL,
                    partDocumentUri TEXT, completedDocumentUri TEXT, state TEXT NOT NULL, workId TEXT,
                    updatedAt INTEGER NOT NULL, PRIMARY KEY(profileId, itemId, partType, partKey))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_download_parts_workId ON abs_download_parts(workId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_abs_download_parts_profileId_itemId ON abs_download_parts(profileId, itemId)")
            }
        }

        /**
         * Drops the isLiked (favorites) column from the audiobooks and ebooks
         * tables. SQLite before 3.35 cannot DROP COLUMN, so each table is
         * rebuilt: create without the column, copy, drop, rename, re-index.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `audiobooks_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL,
                        `author` TEXT NOT NULL, `narrator` TEXT NOT NULL, `year` TEXT NOT NULL,
                        `source` TEXT NOT NULL, `genre` TEXT NOT NULL, `currentIndex` INTEGER NOT NULL,
                        `image` BLOB NOT NULL, `imageURL` TEXT NOT NULL, `audioBookId` INTEGER NOT NULL,
                        `collectionId` INTEGER, `addedOn` INTEGER NOT NULL, `isFinished` INTEGER NOT NULL,
                        `isExcluded` INTEGER NOT NULL, `lastActivity` INTEGER NOT NULL,
                        `origin` TEXT NOT NULL DEFAULT 'LOCAL', `remoteProfileId` TEXT,
                        `remoteItemId` TEXT, `remoteLibraryId` TEXT,
                        `availability` TEXT NOT NULL DEFAULT 'ON_DEVICE',
                        `downloadState` TEXT NOT NULL DEFAULT 'NONE')"""
                )
                db.execSQL(
                    """INSERT INTO `audiobooks_new` (`id`, `name`, `author`, `narrator`, `year`,
                        `source`, `genre`, `currentIndex`, `image`, `imageURL`, `audioBookId`,
                        `collectionId`, `addedOn`, `isFinished`, `isExcluded`, `lastActivity`,
                        `origin`, `remoteProfileId`, `remoteItemId`, `remoteLibraryId`,
                        `availability`, `downloadState`)
                        SELECT `id`, `name`, `author`, `narrator`, `year`, `source`, `genre`,
                        `currentIndex`, `image`, `imageURL`, `audioBookId`, `collectionId`,
                        `addedOn`, `isFinished`, `isExcluded`, `lastActivity`, `origin`,
                        `remoteProfileId`, `remoteItemId`, `remoteLibraryId`, `availability`,
                        `downloadState` FROM `audiobooks`"""
                )
                db.execSQL("DROP TABLE `audiobooks`")
                db.execSQL("ALTER TABLE `audiobooks_new` RENAME TO `audiobooks`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audiobooks_audioBookId` ON `audiobooks` (`audioBookId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audiobooks_collectionId` ON `audiobooks` (`collectionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audiobooks_remoteProfileId_remoteItemId` ON `audiobooks` (`remoteProfileId`, `remoteItemId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audiobooks_remoteLibraryId` ON `audiobooks` (`remoteLibraryId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audiobooks_origin` ON `audiobooks` (`origin`)")

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `ebooks_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL,
                        `author` TEXT NOT NULL, `path` TEXT NOT NULL, `coverPath` TEXT NOT NULL,
                        `collectionId` INTEGER, `addedOn` INTEGER NOT NULL,
                        `progressPercent` REAL NOT NULL, `lastReadPosition` INTEGER NOT NULL,
                        `lastReadChapter` INTEGER NOT NULL, `isFinished` INTEGER NOT NULL,
                        `isExcluded` INTEGER NOT NULL, `ebookId` INTEGER NOT NULL,
                        `lastActivity` INTEGER NOT NULL, `origin` TEXT NOT NULL DEFAULT 'LOCAL',
                        `remoteProfileId` TEXT, `remoteItemId` TEXT, `remoteLibraryId` TEXT,
                        `availability` TEXT NOT NULL DEFAULT 'ON_DEVICE',
                        `downloadState` TEXT NOT NULL DEFAULT 'NONE')"""
                )
                db.execSQL(
                    """INSERT INTO `ebooks_new` (`id`, `name`, `author`, `path`, `coverPath`,
                        `collectionId`, `addedOn`, `progressPercent`, `lastReadPosition`,
                        `lastReadChapter`, `isFinished`, `isExcluded`, `ebookId`, `lastActivity`,
                        `origin`, `remoteProfileId`, `remoteItemId`, `remoteLibraryId`,
                        `availability`, `downloadState`)
                        SELECT `id`, `name`, `author`, `path`, `coverPath`, `collectionId`,
                        `addedOn`, `progressPercent`, `lastReadPosition`, `lastReadChapter`,
                        `isFinished`, `isExcluded`, `ebookId`, `lastActivity`, `origin`,
                        `remoteProfileId`, `remoteItemId`, `remoteLibraryId`, `availability`,
                        `downloadState` FROM `ebooks`"""
                )
                db.execSQL("DROP TABLE `ebooks`")
                db.execSQL("ALTER TABLE `ebooks_new` RENAME TO `ebooks`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ebooks_collectionId` ON `ebooks` (`collectionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ebooks_remoteProfileId_remoteItemId` ON `ebooks` (`remoteProfileId`, `remoteItemId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ebooks_remoteLibraryId` ON `ebooks` (`remoteLibraryId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ebooks_origin` ON `ebooks` (`origin`)")
            }
        }

        /**
         * Adds the edition identifiers the Audiobookshelf server attaches to book
         * metadata. Reading sync uses them to resolve the exact edition on
         * Goodreads/StoryGraph instead of ranking a title search.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Bookmarks are always read by audioBookId; the table had no index for it.
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_bookmarks_audioBookId` ON `bookmarks` (`audioBookId`)")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE abs_items ADD COLUMN isbn TEXT")
                db.execSQL("ALTER TABLE abs_items ADD COLUMN asin TEXT")
            }
        }

    }


}
