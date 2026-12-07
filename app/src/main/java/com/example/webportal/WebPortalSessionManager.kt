package com.example.webportal

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages isolated session states, cookies, and hardened security settings for
 * each website-powered downloader portal (IG, TiK, YT).
 */
object WebPortalSessionManager {

    private val inMemoryCookieStore = ConcurrentHashMap<WebPortalConfig, MutableMap<String, String>>()

    /**
     * Configures the WebView for the specific portal, setting up multi-profile isolation
     * if supported, or applying per-portal cookie partitioning and security settings.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun configurePortalWebView(
        webView: WebView,
        portal: WebPortalConfig
    ) {
        val settings = webView.settings

        // 1. Core web app functionality required by FastDL, TikDownloader, and YTDown
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.loadsImagesAutomatically = true

        // 2. Strict Security Hardening (Prompt Section 8)
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.savePassword = false
        settings.saveFormData = false
        settings.setGeolocationEnabled(false)
        settings.setSupportMultipleWindows(false)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        // 3. User Agent: modern mobile browser header
        settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        // 4. Session Isolation (Multi-Profile API)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching {
                ProfileStore.getInstance().getOrCreateProfile(portal.profileName)
                WebViewCompat.setProfile(webView, portal.profileName)
            }
        } else {
            // Fallback for environments where MULTI_PROFILE is unavailable (e.g. Robolectric / older WebViews)
            isolateLegacyCookies(portal)
        }

        // Enable third-party cookies if needed for CDNs on the page, but confined to the isolated session
        val cookieManager = getCookieManager(webView, portal)
        cookieManager.setAcceptCookie(true)
        runCatching { cookieManager.setAcceptThirdPartyCookies(webView, true) }
    }

    fun getCookieManager(webView: WebView?, portal: WebPortalConfig): CookieManager {
        if (webView != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            val profile = runCatching {
                ProfileStore.getInstance().getProfile(portal.profileName)
            }.getOrNull()
            if (profile != null) {
                return profile.cookieManager
            }
        }
        return CookieManager.getInstance()
    }

    fun getCookiesForUrl(webView: WebView?, portal: WebPortalConfig, targetUrl: String): String? {
        val cm = getCookieManager(webView, portal)
        return runCatching { cm.getCookie(targetUrl) }.getOrNull()
    }

    private fun isolateLegacyCookies(portal: WebPortalConfig) {
        val cm = CookieManager.getInstance()
        // Record and restore only this portal's cookies
        val portalCookies = inMemoryCookieStore.getOrPut(portal) { ConcurrentHashMap() }
        portalCookies.forEach { (url, cookieStr) ->
            cm.setCookie(url, cookieStr)
        }
    }

    fun saveCookieSnapshot(portal: WebPortalConfig, url: String, cookieString: String?) {
        if (!cookieString.isNullOrBlank()) {
            val store = inMemoryCookieStore.getOrPut(portal) { ConcurrentHashMap() }
            store[url] = cookieString
        }
    }

    fun clearPortalSession(context: Context, portal: WebPortalConfig) {
        inMemoryCookieStore.remove(portal)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching {
                val profile = ProfileStore.getInstance().getProfile(portal.profileName)
                profile?.cookieManager?.removeAllCookies(null)
                profile?.webStorage?.deleteAllData()
            }
        }
    }
}
