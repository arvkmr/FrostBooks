package com.krossreg.frostbooksplayer.core.db

import android.content.Context
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.migration.Migration

//database creation using singelton pattern
// NOTE: Real migrations are a pre-release task. For now, version bump with fallbackToDestructiveMigration(true)
// is acceptable for rapid dev.
@Database(entities = [AudioBookEntity::class, AudioBookFileEntity::class, BookmarkEntity::class, CollectionEntity::class, AutoCollectionSuppressionEntity::class, EbookEntity::class, StoryGraphSyncState::class, GoodreadsSyncState::class], version = 12, exportSchema = false)
abstract  class AudioDatabase  :RoomDatabase(){

    abstract fun getAudioBookDao(): AudiobookDao

    abstract fun getAudioFileDao(): AudioFileDao

    abstract fun getBookmarkDao(): BookmarkDao

    abstract fun getCollectionDao(): CollectionDao

    abstract fun getEbookDao(): EbookDao

    abstract fun getStoryGraphSyncDao(): StoryGraphSyncDao

    abstract fun getGoodreadsSyncDao(): GoodreadsSyncDao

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
                    // Keep users' local library when adding the StoryGraph queue.
                    .addMigrations(MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12)
                    .fallbackToDestructiveMigration(true)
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

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS storygraph_sync_state (
                        localKey TEXT NOT NULL PRIMARY KEY,
                        localType TEXT NOT NULL,
                        localId INTEGER NOT NULL,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        storyGraphBookId TEXT,
                        desiredStatus TEXT NOT NULL,
                        syncedStatus TEXT,
                        finishedOnEpochDay INTEGER,
                        occurredAt INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL,
                        lastError TEXT,
                        authenticationRequired INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS goodreads_sync_state (
                        localKey TEXT NOT NULL PRIMARY KEY,
                        localType TEXT NOT NULL,
                        localId INTEGER NOT NULL,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        goodreadsBookId TEXT,
                        desiredStatus TEXT NOT NULL,
                        syncedStatus TEXT,
                        finishedOnEpochDay INTEGER,
                        occurredAt INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL,
                        lastError TEXT,
                        authenticationRequired INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        // Goodreads' first implementation used a legacy endpoint that could return a
        // successful HTML page without applying the shelf change. Requeue those durable
        // desired states once so the verified browser-driven implementation sends them.
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE goodreads_sync_state SET syncedStatus = NULL, lastError = NULL, authenticationRequired = 0")
            }
        }
    }


}
