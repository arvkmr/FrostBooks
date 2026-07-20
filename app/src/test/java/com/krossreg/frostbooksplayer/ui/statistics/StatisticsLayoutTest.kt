package com.krossreg.frostbooksplayer.ui.statistics

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButtonToggleGroup
import com.krossreg.frostbooksplayer.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StatisticsLayoutTest {
    @Test
    fun statisticsLayoutInflatesWithAllInteractiveAndChartViews() {
        val base = ApplicationProvider.getApplicationContext<android.content.Context>()
        val themed = ContextThemeWrapper(base, R.style.AppTheme)
        val root = LayoutInflater.from(themed).inflate(R.layout.statistics_fragment, null, false)

        val group = root.findViewById<MaterialButtonToggleGroup>(R.id.statistics_period_group)

        assertEquals(R.id.stats_period_month, group.checkedButtonId)
        assertNotNull(root.findViewById<View>(R.id.statistics_time_chart))
        assertNotNull(root.findViewById<View>(R.id.statistics_heatmap))
        assertNotNull(root.findViewById<View>(R.id.statistics_streak_view))
        assertNotNull(root.findViewById<View>(R.id.statistics_reading_total))
    }
}
