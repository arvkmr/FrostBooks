package com.krossreg.frostbooksplayer

import android.app.Application
import com.krossreg.frostbooksplayer.core.CoverArtBackfill
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class KrossBooksApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Eagerly open the Room database so the first Flow query doesn't pay the
        // ~100-300ms cost of file-open + WAL recovery. This overlaps DB setup with
        // process creation and Activity initialization.
        val database = AudioDatabase.getDatabase(this)
        database.openHelper.readableDatabase
        CoverArtBackfill.start(this, database)
        PremiumEntitlementManager.get(this).refresh()
    }
}
