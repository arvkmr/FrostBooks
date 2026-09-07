package com.krossreg.frostbooksplayer.audiobookshelf.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfHttpException
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.progress.AudiobookshelfProgressSynchronizer
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

class AudiobookshelfSyncWorker(
    appContext: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun doWork(): Result {
        val dependencies = EntryPointAccessors.fromApplication(
            applicationContext,
            AudiobookshelfWorkerEntryPoint::class.java,
        )
        val profile = dependencies.dao().activeProfile() ?: return Result.success()
        return try {
            val summary = dependencies.catalog().sync()
            dependencies.progress().drainPending()
            dependencies.progress().recoverUnfinishedSessions(profile.id)
            dependencies.progress().reconcileServerBookmarks(profile.id)
            if (summary.complete) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            // WorkManager replacement/cancellation must stop the old reconciliation run. Treating
            // cancellation as a retry allowed two sync IDs to mutate the catalog concurrently.
            throw cancelled
        } catch (error: Exception) {
            when {
                // Auth problems never heal by retrying; each attempt would re-run the
                // full crawl just to fail. Stop and wait for an explicit reconnect.
                isTerminalAuthFailure(error) -> Result.failure(
                    androidx.work.workDataOf("error" to (error.message ?: "Audiobookshelf sign-in is required")),
                )
                runAttemptCount >= MAX_ATTEMPTS -> Result.failure(
                    androidx.work.workDataOf("error" to (error.message ?: "Audiobookshelf sync failed")),
                )
                else -> Result.retry()
            }
        }
    }

    private fun isTerminalAuthFailure(error: Throwable): Boolean {
        return generateSequence(error) { it.cause }.any { nested ->
            nested is AudiobookshelfHttpException && nested.statusCode == 401 ||
                nested is IllegalStateException && (
                    nested.message == "Audiobookshelf sign-in has expired" ||
                        nested.message == "Audiobookshelf credentials are unavailable"
                    )
        }
    }

    companion object {
        private const val MAX_ATTEMPTS = 5
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AudiobookshelfWorkerEntryPoint {
    fun catalog(): AudiobookshelfCatalogRepository
    fun dao(): AudiobookshelfDao
    fun progress(): AudiobookshelfProgressSynchronizer
}

object AudiobookshelfSyncScheduler {
    private const val PERIODIC_WORK = "audiobookshelf-periodic-sync"
    private const val IMMEDIATE_WORK = "audiobookshelf-immediate-sync"
    private const val STALE_MILLIS = 15L * 60L * 1000L

    fun schedule(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<AudiobookshelfSyncWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun syncNow(context: Context, replace: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<AudiobookshelfSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            IMMEDIATE_WORK,
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request,
        )
    }

    suspend fun refreshIfStale(context: Context, dao: AudiobookshelfDao) {
        val profile = dao.activeProfile() ?: return
        val catalogIsEmpty = dao.activeCatalogItemCount() == 0
        if (catalogIsEmpty || System.currentTimeMillis() - profile.lastSuccessfulSyncAt > STALE_MILLIS) {
            syncNow(context)
        }
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(IMMEDIATE_WORK)
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
    }
}
