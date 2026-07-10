package com.krossreg.frostbooksplayer.storygraph

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient

/** Shows StoryGraph's own sign-in experience; FrostBooks never receives a password. */
class StoryGraphLoginActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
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
