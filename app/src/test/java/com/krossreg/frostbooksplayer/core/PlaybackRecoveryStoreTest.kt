package com.krossreg.frostbooksplayer.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlaybackRecoveryStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val store = PlaybackRecoveryStore(context)
    @Before fun reset() { store.clear() }

    @Test fun checkpointSurvivesNewStoreWithExactChapterAndPosition() {
        val checkpoint = PlaybackRecoveryStore.Checkpoint(-42, 12, 83.5f, 1_000)
        store.save(checkpoint)
        assertEquals(checkpoint, PlaybackRecoveryStore(context).read(31_000))
    }

    @Test fun pauseOrConsumptionPreventsRecovery() {
        store.save(PlaybackRecoveryStore.Checkpoint(42, 0, 10f, 1_000))
        store.clear()
        assertNull(PlaybackRecoveryStore(context).read(2_000))
    }

    @Test fun staleFutureAndInvalidCheckpointsAreRejected() {
        val valid = PlaybackRecoveryStore.Checkpoint(42, 0, 10f, 1_000)
        store.save(valid)
        assertNull(store.read(121_001))
        assertNull(store.read(999))
        for (invalid in listOf(valid.copy(chapter = -1), valid.copy(seconds = Float.NaN),
            valid.copy(seconds = -1f), valid.copy(seconds = Float.POSITIVE_INFINITY))) {
            store.save(invalid)
            assertNull(store.read(2_000))
        }
    }
}
