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
    fun migrate12To13CreatesEmptyActivityHistory() {
        helper.createDatabase(TEST_DB, 12).close()
        val migrated = helper.runMigrationsAndValidate(
            TEST_DB,
            13,
            true,
            AudioDatabase.MIGRATION_12_13
        )
        migrated.query("SELECT COUNT(*) FROM activity_events").use { cursor ->
            cursor.moveToFirst()
            assertEquals(0, cursor.getInt(0))
        }
        migrated.close()
    }

    companion object {
        private const val TEST_DB = "activity-migration-test"
    }
}
