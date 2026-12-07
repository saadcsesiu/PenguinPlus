package com.example.model

import androidx.compose.ui.graphics.Color
import com.example.ui.theme.FacebookBlue
import com.example.ui.theme.InstagramPink
import com.example.ui.theme.SiteAPurple
import com.example.ui.theme.SiteBTeal
import com.example.ui.theme.TikTokPink
import com.example.ui.theme.XBlue
import com.example.ui.theme.YouTubeRed
import java.net.URI

enum class PlatformType(
    val title: String,
    val subtitle: String,
    val brandColor: Color,
    val subCategories: List<String>,
    val placeholderUrl: String,
    val hintText: String
) {
    YOUTUBE(
        title = "YouTube",
        subtitle = "Regular Videos & Shorts",
        brandColor = YouTubeRed,
        subCategories = listOf("All Videos", "Shorts", "Audio MP3"),
        placeholderUrl = "https://youtube.com/watch?v=... or shorts/...",
        hintText = "Paste YouTube or Shorts link for magic"
    ),
    INSTAGRAM(
        title = "Instagram",
        subtitle = "Reels, Photos, Story & Highlights",
        brandColor = InstagramPink,
        subCategories = listOf("Reels", "Photos", "Story", "Highlights", "Profile Pictures"),
        placeholderUrl = "https://instagram.com/reel/... or /p/...",
        hintText = "Paste Instagram Reel, Story, or Post link"
    ),
    FACEBOOK(
        title = "Facebook",
        subtitle = "Reels & Public Videos",
        brandColor = FacebookBlue,
        subCategories = listOf("Reels", "Watch Videos", "Stories"),
        placeholderUrl = "https://facebook.com/reel/... or /watch/...",
        hintText = "Paste Facebook video or reel link"
    ),
    TIKTOK(
        title = "TikTok",
        subtitle = "HD Videos (Watermark Free)",
        brandColor = TikTokPink,
        subCategories = listOf("Videos No-Watermark", "Audio Sound"),
        placeholderUrl = "https://vm.tiktok.com/... or tiktok.com/@...",
        hintText = "Paste TikTok video link for magic"
    ),
    X(
        title = "X (Twitter)",
        subtitle = "Videos, GIFs & Multi-Media Posts",
        brandColor = XBlue,
        subCategories = listOf("Videos & GIFs", "Photos", "All Media"),
        placeholderUrl = "https://x.com/username/status/...",
        hintText = "Paste X / Twitter post link for magic"
    ),
    SITE_A(
        title = "Site A",
        subtitle = "Browser & Universal Media Downloader",
        brandColor = SiteAPurple,
        subCategories = listOf("Auto Detect", "Web Browser", "HLS / DASH", "Direct & Docs"),
        placeholderUrl = "https://example.com/video-or-page...",
        hintText = "Browse any public website or paste media / manifest URL"
    ),
    SITE_B(
        title = "Site B",
        subtitle = "Custom Script Downloader B",
        brandColor = SiteBTeal,
        subCategories = listOf("Direct Stream", "Audio Extractor", "Multi-Thread"),
        placeholderUrl = "https://site-b.example.com/stream/...",
        hintText = "Paste media link from supported Site B"
    );

    companion object {
        fun detectPlatform(url: String): PlatformType {
            val trimmed = url.trim()
            val candidateUrl = if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
            val host = runCatching { URI(candidateUrl).host?.lowercase().orEmpty() }.getOrDefault("")
            val lower = trimmed.lowercase()

            return when {
                host == "youtu.be" || host.endsWith(".youtu.be") ||
                    host.endsWith("youtube.com") || host.endsWith("youtube-nocookie.com") ||
                    lower.contains("youtu.be") || lower.contains("youtube.com") -> YOUTUBE
                host == "instagram.com" || host.endsWith(".instagram.com") ||
                    host == "instagr.am" || host.endsWith(".instagr.am") ||
                    host.endsWith("ddinstagram.com") ||
                    lower.contains("instagram.com") || lower.contains("instagr.am") -> INSTAGRAM
                host == "facebook.com" || host.endsWith(".facebook.com") ||
                    host == "fb.watch" || host.endsWith(".fb.watch") ||
                    host == "fb.com" || host.endsWith(".fb.com") ||
                    lower.contains("facebook.com") || lower.contains("fb.watch") -> FACEBOOK
                host == "tiktok.com" || host.endsWith(".tiktok.com") ||
                    lower.contains("tiktok.com") -> TIKTOK
                host == "x.com" || host.endsWith(".x.com") ||
                    host == "twitter.com" || host.endsWith(".twitter.com") ||
                    host == "t.co" || host.endsWith(".t.co") ||
                    host.endsWith("fxtwitter.com") || host.endsWith("vxtwitter.com") -> X
                lower.contains("site-a") -> SITE_A
                lower.contains("site-b") -> SITE_B
                else -> YOUTUBE
            }
        }
    }
}
