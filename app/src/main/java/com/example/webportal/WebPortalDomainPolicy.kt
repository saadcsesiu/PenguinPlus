package com.example.webportal

import android.net.Uri
import java.net.URI
import java.util.Locale

/**
 * Strict domain locking and URL security policy for Penguin Plus+ website downloaders.
 * Enforces per-portal domain boundaries, blocks cross-portal navigation and malicious lookalikes,
 * while permitting legitimate subresources and controlled media download transfers.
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
     * Determines whether a top-level page navigation or redirect is permitted
     * within the specified website portal.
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
                reason = "Blocked non-web scheme ($scheme). Only HTTPS web navigation is supported."
            )
        }

        val host = extractHost(trimmed)
        if (host.isNullOrBlank()) {
            return NavigationDecision(false, reason = "Unable to determine host from URL: $trimmed")
        }

        // Cross-portal leak prevention
        WebPortalConfig.entries.forEach { otherPortal ->
            if (otherPortal != portal && isHostMatchingPortal(otherPortal, host)) {
                return NavigationDecision(
                    isAllowed = false,
                    reason = "Cross-portal navigation blocked: Cannot navigate to ${otherPortal.websiteName} from ${portal.websiteName}."
                )
            }
        }

        // Check if destination host matches assigned portal domain or its strict subdomains
        if (isHostMatchingPortal(portal, host)) {
            return NavigationDecision(true, reason = "Internal ${portal.websiteName} navigation permitted")
        }

        // Detect if link is a direct media/download resource on another domain
        if (isDownloadResourceUrl(trimmed)) {
            return NavigationDecision(
                isAllowed = false,
                isDownload = true,
                reason = "External download stream link detected"
            )
        }

        return NavigationDecision(
            isAllowed = false,
            reason = "External website navigation blocked. Stays locked to ${portal.primaryDomain}."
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

        // Data URIs (inline images, fonts) and HTTPS resources are allowed for page rendering
        if (scheme == "data") return true
        if (scheme != "https" && scheme != "http") return false

        // Unsafe local resource access blocked
        if (scheme == "file" || scheme == "content") return false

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

    private fun isHostMatchingPortal(portal: WebPortalConfig, host: String): Boolean {
        if (portal.allowedHosts.contains(host)) return true
        val primary = portal.primaryDomain.lowercase(Locale.US)
        if (host == primary) return true
        // Strict subdomain match: must end with ".primaryDomain" (e.g., cdn.fastdl.app, not evilfastdl.app)
        if (host.endsWith(".$primary")) return true
        return false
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
