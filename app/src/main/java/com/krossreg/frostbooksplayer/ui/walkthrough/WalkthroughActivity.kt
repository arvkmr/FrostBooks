package com.krossreg.frostbooksplayer.ui.walkthrough

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.activity.enableEdgeToEdge
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.R

class WalkthroughActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "walkthrough_prefs"
        private const val KEY_WALKTHROUGH_COMPLETE = "walkthrough_complete"

        fun isFirstLaunch(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            return !prefs.getBoolean(KEY_WALKTHROUGH_COMPLETE, false)
        }

        fun markWalkthroughComplete(context: Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            prefs.edit { putBoolean(KEY_WALKTHROUGH_COMPLETE, true) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        
        // Enforce light mode only for this activity. Changing the default mode
        // also mutates MainActivity and every fragment in the process, which can
        // leave the app chrome and a newly inflated fragment using different
        // palettes after the walkthrough closes.
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_NO

        // Draw edge-to-edge, then inset the content below so it doesn't sit under
        // the system bars (the app targets SDK 36, where edge-to-edge is enforced).
        setContentView(R.layout.activity_walkthrough)

        // The walkthrough always renders on a light background, so force dark
        // system-bar icons regardless of the device's day/night setting.
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        // Pad the fragment host by the system bar / cutout insets so the Skip/Next
        // controls and buttons aren't hidden behind the status and navigation bars.
        val container = findViewById<View>(R.id.walkthrough_container)
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bars.bottom
            )
            WindowInsetsCompat.CONSUMED
        }

        // Show first walkthrough fragment
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.walkthrough_container, Walkthrough1Fragment.newInstance())
                .commit()
        }
    }

    fun navigateToNextStep() {
        supportFragmentManager.beginTransaction()
            .replace(R.id.walkthrough_container, Walkthrough2Fragment.newInstance())
            .commit()
    }

    fun navigateToFinalStep() {
        supportFragmentManager.beginTransaction()
            .replace(R.id.walkthrough_container, Walkthrough3Fragment.newInstance())
            .commit()
    }

    fun finishWalkthrough() {
        // Mark walkthrough as complete
        markWalkthroughComplete(this)
        
        // Navigate to MainActivity
        val intent = Intent(this, MainActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        startActivity(intent)
        
        // Finish walkthrough activity
        finish()
    }
}
