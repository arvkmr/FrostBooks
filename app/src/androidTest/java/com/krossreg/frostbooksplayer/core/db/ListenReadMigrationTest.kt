package com.krossreg.frostbooksplayer.core.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ListenReadMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AudioDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate2To3PreservesLibraryProgressBookmarksAndProviderQueues() {
        helper.createDatabase(TEST_DB, 2).apply {
            execSQL(
                """INSERT INTO audiobooks
                    (id,name,author,narrator,year,source,genre,currentIndex,image,imageURL,audioBookId,collectionId,isLiked,addedOn,isFinished,isExcluded,lastActivity)
                    VALUES (1,'Audio','Author','Narrator','2026','content://audio','Fiction',2,X'','',42,NULL,1,10,0,0,20)""",
            )
            execSQL(
                """INSERT INTO audiofiles
                    (id,audioBookId,`index`,path,name,durationInSecs,elapsedSeconds,startTimeMs,size)
                    VALUES (1,42,2,'content://audio/book.m4b','Chapter 3',600.0,123.5,1200000,123456)""",
            )
            execSQL(
                """INSERT INTO bookmarks
                    (id,audioBookId,audioFileId,timestamp,note,chapterIndex,createdAt)
                    VALUES (1,42,'content://audio/book.m4b',35.0,'Keep me',2,30)""",
            )
            execSQL(
                """INSERT INTO ebooks
                    (id,name,author,path,coverPath,collectionId,addedOn,progressPercent,lastReadPosition,lastReadChapter,isFinished,isLiked,isExcluded,ebookId,lastActivity)
                    VALUES (7,'Ebook','Author','content://ebook/book.epub','',NULL,10,0.42,321,4,0,1,0,77,40)""",
            )
            execSQL("INSERT INTO storygraph_sync_state (localKey,localType,localId,title,author,desiredStatus,occurredAt,attemptCount,authenticationRequired,desiredProgressPercent) VALUES ('audio:42','audio',42,'Audio','Author','READING',1,0,0,42)")
            execSQL("INSERT INTO goodreads_sync_state (localKey,localType,localId,title,author,desiredStatus,occurredAt,attemptCount,authenticationRequired,desiredProgressPercent) VALUES ('ebook:77','ebook',77,'Ebook','Author','READING',1,0,0,42)")
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            TEST_DB,
            3,
            true,
            AudioDatabase.MIGRATION_2_3,
        )

        assertCount(migrated, "SELECT COUNT(*) FROM audiobooks WHERE audioBookId=42 AND currentIndex=2", 1)
        assertCount(migrated, "SELECT COUNT(*) FROM audiofiles WHERE audioBookId=42 AND elapsedSeconds=123.5", 1)
        assertCount(migrated, "SELECT COUNT(*) FROM bookmarks WHERE note='Keep me'", 1)
        assertCount(migrated, "SELECT COUNT(*) FROM ebooks WHERE id=7 AND lastReadPosition=321 AND lastReadChapter=4", 1)
        assertCount(migrated, "SELECT COUNT(*) FROM storygraph_sync_state WHERE localKey='audio:42' AND desiredProgressPercent=42", 1)
        assertCount(migrated, "SELECT COUNT(*) FROM goodreads_sync_state WHERE localKey='ebook:77' AND desiredProgressPercent=42", 1)
        assertCount(migrated, "SELECT COUNT(*) FROM listen_read_links", 0)
        assertCount(migrated, "SELECT COUNT(*) FROM listen_read_transcripts", 0)
        assertCount(migrated, "SELECT COUNT(*) FROM listen_read_chapter_state", 0)
        migrated.close()
    }

    private fun assertCount(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        query: String,
        expected: Int,
    ) {
        db.query(query).use { cursor ->
            cursor.moveToFirst()
            assertEquals(expected, cursor.getInt(0))
        }
    }

    private companion object {
        const val TEST_DB = "listen-read-migration-test"
    }
}
