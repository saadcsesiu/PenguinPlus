package com.example.webportal

import androidx.compose.ui.graphics.Color

/**
 * Configuration for the three website-powered downloader portals in Penguin Plus+:
 * - IG (FastDL)
 * - TiK (TikDownloader)
 * - YT (YTDown)
 */
enum class WebPortalConfig(
    val cardId: String,
    val cardTitle: String,
    val websiteName: String,
    val subtitle: String,
    val startUrl: String,
    val primaryDomain: String,
    val allowedHosts: Set<String>,
    val brandColor: Color,
    val profileName: String
) {
    IG(
        cardId = "web_portal_ig",
        cardTitle = "IG",
        websiteName = "FastDL",
        subtitle = "FastDL Downloader",
        startUrl = "https://fastdl.app/en5IW",
        primaryDomain = "fastdl.app",
        allowedHosts = setOf("fastdl.app", "www.fastdl.app"),
        brandColor = Color(0xFFE1306C),
        profileName = "penguin_portal_ig"
    ),
    TIK(
        cardId = "web_portal_tik",
        cardTitle = "TiK",
        websiteName = "TikDownloader",
        subtitle = "TikDownloader Portal",
        startUrl = "https://tikdownloader.io/en",
        primaryDomain = "tikdownloader.io",
        allowedHosts = setOf("tikdownloader.io", "www.tikdownloader.io"),
        brandColor = Color(0xFF00B4D8),
        profileName = "penguin_portal_tik"
    ),
    YT(
        cardId = "web_portal_yt",
        cardTitle = "YT",
        websiteName = "YTDown",
        subtitle = "YTDown Portal",
        startUrl = "https://app.ytdown.to/en38/",
        primaryDomain = "app.ytdown.to",
        allowedHosts = setOf("app.ytdown.to", "ytdown.to", "www.app.ytdown.to"),
        brandColor = Color(0xFFEF4444),
        profileName = "penguin_portal_yt"
    );

    val sourceTag: String
        get() = cardTitle

    val headerTitle: String
        get() = "$cardTitle • $websiteName"
}
