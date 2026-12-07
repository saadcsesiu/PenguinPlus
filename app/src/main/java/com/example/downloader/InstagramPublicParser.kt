package com.example.downloader

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure parser for Instagram public SSR embed payloads (/embed/captioned/, /embed/)
 * for Instagram Photo posts and photo carousels.
 * Never fabricates media URLs or bypasses authentication.
 */
object InstagramPublicParser {

    enum class PageStatus {
        AVAILABLE,
        LOGIN_REQUIRED,
        PRIVATE_ACCOUNT,
        UNAVAILABLE
    }

    data class ParsedInstagramPost(
        val title: String?,
        val thumbnailUrl: String?,
        val ownerUsername: String?,
        val items: List<HttpMediaHelper.HttpStreamCandidate>,
        val pageStatus: PageStatus = PageStatus.AVAILABLE,
        val statusMessage: String? = null
    )

    fun parseEmbedPostHtml(
        html: String,
        preferImage: Boolean = true
    ): ParsedInstagramPost {
        val status = detectPageStatus(html)
        if (status == PageStatus.UNAVAILABLE) {
            return ParsedInstagramPost(
                title = null,
                thumbnailUrl = null,
                ownerUsername = null,
                items = emptyList(),
                pageStatus = PageStatus.UNAVAILABLE,
                statusMessage = "This Instagram post is unavailable or has been removed."
            )
        }
        if (status == PageStatus.PRIVATE_ACCOUNT) {
            return ParsedInstagramPost(
                title = null,
                thumbnailUrl = null,
                ownerUsername = null,
                items = emptyList(),
                pageStatus = PageStatus.PRIVATE_ACCOUNT,
                statusMessage = "This Instagram account is private and cannot be downloaded without authorization."
            )
        }

        val candidates = mutableListOf<HttpMediaHelper.HttpStreamCandidate>()
        val seenUrls = linkedSetOf<String>()
        var resolvedTitle: String? = null
        var resolvedThumb: String? = null
        var ownerUsername: String? = null
        var rejectedVideoOnlyPost = false

        fun addImageCandidate(rawUrl: String?, title: String? = null) {
            val cleaned = cleanUrl(rawUrl)
            if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
                if (!isStaticJunkUrl(cleaned) && seenUrls.add(cleaned)) {
                    candidates.add(HttpMediaHelper.HttpStreamCandidate(cleaned, "image/jpeg", title))
                }
            }
        }

