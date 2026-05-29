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
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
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
    @Singleton
    fun provideAudioRepository(
        audioBookDao: AudiobookDao,
        audioFileDao: AudioFileDao,
        bookmarkDao: BookmarkDao,
        collectionDao: CollectionDao,
        ebookDao: EbookDao
    ): AudioRepository = AudioRepository(audioBookDao, audioFileDao, bookmarkDao, collectionDao, ebookDao)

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
        audiobookDao: AudiobookDao
    ): AudioBookPlayer {
        if (!PlayerInstance.isInitialized()) {
            PlayerInstance.initialize(context, bookmarkDao, audioFileDao, audiobookDao)
        }
        return PlayerInstance.getInstance()
    }

    @Provides
    @Singleton
    fun provideTtsPlayer(@ApplicationContext context: Context): TtsPlayer {
        return PlayerInstance.getTtsPlayer()
    }
}
