package com.example.downloader.youtube.longvideo

import com.example.downloader.UrlValidationResult
import com.example.downloader.normalizeHttpUrl
import java.net.URI

internal object YouTubeLongVideoUrlParser {

    fun validateAndCanonicalize(rawUrl: String): UrlValidationResult {
        val normalized = normalizeHttpUrl(rawUrl)
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return UrlValidationResult(false, normalized, "Invalid YouTube URL format.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalized, "Please enter a valid http/https YouTube link.")
        }
        val host = uri.host?.lowercase().orEmpty()
        if (!host.endsWith("youtube.com") && !host.endsWith("youtu.be") && !host.endsWith("youtube-nocookie.com")) {
            return UrlValidationResult(false, normalized, "Not a recognized YouTube domain.")
        }

        val path = uri.path.orEmpty()
        if (CHANNEL_FEED_REGEX.containsMatchIn(path)) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalized,
                errorMessage = "Channel or feed URLs list multiple videos. Please paste a specific YouTube video link.",
                isUnsupportedReason = true
            )
        }

        val videoId = extractVideoId(uri)
        if (videoId.isNullOrBlank()) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalized,
                errorMessage = "Please paste a specific YouTube video link (watch?v=..., youtu.be/..., or /live/...)."
            )
        }

        val canonical = canonicalizeWatchUrl(uri, videoId)
        return UrlValidationResult(isValid = true, normalizedUrl = canonical)
    }

    fun extractVideoId(rawUrl: String): String? {
        val uri = runCatching { URI(normalizeHttpUrl(rawUrl)) }.getOrNull() ?: return null
        return extractVideoId(uri)
    }

    private fun extractVideoId(uri: URI): String? {
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        if (host.endsWith("youtu.be")) {
            val id = path.trim('/').substringBefore('/').trim()
            return id.takeIf { it.isNotBlank() && VALID_ID_REGEX.matches(it) }
        }
        LIVE_OR_EMBED_REGEX.find(path)?.groupValues?.getOrNull(1)?.let { id ->
            if (VALID_ID_REGEX.matches(id)) return id
        }
        val query = uri.rawQuery.orEmpty()
        QUERY_V_REGEX.find(query)?.groupValues?.getOrNull(1)?.let { id ->
            if (VALID_ID_REGEX.matches(id)) return id
        }
        return null
    }

    private fun canonicalizeWatchUrl(uri: URI, videoId: String): String {
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        val cleanedHost = if (host == "m.youtube.com") "www.youtube.com" else host
        val scheme = uri.scheme?.lowercase() ?: "https"
        if (host.endsWith("youtu.be")) {
            return "$scheme://www.youtube.com/watch?v=$videoId"
        }
        if (LIVE_OR_EMBED_REGEX.containsMatchIn(path)) {
            return "$scheme://$cleanedHost$path"
        }
        val keptParams = uri.rawQuery
            ?.split("&")
            ?.filter { param ->
                val key = param.substringBefore("=").lowercase()
                key.isNotBlank() && key !in TRACKING_PARAMS
            }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString("&")
        return buildString {
            append(scheme).append("://").append(cleanedHost).append(path.ifBlank { "/watch" })
            if (!keptParams.isNullOrBlank()) {
                append("?").append(keptParams)
            } else {
                append("?v=").append(videoId)
            }
        }
    }

    private val VALID_ID_REGEX = Regex("""^[A-Za-z0-9_-]{4,64}$""")
    private val QUERY_V_REGEX = Regex("""(?:^|&)v=([A-Za-z0-9_-]+)""")
    private val LIVE_OR_EMBED_REGEX = Regex("""^/(?:live|embed|v)/([A-Za-z0-9_-]+)(?:/.*)?$""", RegexOption.IGNORE_CASE)
    private val CHANNEL_FEED_REGEX = Regex(
        """^/(?:@[^/]+|channel/[^/]+|c/[^/]+|user/[^/]+)(?:/(?:shorts|videos|streams|playlists|featured))?/?$""",
        RegexOption.IGNORE_CASE
    )
    private val TRACKING_PARAMS = setOf("si", "feature", "pp", "ab_channel")
}
