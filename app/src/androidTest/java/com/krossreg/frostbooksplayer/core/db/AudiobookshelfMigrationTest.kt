package com.krossreg.frostbooksplayer.core.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudiobookshelfMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AudioDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate3To4PreservesLocalRowsAndCreatesRemoteSchema() {
        helper.createDatabase(TEST_DB, 3).apply {
            execSQL(
                """INSERT INTO audiobooks
                    (id,name,author,narrator,year,source,genre,currentIndex,image,imageURL,audioBookId,collectionId,isLiked,addedOn,isFinished,isExcluded,lastActivity)
                    VALUES (1,'Local audio','Author','Narrator','2026','content://audio','Fiction',0,X'','',42,NULL,0,10,0,0,20)""",
            )
            execSQL(
                """INSERT INTO ebooks
                    (id,name,author,path,coverPath,collectionId,addedOn,progressPercent,lastReadPosition,lastReadChapter,isFinished,isLiked,isExcluded,ebookId,lastActivity)
                    VALUES (7,'Local ebook','Author','content://ebook','',NULL,10,25.0,100,2,0,0,0,77,20)""",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            TEST_DB,
            4,
            true,
            AudioDatabase.MIGRATION_3_4,
        )

        assertCount(migrated, "SELECT COUNT(*) FROM audiobooks WHERE audioBookId=42 AND origin='LOCAL' AND availability='ON_DEVICE'", 1)
        assertCount(migrated, "SELECT COUNT(*) FROM ebooks WHERE ebookId=77 AND origin='LOCAL' AND availability='ON_DEVICE'", 1)
        listOf(
            "abs_profiles", "abs_libraries", "abs_items", "abs_item_links",
            "abs_audio_tracks", "abs_chapters", "abs_groupings", "abs_grouping_items",
            "abs_progress", "abs_bookmarks", "abs_pending_mutations",
            "abs_playback_sessions", "abs_download_parts",
        ).forEach { table ->
            assertCount(migrated, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='$table'", 1)
        }
        migrated.close()
    }

    @Test
    fun migrate5To6AddsItemIdentifierColumns() {
        helper.createDatabase(TEST_DB, 5).apply {
            execSQL(
                """INSERT INTO abs_items
                    (profileId,itemId,libraryId,title,subtitle,authorName,narratorName,description,
                     publishedYear,genresJson,durationSeconds,addedAt,updatedAt,hasAudio,hasEbook,
                     ebookFileIno,ebookFilename,ebookMimeType,ebookSize,audioBookId,ebookRowId,
                     hiddenLocally,lastSeenSyncId)
                    VALUES ('p','item','lib','Title','','Author','','','2026','[]',60.0,1,2,1,0,
                            NULL,NULL,NULL,NULL,42,NULL,0,'sync')""",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(TEST_DB, 6, true, AudioDatabase.MIGRATION_5_6)

        assertCount(migrated, "SELECT COUNT(*) FROM abs_items WHERE audioBookId=42 AND isbn IS NULL AND asin IS NULL", 1)
        migrated.execSQL("UPDATE abs_items SET isbn='9781774248188', asin='B0BJ353T7J' WHERE itemId='item'")
        assertCount(migrated, "SELECT COUNT(*) FROM abs_items WHERE isbn='9781774248188' AND asin='B0BJ353T7J'", 1)
        migrated.close()
    }

    private fun assertCount(db: SupportSQLiteDatabase, query: String, expected: Int) {
        db.query(query).use { cursor ->
            cursor.moveToFirst()
            assertEquals(expected, cursor.getInt(0))
        }
    }

    private companion object {
        const val TEST_DB = "audiobookshelf-migration-test"
    }
}
