package com.krossreg.frostbooksplayer.ui.walkthrough

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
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
        super.onCreate(savedInstanceState)
        
        // Enforce Light Mode for the walkthrough
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)

        setContentView(R.layout.activity_walkthrough)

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

    fun navigateToThirdStep() {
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
