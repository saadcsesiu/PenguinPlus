package com.example.webportal

import android.net.Uri
import java.util.Locale

/**
 * Navigation policy for the YouTube, TikTok, and Instagram web downloader portals.
 *
 * The starting URL identifies the service initially opened by a card, but it does not
 * restrict subsequent top-level navigation. Public HTTP(S) pages and redirects are allowed.
 * Local files, content URIs, JavaScript URLs, and other non-web schemes remain blocked.
 */
object WebPortalDomainPolicy {

    data class NavigationDecision(
        val isAllowed: Boolean,
        val isDownload: Boolean = false,
        val reason: String = ""
    )

    fun evaluateTopLevelNavigation(
        portal: WebPortalConfig,
        destinationUrl: String?
    ): NavigationDecision {
        if (destinationUrl.isNullOrBlank()) {
            return NavigationDecision(false, reason = "Empty navigation URL")
        }
        val trimmed = destinationUrl.trim()
        val scheme = runCatching {
            Uri.parse(trimmed).scheme?.lowercase(Locale.US)
        }.getOrNull().orEmpty()

        if (scheme != "https" && scheme != "http") {
            return NavigationDecision(
                isAllowed = false,
                reason = "Blocked non-web scheme ($scheme). Only HTTPS and HTTP navigation is supported."
            )
        }

        val host = extractHost(trimmed)
        if (host.isNullOrBlank()) {
            return NavigationDecision(false, reason = "Unable to determine destination host.")
        }

        // Keep direct media links routed through the app's native download handler.
        if (isDownloadResourceUrl(trimmed)) {
            return NavigationDecision(
                isAllowed = true,
                isDownload = true,
                reason = "HTTP(S) download target approved"
            )
        }

        // No assigned-domain or cross-portal restriction: external links and redirects
        // remain inside the current WebView and may navigate to any HTTP(S) website.
        return NavigationDecision(
            isAllowed = true,
            reason = "HTTP(S) navigation permitted from ${portal.websiteName}"
        )
    }

    fun extractHost(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return runCatching {
            Uri.parse(rawUrl.trim()).host?.lowercase(Locale.US)?.trim()?.trimEnd('.')
        }.getOrNull()
    }

    /**
     * Web page subresources may load from any HTTP(S) origin, while local app resources
     * remain unavailable to remote pages.
     */
    fun evaluateSubresource(
        portal: WebPortalConfig,
        resourceUri: Uri?
    ): Boolean {
        if (resourceUri == null) return false
        val scheme = resourceUri.scheme?.lowercase(Locale.US).orEmpty()
        return scheme == "data" || scheme == "https" || scheme == "http"
    }

    fun evaluateDownloadTarget(
        portal: WebPortalConfig,
        downloadUrl: String?
    ): NavigationDecision {
        if (downloadUrl.isNullOrBlank()) {
            return NavigationDecision(false, reason = "Download target URL is empty")
        }
        val trimmed = downloadUrl.trim()
        val scheme = runCatching {
            Uri.parse(trimmed).scheme?.lowercase(Locale.US)
        }.getOrNull().orEmpty()

        if (scheme != "https" && scheme != "http") {
            val message = if (scheme == "blob") {
                "Blob URL downloads are not supported by the external website."
            } else {
                "Blocked unsupported download protocol: $scheme"
            }
            return NavigationDecision(false, reason = message)
        }

        if (extractHost(trimmed).isNullOrBlank()) {
            return NavigationDecision(false, reason = "Invalid download host.")
        }
        return NavigationDecision(true, isDownload = true, reason = "HTTP(S) download target approved")
    }

    private fun isDownloadResourceUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US).substringBefore('?').substringBefore('#')
        val mediaExtensions = setOf(
            ".mp4", ".mkv", ".webm", ".mov", ".m4v", ".3gp",
            ".jpg", ".jpeg", ".png", ".webp", ".gif",
            ".mp3", ".m4a", ".aac", ".wav", ".flac", ".ogg",
            ".pdf", ".zip"
        )
        return mediaExtensions.any { lower.endsWith(it) } ||
            url.contains("download=true", ignoreCase = true) ||
            url.contains("&dl=1", ignoreCase = true) ||
            url.contains("response-content-disposition", ignoreCase = true)
    }
}