        // 1. Parse contextJSON payload inside /embed/captioned/ SSR HTML
        val contextJsonRaw = extractJsonStringValue(html, "contextJSON")
        if (!contextJsonRaw.isNullOrBlank()) {
            runCatching {
                val root = JSONObject(contextJsonRaw)
                val gqlMedia = root.optJSONObject("gql_data")?.optJSONObject("shortcode_media")
                    ?: root.optJSONObject("shortcode_media")
                val ctx = root.optJSONObject("context")

                val ctxCaption = ctx?.optString("caption")?.trim()?.takeIf { it.isNotBlank() }
                val ctxUser = ctx?.optString("username")?.trim()?.takeIf { it.isNotBlank() }
                val gqlOwner = gqlMedia?.optJSONObject("owner")?.optString("username")?.trim()?.takeIf { it.isNotBlank() }
                ownerUsername = gqlOwner ?: ctxUser

                val gqlCaption = gqlMedia?.optJSONObject("edge_media_to_caption")
                    ?.optJSONArray("edges")
                    ?.optJSONObject(0)
                    ?.optJSONObject("node")
                    ?.optString("text")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }

                val rawCaption = (gqlCaption ?: ctxCaption)
                    ?.lineSequence()
                    ?.firstOrNull { it.isNotBlank() }
                    ?.take(72)
                resolvedTitle = when {
                    ownerUsername != null && rawCaption != null -> "@$ownerUsername - $rawCaption"
                    rawCaption != null -> rawCaption
                    ownerUsername != null -> "Instagram by @$ownerUsername"
                    else -> null
                }

                if (gqlMedia != null) {
                    val bestDisplay = extractBestDisplayUrl(gqlMedia)
                    if (bestDisplay != null) {
                        resolvedThumb = bestDisplay
                    }

                    val sidecarEdges = gqlMedia.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
                    if (sidecarEdges != null && sidecarEdges.length() > 0) {
                        var sawAnyVideoChild = false
                        for (i in 0 until sidecarEdges.length()) {
                            val node = sidecarEdges.optJSONObject(i)?.optJSONObject("node") ?: continue
                            val childIsVideo = node.optBoolean("is_video", false) ||
                                node.optString("__typename").equals("GraphVideo", ignoreCase = true)
                            if (childIsVideo) {
                                sawAnyVideoChild = true
                                continue
                            }
                            val childImageUrl = extractBestDisplayUrl(node)
                            if (childImageUrl != null) {
                                addImageCandidate(childImageUrl, resolvedTitle)
                            }
                        }
                        if (candidates.isEmpty() && sawAnyVideoChild) {
                            rejectedVideoOnlyPost = true
                        }
                    } else {
                        val isVideo = gqlMedia.optBoolean("is_video", false) ||
                            gqlMedia.optString("__typename").equals("GraphVideo", ignoreCase = true)
                        if (isVideo) {
                            rejectedVideoOnlyPost = true
                        } else {
                            bestDisplay?.let { addImageCandidate(it, resolvedTitle) }
                        }
                    }
                }

                // Fallback to flat context fields if gql_data wasn't populated and post isn't video-only
                if (!rejectedVideoOnlyPost && candidates.isEmpty() && ctx != null) {
                    val hasCtxVideo = ctx.optString("video_url").startsWith("http") ||
                        ctx.optBoolean("is_video", false)
                    if (hasCtxVideo) {
                        rejectedVideoOnlyPost = true
                    } else {
                        val ctxThumb = ctx.optString("thumbnail_src").takeIf { it.startsWith("http") }
                        if (resolvedThumb == null) resolvedThumb = ctxThumb
                        if (ctxThumb != null) {
                            addImageCandidate(ctxThumb, resolvedTitle)
                        }
                    }
                }
            }
        }

        if (rejectedVideoOnlyPost && candidates.isEmpty()) {
            return ParsedInstagramPost(
                title = resolvedTitle,
                thumbnailUrl = resolvedThumb,
                ownerUsername = ownerUsername,
                items = emptyList(),
                pageStatus = PageStatus.AVAILABLE,
                statusMessage = "Only Instagram Photo posts (/p/...) are supported. Instagram Video and Reels downloading has been removed."
            )
        }

        // 2. Parse SSR HTML photo patterns if contextJSON wasn't present
        if (candidates.isEmpty()) {
            val looksLikeVideoHtml = html.contains("\"is_video\":true", ignoreCase = true) ||
                html.contains("\\\"is_video\\\":true", ignoreCase = true) ||
                html.contains("\"__typename\":\"GraphVideo\"", ignoreCase = true) ||
                html.contains("\\\"__typename\\\":\\\"GraphVideo\\\"", ignoreCase = true) ||
                html.contains("property=\"og:video", ignoreCase = true) ||
                html.contains("property='og:video", ignoreCase = true)
            if (looksLikeVideoHtml) {
                return ParsedInstagramPost(
                    title = resolvedTitle,
                    thumbnailUrl = resolvedThumb,
                    ownerUsername = ownerUsername,
                    items = emptyList(),
                    pageStatus = PageStatus.AVAILABLE,
                    statusMessage = "Only Instagram Photo posts (/p/...) are supported. Instagram Video and Reels downloading has been removed."
                )
            }

            DIRECT_IMAGE_HTML_PATTERNS.forEach { regex ->
                regex.findAll(html).forEach { match ->
                    val candidate = match.groupValues.getOrNull(1)
                    if (resolvedThumb == null) resolvedThumb = cleanUrl(candidate)
                    addImageCandidate(candidate, resolvedTitle)
                }
            }
        }

        if (resolvedTitle.isNullOrBlank()) {
            val captionDiv = CAPTION_TEXT_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?.replace(Regex("<[^>]+>"), " ")
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.takeIf { it.isNotBlank() && !it.startsWith("View this post on Instagram", ignoreCase = true) }
            val usernameHtml = EMBED_USERNAME_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
            if (ownerUsername == null && !usernameHtml.isNullOrBlank()) ownerUsername = usernameHtml
            val ogTitle = extractMetaTag(html, "og:title")
                ?.takeIf { !it.equals("Instagram", ignoreCase = true) }
            resolvedTitle = when {
                ownerUsername != null && captionDiv != null -> "@$ownerUsername - ${captionDiv.take(64)}"
                captionDiv != null -> captionDiv.take(72)
                ogTitle != null -> ogTitle
                ownerUsername != null -> "Instagram by @$ownerUsername"
                else -> null
            }
        }
        if (resolvedThumb.isNullOrBlank()) {
            resolvedThumb = extractMetaTag(html, "og:image")
        }

        val finalStatus = when {
            candidates.isNotEmpty() -> PageStatus.AVAILABLE
            status == PageStatus.LOGIN_REQUIRED -> PageStatus.LOGIN_REQUIRED
            else -> PageStatus.LOGIN_REQUIRED.takeIf { looksLikeSplashOrLoginHtml(html) } ?: PageStatus.AVAILABLE
        }

        return ParsedInstagramPost(
            title = resolvedTitle,
            thumbnailUrl = resolvedThumb,
            ownerUsername = ownerUsername,
            items = candidates,
            pageStatus = finalStatus,
            statusMessage = when (finalStatus) {
                PageStatus.LOGIN_REQUIRED ->
                    "Instagram returned a login gate or restricted this post. Only publicly accessible photo posts can be downloaded."
                PageStatus.PRIVATE_ACCOUNT ->
                    "This Instagram account is private."
                PageStatus.UNAVAILABLE ->
                    "This Instagram post is unavailable or has been deleted."
                PageStatus.AVAILABLE -> null
            }
        )
    }

    private fun extractHighestUrlFromVersions(array: JSONArray?): String? {
        if (array == null || array.length() == 0) return null
        var bestUrl: String? = null
        var bestPixels = -1L
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val url = obj.optString("src").takeIf { it.startsWith("http") }
                ?: obj.optString("url").takeIf { it.startsWith("http") }
                ?: continue
            val w = obj.optLong("config_width", obj.optLong("width", 0L))
            val h = obj.optLong("config_height", obj.optLong("height", 0L))
            val pixels = w * h
            if (bestUrl == null || pixels > bestPixels) {
                bestUrl = url
                bestPixels = pixels
            }
        }
        return bestUrl
    }

    private fun extractBestDisplayUrl(node: JSONObject): String? {
        val fromResources = extractHighestUrlFromVersions(node.optJSONArray("display_resources"))
        if (fromResources != null) return fromResources
        return node.optString("display_url").takeIf { it.startsWith("http") }
    }

    internal fun extractJsonStringValue(text: String, key: String): String? {
        val marker = "\"$key\""
        var searchFrom = 0
        while (searchFrom < text.length) {
            val keyIdx = text.indexOf(marker, searchFrom)
            if (keyIdx == -1) return null
            var pos = keyIdx + marker.length
            while (pos < text.length && text[pos].isWhitespace()) pos++
            if (pos >= text.length || text[pos] != ':') {
                searchFrom = keyIdx + marker.length
                continue
            }
            pos++
            while (pos < text.length && text[pos].isWhitespace()) pos++
            if (pos >= text.length || text[pos] != '"') {
                searchFrom = pos
                continue
            }
            val literalStart = pos
            pos++
            var escaped = false
            while (pos < text.length) {
                val ch = text[pos]
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    val rawJsonLiteral = text.substring(literalStart, pos + 1)
                    return runCatching {
                        JSONObject("{\"v\":$rawJsonLiteral}").getString("v")
                    }.getOrNull()
                }
                pos++
            }
            return null
        }
        return null
    }

    internal fun detectPageStatus(html: String): PageStatus {
        val lower = html.lowercase()
        val hasMedia = hasMediaPayloadMarkers(lower)
        if (!hasMedia && (
                lower.contains("the link to this photo or video may be broken") ||
                    lower.contains("sorry, this page isn't available") ||
                    lower.contains("post isn't available") ||
                    lower.contains("page not found")
                )
        ) {
            return PageStatus.UNAVAILABLE
        }
        if (!hasMedia && (
                lower.contains("this account is private") ||
                    lower.contains("\"is_private\":true") ||
                    lower.contains("\\\"is_private\\\":true")
                )
        ) {
            return PageStatus.PRIVATE_ACCOUNT
        }
        if (looksLikeSplashOrLoginHtml(html)) {
            return PageStatus.LOGIN_REQUIRED
        }
        return PageStatus.AVAILABLE
    }

    private fun hasMediaPayloadMarkers(lowerHtml: String): Boolean {
        return lowerHtml.contains("shortcode_media") ||
            lowerHtml.contains("embeddedmediaimage") ||
            lowerHtml.contains("xdt_shortcode_media") ||
            lowerHtml.contains("xdt_api__v1__media__shortcode__web_info") ||
            lowerHtml.contains("\"display_url\"")
    }

    private fun looksLikeSplashOrLoginHtml(html: String): Boolean {
        val lower = html.lowercase()
        if (hasMediaPayloadMarkers(lower)) return false
        return lower.contains("id=\"splash-screen\"") ||
            lower.contains("loginform") ||
            lower.contains("loginandsignuppage") ||
            lower.contains("log in to continue") ||
            lower.contains("\"require_login\":true")
    }

    private fun extractMetaTag(html: String, property: String): String? {
        val p1 = Regex("""<meta[^>]+property=["']${Regex.escape(property)}["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val p2 = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']${Regex.escape(property)}["']""", RegexOption.IGNORE_CASE)
        return (p1.find(html) ?: p2.find(html))?.groupValues?.getOrNull(1)
            ?.replace("&amp;", "&")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    private fun cleanUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return ""
        return rawUrl
            .replace("""\\/""", "/")
            .replace("""\/""", "/")
            .replace("""\\u002F""", "/", ignoreCase = true)
            .replace("""\u002F""", "/", ignoreCase = true)
            .replace("""\\u0026""", "&", ignoreCase = true)
            .replace("""\u0026""", "&", ignoreCase = true)
            .replace("""\\u003D""", "=", ignoreCase = true)
            .replace("""\u003D""", "=", ignoreCase = true)
            .replace("""\\u0025""", "%", ignoreCase = true)
            .replace("""\u0025""", "%", ignoreCase = true)
            .replace("&amp;", "&")
            .trim()
    }

    private fun isStaticJunkUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("static.cdninstagram.com") ||
            lower.contains("/rsrc.php") ||
            lower.contains("/images/instagram/") ||
            lower.contains("favicon") ||
            lower.endsWith(".js") ||
            lower.endsWith(".css") ||
            lower.endsWith(".svg")
    }

    private val DIRECT_IMAGE_HTML_PATTERNS = listOf(
        Regex("""<img[^>]+class=["'][^"']*EmbeddedMediaImage[^"']*["'][^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<img[^>]+src=["'](https?://[^"']+)["'][^>]+class=["'][^"']*EmbeddedMediaImage[^"']*["']""", RegexOption.IGNORE_CASE),
        Regex(""""display_url"\s*:\s*\\?"(https?:(?:[^"\\]|\\[^"])+)\\?""""),
        Regex("""<meta[^>]+property=["']og:image(?::secure_url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    )

    private val CAPTION_TEXT_REGEX = Regex(
        """<div[^>]+class=["'][^"']*Caption[^"']*["'][^>]*>(.*?)</div>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    private val EMBED_USERNAME_REGEX = Regex(
        """class=["'][^"']*UsernameText[^"']*["'][^>]*>([^<]+)<""",
        RegexOption.IGNORE_CASE
    )
}
