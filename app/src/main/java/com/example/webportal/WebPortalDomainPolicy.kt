package com.example.webportal

import android.net.Uri
import java.net.URI
import java.util.Locale

/**
 * URL security policy for Penguin Plus+ website downloaders (IG, TiK, YT).
 * Allows unrestricted http/https navigation and redirects across websites while
 * strictly blocking unsafe URL schemes (file, content, javascript, intent, blob, data),
 * invalid/empty hosts, and routing direct media links to native downloads.
 */
object WebPortalDomainPolicy {

    data class NavigationDecision(
        val isAllowed: Boolean,
        val isDownload: Boolean = false,
        val reason: String = ""
    )

    fun extractHost(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        val parsedUri = runCatching { Uri.parse(trimmed) }.getOrNull()
        val hostFromAndroidUri = parsedUri?.host
        if (!hostFromAndroidUri.isNullOrBlank()) {
            return hostFromAndroidUri.lowercase(Locale.US).trim().trimEnd('.')
        }
        val hostFromJavaUri = runCatching { URI(trimmed).host }.getOrNull()
        if (!hostFromJavaUri.isNullOrBlank()) {
            return hostFromJavaUri.lowercase(Locale.US).trim().trimEnd('.')
        }
        return null
    }

    /**
     * Determines whether a top-level page navigation or redirect is permitted.
     * Any valid http/https URL is allowed so users can follow external links and redirects freely;
     * unsafe URL schemes and malformed/hostless URLs are blocked.
     */
    fun evaluateTopLevelNavigation(
        portal: WebPortalConfig,
        destinationUrl: String?
    ): NavigationDecision {
        if (destinationUrl.isNullOrBlank()) {
            return NavigationDecision(false, reason = "Empty navigation URL")
        }
        val trimmed = destinationUrl.trim()
        val scheme = runCatching { Uri.parse(trimmed).scheme?.lowercase(Locale.US) }.getOrNull().orEmpty()

        if (scheme != "https" && scheme != "http") {
            return NavigationDecision(
                isAllowed = false,
                reason = "Blocked unsafe scheme ($scheme). Only http and https web navigation is allowed."
            )
        }

        val host = extractHost(trimmed)
        if (host.isNullOrBlank()) {
            return NavigationDecision(false, reason = "Unable to determine host from URL: $trimmed")
        }

        // Route direct downloadable media/document links directly to native download manager
        if (isDownloadResourceUrl(trimmed)) {
            return NavigationDecision(
                isAllowed = false,
                isDownload = true,
                reason = "Direct download stream link detected"
            )
        }

        return NavigationDecision(
            isAllowed = true,
            reason = "Web navigation permitted"
        )
    }

    /**
     * Evaluates whether a subresource (CSS, script, font, image, API, CAPTCHA, or media chunk)
     * requested by the web page is safe and allowed to load.
     */
    fun evaluateSubresource(
        portal: WebPortalConfig,
        resourceUri: Uri?
    ): Boolean {
        if (resourceUri == null) return false
        val scheme = resourceUri.scheme?.lowercase(Locale.US).orEmpty()

        // Data URIs (inline images, fonts) and HTTP/HTTPS resources are allowed for page rendering
        if (scheme == "data") return true
        if (scheme != "https" && scheme != "http") return false

        return true
    }

    /**
     * Validates whether a download URL triggered via setDownloadListener or link action
     * is acceptable for native transfer.
     */
    fun evaluateDownloadTarget(
        portal: WebPortalConfig,
        downloadUrl: String?
    ): NavigationDecision {
        if (downloadUrl.isNullOrBlank()) {
            return NavigationDecision(false, reason = "Download target URL is empty")
        }
        val trimmed = downloadUrl.trim()
        val scheme = runCatching { Uri.parse(trimmed).scheme?.lowercase(Locale.US) }.getOrNull().orEmpty()

        if (scheme != "https" && scheme != "http") {
            if (scheme == "blob") {
                return NavigationDecision(
                    isAllowed = false,
                    reason = "Blob URL downloads are not supported by the external website."
                )
            }
            return NavigationDecision(
                isAllowed = false,
                reason = "Blocked unsupported download protocol: $scheme"
            )
        }

        val host = extractHost(trimmed)
        if (host.isNullOrBlank()) {
            return NavigationDecision(false, reason = "Invalid download host in $trimmed")
        }

        return NavigationDecision(true, isDownload = true, reason = "Download target approved")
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
