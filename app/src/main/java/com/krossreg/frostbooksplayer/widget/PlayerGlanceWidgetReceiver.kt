package com.krossreg.frostbooksplayer.widget

import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/**
 * Broadcast receiver that binds the [PlayerGlanceWidget] to the home screen.
 * Declared in AndroidManifest with the APPWIDGET_UPDATE intent filter.
 */
class PlayerGlanceWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PlayerGlanceWidget()
}
