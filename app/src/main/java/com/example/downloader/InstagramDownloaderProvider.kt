package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder

/**
 * Instagram Photo Downloader provider.
 *
 * Uses non-SPA SSR /embed/captioned/, /embed/, and /p/{code}/media/?size=l
 * for public Instagram photo posts and photo carousels.
 * Rejects Reels, Video posts, IGTV, Stories, Highlights, and Profiles.
 * Never bypasses login gates, private accounts, or fabricates media URLs.
 */
class InstagramDownloaderProvider(
    private val ytDlpEngine: YtDlpEngine,
    private val httpHelper: HttpMediaHelper,
    private val metadataCache: MediaMetadataCache = MediaMetadataCache()
) : MediaProvider {

    override val platform: PlatformType = PlatformType.INSTAGRAM

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        val host = extractHost(url)
        return isInstagramHost(host)
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val trimmed = url.trim()
        val normalizedRaw = unwrapRedirectTarget(normalizeHttpUrl(trimmed))
        val uri = runCatching { URI(normalizedRaw) }.getOrNull()
            ?: return UrlValidationResult(false, normalizedRaw, "Invalid Instagram URL format.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalizedRaw, "Please enter a valid http/https Instagram photo link.")
        }

        val host = uri.host?.lowercase().orEmpty()
        if (!isInstagramHost(host)) {
            return UrlValidationResult(false, normalizedRaw, "Not a recognized Instagram domain.")
        }

        val path = uri.path.orEmpty()
        if (path.isBlank() || path == "/") {
            return UrlValidationResult(false, normalizedRaw, "Please paste an Instagram Photo post link (/p/...).")
        }

        val lowerPath = path.lowercase()
        if (lowerPath.startsWith("/accounts/") || lowerPath.startsWith("/direct/") ||
            lowerPath.startsWith("/explore") || lowerPath.startsWith("/legal/")
        ) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalizedRaw,
                errorMessage = "This Instagram system page does not contain downloadable photos."
            )
        }

        if (isDisallowedVideoOrStoryPath(lowerPath)) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = canonicalizeInstagramUrl(uri),
                errorMessage = VIDEO_REMOVED_MESSAGE
            )
        }

        val canonical = canonicalizeInstagramUrl(uri)
        val isDirectCdnMedia = host.contains("cdninstagram.com") || host.contains("fbcdn.net")
        if (isDirectCdnMedia) {
            if (lowerPath.endsWith(".mp4") || lowerPath.endsWith(".webm") || lowerPath.endsWith(".m3u8")) {
                return UrlValidationResult(
                    isValid = false,
                    normalizedUrl = canonical,
                    errorMessage = VIDEO_REMOVED_MESSAGE
                )
            }
            return UrlValidationResult(isValid = true, normalizedUrl = canonical)
        }

        val hasPhotoRoute = extractShortcode(canonical) != null ||
            (lowerPath.startsWith("/share/") && !lowerPath.startsWith("/share/reel")) ||
            host.endsWith("instagr.am")

        if (!hasPhotoRoute) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = canonical,
                errorMessage = "Please paste a specific Instagram Photo post link (/p/...)."
            )
        }

        return UrlValidationResult(isValid = true, normalizedUrl = canonical)
    }

    override suspend fun fetchMetadata(url: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            return Result.failure(IllegalStateException(validation.errorMessage ?: "Invalid Instagram photo link."))
        }

        val canonicalUrl = runCatching { resolveCanonicalMediaUrl(validation.normalizedUrl) }
            .getOrElse { err ->
                if (err is CancellationException) throw err
                return Result.failure(err)
            }

        if (isCdnMediaUrl(canonicalUrl)) {
            val probe = runCatching { httpHelper.probeRemoteResource(canonicalUrl, EMBED_HEADERS) }.getOrNull()
            val mime = probe?.contentType?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
            if (probe?.contentType?.startsWith("video/", ignoreCase = true) == true) {
                return Result.failure(MediaDownloadException(DownloadFailureReason.INVALID_URL, VIDEO_REMOVED_MESSAGE))
            }
            return Result.success(
                ResolvedMediaMetadata(
                    title = "Instagram Photo",
                    platform = platform,
                    subCategory = subCategory,
                    originalUrl = canonicalUrl,
                    directStreamUrl = canonicalUrl,
                    mimeType = mime
                )
            )
        }

        return runCatching {
            val parsedPost = inspectPublicPostViaEmbed(canonicalUrl)
            if (parsedPost.items.isEmpty()) {
                throw buildPostFailure(parsedPost)
            }
            buildResolvedMetadataFromParsed(canonicalUrl, subCategory, parsedPost)
        }
    }

    override suspend fun download(
        taskId: String,
        url: String,
        subCategory: String,
        resolution: VideoResolution,
        titleHint: String?,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            throw IllegalStateException(validation.errorMessage ?: "Unsupported Instagram photo link.")
        }

        val canonicalUrl = resolveCanonicalMediaUrl(validation.normalizedUrl)

        if (isCdnMediaUrl(canonicalUrl)) {
            val mime = "image/jpeg"
            val ext = httpHelper.extensionForMime(mime)
            val baseName = sanitizeFileBase(titleHint ?: "instagram_photo")
            val artifact = httpHelper.downloadToFile(
                mediaUrl = canonicalUrl,
                destFile = File(workDir, "$baseName.$ext"),
                expectedTitle = titleHint,
                fallbackMime = mime,
                extraHeaders = EMBED_HEADERS,
                onProgress = onProgress,
                isPaused = isPaused
            )
            return MediaDownloadResult(artifacts = listOf(artifact))
        }

        var activeParsedPost = try {
            inspectPublicPostViaEmbed(canonicalUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw mapFailureException(e)
        }
        if (activeParsedPost.items.isEmpty()) {
            throw buildPostFailure(activeParsedPost)
        }

        // Respect img_index query parameter if user pasted a specific slide of a carousel
        val imgIndex = extractImgIndex(canonicalUrl)
        val orderedItems = if (imgIndex != null && imgIndex in 1..activeParsedPost.items.size) {
            listOf(activeParsedPost.items[imgIndex - 1])
        } else {
            activeParsedPost.items.take(20)
        }

        val artifacts = mutableListOf<DownloadedFileArtifact>()
        var retriedExpiredCdn = false

        var index = 0
        while (index < orderedItems.size) {
            val candidate = orderedItems[index]
            val ext = httpHelper.extensionForMime(candidate.mimeType)
            val baseName = sanitizeFileBase(titleHint ?: activeParsedPost.title ?: "instagram_photo")
            val destFile = File(workDir, "${baseName}_${index + 1}.$ext")
            try {
                val downloadedArtifact = httpHelper.downloadToFile(
                    mediaUrl = candidate.url,
                    destFile = destFile,
                    expectedTitle = if (orderedItems.size > 1) {
                        "${titleHint ?: activeParsedPost.title ?: "Instagram Photo"} #${index + 1}"
                    } else {
                        titleHint ?: activeParsedPost.title
                    },
                    fallbackMime = candidate.mimeType,
                    extraHeaders = EMBED_HEADERS,
                    onProgress = onProgress,
                    isPaused = isPaused
                )
                artifacts.add(downloadedArtifact)
                index++
            } catch (e: MediaDownloadException) {
                val isExpiredCdn = e.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED &&
                    !retriedExpiredCdn &&
                    (e.message.contains("403") || e.message.contains("401"))
                if (isExpiredCdn) {
                    retriedExpiredCdn = true
                    metadataCache.invalidateUrl(canonicalUrl)
                    activeParsedPost = inspectPublicPostViaEmbed(canonicalUrl)
                    val refreshed = activeParsedPost.items.getOrNull(index)
                    if (refreshed != null && refreshed.url != candidate.url) {
                        val retryArtifact = httpHelper.downloadToFile(
                            mediaUrl = refreshed.url,
                            destFile = destFile,
                            expectedTitle = titleHint ?: activeParsedPost.title,
                            fallbackMime = refreshed.mimeType,
                            extraHeaders = EMBED_HEADERS,
                            onProgress = onProgress,
                            isPaused = isPaused
                        )
                        artifacts.add(retryArtifact)
                        index++
                        continue
                    }
                }
                metadataCache.invalidateUrl(canonicalUrl)
                throw e
            }
        }

        return MediaDownloadResult(artifacts = artifacts)
    }

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
    }

    internal suspend fun inspectPublicPostViaEmbed(
        canonicalUrl: String
    ): InstagramPublicParser.ParsedInstagramPost {
        val targets = buildPublicInspectionTargets(canonicalUrl)
        var bestTitle: String? = null
        var bestThumb: String? = null
        var sawPublicPostPage = false
        var sawVideoOnlyMessage: String? = null
        var sawHttp400BadRequest = false
        var sawEmbedOrApiLoginGate = false
        var sawCanonicalOnlyLoginGate = false
        var sawUnavailable = false
        var sawPrivate = false
        var sawHttpServerError = false
        var lastIoError: IOException? = null

        targetLoop@ for (targetUrl in targets) {
            val isEmbedTarget = targetUrl.contains("/embed", ignoreCase = true)
            for (ua in EMBED_USER_AGENTS) {
                val resp = try {
                    httpHelper.fetchTextWithHeaders(
                        url = targetUrl,
                        userAgent = ua,
                        headers = EMBED_HEADERS
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    lastIoError = e
                    if (isOfflineNetworkError(e)) {
                        break@targetLoop
                    }
                    continue
                }

                when (resp.code) {
                    429 -> throw MediaDownloadException(
                        DownloadFailureReason.RATE_LIMITED,
                        "Instagram temporarily rate-limited requests (HTTP 429). Please wait and try again."
                    )
                    404, 410 -> {
                        sawUnavailable = true
                        break
                    }
                    400 -> {
                        sawHttp400BadRequest = true
                        continue
                    }
                    401, 403 -> {
                        if (isEmbedTarget) sawEmbedOrApiLoginGate = true else sawCanonicalOnlyLoginGate = true
                        continue
                    }
                    in 500..599 -> {
                        sawHttpServerError = true
                        continue
                    }
                }

                if (resp.code !in 200..299) continue

                if (resp.finalUrl.contains("accounts/login", ignoreCase = true) ||
                    resp.finalUrl.contains("/challenge/", ignoreCase = true)
                ) {
                    if (isEmbedTarget) sawEmbedOrApiLoginGate = true else sawCanonicalOnlyLoginGate = true
                    continue
                }

                val parsed = InstagramPublicParser.parseEmbedPostHtml(resp.body, preferImage = true)
                if (parsed.title != null && bestTitle == null) bestTitle = parsed.title
                if (parsed.thumbnailUrl != null && bestThumb == null) bestThumb = parsed.thumbnailUrl

                when (parsed.pageStatus) {
                    InstagramPublicParser.PageStatus.UNAVAILABLE -> {
                        sawUnavailable = true
                        break
                    }
                    InstagramPublicParser.PageStatus.PRIVATE_ACCOUNT -> {
                        sawPrivate = true
                        break@targetLoop
                    }
                    InstagramPublicParser.PageStatus.LOGIN_REQUIRED -> {
                        if (isEmbedTarget) sawEmbedOrApiLoginGate = true else sawCanonicalOnlyLoginGate = true
                    }
                    InstagramPublicParser.PageStatus.AVAILABLE -> {
                        if (resp.body.isNotBlank()) {
                            sawPublicPostPage = true
                        }
                        if (!parsed.statusMessage.isNullOrBlank() && parsed.items.isEmpty()) {
                            sawVideoOnlyMessage = parsed.statusMessage
                            break@targetLoop
                        }
                    }
                }

                if (parsed.items.isNotEmpty()) {
                    return parsed.copy(
                        title = parsed.title ?: bestTitle,
                        thumbnailUrl = parsed.thumbnailUrl ?: bestThumb
                    )
                }
            }
        }

        if (sawVideoOnlyMessage != null) {
            return InstagramPublicParser.ParsedInstagramPost(
                title = bestTitle,
                thumbnailUrl = bestThumb,
                ownerUsername = null,
                items = emptyList(),
                pageStatus = InstagramPublicParser.PageStatus.AVAILABLE,
                statusMessage = sawVideoOnlyMessage
            )
        }

        // Photo-specific fallback via /p/{code}/media/?size=l if embed returned no image candidate
        extractShortcode(canonicalUrl)?.let { (_, code) ->
            val mediaUrl = "https://www.instagram.com/p/$code/media/?size=l"
            val probe = runCatching { httpHelper.probeRemoteResource(mediaUrl, EMBED_HEADERS) }.getOrNull()
            if (probe != null && probe.statusCode in 200..299 &&
                probe.contentType.startsWith("image/") &&
                !probe.finalUrl.contains("accounts/login", ignoreCase = true)
            ) {
                return InstagramPublicParser.ParsedInstagramPost(
                    title = bestTitle,
                    thumbnailUrl = probe.finalUrl,
                    ownerUsername = null,
                    items = listOf(HttpMediaHelper.HttpStreamCandidate(probe.finalUrl, probe.contentType, bestTitle)),
                    pageStatus = InstagramPublicParser.PageStatus.AVAILABLE
                )
            }
        }

        if (sawPrivate) {
            return InstagramPublicParser.ParsedInstagramPost(
                title = bestTitle,
                thumbnailUrl = bestThumb,
                ownerUsername = null,
                items = emptyList(),
                pageStatus = InstagramPublicParser.PageStatus.PRIVATE_ACCOUNT,
                statusMessage = "This Instagram account is private."
            )
        }
        if (sawUnavailable) {
            return InstagramPublicParser.ParsedInstagramPost(
                title = bestTitle,
                thumbnailUrl = bestThumb,
                ownerUsername = null,
                items = emptyList(),
                pageStatus = InstagramPublicParser.PageStatus.UNAVAILABLE,
                statusMessage = "This Instagram post is unavailable or has been deleted."
            )
        }
        if (sawPublicPostPage || sawHttp400BadRequest) {
            val detail = if (sawHttp400BadRequest && !sawEmbedOrApiLoginGate) {
                "Instagram rejected the anonymous metadata query (HTTP 400)."
            } else {
                "Instagram served this public post page, but did not expose a downloadable photo URL."
            }
            return InstagramPublicParser.ParsedInstagramPost(
                title = bestTitle,
                thumbnailUrl = bestThumb,
                ownerUsername = null,
                items = emptyList(),
                pageStatus = InstagramPublicParser.PageStatus.AVAILABLE,
                statusMessage = detail
            )
        }
        if (sawHttpServerError && !sawEmbedOrApiLoginGate && !sawCanonicalOnlyLoginGate) {
            throw MediaDownloadException(
                DownloadFailureReason.PROVIDER_UNAVAILABLE,
                "Instagram returned a temporary server error while loading this photo post. Please try again."
            )
        }
        if (lastIoError != null && !sawEmbedOrApiLoginGate && !sawCanonicalOnlyLoginGate) {
            throw lastIoError
        }

        val sawLoginGate = sawEmbedOrApiLoginGate || sawCanonicalOnlyLoginGate
        return InstagramPublicParser.ParsedInstagramPost(
            title = bestTitle,
            thumbnailUrl = bestThumb,
            ownerUsername = null,
            items = emptyList(),
            pageStatus = if (sawLoginGate) {
                InstagramPublicParser.PageStatus.LOGIN_REQUIRED
            } else {
                InstagramPublicParser.PageStatus.AVAILABLE
            }
        )
    }

    internal suspend fun resolveCanonicalMediaUrl(normalizedUrl: String): String {
        val uri = runCatching { URI(normalizedUrl) }.getOrNull() ?: return normalizedUrl
        val host = uri.host?.lowercase().orEmpty()
        if (isCdnMediaUrl(normalizedUrl)) return normalizedUrl
        val path = uri.path.orEmpty().lowercase()

        if (path.startsWith("/accounts/login") || path.startsWith("/login")) {
            extractNextUrlFromLoginRedirect(normalizedUrl)?.let { unwrapped ->
                val unwrappedUri = runCatching { URI(unwrapped) }.getOrNull()
                val canonicalUnwrapped = if (unwrappedUri != null) canonicalizeInstagramUrl(unwrappedUri) else unwrapped
                rejectIfVideoOrStoryUrl(canonicalUnwrapped)
                return canonicalUnwrapped
            }
        }

        val needsRedirectResolution = host.endsWith("instagr.am") || path.startsWith("/share/")
        if (!needsRedirectResolution) {
            val canonical = canonicalizeInstagramUrl(uri)
            rejectIfVideoOrStoryUrl(canonical)
            return canonical
        }

        val resolved = try {
            httpHelper.resolveRedirectUrl(normalizedUrl, EMBED_HEADERS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw MediaDownloadException(
                DownloadFailureReason.NETWORK_FAILURE,
                "Network error while resolving Instagram share link: ${e.message ?: "connection failed"}",
                e
            )
        }
        if (resolved.contains("accounts/login", ignoreCase = true) ||
            resolved.contains("/login", ignoreCase = true)
        ) {
            extractNextUrlFromLoginRedirect(resolved)?.let { nextMediaUrl ->
                DownloaderLogger.info(
                    stage = "ig_share_next_unwrapped",
                    platform = platform,
                    url = nextMediaUrl
                )
                val nextUri = runCatching { URI(nextMediaUrl) }.getOrNull()
                val canonicalNext = if (nextUri != null) canonicalizeInstagramUrl(nextUri) else nextMediaUrl
                rejectIfVideoOrStoryUrl(canonicalNext)
                return canonicalNext
            }
            throw MediaDownloadException(
                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                "Instagram redirected this share link to a login screen without a target photo post ID. Open the photo post and copy its /p/ link."
            )
        }
        val resolvedUri = runCatching { URI(resolved) }.getOrNull()
        val canonicalResolved = if (resolvedUri != null) canonicalizeInstagramUrl(resolvedUri) else resolved
        rejectIfVideoOrStoryUrl(canonicalResolved)
        return canonicalResolved
    }

    private fun rejectIfVideoOrStoryUrl(url: String) {
        val uri = runCatching { URI(url) }.getOrNull() ?: return
        val lowerPath = uri.path.orEmpty().lowercase()
        if (isDisallowedVideoOrStoryPath(lowerPath)) {
            throw MediaDownloadException(DownloadFailureReason.INVALID_URL, VIDEO_REMOVED_MESSAGE)
        }
    }

    internal fun buildPublicInspectionTargets(canonicalUrl: String): List<String> =
        Companion.buildPublicInspectionTargets(canonicalUrl)

    internal fun canonicalizeInstagramUrl(uri: URI): String {
        val host = uri.host?.lowercase().orEmpty()
        if (isCdnHost(host)) return uri.toString()
        val normalizedHost = if (host.endsWith("ddinstagram.com") || host == "instagram.com") {
            "www.instagram.com"
        } else {
            host
        }
        var path = uri.path.orEmpty()
        val userScopedMatch = Regex("""^/[^/]+/(p|reel|reels|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(path)
        if (userScopedMatch != null) {
            path = "/${userScopedMatch.groupValues[1].lowercase()}/${userScopedMatch.groupValues[2]}/"
        }
        val keptParams = uri.rawQuery
            ?.split("&")
            ?.filter { param ->
                val key = param.substringBefore("=").lowercase()
                key.isNotBlank() && key !in TRACKING_QUERY_PARAMS
            }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString("&")

        val scheme = uri.scheme?.lowercase() ?: "https"
        val cleanPath = if (path.endsWith("/")) path else "$path/"
        return buildString {
            append(scheme).append("://").append(normalizedHost).append(cleanPath)
            if (!keptParams.isNullOrBlank()) {
                append("?").append(keptParams)
            }
        }
    }

    internal fun extractShortcode(url: String): Pair<String, String>? = Companion.extractShortcode(url)

    private fun extractImgIndex(url: String): Int? = Companion.extractImgIndex(url)

    private fun unwrapRedirectTarget(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val host = uri.host?.lowercase().orEmpty()
        if (host.endsWith("l.instagram.com")) {
            val rawU = uri.rawQuery
                ?.split("&")
                ?.firstOrNull { it.startsWith("u=", ignoreCase = true) }
                ?.substringAfter("=")
                ?: return url
            return runCatching { URLDecoder.decode(rawU, "UTF-8") }.getOrDefault(url)
        }
        if (isInstagramHost(host)) {
            extractNextUrlFromLoginRedirect(url)?.let { return it }
        }
        return url
    }

    internal fun extractNextUrlFromLoginRedirect(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val path = uri.path.orEmpty().lowercase()
        if (!path.startsWith("/accounts/login") && !path.startsWith("/login")) return null
        val rawNext = uri.rawQuery
            ?.split("&")
            ?.firstOrNull { it.startsWith("next=", ignoreCase = true) }
            ?.substringAfter("=")
            ?.takeIf { it.isNotBlank() }
            ?: return null

        var decoded = rawNext
        repeat(2) {
            if (decoded.contains('%')) {
                decoded = runCatching { URLDecoder.decode(decoded, "UTF-8") }.getOrDefault(decoded)
            }
        }
        val resolvedTarget = when {
            decoded.startsWith("http://", ignoreCase = true) ||
                decoded.startsWith("https://", ignoreCase = true) -> decoded
            decoded.startsWith("/") -> "https://www.instagram.com$decoded"
            else -> return null
        }
        val targetHost = extractHost(resolvedTarget)
        if (targetHost.isNotBlank() && !isInstagramHost(targetHost)) return null
        return if (extractShortcode(resolvedTarget) != null) resolvedTarget else null
    }

    private fun isDisallowedVideoOrStoryPath(lowerPath: String): Boolean {
        return lowerPath.contains("/reel/") ||
            lowerPath.contains("/reels/") ||
            lowerPath.contains("/tv/") ||
            lowerPath.startsWith("/share/reel") ||
            lowerPath.startsWith("/stories/")
    }

    private fun isInstagramHost(host: String): Boolean {
        return host == "instagram.com" ||
            host.endsWith(".instagram.com") ||
            host == "instagr.am" ||
            host.endsWith(".instagr.am") ||
            host == "ddinstagram.com" ||
            host.endsWith(".ddinstagram.com") ||
            isCdnHost(host)
    }

    private fun isCdnHost(host: String): Boolean {
        return host.endsWith(".cdninstagram.com") ||
            (host.endsWith(".fbcdn.net") && host.contains("instagram"))
    }

    private fun isCdnMediaUrl(url: String): Boolean {
        val host = extractHost(url)
        return isCdnHost(host)
    }

    private fun buildResolvedMetadataFromParsed(
        canonicalUrl: String,
        subCategory: String,
        parsedPost: InstagramPublicParser.ParsedInstagramPost
    ): ResolvedMediaMetadata {
        val first = parsedPost.items.first()
        return ResolvedMediaMetadata(
            title = parsedPost.title ?: "Instagram Photo",
            platform = platform,
            subCategory = subCategory,
            originalUrl = canonicalUrl,
            thumbnailUrl = parsedPost.thumbnailUrl,
            directStreamUrl = first.url,
            mimeType = first.mimeType,
            mediaItems = parsedPost.items.mapIndexed { idx, c ->
                ResolvedMediaItem(
                    title = "${parsedPost.title ?: "Instagram Photo"} (${idx + 1})",
                    url = c.url,
                    mimeType = c.mimeType,
                    ext = httpHelper.extensionForMime(c.mimeType)
                )
            }
        )
    }

    private fun isOfflineNetworkError(error: Throwable?): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is java.net.UnknownHostException ||
                cur is java.net.ConnectException ||
                cur is java.net.NoRouteToHostException
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun buildPostFailure(
        parsedPost: InstagramPublicParser.ParsedInstagramPost
    ): MediaDownloadException {
        return when {
            parsedPost.pageStatus == InstagramPublicParser.PageStatus.UNAVAILABLE ->
                MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    parsedPost.statusMessage ?: "This Instagram post is unavailable or has been deleted."
                )
            parsedPost.pageStatus == InstagramPublicParser.PageStatus.PRIVATE_ACCOUNT ->
                MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    parsedPost.statusMessage ?: "This Instagram account is private."
                )
            parsedPost.pageStatus == InstagramPublicParser.PageStatus.AVAILABLE &&
                !parsedPost.statusMessage.isNullOrBlank() ->
                MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    parsedPost.statusMessage
                )
            parsedPost.pageStatus == InstagramPublicParser.PageStatus.LOGIN_REQUIRED ->
                MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    parsedPost.statusMessage ?: "Instagram returned a login gate or this photo post is restricted. Only public photos accessible without sign-in can be downloaded."
                )
            else ->
                MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "No public downloadable photo found on this Instagram link."
                )
        }
    }

    private fun mapFailureException(fallbackError: Exception): Exception {
        if (fallbackError is MediaDownloadException) return fallbackError
        if (fallbackError is IOException && fallbackError.message?.contains("429") == true) {
            return MediaDownloadException(
                DownloadFailureReason.RATE_LIMITED,
                "Instagram temporarily rate-limited requests (HTTP 429). Please wait and try again.",
                fallbackError
            )
        }
        val msg = fallbackError.message
        return if (fallbackError is IOException) {
            MediaDownloadException(
                DownloadFailureReason.NETWORK_FAILURE,
                "Network error while contacting Instagram: ${msg ?: "connection failed"}",
                fallbackError
            )
        } else {
            classifyNetworkOrServerException("Instagram", fallbackError)
        }
    }

    private fun sanitizeFileBase(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "instagram_photo" }
    }

    companion object {
        private const val VIDEO_REMOVED_MESSAGE =
            "Instagram Video and Reels downloading has been removed. Only Instagram Photo posts (/p/...) are supported."

        private val PHOTO_SHORTCODE_REGEX = Regex(
            """/(p)/([A-Za-z0-9_-]+)""",
            RegexOption.IGNORE_CASE
        )

        private val TRACKING_QUERY_PARAMS = setOf(
            "igsh", "igshid", "utm_source", "utm_medium", "utm_campaign", "utm_content", "fbclid", "rdid", "share_url"
        )

        private val EMBED_USER_AGENTS = listOf(
            "curl/8.5.0",
            "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"
        )

        private val EMBED_HEADERS = mapOf(
            "Referer" to "https://www.instagram.com/"
        )

        internal fun buildPublicInspectionTargets(canonicalUrl: String): List<String> {
            val shortcodeMatch = extractShortcode(canonicalUrl) ?: return listOf(canonicalUrl)
            val (_, code) = shortcodeMatch
            return listOf(
                "https://www.instagram.com/p/$code/embed/captioned/",
                "https://www.instagram.com/p/$code/embed/",
                canonicalUrl
            ).distinct()
        }

        internal fun extractShortcode(url: String): Pair<String, String>? {
            val match = PHOTO_SHORTCODE_REGEX.find(url) ?: return null
            return "p" to match.groupValues[2]
        }

        internal fun extractImgIndex(url: String): Int? {
            val match = Regex("""[?&]img_index=([0-9]+)""", RegexOption.IGNORE_CASE).find(url)
            return match?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
    }
}
