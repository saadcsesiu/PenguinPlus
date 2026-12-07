package com.example.downloader

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure parser for Instagram public SSR embed payloads (/embed/captioned/, /{user}/embed/)
 * and public Highlights JSON payloads when exposed without login.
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

    data class ParsedInstagramProfile(
        val username: String,
        val fullName: String?,
        val ownerId: String?,
        val profilePicUrl: String?,
        val hasPublicStory: Boolean = false,
        val followersCount: Long? = null,
        val postsCount: Long? = null,
        val isPrivate: Boolean = false,
        val pageStatus: PageStatus = PageStatus.AVAILABLE
    )

    data class ParsedHighlightSummary(
        val id: String,
        val title: String,
        val coverUrl: String?
    )

    data class ParsedHighlightMediaItem(
        val id: String,
        val highlightId: String,
        val title: String,
        val mediaUrl: String,
        val mimeType: String,
        val thumbnailUrl: String?,
        val takenAtSeconds: Long?,
        val durationSeconds: Int?
    )

    fun parseEmbedPostHtml(
        html: String,
        preferImage: Boolean = false
    ): ParsedInstagramPost {
        val status = detectPageStatus(html)
        if (status == PageStatus.UNAVAILABLE) {
            return ParsedInstagramPost(
                title = null,
                thumbnailUrl = null,
                ownerUsername = null,
                items = emptyList(),
                pageStatus = PageStatus.UNAVAILABLE,
                statusMessage = "This Instagram post or Reel is unavailable or has been removed."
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

        fun addCandidate(rawUrl: String?, mime: String, title: String? = null) {
            val cleaned = cleanUrl(rawUrl)
            if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
                if (!isStaticJunkUrl(cleaned) && seenUrls.add(cleaned)) {
                    candidates.add(HttpMediaHelper.HttpStreamCandidate(cleaned, mime, title))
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
                        for (i in 0 until sidecarEdges.length()) {
                            val node = sidecarEdges.optJSONObject(i)?.optJSONObject("node") ?: continue
                            val childIsVideo = node.optBoolean("is_video", false)
                            val childVideoUrl = node.optString("video_url").takeIf { it.startsWith("http") }
                            val childImageUrl = extractBestDisplayUrl(node)
                            if (childIsVideo && childVideoUrl != null && !preferImage) {
                                addCandidate(childVideoUrl, "video/mp4", resolvedTitle)
                            } else if (childImageUrl != null) {
                                addCandidate(childImageUrl, "image/jpeg", resolvedTitle)
                            } else if (childVideoUrl != null) {
                                addCandidate(childVideoUrl, "video/mp4", resolvedTitle)
                            }
                        }
                    } else {
                        val isVideo = gqlMedia.optBoolean("is_video", false) ||
                            gqlMedia.optString("__typename").equals("GraphVideo", ignoreCase = true)
                        val videoUrl = extractHighestUrlFromVersions(gqlMedia.optJSONArray("video_versions"))
                            ?: extractHighestUrlFromVersions(gqlMedia.optJSONArray("video_resources"))
                            ?: gqlMedia.optString("video_url").takeIf { it.startsWith("http") }
                            ?: gqlMedia.optString("playback_url").takeIf { it.startsWith("http") }
                        if ((isVideo || !preferImage) && videoUrl != null && !preferImage) {
                            addCandidate(videoUrl, "video/mp4", resolvedTitle)
                        }
                        if (preferImage || (!isVideo && candidates.isEmpty())) {
                            bestDisplay?.let { addCandidate(it, "image/jpeg", resolvedTitle) }
                        }
                        if (preferImage && candidates.isEmpty() && videoUrl != null) {
                            addCandidate(videoUrl, "video/mp4", resolvedTitle)
                        }
                    }
                }

                // Fallback to flat context fields if gql_data wasn't populated
                if (candidates.isEmpty() && ctx != null) {
                    val ctxVideo = ctx.optString("video_url").takeIf { it.startsWith("http") }
                    val ctxThumb = ctx.optString("thumbnail_src").takeIf { it.startsWith("http") }
                    if (resolvedThumb == null) resolvedThumb = ctxThumb
                    if (!preferImage && ctxVideo != null) {
                        addCandidate(ctxVideo, "video/mp4", resolvedTitle)
                    }
                    if (ctxThumb != null && preferImage) {
                        addCandidate(ctxThumb, "image/jpeg", resolvedTitle)
                    }
                }
            }
        }

        // 2. Parse SSR HTML / embedded JSON scripts (video_versions, escaped video_url, playable_url, og:video, DASH)
        if (candidates.isEmpty()) {
            if (!preferImage) {
                extractBestVideoVersionsFromText(html).forEach { videoUrl ->
                    addCandidate(videoUrl, "video/mp4", resolvedTitle)
                }
                DIRECT_VIDEO_HTML_PATTERNS.forEach { regex ->
                    regex.findAll(html).forEach { match ->
                        addCandidate(match.groupValues.getOrNull(1), "video/mp4", resolvedTitle)
                    }
                }
                if (candidates.isEmpty()) {
                    extractDashManifestVideoUrlFromHtml(html)?.let { dashUrl ->
                        addCandidate(dashUrl, "video/mp4", resolvedTitle)
                    }
                }
                // Only fall back to image patterns if no video stream was found in video mode
                if (candidates.isEmpty()) {
                    DIRECT_IMAGE_HTML_PATTERNS.forEach { regex ->
                        regex.findAll(html).forEach { match ->
                            val candidate = match.groupValues.getOrNull(1)
                            if (resolvedThumb == null) resolvedThumb = cleanUrl(candidate)
                            addCandidate(candidate, "image/jpeg", resolvedTitle)
                        }
                    }
                }
            } else {
                DIRECT_IMAGE_HTML_PATTERNS.forEach { regex ->
                    regex.findAll(html).forEach { match ->
                        val candidate = match.groupValues.getOrNull(1)
                        if (resolvedThumb == null) resolvedThumb = cleanUrl(candidate)
                        addCandidate(candidate, "image/jpeg", resolvedTitle)
                    }
                }
                if (candidates.isEmpty()) {
                    DIRECT_VIDEO_HTML_PATTERNS.forEach { regex ->
                        regex.findAll(html).forEach { match ->
                            addCandidate(match.groupValues.getOrNull(1), "video/mp4", resolvedTitle)
                        }
                    }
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
                    "Instagram returned a login gate or restricted this post. Only publicly accessible posts and Reels can be downloaded."
                PageStatus.PRIVATE_ACCOUNT ->
                    "This Instagram account is private."
                PageStatus.UNAVAILABLE ->
                    "This Instagram post or Reel is unavailable or has been deleted."
                PageStatus.AVAILABLE -> null
            }
        )
    }

    fun parsePublicPostGraphqlJson(
        jsonBody: String,
        preferImage: Boolean = false
    ): ParsedInstagramPost {
        if (jsonBody.isBlank()) {
            return ParsedInstagramPost(null, null, null, emptyList(), PageStatus.AVAILABLE)
        }
        return runCatching {
            val root = JSONObject(jsonBody)
            val dataObj = root.optJSONObject("data")
            val webInfoItem = dataObj
                ?.optJSONObject("xdt_api__v1__media__shortcode__web_info")
                ?.optJSONArray("items")
                ?.optJSONObject(0)
            val mediaObj = webInfoItem
                ?: dataObj?.optJSONObject("xdt_shortcode_media")
                ?: dataObj?.optJSONObject("shortcode_media")
                ?: root.optJSONObject("graphql")?.optJSONObject("shortcode_media")
                ?: root.optJSONArray("items")?.optJSONObject(0)

            val requireLogin = root.optBoolean("require_login", false) ||
                (mediaObj == null && root.optString("message").contains("login", ignoreCase = true))
            if (requireLogin && mediaObj == null) {
                return ParsedInstagramPost(
                    title = null,
                    thumbnailUrl = null,
                    ownerUsername = null,
                    items = emptyList(),
                    pageStatus = PageStatus.LOGIN_REQUIRED,
                    statusMessage = "Instagram requires sign-in (require_login) to access this media."
                )
            }

            if (mediaObj == null) {
                val rawMsg = root.optString("message").lowercase()
                val explicitlyMissing = rawMsg.contains("not found") ||
                    rawMsg.contains("unavailable") ||
                    rawMsg.contains("deleted") ||
                    (dataObj != null && (
                        (dataObj.has("xdt_shortcode_media") && dataObj.isNull("xdt_shortcode_media")) ||
                            (dataObj.has("shortcode_media") && dataObj.isNull("shortcode_media"))
                        ))
                return ParsedInstagramPost(
                    title = null,
                    thumbnailUrl = null,
                    ownerUsername = null,
                    items = emptyList(),
                    pageStatus = if (explicitlyMissing) PageStatus.UNAVAILABLE else PageStatus.AVAILABLE,
                    statusMessage = if (explicitlyMissing) {
                        "This Instagram post or Reel is unavailable or has been removed."
                    } else {
                        "Instagram returned an unrecognized public metadata payload; video stream not exposed."
                    }
                )
            }

            val ownerObj = mediaObj.optJSONObject("owner") ?: mediaObj.optJSONObject("user")
            val isPrivate = ownerObj?.optBoolean("is_private", false) == true
            if (isPrivate) {
                return ParsedInstagramPost(
                    title = null,
                    thumbnailUrl = null,
                    ownerUsername = ownerObj?.optString("username")?.takeIf { it.isNotBlank() },
                    items = emptyList(),
                    pageStatus = PageStatus.PRIVATE_ACCOUNT,
                    statusMessage = "This Instagram account is private."
                )
            }

            val username = ownerObj?.optString("username")?.trim()?.takeIf { it.isNotBlank() }
            val captionText = mediaObj.optJSONObject("caption")?.optString("text")?.trim()?.takeIf { it.isNotBlank() }
                ?: mediaObj.optJSONObject("edge_media_to_caption")
                    ?.optJSONArray("edges")
                    ?.optJSONObject(0)
                    ?.optJSONObject("node")
                    ?.optString("text")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            val title = when {
                username != null && captionText != null -> "@$username - ${captionText.lineSequence().firstOrNull()?.take(72).orEmpty()}"
                captionText != null -> captionText.lineSequence().firstOrNull()?.take(72)
                username != null -> "Instagram by @$username"
                else -> null
            }

            val thumb = extractHighestUrlFromVersions(
                mediaObj.optJSONObject("image_versions2")?.optJSONArray("candidates")
            )?.let(::cleanUrl) ?: extractBestDisplayUrl(mediaObj)?.let(::cleanUrl)

            val candidates = mutableListOf<HttpMediaHelper.HttpStreamCandidate>()
            val seen = linkedSetOf<String>()
            fun addCand(rawUrl: String?, mime: String) {
                val cleaned = cleanUrl(rawUrl)
                if ((cleaned.startsWith("http://") || cleaned.startsWith("https://")) &&
                    !isStaticJunkUrl(cleaned) &&
                    seen.add(cleaned)
                ) {
                    candidates.add(HttpMediaHelper.HttpStreamCandidate(cleaned, mime, title))
                }
            }

            val sidecarEdges = mediaObj.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
            if (sidecarEdges != null && sidecarEdges.length() > 0) {
                for (i in 0 until sidecarEdges.length()) {
                    val node = sidecarEdges.optJSONObject(i)?.optJSONObject("node") ?: continue
                    val vUrl = extractHighestUrlFromVersions(node.optJSONArray("video_versions"))
                        ?: node.optString("video_url").takeIf { it.startsWith("http") }
                    val imgUrl = extractBestDisplayUrl(node)
                    if (!preferImage && vUrl != null) {
                        addCand(vUrl, "video/mp4")
                    } else if (imgUrl != null) {
                        addCand(imgUrl, "image/jpeg")
                    } else if (vUrl != null) {
                        addCand(vUrl, "video/mp4")
                    }
                }
            } else {
                val videoUrl = extractHighestUrlFromVersions(mediaObj.optJSONArray("video_versions"))
                    ?: extractHighestUrlFromVersions(mediaObj.optJSONArray("video_resources"))
                    ?: mediaObj.optString("video_url").takeIf { it.startsWith("http") }
                    ?: mediaObj.optString("playback_url").takeIf { it.startsWith("http") }
                if (!preferImage && videoUrl != null) {
                    addCand(videoUrl, "video/mp4")
                } else if (preferImage && thumb != null) {
                    addCand(thumb, "image/jpeg")
                }
            }

            ParsedInstagramPost(
                title = title,
                thumbnailUrl = thumb,
                ownerUsername = username,
                items = candidates,
                pageStatus = PageStatus.AVAILABLE
            )
        }.getOrElse {
            ParsedInstagramPost(null, null, null, emptyList(), PageStatus.AVAILABLE)
        }
    }

    fun parseProfileEmbedHtml(html: String, requestedUsername: String): ParsedInstagramProfile? {
        if (html.isBlank()) return null
        val contextJsonRaw = extractJsonStringValue(html, "contextJSON")
        if (!contextJsonRaw.isNullOrBlank()) {
            val parsed = runCatching {
                val root = JSONObject(contextJsonRaw)
                val ctx = root.optJSONObject("context") ?: root
                val username = ctx.optString("username").trim().ifBlank { requestedUsername }
                val fullName = ctx.optString("full_name").trim().takeIf { it.isNotBlank() }
                val ownerId = ctx.optString("owner_id").trim().takeIf { it.isNotBlank() && it != "0" }
                val profilePic = ctx.optString("profile_pic_url_hd").takeIf { it.startsWith("http") }
                    ?: ctx.optString("profile_pic_url").takeIf { it.startsWith("http") }
                val hasPublicStory = ctx.optBoolean("has_public_story", false)
                val followersCount = ctx.optLong("followers_count", -1L).takeIf { it >= 0L }
                val postsCount = ctx.optLong("posts_count", -1L).takeIf { it >= 0L }
                val isPrivate = ctx.optBoolean("is_private", false)
                ParsedInstagramProfile(
                    username = username,
                    fullName = fullName,
                    ownerId = ownerId,
                    profilePicUrl = cleanUrl(profilePic).takeIf { it.startsWith("http") },
                    hasPublicStory = hasPublicStory,
                    followersCount = followersCount,
                    postsCount = postsCount,
                    isPrivate = isPrivate,
                    pageStatus = if (isPrivate) PageStatus.PRIVATE_ACCOUNT else PageStatus.AVAILABLE
                )
            }.getOrNull()
            if (parsed != null) return parsed
        }

        // Fallback regex parse for profile_pic_url in HTML
        val pic = Regex(""""profile_pic_url(?:_hd)?"\s*:\s*\\?"(https?:[^"\\]+)\\?"""")
            .find(html)?.groupValues?.getOrNull(1)?.let(::cleanUrl)
        val ownerId = Regex(""""owner_id"\s*:\s*\\?"?([0-9]+)\\?"?""")
            .find(html)?.groupValues?.getOrNull(1)
        val fullName = Regex(""""full_name"\s*:\s*\\?"([^"\\]+)\\?"""")
            .find(html)?.groupValues?.getOrNull(1)
        return if (pic != null || ownerId != null) {
            ParsedInstagramProfile(
                username = requestedUsername,
                fullName = fullName,
                ownerId = ownerId,
                profilePicUrl = pic
            )
        } else {
            null
        }
    }

    fun parseHighlightsTrayJson(jsonBody: String): Pair<List<ParsedHighlightSummary>, Boolean> {
        if (jsonBody.isBlank()) return emptyList<ParsedHighlightSummary>() to false
        return runCatching {
            val root = JSONObject(jsonBody)
            val requireLogin = root.optBoolean("require_login", false) ||
                root.optString("message").contains("login", ignoreCase = true)
            if (requireLogin) {
                return emptyList<ParsedHighlightSummary>() to true
            }

            val summaries = mutableListOf<ParsedHighlightSummary>()

            // GraphQL edge_highlight_reels format
            val edges = root.optJSONObject("data")
                ?.optJSONObject("user")
                ?.optJSONObject("edge_highlight_reels")
                ?.optJSONArray("edges")
            if (edges != null) {
                for (i in 0 until edges.length()) {
                    val node = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
                    val id = node.optString("id").trim()
                    if (id.isBlank()) continue
                    val title = node.optString("title").trim().ifBlank { "Highlight #${i + 1}" }
                    val cover = node.optJSONObject("cover_media")
                        ?.optJSONObject("cropped_image_version")
                        ?.optString("url")
                        ?.takeIf { it.startsWith("http") }
                        ?: node.optJSONObject("cover_media")?.optString("thumbnail_src")?.takeIf { it.startsWith("http") }
                    summaries.add(ParsedHighlightSummary(id = id, title = title, coverUrl = cover))
                }
            }

            // REST v1 tray[] format
            val tray = root.optJSONArray("tray")
            if (tray != null) {
                for (i in 0 until tray.length()) {
                    val item = tray.optJSONObject(i) ?: continue
                    val rawId = item.optString("id").trim()
                    if (rawId.isBlank()) continue
                    val id = rawId.removePrefix("highlight:")
                    val title = item.optString("title").trim().ifBlank { "Highlight #${i + 1}" }
                    val cover = item.optJSONObject("cover_media")
                        ?.optJSONObject("cropped_image_version")
                        ?.optString("url")
                        ?.takeIf { it.startsWith("http") }
                    summaries.add(ParsedHighlightSummary(id = id, title = title, coverUrl = cover))
                }
            }

            summaries to false
        }.getOrDefault(emptyList<ParsedHighlightSummary>() to false)
    }

    fun parseHighlightReelItemsJson(jsonBody: String, fallbackTitle: String = "Highlight"): Pair<List<ParsedHighlightMediaItem>, Boolean> {
        if (jsonBody.isBlank()) return emptyList<ParsedHighlightMediaItem>() to false
        return runCatching {
            val root = JSONObject(jsonBody)
            val requireLogin = root.optBoolean("require_login", false) ||
                root.optString("message").contains("login", ignoreCase = true)
            if (requireLogin) {
                return emptyList<ParsedHighlightMediaItem>() to true
            }

            val result = mutableListOf<ParsedHighlightMediaItem>()
            val reelsMedia = root.optJSONObject("data")?.optJSONArray("reels_media")
                ?: root.optJSONArray("reels_media")

            if (reelsMedia != null) {
                for (r in 0 until reelsMedia.length()) {
                    val reel = reelsMedia.optJSONObject(r) ?: continue
                    val highlightId = reel.optString("id").removePrefix("highlight:").ifBlank { "hl_$r" }
                    val reelTitle = reel.optString("title").trim().ifBlank { fallbackTitle }
                    val items = reel.optJSONArray("items") ?: continue
                    extractReelItemsArray(items, highlightId, reelTitle, result)
                }
            }

            val reelsMap = root.optJSONObject("reels")
            if (reelsMap != null) {
                val keys = reelsMap.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val reel = reelsMap.optJSONObject(key) ?: continue
                    val highlightId = key.removePrefix("highlight:")
                    val reelTitle = reel.optString("title").trim().ifBlank { fallbackTitle }
                    val items = reel.optJSONArray("items") ?: continue
                    extractReelItemsArray(items, highlightId, reelTitle, result)
                }
            }

            result to false
        }.getOrDefault(emptyList<ParsedHighlightMediaItem>() to false)
    }

    private fun extractReelItemsArray(
        items: JSONArray,
        highlightId: String,
        reelTitle: String,
        out: MutableList<ParsedHighlightMediaItem>
    ) {
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val itemId = item.optString("id").ifBlank { "${highlightId}_$i" }
            val takenAt = item.optLong("taken_at_timestamp", item.optLong("taken_at", 0L)).takeIf { it > 0L }
            val duration = item.optDouble("video_duration", -1.0).takeIf { it > 0.0 }?.toInt()

            val videoUrl = extractHighestUrlFromVersions(item.optJSONArray("video_resources"))
                ?: extractHighestUrlFromVersions(item.optJSONArray("video_versions"))
                ?: item.optString("video_url").takeIf { it.startsWith("http") }

            val imageUrl = extractHighestUrlFromVersions(
                item.optJSONObject("image_versions2")?.optJSONArray("candidates")
            ) ?: item.optString("display_url").takeIf { it.startsWith("http") }

            val isVideo = videoUrl != null
            val mediaUrl = videoUrl ?: imageUrl ?: continue
            out.add(
                ParsedHighlightMediaItem(
                    id = itemId,
                    highlightId = highlightId,
                    title = "$reelTitle (${i + 1})",
                    mediaUrl = cleanUrl(mediaUrl),
                    mimeType = if (isVideo) "video/mp4" else "image/jpeg",
                    thumbnailUrl = imageUrl?.let(::cleanUrl),
                    takenAtSeconds = takenAt,
                    durationSeconds = duration
                )
            )
        }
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
            // Scan string literal until unescaped closing quote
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
            lowerHtml.contains("\"video_versions\"") ||
            lowerHtml.contains("\\\"video_versions\\\"") ||
            lowerHtml.contains("\"playable_url") ||
            lowerHtml.contains("\"playback_url") ||
            lowerHtml.contains("og:video") ||
            lowerHtml.contains("<video")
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

    private fun extractBestVideoVersionsFromText(html: String): List<String> {
        val out = linkedSetOf<String>()
        VIDEO_VERSIONS_REGEX_LIST.forEach { blockRegex ->
            blockRegex.findAll(html).forEach { blockMatch ->
                val rawArray = blockMatch.groupValues.getOrNull(1).orEmpty()
                if (rawArray.isNotBlank()) {
                    val normalizedArray = if (rawArray.contains("\\\"")) {
                        rawArray.replace("\\\"", "\"")
                    } else {
                        rawArray
                    }
                    val parsedBest = runCatching {
                        extractHighestUrlFromVersions(JSONArray("[$normalizedArray]"))
                    }.getOrNull()
                    if (!parsedBest.isNullOrBlank()) {
                        out.add(cleanUrl(parsedBest))
                    } else {
                        JSON_ESCAPED_URL_REGEX.findAll(rawArray).forEach { urlMatch ->
                            val candidate = cleanUrl(urlMatch.groupValues.getOrNull(1))
                            if (candidate.startsWith("http")) out.add(candidate)
                        }
                    }
                }
            }
        }
        return out.toList()
    }

    private fun extractDashManifestVideoUrlFromHtml(html: String): String? {
        val manifestRaw = extractJsonStringValue(html, "video_dash_manifest")
            ?: extractJsonStringValue(html, "dash_manifest")
            ?: return null
        val unescaped = manifestRaw
            .replace("\\u003C", "<", ignoreCase = true)
            .replace("\\u003E", ">", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\/", "/")
            .replace("&amp;", "&")
        val videoSetMatch = Regex(
            """<AdaptationSet[^>]*contentType=["']video["'][^>]*>(.*?)</AdaptationSet>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(unescaped) ?: return null
        val baseUrls = Regex("""<BaseURL[^>]*>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
            .findAll(videoSetMatch.groupValues[1])
            .map { cleanUrl(it.groupValues[1]) }
            .filter { it.startsWith("http") }
            .toList()
        return baseUrls.lastOrNull()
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

    private val VIDEO_VERSIONS_REGEX_LIST = listOf(
        Regex(""""video_versions"\s*:\s*\[([^\]]+)]"""),
        Regex("""\\"video_versions\\"\s*:\s*\[([^\]]+)]""")
    )

    private val JSON_ESCAPED_URL_REGEX = Regex("""\\?"url\\?"\s*:\s*\\?"(https?:(?:[^"\\]|\\[^"])+)\\?"""")

    private val DIRECT_VIDEO_HTML_PATTERNS = listOf(
        Regex("""\\?"(?:video_url|playable_url_quality_hd|playable_url|playback_url|browser_native_hd_url|browser_native_sd_url|contentUrl)\\?"\s*:\s*\\?"(https?:(?:[^"\\]|\\[^"])+)\\?""""),
        Regex("""<video[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<source[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+property=["']og:video(?::secure_url|:url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video(?::secure_url|:url)?["']""", RegexOption.IGNORE_CASE)
    )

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
