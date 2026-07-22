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
class ActivityMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AudioDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test
    fun migrate1To2PreservesProviderQueuesAndAddsProgress() {
        helper.createDatabase(TEST_DB, 1).apply {
            execSQL("INSERT INTO storygraph_sync_state (localKey, localType, localId, title, author, desiredStatus, occurredAt, attemptCount, authenticationRequired) VALUES ('audio:1', 'audio', 1, 'Book', 'Author', 'READING', 1, 0, 0)")
            execSQL("INSERT INTO goodreads_sync_state (localKey, localType, localId, title, author, desiredStatus, occurredAt, attemptCount, authenticationRequired) VALUES ('ebook:2', 'ebook', 2, 'Other', 'Writer', 'READING', 2, 0, 0)")
            close()
        }
        val migrated = helper.runMigrationsAndValidate(
            TEST_DB,
            2,
            true,
            AudioDatabase.MIGRATION_1_2
        )
        migrated.query("SELECT COUNT(*) FROM storygraph_sync_state WHERE localKey = 'audio:1' AND desiredProgressPercent IS NULL").use { cursor ->
            cursor.moveToFirst()
            assertEquals(1, cursor.getInt(0))
        }
        migrated.query("SELECT COUNT(*) FROM goodreads_sync_state WHERE localKey = 'ebook:2' AND syncedProgressPercent IS NULL").use { cursor ->
            cursor.moveToFirst()
            assertEquals(1, cursor.getInt(0))
        }
        migrated.close()
    }

    companion object {
        private const val TEST_DB = "activity-migration-test"
    }
}
