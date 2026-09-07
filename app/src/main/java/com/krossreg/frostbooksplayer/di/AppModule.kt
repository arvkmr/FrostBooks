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
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.api.OkHttpAudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfCredentialStore
import com.krossreg.frostbooksplayer.audiobookshelf.auth.DefaultAudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.auth.KeystoreAudiobookshelfCredentialStore
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCoverCache
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.DefaultAudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfPlaybackCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfActiveSessionRegistry
import com.krossreg.frostbooksplayer.audiobookshelf.playback.DefaultAudiobookshelfPlaybackCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.download.AudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.download.DefaultAudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.progress.AudiobookshelfProgressSynchronizer
import com.krossreg.frostbooksplayer.audiobookshelf.upload.AudiobookshelfUploadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.upload.DefaultAudiobookshelfUploadCoordinator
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
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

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
    fun provideAudiobookshelfDao(db: AudioDatabase): AudiobookshelfDao = db.getAudiobookshelfDao()

    @Provides
    @Singleton
    fun provideGson(): Gson = Gson()

    @Provides
    @Singleton
    fun provideAudiobookshelfHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    @Provides
    @Singleton
    fun provideAudiobookshelfApi(client: OkHttpClient, gson: Gson): AudiobookshelfApi =
        OkHttpAudiobookshelfApi(client, gson)

    @Provides
    @Singleton
    fun provideAudiobookshelfCredentialStore(
        @ApplicationContext context: Context,
        gson: Gson,
    ): AudiobookshelfCredentialStore = KeystoreAudiobookshelfCredentialStore(context, gson)

    @Provides
    @Singleton
    fun provideAudiobookshelfConnectionRepository(
        db: AudioDatabase,
        dao: AudiobookshelfDao,
        api: AudiobookshelfApi,
        credentials: AudiobookshelfCredentialStore,
        gson: Gson,
    ): AudiobookshelfConnectionRepository = DefaultAudiobookshelfConnectionRepository(
        db,
        dao,
        api,
        credentials,
        gson,
    )

    @Provides
    @Singleton
    fun provideAudiobookshelfCoverCache(
        @ApplicationContext context: Context,
        connection: AudiobookshelfConnectionRepository,
        api: AudiobookshelfApi,
    ): AudiobookshelfCoverCache = AudiobookshelfCoverCache(context, connection, api)

    @Provides
    @Singleton
    fun provideAudiobookshelfCatalogRepository(
        @ApplicationContext context: Context,
        db: AudioDatabase,
        dao: AudiobookshelfDao,
        api: AudiobookshelfApi,
        connection: AudiobookshelfConnectionRepository,
        coverCache: AudiobookshelfCoverCache,
        gson: Gson,
    ): AudiobookshelfCatalogRepository = DefaultAudiobookshelfCatalogRepository(
        context,
        db,
        dao,
        api,
        connection,
        coverCache,
        gson,
    )

    @Provides
    @Singleton
    fun provideAudiobookshelfPlaybackCoordinator(
        @ApplicationContext context: Context,
        player: AudioBookPlayer,
        catalog: AudiobookshelfCatalogRepository,
        connection: AudiobookshelfConnectionRepository,
        api: AudiobookshelfApi,
        dao: AudiobookshelfDao,
        audioFileDao: AudioFileDao,
        audiobookDao: AudiobookDao,
        gson: Gson,
        activeSessionRegistry: AudiobookshelfActiveSessionRegistry,
    ): AudiobookshelfPlaybackCoordinator = DefaultAudiobookshelfPlaybackCoordinator(
        context,
        player,
        catalog,
        connection,
        api,
        dao,
        audioFileDao,
        audiobookDao,
        gson,
        activeSessionRegistry,
    )

    @Provides
    @Singleton
    fun provideAudiobookshelfDownloadCoordinator(
        @ApplicationContext context: Context,
        db: AudioDatabase,
        dao: AudiobookshelfDao,
        player: AudioBookPlayer,
    ): AudiobookshelfDownloadCoordinator = DefaultAudiobookshelfDownloadCoordinator(context, db, dao, player)

    @Provides
    @Singleton
    fun provideAudiobookshelfUploadCoordinator(
        @ApplicationContext context: Context,
        connection: AudiobookshelfConnectionRepository,
        api: AudiobookshelfApi,
    ): AudiobookshelfUploadCoordinator = DefaultAudiobookshelfUploadCoordinator(context, connection, api)

    @Provides
    @Singleton
    fun provideAudiobookshelfProgressSynchronizer(
        audiobookDao: AudiobookDao,
        bookmarkDao: BookmarkDao,
        dao: AudiobookshelfDao,
        connection: AudiobookshelfConnectionRepository,
        api: AudiobookshelfApi,
        gson: Gson,
        activeSessionRegistry: AudiobookshelfActiveSessionRegistry,
    ): AudiobookshelfProgressSynchronizer = AudiobookshelfProgressSynchronizer(
        audiobookDao,
        bookmarkDao,
        dao,
        connection,
        api,
        gson,
        activeSessionRegistry,
    )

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
        audiobookshelfProgress: AudiobookshelfProgressSynchronizer,
    ): AudioRepository = AudioRepository(
        audioBookDao,
        audioFileDao,
        bookmarkDao,
        collectionDao,
        ebookDao,
        readingActivitySyncCoordinator,
        activityEventDao,
        listenReadDao,
        audiobookshelfProgress,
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
