package com.krossreg.frostbooksplayer.core.db

import android.content.Context
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase

//database creation using singelton pattern
// NOTE: Real migrations are a pre-release task. For now, version bump with fallbackToDestructiveMigration(true)
// is acceptable for rapid dev.
@Database(entities = [AudioBookEntity::class, AudioBookFileEntity::class, BookmarkEntity::class, CollectionEntity::class, AutoCollectionSuppressionEntity::class, EbookEntity::class], version = 9, exportSchema = false)
abstract  class AudioDatabase  :RoomDatabase(){

    abstract fun getAudioBookDao(): AudiobookDao

    abstract fun getAudioFileDao(): AudioFileDao

    abstract fun getBookmarkDao(): BookmarkDao

    abstract fun getCollectionDao(): CollectionDao

    abstract fun getEbookDao(): EbookDao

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
    }


}
