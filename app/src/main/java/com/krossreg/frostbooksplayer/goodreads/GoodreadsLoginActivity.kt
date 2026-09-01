package com.krossreg.frostbooksplayer.goodreads

import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.activity.enableEdgeToEdge
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.ui.applySystemBarPadding
import com.krossreg.frostbooksplayer.ui.theme.AppThemeMode

/** Shows Goodreads' own sign-in page; FrostBooks never sees the submitted password. */
class GoodreadsLoginActivity : AppCompatActivity() {
    private var completed = false
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        val preference = getSharedPreferences(
            getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE
        ).getString("app_theme", AppThemeMode.AUTOMATIC_PREFERENCE)
        AppCompatDelegate.setDefaultNightMode(AppThemeMode.nightMode(preference))
        super.onCreate(savedInstanceState)
        CookieManager.getInstance().setAcceptCookie(true)
        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    if (completed || !GoodreadsLoginPage.isGoodreadsPage(url)) return
                    // Goodreads issues anonymous session cookies before a user signs in.
                    // Only its authenticated navigation proves that the sign-in flow finished.
                    view.evaluateJavascript(GoodreadsLoginPage.AUTHENTICATED_NAVIGATION_CHECK) { result ->
                        if (!completed && result == "true") completeConnection()
                    }
                }
            }
            loadUrl("${GoodreadsSession.BASE_URL}/user/sign_in")
            applySystemBarPadding()
        }
        setContentView(webView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun completeConnection() {
        completed = true
        CookieManager.getInstance().flush()
        setResult(RESULT_OK)
        finish()
    }
}

/** Keep login completion tied to an authenticated Goodreads page, never merely a cookie. */
internal object GoodreadsLoginPage {
    fun isGoodreadsPage(url: String): Boolean = runCatching {
        val host = java.net.URI(url).host?.lowercase().orEmpty()
        host == "goodreads.com" || host.endsWith(".goodreads.com")
    }.getOrDefault(false)

    // Goodreads has used both the legacy nav and the newer siteHeader variants.
    // The selectors intentionally identify account navigation, not a generic session cookie.
    const val AUTHENTICATED_NAVIGATION_CHECK = """
        (function() {
          return !!document.querySelector(
            'a[href*="/user/show/"], a[href*="/user/edit"], a[href*="/review/list/"], ' +
            '.siteHeader__personal, .siteHeader__personalNav, #nav_profile, .dropdown__profileMenu'
          );
        })();
    """
}
