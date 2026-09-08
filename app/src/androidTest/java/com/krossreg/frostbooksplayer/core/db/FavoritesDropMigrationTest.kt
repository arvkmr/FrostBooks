package com.krossreg.frostbooksplayer.core.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FavoritesDropMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AudioDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate4To5DropsIsLikedAndPreservesLibrary() {
        helper.createDatabase(TEST_DB, 4).apply {
            execSQL(
                """INSERT INTO audiobooks
                    (id,name,author,narrator,year,source,genre,currentIndex,image,imageURL,audioBookId,collectionId,isLiked,addedOn,isFinished,isExcluded,lastActivity,origin,remoteProfileId,remoteItemId,remoteLibraryId,availability,downloadState)
                    VALUES (1,'Audio','Author','Narrator','2026','content://audio','Fiction',3,X'','',42,NULL,1,10,0,0,20,'AUDIOBOOKSHELF','p','i','lib','REMOTE_ONLY','NONE')""",
            )
            execSQL(
                """INSERT INTO ebooks
                    (id,name,author,path,coverPath,collectionId,addedOn,progressPercent,lastReadPosition,lastReadChapter,isFinished,isLiked,isExcluded,ebookId,lastActivity,origin,remoteProfileId,remoteItemId,remoteLibraryId,availability,downloadState)
                    VALUES (7,'Ebook','Author','content://ebook','/covers/e.jpg',NULL,10,25.0,100,2,0,1,0,77,20,'LOCAL',NULL,NULL,NULL,'ON_DEVICE','NONE')""",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            TEST_DB,
            5,
            true,
            AudioDatabase.MIGRATION_4_5,
        )

        assertCount(migrated, "SELECT COUNT(*) FROM audiobooks WHERE audioBookId=42 AND currentIndex=3 AND origin='AUDIOBOOKSHELF' AND availability='REMOTE_ONLY'", 1)
        assertCount(migrated, "SELECT COUNT(*) FROM ebooks WHERE ebookId=77 AND progressPercent=25.0 AND origin='LOCAL'", 1)
        migrated.query("PRAGMA table_info(audiobooks)").use { cursor ->
            val likedIndex = cursor.getColumnIndex("name")
            val hasIsLiked = buildList {
                while (cursor.moveToNext()) add(cursor.getString(likedIndex))
            }.contains("isLiked")
            assertFalse("audiobooks.isLiked should be dropped", hasIsLiked)
        }
        migrated.query("PRAGMA table_info(ebooks)").use { cursor ->
            val likedIndex = cursor.getColumnIndex("name")
            val hasIsLiked = buildList {
                while (cursor.moveToNext()) add(cursor.getString(likedIndex))
            }.contains("isLiked")
            assertFalse("ebooks.isLiked should be dropped", hasIsLiked)
        }
        migrated.close()
    }

    private fun assertCount(db: SupportSQLiteDatabase, query: String, expected: Int) {
        db.query(query).use { cursor ->
            cursor.moveToFirst()
            assertEquals(expected, cursor.getInt(0))
        }
    }

    private companion object {
        const val TEST_DB = "favorites-drop-migration-test"
    }
}
