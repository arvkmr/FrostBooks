package com.krossreg.frostbooksplayer.core.db

import android.content.Context
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.migration.Migration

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
    ],
    version = 3,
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
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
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

    }


}
