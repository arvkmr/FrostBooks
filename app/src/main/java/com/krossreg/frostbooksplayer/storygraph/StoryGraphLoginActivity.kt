package com.krossreg.frostbooksplayer.storygraph

import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.krossreg.frostbooksplayer.R

/** Shows StoryGraph's own sign-in experience; FrostBooks never receives a password. */
class StoryGraphLoginActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // This activity is opened on top of MainActivity. Apply the same explicit user
        // choice before AppCompat creates its resources so it cannot fall back to the
        // device's light configuration while the rest of FrostBooks remains dark.
        when (getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .getString("app_theme", "system")) {
            "dark" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
            "light", "eink" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
            else -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
        super.onCreate(savedInstanceState)
        CookieManager.getInstance().setAcceptCookie(true)
        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    val hasSession = CookieManager.getInstance().getCookie(StoryGraphSession.BASE_URL)?.contains("_storygraph_session") == true
                    if (hasSession && !url.contains("/users/sign_in")) {
                        CookieManager.getInstance().flush()
                        setResult(RESULT_OK)
                        finish()
                    }
                }
            }
            loadUrl("${StoryGraphSession.BASE_URL}/users/sign_in")
        }
        setContentView(webView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
}
