package com.krossreg.frostbooksplayer.audiobookshelf.auth

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.audiobookshelf.sync.AudiobookshelfSyncScheduler
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.krossreg.frostbooksplayer.R

@AndroidEntryPoint
class AudiobookshelfAuthActivity : AppCompatActivity() {
    @Inject lateinit var connection: AudiobookshelfConnectionRepository
    @Inject lateinit var gson: Gson

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A configuration change re-creates the activity with the original intent.
        // Re-running begin() would overwrite the pending PKCE verifier (guaranteed
        // state mismatch) and re-fire the browser; re-running complete() would toast
        // a spurious "no sign-in pending". The flow is driven exactly once, from
        // either a fresh create or onNewIntent.
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        val callback = intent.data
        if (callback?.scheme == "frostbooks") complete(callback)
        else begin(
            intent.getStringExtra(EXTRA_SERVER_URL).orEmpty(),
            intent.getStringExtra(EXTRA_CUSTOM_HEADERS),
        )
    }

    private fun begin(serverUrl: String, customHeadersJson: String?) {
        lifecycleScope.launch {
            val headers = runCatching<Map<String, String>> {
                gson.fromJson(
                    customHeadersJson ?: "{}",
                    object : TypeToken<Map<String, String>>() {}.type,
                )
            }.getOrDefault(emptyMap())
            runCatching { connection.beginOpenId(serverUrl, headers) }
                .onSuccess { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it.authorizationUrl))) }
                .onFailure { fail(it.message ?: "Could not start OpenID sign-in") }
        }
    }

    private fun complete(callback: Uri) {
        lifecycleScope.launch {
            runCatching { connection.completePendingOpenId(callback) }
                .onSuccess {
                    AudiobookshelfSyncScheduler.schedule(applicationContext)
                    AudiobookshelfSyncScheduler.syncNow(applicationContext, replace = true)
                    Toast.makeText(this@AudiobookshelfAuthActivity, R.string.msg_audiobookshelf_connected, Toast.LENGTH_SHORT).show()
                    startActivity(
                        Intent(this@AudiobookshelfAuthActivity, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                    finish()
                }
                .onFailure { fail(it.message ?: "OpenID sign-in failed") }
        }
    }

    private fun fail(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_CUSTOM_HEADERS = "custom_headers"
    }
}
