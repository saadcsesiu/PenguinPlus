package com.example.downloader

import com.example.model.InstagramParsedMedia
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Repaired Instagram downloader provider.
 *
 * Uses non-SPA SSR /embed/captioned/ & /{username}/embed/ extraction alongside yt-dlp
 * for public Reels, Videos, Photos, Carousels, Profile Pictures, and public Highlights lookup.
 * Never bypasses login gates, private accounts, or fabricates media URLs.
 */
class InstagramDownloaderProvider(
    private val ytDlpEngine: YtDlpEngine,
    private val httpHelper: HttpMediaHelper,
    private val metadataCache: MediaMetadataCache = MediaMetadataCache()
) : MediaProvider {

    data class InstagramHighlightsResult(
        val profileSummary: String,
        val items: List<InstagramParsedMedia>
    )

    override val platform: PlatformType = PlatformType.INSTAGRAM

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        val host = extractHost(url)
        return isInstagramHost(host)
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val trimmed = url.trim()
        val isHighlightsTab = subCategory.equals("Highlights", ignoreCase = true)
        val isStoryTab = subCategory.equals("Story", ignoreCase = true)
        val isProfileMode = subCategory.contains("Profile", ignoreCase = true)

        if (isStoryTab) {
            val normalizedCandidate = unwrapRedirectTarget(normalizeHttpUrl(trimmed))
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalizedCandidate,
                errorMessage = "Instagram active Stories require an authenticated account session and are not publicly downloadable without sign-in. Switch to Highlights for public Story Highlights."
            )
        }

        // Allow @username or plain username when user is in Profile Pictures or Highlights tab
        if ((isHighlightsTab || isProfileMode) && looksLikeInstagramUsername(trimmed)) {
            val cleanUser = trimmed.removePrefix("@").trim().trim('/')
            return UrlValidationResult(
                isValid = true,
                normalizedUrl = "https://www.instagram.com/$cleanUser/"
            )
        }

        val normalizedRaw = unwrapRedirectTarget(normalizeHttpUrl(trimmed))
        val uri = runCatching { URI(normalizedRaw) }.getOrNull()
            ?: return UrlValidationResult(false, normalizedRaw, "Invalid Instagram URL format.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalizedRaw, "Please enter a valid http/https Instagram link.")
        }

        val host = uri.host?.lowercase().orEmpty()
        if (!isInstagramHost(host)) {
            return UrlValidationResult(false, normalizedRaw, "Not a recognized Instagram domain.")
        }

        val path = uri.path.orEmpty()
        if (path.isBlank() || path == "/") {
            return UrlValidationResult(false, normalizedRaw, "Please paste an Instagram Reel, Post, TV, or public profile link.")
        }

        val lowerPath = path.lowercase()
        if (lowerPath.startsWith("/accounts/") || lowerPath.startsWith("/direct/") ||
            lowerPath.startsWith("/explore") || lowerPath.startsWith("/legal/")
        ) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalizedRaw,
                errorMessage = "This Instagram system page does not contain downloadable media."
            )
        }

        val canonical = canonicalizeInstagramUrl(uri)
        val isHighlightUrl = extractHighlightId(canonical) != null
        val isStoryUrl = lowerPath.startsWith("/stories/") && !isHighlightUrl
        val isDirectCdnMedia = host.contains("cdninstagram.com") || host.contains("fbcdn.net")
        val hasMediaRoute = extractShortcode(canonical) != null ||
            lowerPath.startsWith("/share/") ||
            host.endsWith("instagr.am") ||
            isHighlightUrl ||
            isDirectCdnMedia

        val profileUsername = extractUsernameFromProfileUrl(canonical)

        if (isStoryUrl) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = canonical,
                errorMessage = "Instagram active Stories require an authenticated account session and cannot be downloaded without sign-in."
            )
        }

        if (isHighlightsTab) {
            if (isHighlightUrl || profileUsername != null) {
                return UrlValidationResult(isValid = true, normalizedUrl = canonical)
            }
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = canonical,
                errorMessage = "Enter a public Instagram profile URL (instagram.com/username), @username, or Highlight link (/stories/highlights/...)."
            )
        }

        if (!hasMediaRoute && !isProfileMode) {
            if (profileUsername != null) {
                return UrlValidationResult(
                    isValid = false,
                    normalizedUrl = canonical,
                    errorMessage = "Profile URLs can be used under Profile Pictures or Highlights. For posts, paste a /reel/ or /p/ link."
                )
            }
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = canonical,
                errorMessage = "Please paste a specific Instagram Reel (/reel/...), Post (/p/...), or switch to Profile Pictures."
            )
        }

        return UrlValidationResult(isValid = true, normalizedUrl = canonical)
    }

    override suspend fun fetchMetadata(url: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            return Result.failure(IllegalStateException(validation.errorMessage ?: "Invalid Instagram link."))
        }

        val isProfileMode = subCategory.contains("Profile", ignoreCase = true)
        val preferImage = subCategory.contains("Photo", ignoreCase = true) || isProfileMode

        val canonicalUrl = runCatching { resolveCanonicalMediaUrl(validation.normalizedUrl) }
            .getOrElse { err ->
                if (err is CancellationException) throw err
                return Result.failure(err)
            }

        // Direct CDN media URL (e.g., passed from selected Highlight item)
        if (isCdnMediaUrl(canonicalUrl)) {
            val probe = runCatching { httpHelper.probeRemoteResource(canonicalUrl, EMBED_HEADERS) }.getOrNull()
            val mime = probe?.contentType?.takeIf { it.startsWith("video/") || it.startsWith("image/") }
                ?: httpHelper.normalizeMimeType("", canonicalUrl)
            return Result.success(
                ResolvedMediaMetadata(
                    title = "Instagram Media",
                    platform = platform,
                    subCategory = subCategory,
                    originalUrl = canonicalUrl,
                    directStreamUrl = canonicalUrl,
                    mimeType = mime
                )
            )
        }

        if (isProfileMode) {
            return fetchProfilePictureMetadata(canonicalUrl, subCategory)
        }

        if (!preferImage) {
            metadataCache.getResolvedMetadata(platform, subCategory, canonicalUrl)?.let { cached ->
                DownloaderLogger.info(
                    stage = "ig_video_meta_cache_hit",
                    platform = platform,
                    url = canonicalUrl
                )
                return Result.success(cached)
            }

            // Bounded fast public inspection (embed + CSRF-bootstrapped GraphQL) BEFORE cold-start unauthenticated yt-dlp.
            var fastPublicFailure: Throwable? = null
            var parsedPublicPost: InstagramPublicParser.ParsedInstagramPost? = null
            val publicMetaAttempt = runCatching {
                val parsedPost = inspectPublicPostViaEmbed(canonicalUrl, preferImage = false)
                parsedPublicPost = parsedPost
                if (parsedPost.items.isNotEmpty()) {
                    buildResolvedMetadataFromParsed(canonicalUrl, subCategory, parsedPost)
                } else {
                    null
                }
            }
            if (publicMetaAttempt.isSuccess) {
                val resolvedMeta = publicMetaAttempt.getOrNull()
                if (resolvedMeta != null) {
                    metadataCache.putResolvedMetadata(platform, subCategory, canonicalUrl, resolvedMeta)
                    DownloaderLogger.info(
                        stage = "ig_video_meta_public_hit",
                        platform = platform,
                        url = canonicalUrl,
                        details = mapOf("items" to resolvedMeta.mediaItems.size.coerceAtLeast(1))
                    )
                    return Result.success(resolvedMeta)
                }
            } else {
                val err = publicMetaAttempt.exceptionOrNull()
                if (err is CancellationException) throw err
                fastPublicFailure = err
            }

            // Immediately surface definitive terminal states without wasting 10-15s on unauthenticated yt-dlp
            if (isTerminalPublicInstagramFailure(fastPublicFailure, parsedPublicPost)) {
                val finalErr = fastPublicFailure ?: buildPostFailure(parsedPublicPost!!, null)
                return Result.failure(finalErr)
            }

            var ytdlFailure: Throwable? = null
            if (extractShortcode(canonicalUrl) != null) {
                val ytdlMeta = runCatching {
                    ytDlpEngine.fetchMetadata(
                        url = canonicalUrl,
                        platform = platform,
                        subCategory = subCategory,
                        extraOptions = ytDlpInstagramOptions()
                    )
                }
                if (ytdlMeta.isSuccess) {
                    val meta = ytdlMeta.getOrThrow()
                    metadataCache.putResolvedMetadata(platform, subCategory, canonicalUrl, meta)
                    return Result.success(meta)
                }
                val err = ytdlMeta.exceptionOrNull()
                if (err is CancellationException) throw err
                ytdlFailure = err
            }

            val finalError = when {
                parsedPublicPost != null -> buildPostFailure(parsedPublicPost!!, ytdlFailure)
                fastPublicFailure != null && ytdlFailure == null -> mapFailureException(
                    fastPublicFailure as? Exception ?: IllegalStateException(fastPublicFailure.message),
                    null
                )
                fastPublicFailure != null && !isOfflineNetworkError(fastPublicFailure) -> mapFailureException(
                    fastPublicFailure as? Exception ?: IllegalStateException(fastPublicFailure.message),
                    ytdlFailure
                )
                ytdlFailure != null -> classifyNetworkOrServerException("Instagram", ytdlFailure)
                else -> MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "No public downloadable video stream found on this Instagram Reel/video."
                )
            }
            return Result.failure(finalError)
        }

        // Photos / image posts keep original behavior untouched
        return runCatching {
            val parsedPost = inspectPublicPostViaEmbed(canonicalUrl, preferImage = true)
            if (parsedPost.items.isEmpty()) {
                throw buildPostFailure(parsedPost, null)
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
            throw IllegalStateException(validation.errorMessage ?: "Unsupported Instagram link.")
        }

        val isProfileMode = subCategory.contains("Profile", ignoreCase = true)
        val preferImage = subCategory.contains("Photo", ignoreCase = true) || isProfileMode
        val canonicalUrl = resolveCanonicalMediaUrl(validation.normalizedUrl)

        // Direct CDN stream download (for already-resolved Highlight/Story item URLs)
        if (isCdnMediaUrl(canonicalUrl)) {
            val fallbackMime = if (preferImage || canonicalUrl.lowercase().contains(".jpg") || canonicalUrl.lowercase().contains(".webp")) {
                "image/jpeg"
            } else {
                "video/mp4"
            }
            val ext = httpHelper.extensionForMime(fallbackMime)
            val baseName = sanitizeFileBase(titleHint ?: "instagram_media")
            val artifact = httpHelper.downloadToFile(
                mediaUrl = canonicalUrl,
                destFile = File(workDir, "$baseName.$ext"),
                expectedTitle = titleHint,
                fallbackMime = fallbackMime,
                extraHeaders = EMBED_HEADERS,
                onProgress = onProgress,
                isPaused = isPaused
            )
            return MediaDownloadResult(artifacts = listOf(artifact))
        }

        if (isProfileMode) {
            val username = extractUsernameFromProfileUrl(canonicalUrl)
                ?: throw MediaDownloadException(
                    DownloadFailureReason.INVALID_URL,
                    "Please enter a valid Instagram profile URL (instagram.com/username) or @username."
                )
            val profile = fetchPublicProfile(username)
            val picUrl = profile.profilePicUrl
                ?: throw MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "No public profile picture found for @$username."
                )
            val baseName = sanitizeFileBase(titleHint ?: "${profile.username}_profile")
            val artifact = httpHelper.downloadToFile(
                mediaUrl = picUrl,
                destFile = File(workDir, "$baseName.jpg"),
                expectedTitle = titleHint ?: "@${profile.username} Profile Picture",
                fallbackMime = "image/jpeg",
                extraHeaders = EMBED_HEADERS,
                onProgress = onProgress,
                isPaused = isPaused
            )
            return MediaDownloadResult(artifacts = listOf(artifact))
        }

        var parsedPost: InstagramPublicParser.ParsedInstagramPost? = null
        var fastPublicFailure: Throwable? = null
        var ytdlFailure: Throwable? = null

        if (!preferImage) {
            DownloaderLogger.info(
                stage = "ig_video_download_start",
                platform = platform,
                url = canonicalUrl,
                details = mapOf("taskId" to taskId.take(8), "subCategory" to subCategory)
            )

            // 1. Reuse cached stream URLs from inspect/fetchMetadata when still fresh
            val cached = metadataCache.getResolvedMetadata(platform, subCategory, canonicalUrl)
            if (cached != null) {
                val cachedCandidates = cached.mediaItems
                    .filter { it.url.startsWith("http") }
                    .map { HttpMediaHelper.HttpStreamCandidate(it.url, it.mimeType, it.title) }
                    .ifEmpty {
                        cached.directStreamUrl?.takeIf { it.startsWith("http") }?.let { direct ->
                            listOf(HttpMediaHelper.HttpStreamCandidate(direct, cached.mimeType, cached.title))
                        }.orEmpty()
                    }
                if (cachedCandidates.isNotEmpty()) {
                    parsedPost = InstagramPublicParser.ParsedInstagramPost(
                        title = cached.title,
                        thumbnailUrl = cached.thumbnailUrl,
                        ownerUsername = null,
                        items = cachedCandidates,
                        pageStatus = InstagramPublicParser.PageStatus.AVAILABLE
                    )
                }
            }

            // 2. Bounded fast public embed + CSRF-bootstrapped GraphQL extraction BEFORE cold-start yt-dlp
            if (parsedPost == null || parsedPost.items.isEmpty()) {
                val publicAttempt = runCatching {
                    withTimeoutOrNull(FAST_PUBLIC_PRECHECK_TIMEOUT_MS) {
                        inspectPublicPostViaEmbed(canonicalUrl, preferImage = false)
                    }
                }
                if (publicAttempt.isSuccess) {
                    parsedPost = publicAttempt.getOrNull()
                    if (parsedPost == null) {
                        DownloaderLogger.info(
                            stage = "ig_video_public_precheck_timeout",
                            platform = platform,
                            url = canonicalUrl,
                            details = mapOf("taskId" to taskId.take(8), "budgetMs" to FAST_PUBLIC_PRECHECK_TIMEOUT_MS)
                        )
                    }
                } else {
                    val err = publicAttempt.exceptionOrNull()
                    if (err is CancellationException) throw err
                    fastPublicFailure = err
                }
            }

            // 3. Fail fast on definitive terminal errors (rate limit, deleted/404, is_private)
            if (isTerminalPublicInstagramFailure(fastPublicFailure, parsedPost)) {
                metadataCache.invalidateUrl(canonicalUrl)
                throw (fastPublicFailure ?: buildPostFailure(parsedPost!!, null))
            }

            // 4. Only invoke unauthenticated yt-dlp if fast public HTTP extraction found no downloadable video stream
            if ((parsedPost == null || parsedPost.items.isEmpty()) && extractShortcode(canonicalUrl) != null) {
                DownloaderLogger.info(
                    stage = "ig_video_ytdlp_fallback",
                    platform = platform,
                    url = canonicalUrl,
                    details = mapOf("taskId" to taskId.take(8))
                )
                val ytdlResult = runCatching {
                    ytDlpEngine.download(
                        taskId = taskId,
                        url = canonicalUrl,
                        platform = platform,
                        subCategory = subCategory,
                        resolution = resolution,
                        titleHint = titleHint,
                        workDir = workDir,
                        extraOptions = ytDlpInstagramOptions(),
                        onProgress = onProgress
                    )
                }
                if (ytdlResult.isSuccess) {
                    return ytdlResult.getOrThrow()
                }
                val ytdlErr = ytdlResult.exceptionOrNull()
                if (ytdlErr is CancellationException) throw ytdlErr
                ytdlFailure = ytdlErr
            }

            if (parsedPost == null) {
                metadataCache.invalidateUrl(canonicalUrl)
                val errToThrow = fastPublicFailure
                if (errToThrow is Exception) {
                    throw mapFailureException(errToThrow, ytdlFailure)
                }
                throw (ytdlFailure ?: IllegalStateException("Unable to inspect Instagram Reel/video."))
            }
            if (parsedPost.items.isEmpty()) {
                metadataCache.invalidateUrl(canonicalUrl)
                throw buildPostFailure(parsedPost, ytdlFailure)
            }
        } else {
            // Photos mode keeps original inspection path untouched
            parsedPost = try {
                inspectPublicPostViaEmbed(canonicalUrl, preferImage = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw mapFailureException(e, null)
            }
            if (parsedPost.items.isEmpty()) {
                throw buildPostFailure(parsedPost, null)
            }
        }

        var activeParsedPost = parsedPost!!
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
            val baseName = sanitizeFileBase(titleHint ?: activeParsedPost.title ?: "instagram_media")
            val destFile = File(workDir, "${baseName}_${index + 1}.$ext")
            try {
                val downloadedArtifact = httpHelper.downloadToFile(
                    mediaUrl = candidate.url,
                    destFile = destFile,
                    expectedTitle = if (orderedItems.size > 1) {
                        "${titleHint ?: activeParsedPost.title ?: "Instagram"} #${index + 1}"
                    } else {
                        titleHint ?: activeParsedPost.title
                    },
                    fallbackMime = candidate.mimeType,
                    extraHeaders = EMBED_HEADERS,
                    onProgress = onProgress,
                    isPaused = isPaused
                )
                val artifact = enrichDownloadedVideoArtifact(downloadedArtifact, preferImage)
                artifacts.add(artifact)
                index++
            } catch (e: MediaDownloadException) {
                val isExpiredCdn = e.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED &&
                    !retriedExpiredCdn &&
                    (e.message.contains("403") || e.message.contains("401"))
                if (isExpiredCdn) {
                    retriedExpiredCdn = true
                    metadataCache.invalidateUrl(canonicalUrl)
                    activeParsedPost = inspectPublicPostViaEmbed(canonicalUrl, preferImage)
                    val refreshed = activeParsedPost.items.getOrNull(index)
                    if (refreshed != null && refreshed.url != candidate.url) {
                        val retryDownloaded = httpHelper.downloadToFile(
                            mediaUrl = refreshed.url,
                            destFile = destFile,
                            expectedTitle = titleHint ?: activeParsedPost.title,
                            fallbackMime = refreshed.mimeType,
                            extraHeaders = EMBED_HEADERS,
                            onProgress = onProgress,
                            isPaused = isPaused
                        )
                        val retryArtifact = enrichDownloadedVideoArtifact(retryDownloaded, preferImage)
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

    /**
     * Fetches public Story Highlights when a user supplies an Instagram profile URL, @username,
     * or highlight link. Queries real public Instagram endpoints and reports honestly if
     * Instagram requires an authenticated session.
     */
    suspend fun fetchPublicHighlights(
        input: String,
        isHighlightMode: Boolean
    ): Result<InstagramHighlightsResult> {
        val subCat = if (isHighlightMode) "Highlights" else "Story"
        val validation = validateUrl(input, subCat)
        if (!validation.isValid) {
            return Result.failure(
                MediaDownloadException(
                    DownloadFailureReason.INVALID_URL,
                    validation.errorMessage ?: "Please enter a valid Instagram profile URL or @username."
                )
            )
        }

        return runCatching {
            val canonical = resolveCanonicalMediaUrl(validation.normalizedUrl)
            val directHighlightId = extractHighlightId(canonical)
            if (directHighlightId != null) {
                val cookieHeader = fetchInstagramCookieHeader(canonical)
                val queryJson = fetchHighlightsReelsJson(listOf(directHighlightId), cookieHeader)
                val (items, requireLogin) = InstagramPublicParser.parseHighlightReelItemsJson(
                    queryJson,
                    fallbackTitle = "Highlight $directHighlightId"
                )
                if (items.isNotEmpty()) {
                    return@runCatching InstagramHighlightsResult(
                        profileSummary = "Highlight #$directHighlightId • ${items.size} item(s)",
                        items = items.map { it.toParsedMedia() }
                    )
                }
                if (requireLogin) {
                    throw MediaDownloadException(
                        DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                        "Instagram requires an authenticated account session (require_login) to access Story Highlights."
                    )
                }
                throw MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    "No publicly downloadable media found in Highlight #$directHighlightId."
                )
            }

            if (canonical.contains("/stories/", ignoreCase = true) && !isHighlightMode) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    "Instagram active Stories require an authenticated account session and are not exposed publicly without sign-in."
                )
            }

            val username = extractUsernameFromProfileUrl(canonical)
                ?: throw MediaDownloadException(
                    DownloadFailureReason.INVALID_URL,
                    "Please enter a valid Instagram profile URL (instagram.com/username) or @username."
                )

            val profile = fetchPublicProfile(username)
            if (profile.isPrivate) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    "@${profile.username} is a private Instagram account."
                )
            }

            val profileLabel = buildString {
                append("@").append(profile.username)
                profile.fullName?.let { append(" (").append(it).append(")") }
            }

            val ownerId = profile.ownerId
                ?: throw MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "Verified profile $profileLabel, but Instagram did not expose a public user ID for Highlights lookup."
                )

            val cookieHeader = fetchInstagramCookieHeader("https://www.instagram.com/${profile.username}/")
            val trayJson = fetchHighlightsTrayJson(ownerId, cookieHeader)
            val (trays, trayRequireLogin) = InstagramPublicParser.parseHighlightsTrayJson(trayJson)
            if (trayRequireLogin) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    "Profile $profileLabel found, but Instagram requires login (require_login) to load Story Highlights from anonymous devices."
                )
            }
            if (trays.isEmpty()) {
                throw MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    "Profile $profileLabel has no public Story Highlights exposed without login."
                )
            }

            val highlightIds = trays.take(10).map { it.id }
            val reelsJson = fetchHighlightsReelsJson(highlightIds, cookieHeader)
            val titleById = trays.associate { it.id to it.title }
            val (reelItems, reelsRequireLogin) = InstagramPublicParser.parseHighlightReelItemsJson(reelsJson)
            if (reelsRequireLogin) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    "Found ${trays.size} highlight(s) on $profileLabel, but Instagram requires login to fetch Highlight media streams."
                )
            }
            if (reelItems.isEmpty()) {
                throw MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    "No downloadable Highlight slides were returned for $profileLabel."
                )
            }

            val mapped = reelItems.map { item ->
                val trayTitle = titleById[item.highlightId] ?: "Highlight"
                item.toParsedMedia(overrideTitle = "$trayTitle - ${item.id.takeLast(4)}")
            }
            InstagramHighlightsResult(
                profileSummary = "$profileLabel • ${trays.size} Highlights",
                items = mapped
            )
        }
    }

    private suspend fun fetchProfilePictureMetadata(
        canonicalUrl: String,
        subCategory: String
    ): Result<ResolvedMediaMetadata> = runCatching {
        val username = extractUsernameFromProfileUrl(canonicalUrl)
            ?: throw MediaDownloadException(
                DownloadFailureReason.INVALID_URL,
                "Please enter a valid Instagram profile URL or @username."
            )
        val profile = fetchPublicProfile(username)
        val picUrl = profile.profilePicUrl
            ?: throw MediaDownloadException(
                DownloadFailureReason.EXTRACTION_FAILURE,
                "No public profile picture returned for @$username."
            )
        val title = profile.fullName?.let { "@${profile.username} ($it)" } ?: "@${profile.username}"
        ResolvedMediaMetadata(
            title = "$title Profile Picture",
            platform = platform,
            subCategory = subCategory,
            originalUrl = canonicalUrl,
            thumbnailUrl = picUrl,
            directStreamUrl = picUrl,
            mimeType = "image/jpeg"
        )
    }

    internal suspend fun fetchPublicProfile(username: String): InstagramPublicParser.ParsedInstagramProfile {
        val cleanUser = username.removePrefix("@").trim().trim('/')
        val url = "https://www.instagram.com/$cleanUser/embed/"
        var lastError: Throwable? = null
        for (ua in EMBED_USER_AGENTS) {
            val resp = runCatching {
                httpHelper.fetchTextWithHeaders(
                    url = url,
                    userAgent = ua,
                    headers = EMBED_HEADERS
                )
            }.onFailure { err ->
                if (err is CancellationException) throw err
                lastError = err
            }.getOrNull() ?: continue

            if (resp.code == 404) {
                throw MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    "Instagram profile @$cleanUser was not found (HTTP 404)."
                )
            }
            if (resp.code == 429) {
                throw MediaDownloadException(
                    DownloadFailureReason.RATE_LIMITED,
                    "Instagram temporarily rate-limited requests (HTTP 429). Please wait and try again."
                )
            }
            if (resp.code in 200..299) {
                val parsed = InstagramPublicParser.parseProfileEmbedHtml(resp.body, cleanUser)
                if (parsed != null) return parsed
            }
        }
        if (lastError is IOException) {
            throw MediaDownloadException(
                DownloadFailureReason.NETWORK_FAILURE,
                "Network error contacting Instagram profile @$cleanUser.",
                lastError
            )
        }
        throw MediaDownloadException(
            DownloadFailureReason.EXTRACTION_FAILURE,
            "Unable to load public profile info for @$cleanUser."
        )
    }

    internal suspend fun inspectPublicPostViaEmbed(
        canonicalUrl: String,
        preferImage: Boolean
    ): InstagramPublicParser.ParsedInstagramPost {
        val targets = buildPublicInspectionTargets(canonicalUrl, preferImage)
        val userAgents = if (preferImage) EMBED_USER_AGENTS else VIDEO_EMBED_USER_AGENTS
        var bestTitle: String? = null
        var bestThumb: String? = null
        var fallbackImageResult: InstagramPublicParser.ParsedInstagramPost? = null
        var sawPublicPostPage = false
        var sawSchemaChanged = false
        var sawHttp400BadRequest = false
        var sawEmbedOrApiLoginGate = false
        var sawCanonicalOnlyLoginGate = false
        var sawUnavailable = false
        var sawPrivate = false
        var sawHttpServerError = false
        var lastIoError: IOException? = null
        var hostUnreachable = false
        val collectedSetCookies = linkedSetOf<String>()

        targetLoop@ for (targetUrl in targets) {
            val isEmbedTarget = targetUrl.contains("/embed", ignoreCase = true)
            for (ua in userAgents) {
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
                        hostUnreachable = true
                        break@targetLoop
                    }
                    continue
                }
                collectedSetCookies.addAll(resp.setCookies)

                when (resp.code) {
                    429 -> throw MediaDownloadException(
                        DownloadFailureReason.RATE_LIMITED,
                        "Instagram temporarily rate-limited requests (HTTP 429). Please wait and try again."
                    )
                    404, 410 -> {
                        sawUnavailable = true
                        if (!preferImage) break@targetLoop else break
                    }
                    400 -> {
                        sawHttp400BadRequest = true
                        continue
                    }
                    401, 403 -> {
                        if (isEmbedTarget) sawEmbedOrApiLoginGate = true else sawCanonicalOnlyLoginGate = true
                        if (!preferImage) break@targetLoop else continue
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
                    if (!preferImage) break@targetLoop else continue
                }

                val parsed = InstagramPublicParser.parseEmbedPostHtml(resp.body, preferImage = preferImage)
                if (parsed.title != null && bestTitle == null) bestTitle = parsed.title
                if (parsed.thumbnailUrl != null && bestThumb == null) bestThumb = parsed.thumbnailUrl

                when (parsed.pageStatus) {
                    InstagramPublicParser.PageStatus.UNAVAILABLE -> {
                        sawUnavailable = true
                        if (!preferImage) break@targetLoop else break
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
                    }
                }

                if (parsed.items.isNotEmpty()) {
                    val enriched = parsed.copy(
                        title = parsed.title ?: bestTitle,
                        thumbnailUrl = parsed.thumbnailUrl ?: bestThumb
                    )
                    if (preferImage || enriched.items.any { it.mimeType.startsWith("video/", ignoreCase = true) }) {
                        return enriched
                    }
                    if (fallbackImageResult == null) {
                        fallbackImageResult = enriched
                    }
                }

                // For Video/Reels, once /embed/captioned/ returns an authoritative 200 HTML response
                // without a playable video stream, skip duplicate embed variants and proceed straight to GraphQL.
                if (!preferImage && isEmbedTarget &&
                    (sawPublicPostPage || parsed.pageStatus == InstagramPublicParser.PageStatus.LOGIN_REQUIRED)
                ) {
                    break@targetLoop
                }
            }
        }

        // Video/Reels public GraphQL post fallback (with session/CSRF bootstrap) when embed HTML did not expose a direct video URL
        if (!preferImage && !hostUnreachable && !sawPrivate && !sawUnavailable) {
            val gqlOutcome = fetchPublicPostGraphql(
                canonicalUrl = canonicalUrl,
                preferImage = false,
                seedCookies = collectedSetCookies.toList()
            )
            if (gqlOutcome.http400Count > 0) sawHttp400BadRequest = true
            if (gqlOutcome.httpAuthCount > 0) sawEmbedOrApiLoginGate = true
            if (gqlOutcome.http5xxCount > 0) sawHttpServerError = true
            if (gqlOutcome.schemaMismatch) sawSchemaChanged = true
            if (lastIoError == null && gqlOutcome.ioError != null) lastIoError = gqlOutcome.ioError

            val gqlParsed = gqlOutcome.parsed
            if (gqlParsed != null) {
                if (gqlParsed.title != null && bestTitle == null) bestTitle = gqlParsed.title
                if (gqlParsed.thumbnailUrl != null && bestThumb == null) bestThumb = gqlParsed.thumbnailUrl
                when (gqlParsed.pageStatus) {
                    InstagramPublicParser.PageStatus.PRIVATE_ACCOUNT -> sawPrivate = true
                    InstagramPublicParser.PageStatus.UNAVAILABLE -> sawUnavailable = true
                    InstagramPublicParser.PageStatus.LOGIN_REQUIRED -> sawEmbedOrApiLoginGate = true
                    InstagramPublicParser.PageStatus.AVAILABLE -> sawPublicPostPage = true
                }
                if (gqlParsed.items.any { it.mimeType.startsWith("video/", ignoreCase = true) }) {
                    return gqlParsed.copy(
                        title = gqlParsed.title ?: bestTitle,
                        thumbnailUrl = gqlParsed.thumbnailUrl ?: bestThumb
                    )
                }
                if (fallbackImageResult == null && gqlParsed.items.isNotEmpty()) {
                    fallbackImageResult = gqlParsed.copy(
                        title = gqlParsed.title ?: bestTitle,
                        thumbnailUrl = gqlParsed.thumbnailUrl ?: bestThumb
                    )
                }
            }
        }

        // If a /p/ link turned out to be a photo post while in the default Video/Reels tab, still allow returning the photo.
        // For /reel/ links, never silently downgrade to returning only a cover thumbnail image.
        if (!preferImage && fallbackImageResult != null && !canonicalUrl.contains("/reel/", ignoreCase = true)) {
            return fallbackImageResult
        }

        // Photo-specific fallback via /p/{code}/media/?size=l if embed returned no image candidate
        if (preferImage) {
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
                statusMessage = "This Instagram post or Reel is unavailable or has been deleted."
            )
        }
        if (sawPublicPostPage || sawSchemaChanged || sawHttp400BadRequest) {
            val detail = when {
                sawSchemaChanged ->
                    "Instagram updated its public metadata payload format and did not expose a playable video stream URL."
                sawHttp400BadRequest && !sawEmbedOrApiLoginGate ->
                    "Instagram rejected the anonymous metadata query (HTTP 400 — endpoint parameters may have changed)."
                else ->
                    "Instagram served this public post page, but did not expose a playable video stream URL in the public payload."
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
                "Instagram returned a temporary server error while loading this public Reel/video. Please try again."
            )
        }
        if (lastIoError != null && !sawEmbedOrApiLoginGate && !sawCanonicalOnlyLoginGate) {
            throw lastIoError
        }

        // For Video/Reels, canonical HTML never runs in inspection; if anything did hit an embed/API gate, report LOGIN_REQUIRED honestly.
        val sawLoginGate = if (preferImage) {
            sawEmbedOrApiLoginGate || sawCanonicalOnlyLoginGate
        } else {
            sawEmbedOrApiLoginGate
        }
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

    private data class GraphqlFetchOutcome(
        val parsed: InstagramPublicParser.ParsedInstagramPost? = null,
        val http400Count: Int = 0,
        val httpAuthCount: Int = 0,
        val http5xxCount: Int = 0,
        val schemaMismatch: Boolean = false,
        val ioError: IOException? = null
    )

    private data class InstagramSessionContext(
        val cookieHeader: String = "",
        val csrfToken: String = ""
    )

    private fun parseCookieContext(setCookies: List<String>): InstagramSessionContext {
        if (setCookies.isEmpty()) return InstagramSessionContext()
        val cookiePairs = setCookies.mapNotNull { cookie ->
            cookie.substringBefore(";").trim().takeIf { it.contains("=") }
        }.distinctBy { it.substringBefore("=").lowercase() }
        val csrf = cookiePairs
            .firstOrNull { it.startsWith("csrftoken=", ignoreCase = true) }
            ?.substringAfter("=")
            ?.trim()
            .orEmpty()
        return InstagramSessionContext(
            cookieHeader = cookiePairs.joinToString("; "),
            csrfToken = csrf
        )
    }

    private suspend fun fetchInstagramSessionContext(refererUrl: String): InstagramSessionContext {
        val resp = runCatching {
            httpHelper.fetchTextWithHeaders(
                url = "https://www.instagram.com/",
                userAgent = HttpMediaHelper.MOBILE_USER_AGENT,
                headers = mapOf("Referer" to refererUrl),
                maxChars = 4096
            )
        }.getOrNull() ?: return InstagramSessionContext()

        return parseCookieContext(resp.setCookies)
    }

    private suspend fun fetchPublicPostGraphql(
        canonicalUrl: String,
        preferImage: Boolean,
        seedCookies: List<String> = emptyList()
    ): GraphqlFetchOutcome {
        val (_, shortcode) = extractShortcode(canonicalUrl) ?: return GraphqlFetchOutcome()
        val vars = JSONObject().put("shortcode", shortcode).toString()
        val encodedVars = URLEncoder.encode(vars, "UTF-8")
        val graphqlUrls = listOf(
            "https://www.instagram.com/graphql/query/?doc_id=$POST_WEB_INFO_DOC_ID&variables=$encodedVars",
            "https://www.instagram.com/graphql/query/?query_hash=$POST_SHORTCODE_QUERY_HASH&variables=$encodedVars"
        )
        val seededSession = parseCookieContext(seedCookies)
        val session = if (seededSession.csrfToken.isNotBlank()) {
            seededSession
        } else {
            fetchInstagramSessionContext(canonicalUrl)
        }
        val headers = buildMap {
            put("Referer", canonicalUrl)
            put("Origin", "https://www.instagram.com")
            put("X-IG-App-ID", IG_WEB_APP_ID)
            put("X-Requested-With", "XMLHttpRequest")
            if (session.cookieHeader.isNotBlank()) put("Cookie", session.cookieHeader)
            if (session.csrfToken.isNotBlank()) put("X-CSRFToken", session.csrfToken)
        }
        var fallbackParsed: InstagramPublicParser.ParsedInstagramPost? = null
        var http400Count = 0
        var httpAuthCount = 0
        var http5xxCount = 0
        var schemaMismatch = false
        var lastIoError: IOException? = null

        for (url in graphqlUrls) {
            val resp = try {
                httpHelper.fetchTextWithHeaders(
                    url = url,
                    userAgent = HttpMediaHelper.MOBILE_USER_AGENT,
                    headers = headers
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastIoError = e
                if (isOfflineNetworkError(e)) break
                continue
            }
            when (resp.code) {
                429 -> throw MediaDownloadException(
                    DownloadFailureReason.RATE_LIMITED,
                    "Instagram temporarily rate-limited requests (HTTP 429). Please wait and try again."
                )
                400 -> {
                    http400Count++
                    continue
                }
                401, 403 -> httpAuthCount++
                in 500..599 -> {
                    http5xxCount++
                    continue
                }
            }
            if (resp.code !in 200..299 && resp.code !in setOf(401, 403)) continue
            if (!resp.body.trimStart().startsWith("{")) {
                if (resp.code == 401 || resp.code == 403) break
                continue
            }

            val parsed = InstagramPublicParser.parsePublicPostGraphqlJson(resp.body, preferImage = preferImage)
            if (parsed.items.isEmpty() && parsed.pageStatus == InstagramPublicParser.PageStatus.AVAILABLE &&
                !parsed.statusMessage.isNullOrBlank()
            ) {
                schemaMismatch = true
            }
            if (parsed.items.any { it.mimeType.startsWith("video/", ignoreCase = true) }) {
                return GraphqlFetchOutcome(
                    parsed = parsed,
                    http400Count = http400Count,
                    httpAuthCount = httpAuthCount,
                    http5xxCount = http5xxCount,
                    schemaMismatch = schemaMismatch,
                    ioError = lastIoError
                )
            }
            if (fallbackParsed == null) {
                fallbackParsed = parsed
            }
            if (resp.code == 401 || resp.code == 403 ||
                parsed.pageStatus == InstagramPublicParser.PageStatus.LOGIN_REQUIRED ||
                parsed.pageStatus == InstagramPublicParser.PageStatus.PRIVATE_ACCOUNT ||
                parsed.pageStatus == InstagramPublicParser.PageStatus.UNAVAILABLE
            ) {
                break
            }
        }
        return GraphqlFetchOutcome(
            parsed = fallbackParsed,
            http400Count = http400Count,
            httpAuthCount = httpAuthCount,
            http5xxCount = http5xxCount,
            schemaMismatch = schemaMismatch,
            ioError = lastIoError
        )
    }

    private suspend fun fetchInstagramCookieHeader(refererUrl: String): String {
        return fetchInstagramSessionContext(refererUrl).cookieHeader
    }

    private suspend fun fetchHighlightsTrayJson(ownerId: String, cookieHeader: String): String {
        val vars = JSONObject()
            .put("user_id", ownerId)
            .put("include_chaining", false)
            .put("include_reel", true)
            .put("include_suggested_users", false)
            .put("include_logged_out_extras", false)
            .put("include_highlight_reels", true)
            .put("include_live_status", false)
            .toString()
        val encodedVars = URLEncoder.encode(vars, "UTF-8")
        val url = "https://www.instagram.com/graphql/query/?query_hash=$HIGHLIGHTS_TRAY_QUERY_HASH&variables=$encodedVars"
        val headers = buildMap {
            put("Referer", "https://www.instagram.com/")
            put("X-IG-App-ID", IG_WEB_APP_ID)
            put("X-Requested-With", "XMLHttpRequest")
            if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
        }
        return runCatching {
            httpHelper.fetchTextWithHeaders(
                url = url,
                userAgent = HttpMediaHelper.MOBILE_USER_AGENT,
                headers = headers
            ).body
        }.getOrDefault("")
    }

    private suspend fun fetchHighlightsReelsJson(highlightIds: List<String>, cookieHeader: String): String {
        val vars = JSONObject()
            .put("reel_ids", org.json.JSONArray())
            .put("tag_names", org.json.JSONArray())
            .put("location_ids", org.json.JSONArray())
            .put("highlight_reel_ids", org.json.JSONArray(highlightIds))
            .put("precomposed_overlay", false)
            .toString()
        val encodedVars = URLEncoder.encode(vars, "UTF-8")
        val url = "https://www.instagram.com/graphql/query/?query_hash=$HIGHLIGHT_REELS_QUERY_HASH&variables=$encodedVars"
        val headers = buildMap {
            put("Referer", "https://www.instagram.com/")
            put("X-IG-App-ID", IG_WEB_APP_ID)
            put("X-Requested-With", "XMLHttpRequest")
            if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
        }
        return runCatching {
            httpHelper.fetchTextWithHeaders(
                url = url,
                userAgent = HttpMediaHelper.MOBILE_USER_AGENT,
                headers = headers
            ).body
        }.getOrDefault("")
    }

    internal suspend fun resolveCanonicalMediaUrl(normalizedUrl: String): String {
        val uri = runCatching { URI(normalizedUrl) }.getOrNull() ?: return normalizedUrl
        val host = uri.host?.lowercase().orEmpty()
        if (isCdnMediaUrl(normalizedUrl)) return normalizedUrl
        val path = uri.path.orEmpty().lowercase()

        if (path.startsWith("/accounts/login") || path.startsWith("/login")) {
            extractNextUrlFromLoginRedirect(normalizedUrl)?.let { unwrapped ->
                val unwrappedUri = runCatching { URI(unwrapped) }.getOrNull()
                return if (unwrappedUri != null) canonicalizeInstagramUrl(unwrappedUri) else unwrapped
            }
        }

        val needsRedirectResolution = host.endsWith("instagr.am") || path.startsWith("/share/")
        if (!needsRedirectResolution) {
            return canonicalizeInstagramUrl(uri)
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
                return if (nextUri != null) canonicalizeInstagramUrl(nextUri) else nextMediaUrl
            }
            throw MediaDownloadException(
                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                "Instagram redirected this share link to a login screen without a target post ID. Open the post/Reel and copy its direct link."
            )
        }
        val resolvedUri = runCatching { URI(resolved) }.getOrNull() ?: return resolved
        return canonicalizeInstagramUrl(resolvedUri)
    }

    internal fun buildPublicInspectionTargets(
        canonicalUrl: String,
        preferImage: Boolean = false
    ): List<String> {
        val shortcodeMatch = extractShortcode(canonicalUrl) ?: return listOf(canonicalUrl)
        val (kind, code) = shortcodeMatch
        val targets = linkedSetOf<String>()
        targets.add("https://www.instagram.com/$kind/$code/embed/captioned/")
        if (preferImage && kind != "p") {
            targets.add("https://www.instagram.com/p/$code/embed/captioned/")
        } else if (kind == "tv") {
            targets.add("https://www.instagram.com/p/$code/embed/captioned/")
        }
        targets.add("https://www.instagram.com/$kind/$code/embed/")
        // Canonical HTML almost always returns an SPA login shell to anonymous clients for Reels/videos;
        // omit it in Video/Reels mode so it cannot poison login-gate flags or waste extra HTTP requests.
        if (preferImage) {
            targets.add(canonicalUrl)
        }
        return targets.toList()
    }

    internal fun canonicalizeInstagramUrl(uri: URI): String {
        val host = uri.host?.lowercase().orEmpty()
        if (isCdnHost(host)) return uri.toString()
        val normalizedHost = if (host.endsWith("ddinstagram.com") || host == "instagram.com") {
            "www.instagram.com"
        } else {
            host
        }
        var path = uri.path.orEmpty()
        if (path.contains("/reels/", ignoreCase = true)) {
            path = path.replace(Regex("/reels/", RegexOption.IGNORE_CASE), "/reel/")
        }
        // Handle /{username}/reel/{code}/ or /{username}/p/{code}/
        val userScopedMatch = Regex("""^/[^/]+/(p|reel|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(path)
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

    internal fun extractShortcode(url: String): Pair<String, String>? {
        val match = SHORTCODE_REGEX.find(url) ?: return null
        val rawKind = match.groupValues[1].lowercase()
        val kind = if (rawKind == "reels") "reel" else rawKind
        val code = match.groupValues[2]
        return kind to code
    }

    internal fun extractUsernameFromProfileUrl(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val segments = uri.path.orEmpty().split("/").filter { it.isNotBlank() }
        if (segments.isEmpty()) return null
        val first = segments.first().lowercase()
        if (first in RESERVED_PATHS) return null
        if (segments.size == 1) return segments[0].removePrefix("@")
        if (segments.size == 2 && segments[1].lowercase() in setOf("reels", "tagged", "channel")) {
            return segments[0].removePrefix("@")
        }
        return null
    }

    private fun extractHighlightId(url: String): String? {
        val match = Regex("""/stories/highlights/([0-9]+)""", RegexOption.IGNORE_CASE).find(url)
        return match?.groupValues?.getOrNull(1)
    }

    private fun extractImgIndex(url: String): Int? {
        val match = Regex("""[?&]img_index=([0-9]+)""", RegexOption.IGNORE_CASE).find(url)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun looksLikeInstagramUsername(raw: String): Boolean {
        if (raw.isBlank() || raw.contains("://") || raw.contains("/") || raw.contains(" ")) return false
        val stripped = raw.removePrefix("@")
        return stripped.length in 1..30 && stripped.all { it.isLetterOrDigit() || it == '.' || it == '_' }
    }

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
        return if (extractShortcode(resolvedTarget) != null || extractHighlightId(resolvedTarget) != null) {
            resolvedTarget
        } else {
            null
        }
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

    private fun ytDlpInstagramOptions(): List<Pair<String, String?>> = listOf(
        "--add-header" to "Referer:https://www.instagram.com/"
    )

    private fun buildResolvedMetadataFromParsed(
        canonicalUrl: String,
        subCategory: String,
        parsedPost: InstagramPublicParser.ParsedInstagramPost
    ): ResolvedMediaMetadata {
        val first = parsedPost.items.first()
        return ResolvedMediaMetadata(
            title = parsedPost.title ?: "Instagram $subCategory",
            platform = platform,
            subCategory = subCategory,
            originalUrl = canonicalUrl,
            thumbnailUrl = parsedPost.thumbnailUrl,
            directStreamUrl = first.url,
            mimeType = first.mimeType,
            mediaItems = parsedPost.items.mapIndexed { idx, c ->
                ResolvedMediaItem(
                    title = "${parsedPost.title ?: "Instagram Media"} (${idx + 1})",
                    url = c.url,
                    mimeType = c.mimeType,
                    ext = httpHelper.extensionForMime(c.mimeType)
                )
            }
        )
    }

    private fun enrichDownloadedVideoArtifact(
        artifact: DownloadedFileArtifact,
        preferImage: Boolean
    ): DownloadedFileArtifact {
        if (preferImage || !artifact.mimeType.startsWith("video/", ignoreCase = true)) {
            return artifact
        }
        val probed = runCatching { MediaDimensionProbe.probeFile(artifact.stagedFile) }.getOrNull()
        return if (probed != null && (probed.width > 0 || probed.height > 0 || probed.durationMs > 0L)) {
            artifact.copy(
                actualWidth = probed.width.takeIf { it > 0 } ?: artifact.actualWidth,
                actualHeight = probed.height.takeIf { it > 0 } ?: artifact.actualHeight,
                durationSeconds = (probed.durationMs / 1000L).toInt().takeIf { it > 0 } ?: artifact.durationSeconds,
                hasAudioTrack = probed.hasAudio ?: artifact.hasAudioTrack
            )
        } else {
            artifact
        }
    }

    private fun isTerminalPublicInstagramFailure(
        error: Throwable?,
        parsedPost: InstagramPublicParser.ParsedInstagramPost?
    ): Boolean {
        if (parsedPost != null && (
                parsedPost.pageStatus == InstagramPublicParser.PageStatus.UNAVAILABLE ||
                    parsedPost.pageStatus == InstagramPublicParser.PageStatus.PRIVATE_ACCOUNT
                )
        ) {
            return true
        }
        val reason = (error as? MediaDownloadException)?.reason ?: return false
        return reason == DownloadFailureReason.RATE_LIMITED ||
            reason == DownloadFailureReason.MEDIA_UNAVAILABLE ||
            reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED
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
        parsedPost: InstagramPublicParser.ParsedInstagramPost,
        ytdlFailure: Throwable?
    ): MediaDownloadException {
        val ytdlMsg = ytdlFailure?.message.orEmpty()
        return when {
            parsedPost.pageStatus == InstagramPublicParser.PageStatus.UNAVAILABLE ->
                MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    parsedPost.statusMessage ?: "This Instagram post or Reel is unavailable or has been deleted."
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
            ytdlMsg.contains("404", ignoreCase = true) || ytdlMsg.contains("unavailable", ignoreCase = true) ->
                MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    parsedPost.statusMessage ?: "This Instagram post or Reel is unavailable or has been deleted."
                )
            ytdlMsg.contains("429", ignoreCase = true) || ytdlMsg.contains("rate-limit", ignoreCase = true) ->
                MediaDownloadException(
                    DownloadFailureReason.RATE_LIMITED,
                    "Instagram temporarily rate-limited requests (HTTP 429). Please wait and try again."
                )
            parsedPost.pageStatus == InstagramPublicParser.PageStatus.LOGIN_REQUIRED ||
                ytdlMsg.contains("login", ignoreCase = true) ||
                ytdlMsg.contains("private", ignoreCase = true) ||
                ytdlMsg.contains("cookies", ignoreCase = true) ->
                MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    parsedPost.statusMessage ?: "Instagram returned a login gate or this post is restricted. Only public Reels and posts accessible without sign-in can be downloaded."
                )
            ytdlMsg.isNotBlank() ->
                classifyNetworkOrServerException("Instagram", ytdlFailure!!)
            else ->
                MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "No public downloadable video or photo stream found on this Instagram link."
                )
        }
    }

    private fun mapFailureException(fallbackError: Exception, ytdlFailure: Throwable?): Exception {
        if (fallbackError is MediaDownloadException) return fallbackError
        if (fallbackError is IOException && fallbackError.message?.contains("429") == true) {
            return MediaDownloadException(
                DownloadFailureReason.RATE_LIMITED,
                "Instagram temporarily rate-limited requests (HTTP 429). Please wait and try again.",
                fallbackError
            )
        }
        val msg = fallbackError.message ?: ytdlFailure?.message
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
            .ifBlank { "instagram_media" }
    }

    private fun InstagramPublicParser.ParsedHighlightMediaItem.toParsedMedia(
        overrideTitle: String? = null
    ): InstagramParsedMedia {
        val isVideo = mimeType.startsWith("video/")
        return InstagramParsedMedia(
            id = id,
            title = overrideTitle ?: title,
            mediaType = if (isVideo) "Highlight Video" else "Highlight Photo",
            timestampAgo = if (takenAtSeconds != null) "Public Highlight" else "Highlight",
            durationText = durationSeconds?.let { "${it}s" } ?: if (isVideo) "Video" else "Photo",
            approxSize = if (isVideo) "HD MP4" else "JPG",
            isSelected = true,
            mediaUrl = mediaUrl,
            mimeType = mimeType,
            thumbnailUrl = thumbnailUrl,
            highlightId = highlightId
        )
    }

    companion object {
        private val SHORTCODE_REGEX = Regex(
            """/(p|reel|reels|tv)/([A-Za-z0-9_-]+)""",
            RegexOption.IGNORE_CASE
        )

        private val RESERVED_PATHS = setOf(
            "p", "reel", "reels", "tv", "stories", "explore", "accounts", "direct", "legal", "share", "graphql", "api"
        )

        private val TRACKING_QUERY_PARAMS = setOf(
            "igsh", "igshid", "utm_source", "utm_medium", "utm_campaign", "utm_content", "fbclid", "rdid", "share_url"
        )

        private val EMBED_USER_AGENTS = listOf(
            "curl/8.5.0",
            "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"
        )

        private val VIDEO_EMBED_USER_AGENTS = listOf(
            HttpMediaHelper.MOBILE_USER_AGENT,
            "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"
        )

        private val EMBED_HEADERS = mapOf(
            "Referer" to "https://www.instagram.com/"
        )

        private const val IG_WEB_APP_ID = "936619743392459"
        private const val POST_WEB_INFO_DOC_ID = "8845758582119845"
        private const val POST_SHORTCODE_QUERY_HASH = "b3055c01b4b222b8a47dc12b090e4e64"
        private const val HIGHLIGHTS_TRAY_QUERY_HASH = "d4d88dc1500312af6f937f7b804c68c3"
        private const val HIGHLIGHT_REELS_QUERY_HASH = "45246d3fe16ccc6577e0bd297a5db1ab"
        private const val FAST_PUBLIC_PRECHECK_TIMEOUT_MS = 1800L
    }
}
