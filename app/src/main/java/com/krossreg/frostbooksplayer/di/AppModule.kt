package com.krossreg.frostbooksplayer.di

import android.content.Context
import android.content.SharedPreferences
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.TtsPlayer
import com.krossreg.frostbooksplayer.core.concurrency.DefaultDispatcherProvider
import com.krossreg.frostbooksplayer.core.concurrency.DispatcherProvider
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioFileDao
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.BookmarkDao
import com.krossreg.frostbooksplayer.core.db.CollectionDao
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.StoryGraphSyncDao
import com.krossreg.frostbooksplayer.core.db.GoodreadsSyncDao
import com.krossreg.frostbooksplayer.core.db.ActivityEventDao
import com.krossreg.frostbooksplayer.core.db.ListenReadDao
import com.krossreg.frostbooksplayer.core.ReadingActivitySyncCoordinator
import com.krossreg.frostbooksplayer.core.listenread.ListenReadRepository
import com.krossreg.frostbooksplayer.goodreads.GoodreadsSyncCoordinator
import com.krossreg.frostbooksplayer.storygraph.StoryGraphSyncCoordinator
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun providePremiumEntitlementManager(@ApplicationContext context: Context): PremiumEntitlementManager =
        PremiumEntitlementManager.get(context)

    @Provides
    @Singleton
    fun provideAudioDatabase(@ApplicationContext context: Context): AudioDatabase {
        return AudioDatabase.getDatabase(context)
    }

    @Provides
    fun provideAudiobookDao(db: AudioDatabase): AudiobookDao = db.getAudioBookDao()

    @Provides
    fun provideAudioFileDao(db: AudioDatabase): AudioFileDao = db.getAudioFileDao()

    @Provides
    fun provideBookmarkDao(db: AudioDatabase): BookmarkDao = db.getBookmarkDao()

    @Provides
    fun provideCollectionDao(db: AudioDatabase): CollectionDao = db.getCollectionDao()

    @Provides
    fun provideEbookDao(db: AudioDatabase): EbookDao = db.getEbookDao()

    @Provides
    fun provideStoryGraphSyncDao(db: AudioDatabase): StoryGraphSyncDao = db.getStoryGraphSyncDao()

    @Provides
    fun provideGoodreadsSyncDao(db: AudioDatabase): GoodreadsSyncDao = db.getGoodreadsSyncDao()

    @Provides
    fun provideActivityEventDao(db: AudioDatabase): ActivityEventDao = db.getActivityEventDao()

    @Provides
    fun provideListenReadDao(db: AudioDatabase): ListenReadDao = db.getListenReadDao()

    @Provides
    @Singleton
    fun provideListenReadRepository(dao: ListenReadDao): ListenReadRepository =
        ListenReadRepository(dao)

    @Provides
    @Singleton
    fun provideStoryGraphSyncCoordinator(
        @ApplicationContext context: Context,
        audiobookDao: AudiobookDao,
        ebookDao: EbookDao,
        syncDao: StoryGraphSyncDao,
        activityEventDao: ActivityEventDao
    ) = StoryGraphSyncCoordinator(context, audiobookDao, ebookDao, syncDao, activityEventDao)

    @Provides
    @Singleton
    fun provideGoodreadsSyncCoordinator(
        @ApplicationContext context: Context,
        audiobookDao: AudiobookDao,
        ebookDao: EbookDao,
        syncDao: GoodreadsSyncDao,
        activityEventDao: ActivityEventDao
    ) = GoodreadsSyncCoordinator(context, audiobookDao, ebookDao, syncDao, activityEventDao)

    @Provides
    @Singleton
    fun provideReadingActivitySyncCoordinator(
        storyGraph: StoryGraphSyncCoordinator,
        goodreads: GoodreadsSyncCoordinator,
        activityEventDao: ActivityEventDao
    ) = ReadingActivitySyncCoordinator(storyGraph, goodreads, activityEventDao)

    @Provides
    @Singleton
    fun provideAudioRepository(
        audioBookDao: AudiobookDao,
        audioFileDao: AudioFileDao,
        bookmarkDao: BookmarkDao,
        collectionDao: CollectionDao,
        ebookDao: EbookDao,
        readingActivitySyncCoordinator: ReadingActivitySyncCoordinator,
        activityEventDao: ActivityEventDao,
        listenReadDao: ListenReadDao,
    ): AudioRepository = AudioRepository(
        audioBookDao,
        audioFileDao,
        bookmarkDao,
        collectionDao,
        ebookDao,
        readingActivitySyncCoordinator,
        activityEventDao,
        listenReadDao,
    )

    @Provides
    @Singleton
    fun provideAppSharedPreferences(@ApplicationContext context: Context): SharedPreferences {
        return context.getSharedPreferences(
            context.getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE
        )
    }

    @Provides
    @Singleton
    fun provideDispatcherProvider(): DispatcherProvider = DefaultDispatcherProvider()

    @Provides
    @Singleton
    fun provideAudioBookPlayer(
        @ApplicationContext context: Context,
        bookmarkDao: BookmarkDao,
        audioFileDao: AudioFileDao,
        audiobookDao: AudiobookDao,
        readingActivitySyncCoordinator: ReadingActivitySyncCoordinator
    ): AudioBookPlayer {
        if (!PlayerInstance.isInitialized()) {
            PlayerInstance.initialize(context, bookmarkDao, audioFileDao, audiobookDao, readingActivitySyncCoordinator)
        }
        return PlayerInstance.getInstance()
    }

    @Provides
    @Singleton
    fun provideTtsPlayer(@ApplicationContext context: Context): TtsPlayer {
        return PlayerInstance.getTtsPlayer()
    }
}
