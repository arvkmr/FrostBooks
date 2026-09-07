package com.krossreg.frostbooksplayer.ui

import android.content.SharedPreferences
import android.widget.ImageView
import kotlin.math.roundToInt

/** Shared cover sizing for audiobook, collection, and ebook shelf rows. */
object ShelfCoverSize {
    const val PREFERENCE = "shelf_cover_size_percent"
    const val DEFAULT_PERCENT = 100
    const val MAX_PERCENT = 200

    fun read(preferences: SharedPreferences): Int =
        preferences.getInt(PREFERENCE, DEFAULT_PERCENT).coerceIn(DEFAULT_PERCENT, MAX_PERCENT)

    fun apply(image: ImageView, percent: Int) {
        val size = (64f * percent.coerceIn(DEFAULT_PERCENT, MAX_PERCENT) / 100f *
            image.resources.displayMetrics.density).roundToInt()
        val params = image.layoutParams
        if (params.width != size || params.height != size) {
            params.width = size
            params.height = size
            image.layoutParams = params
        }
    }
}
