package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Isolated downloader for Instagram Video & Reels posts.
 *
 * Keeps Photos, Carousels, Profile Pictures, and Highlights untouched in [InstagramDownloaderProvider].
 * Provides:
 * - Single-flight cached public metadata extraction (SSR /embed/captioned/ + CSRF-seeded GraphQL)
 * - Per-canonical-URL / per-shortcode HTTP 429 cooldown with ZERO retries
 * - Bounded public pre-check timeout (<2500ms) in live download mode before falling back to yt-dlp
 * - Single expired-CDN (401/403) URL refresh retry and MP4 dimension/integrity verification
 */
internal class InstagramVideoDownloader(
    private val ytDlpEngine: YtDlpEngine,
    private val httpHelper: HttpMediaHelper,
    private val metadataCache: MediaMetadataCache,
    private val clock: () -> Long = System::currentTimeMillis
) {

    private val platform: PlatformType = PlatformType.INSTAGRAM
    private val rateLimitCooldownUntilByKey = ConcurrentHashMap<String, Long>()

    suspend fun fetchMetadata(
        canonicalUrl: String,
        subCategory: String
    ): Result<ResolvedMediaMetadata> {
        ensureNotRateLimited(canonicalUrl)?.let { return Result.failure(it) }

        metadataCache.getResolvedMetadata(platform, subCategory, canonicalUrl)?.let { cached ->
            DownloaderLogger.info(
                stage = "ig_video_meta_cache_hit",
                platform = platform,
                url = canonicalUrl
            )
            return Result.success(cached)
        }

        return metadataCache.runSingleFlight(singleFlightKey(canonicalUrl)) {
            ensureNotRateLimited(canonicalUrl)?.let { return@runSingleFlight Result.failure(it) }
            metadataCache.getResolvedMetadata(platform, subCategory, canonicalUrl)?.let { cached ->
                return@runSingleFlight Result.success(cached)
            }

            var fastPublicFailure: Throwable? = null
            var parsedPublicPost: InstagramPublicParser.ParsedInstagramPost? = null

            val publicMetaAttempt = runCatching {
                val parsedPost = inspectPublicVideoPost(canonicalUrl)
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
                    return@runSingleFlight Result.success(resolvedMeta)
                }
            } else {
                val err = publicMetaAttempt.exceptionOrNull()
                if (err is CancellationException) throw err
                fastPublicFailure = err
            }

            if (isRateLimitedError(fastPublicFailure)) {
                recordRateLimitCooldown(canonicalUrl)
            }

            if (isTerminalPublicFailure(fastPublicFailure, parsedPublicPost)) {
                val finalErr = fastPublicFailure ?: buildPostFailure(parsedPublicPost!!, null)
                return@runSingleFlight Result.failure(finalErr)
            }

            var ytdlFailure: Throwable? = null
            if (InstagramDownloaderProvider.extractShortcode(canonicalUrl) != null) {
                val ytdlMeta = runCatching {
                    ytDlpEngine.fetchMetadata(
                        url = canonicalUrl,
                        platform = platform,
                        subCategory = subCategory,
                        extraOptions = ytDlpInstagramVideoOptions()
                    )
                }
                if (ytdlMeta.isSuccess) {
                    val meta = ytdlMeta.getOrThrow()
                    metadataCache.putResolvedMetadata(platform, subCategory, canonicalUrl, meta)
                    return@runSingleFlight Result.success(meta)
                }
                val err = ytdlMeta.exceptionOrNull()
                if (err is CancellationException) throw err
                ytdlFailure = err
                if (isRateLimitedError(err)) {
                    recordRateLimitCooldown(canonicalUrl)
                    return@runSingleFlight Result.failure(
                        MediaDownloadException(
                            DownloadFailureReason.RATE_LIMITED,
                            RATE_LIMIT_MESSAGE,
                            err
                        )
                    )
                }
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
            Result.failure(finalError)
        }
    }

    suspend fun download(
        taskId: String,
        canonicalUrl: String,
        subCategory: String,
        resolution: VideoResolution,
        titleHint: String?,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult {
        ensureNotRateLimited(canonicalUrl)?.let { throw it }

        DownloaderLogger.info(
            stage = "ig_video_download_start",
            platform = platform,
            url = canonicalUrl,
            details = mapOf("taskId" to taskId.take(8), "subCategory" to subCategory)
        )

        var parsedPost: InstagramPublicParser.ParsedInstagramPost? = null
        var fastPublicFailure: Throwable? = null
        var ytdlFailure: Throwable? = null

        // 1. Reuse cached stream candidates from recent metadata resolution if fresh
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

        // 2. Bounded fast public inspection (single-flight deduplicated) BEFORE yt-dlp fallback
        if (parsedPost == null || parsedPost.items.isEmpty()) {
            val publicResult = withTimeoutOrNull(FAST_PUBLIC_PRECHECK_TIMEOUT_MS) {
                metadataCache.runSingleFlight(singleFlightKey("dl::$canonicalUrl")) {
                    runCatching { inspectPublicVideoPost(canonicalUrl) }
                }
            }
            if (publicResult == null) {
                DownloaderLogger.info(
                    stage = "ig_video_public_precheck_timeout",
                    platform = platform,
                    url = canonicalUrl,
                    details = mapOf("taskId" to taskId.take(8), "budgetMs" to FAST_PUBLIC_PRECHECK_TIMEOUT_MS)
                )
            } else if (publicResult.isSuccess) {
                parsedPost = publicResult.getOrNull()
                if (parsedPost != null && parsedPost.items.isNotEmpty()) {
                    metadataCache.putResolvedMetadata(
                        platform,
                        subCategory,
                        canonicalUrl,
                        buildResolvedMetadataFromParsed(canonicalUrl, subCategory, parsedPost)
                    )
                }
            } else {
                val err = publicResult.exceptionOrNull()
                if (err is CancellationException) throw err
                fastPublicFailure = err
            }
        }

        if (isRateLimitedError(fastPublicFailure)) {
            recordRateLimitCooldown(canonicalUrl)
        }

        // 3. Fail fast on definitive terminal errors (HTTP 429 rate-limit, deleted/404, private account)
        if (isTerminalPublicFailure(fastPublicFailure, parsedPost)) {
            metadataCache.invalidateUrl(canonicalUrl)
            throw (fastPublicFailure ?: buildPostFailure(parsedPost!!, null))
        }

        // 4. Invoke yt-dlp fallback ONLY when fast public HTTP inspection yielded no video stream
        if ((parsedPost == null || parsedPost.items.isEmpty()) &&
            InstagramDownloaderProvider.extractShortcode(canonicalUrl) != null
        ) {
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
                    extraOptions = ytDlpInstagramVideoOptions(),
                    onProgress = onProgress
                )
            }
            if (ytdlResult.isSuccess) {
                return ytdlResult.getOrThrow()
            }
            val ytdlErr = ytdlResult.exceptionOrNull()
            if (ytdlErr is CancellationException) throw ytdlErr
            ytdlFailure = ytdlErr
            if (isRateLimitedError(ytdlErr)) {
                recordRateLimitCooldown(canonicalUrl)
                metadataCache.invalidateUrl(canonicalUrl)
                throw MediaDownloadException(
                    DownloadFailureReason.RATE_LIMITED,
                    RATE_LIMIT_MESSAGE,
                    ytdlErr
                )
            }
        }

        val resolvedPost = parsedPost ?: run {
            metadataCache.invalidateUrl(canonicalUrl)
            val errToThrow = fastPublicFailure
            if (errToThrow is Exception) {
                throw mapFailureException(errToThrow, ytdlFailure)
            }
            throw (ytdlFailure ?: IllegalStateException("Unable to inspect Instagram Reel/video."))
        }
        if (resolvedPost.items.isEmpty()) {
            metadataCache.invalidateUrl(canonicalUrl)
            throw buildPostFailure(resolvedPost, ytdlFailure)
        }

        var activeParsedPost: InstagramPublicParser.ParsedInstagramPost = resolvedPost
        val imgIndex = InstagramDownloaderProvider.extractImgIndex(canonicalUrl)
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
                artifacts.add(enrichDownloadedVideoArtifact(downloadedArtifact))
                index++
            } catch (e: MediaDownloadException) {
                if (e.reason == DownloadFailureReason.RATE_LIMITED) {
                    recordRateLimitCooldown(canonicalUrl)
                    metadataCache.invalidateUrl(canonicalUrl)
                    throw e
                }
                val isExpiredCdn = e.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED &&
                    !retriedExpiredCdn &&
                    (e.message.contains("403") || e.message.contains("401"))
                if (isExpiredCdn) {
                    retriedExpiredCdn = true
                    metadataCache.invalidateUrl(canonicalUrl)
                    activeParsedPost = inspectPublicVideoPost(canonicalUrl)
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
                        artifacts.add(enrichDownloadedVideoArtifact(retryDownloaded))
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

    internal suspend fun inspectPublicVideoPost(
        canonicalUrl: String
    ): InstagramPublicParser.ParsedInstagramPost {
        val targets = InstagramDownloaderProvider.buildPublicInspectionTargets(
            canonicalUrl = canonicalUrl,
            preferImage = false
        )
        var bestTitle: String? = null
        var bestThumb: String? = null
        var fallbackImageResult: InstagramPublicParser.ParsedInstagramPost? = null
        var sawPublicPostPage = false
        var sawSchemaChanged = false
        var sawHttp400BadRequest = false
        var sawEmbedOrApiLoginGate = false
        var sawUnavailable = false
        var sawPrivate = false
        var sawHttpServerError = false
        var lastIoError: IOException? = null
        var hostUnreachable = false
        val collectedSetCookies = linkedSetOf<String>()

        targetLoop@ for (targetUrl in targets) {
            val isEmbedTarget = targetUrl.contains("/embed", ignoreCase = true)
            for (ua in VIDEO_EMBED_USER_AGENTS) {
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
                    429 -> {
                        recordRateLimitCooldown(canonicalUrl)
                        throw MediaDownloadException(
                            DownloadFailureReason.RATE_LIMITED,
                            RATE_LIMIT_MESSAGE
                        )
                    }
                    404, 410 -> {
                        sawUnavailable = true
                        break@targetLoop
                    }
                    400 -> {
                        sawHttp400BadRequest = true
                        continue
                    }
                    401, 403 -> {
                        sawEmbedOrApiLoginGate = true
                        break@targetLoop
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
                    sawEmbedOrApiLoginGate = true
                    break@targetLoop
                }

                val parsed = InstagramPublicParser.parseEmbedPostHtml(resp.body, preferImage = false)
                if (parsed.title != null && bestTitle == null) bestTitle = parsed.title
                if (parsed.thumbnailUrl != null && bestThumb == null) bestThumb = parsed.thumbnailUrl

                when (parsed.pageStatus) {
                    InstagramPublicParser.PageStatus.UNAVAILABLE -> {
                        sawUnavailable = true
                        break@targetLoop
                    }
                    InstagramPublicParser.PageStatus.PRIVATE_ACCOUNT -> {
                        sawPrivate = true
                        break@targetLoop
                    }
                    InstagramPublicParser.PageStatus.LOGIN_REQUIRED -> {
                        sawEmbedOrApiLoginGate = true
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
                    if (enriched.items.any { it.mimeType.startsWith("video/", ignoreCase = true) }) {
                        return enriched
                    }
                    if (fallbackImageResult == null) {
                        fallbackImageResult = enriched
                    }
                }

                if (isEmbedTarget &&
                    (sawPublicPostPage || parsed.pageStatus == InstagramPublicParser.PageStatus.LOGIN_REQUIRED)
                ) {
                    break@targetLoop
                }
            }
        }

        if (!hostUnreachable && !sawPrivate && !sawUnavailable) {
            val gqlOutcome = fetchPublicPostGraphql(
                canonicalUrl = canonicalUrl,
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

        // Allow /p/ photo posts pasted in the default Video/Reels tab, but never silently
        // downgrade /reel/ URLs to cover images.
        if (fallbackImageResult != null && !canonicalUrl.contains("/reel/", ignoreCase = true)) {
            return fallbackImageResult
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
        if (sawHttpServerError && !sawEmbedOrApiLoginGate) {
            throw MediaDownloadException(
                DownloadFailureReason.PROVIDER_UNAVAILABLE,
                "Instagram returned a temporary server error while loading this public Reel/video. Please try again."
            )
        }
        if (lastIoError != null && !sawEmbedOrApiLoginGate) {
            throw lastIoError
        }

        return InstagramPublicParser.ParsedInstagramPost(
            title = bestTitle,
            thumbnailUrl = bestThumb,
            ownerUsername = null,
            items = emptyList(),
            pageStatus = if (sawEmbedOrApiLoginGate) {
                InstagramPublicParser.PageStatus.LOGIN_REQUIRED
            } else {
                InstagramPublicParser.PageStatus.AVAILABLE
            }
        )
    }

    private suspend fun fetchPublicPostGraphql(
        canonicalUrl: String,
        seedCookies: List<String>
    ): GraphqlFetchOutcome {
        val (_, shortcode) = InstagramDownloaderProvider.extractShortcode(canonicalUrl)
            ?: return GraphqlFetchOutcome()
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
                429 -> {
                    recordRateLimitCooldown(canonicalUrl)
                    throw MediaDownloadException(
                        DownloadFailureReason.RATE_LIMITED,
                        RATE_LIMIT_MESSAGE
                    )
                }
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

            val parsed = InstagramPublicParser.parsePublicPostGraphqlJson(resp.body, preferImage = false)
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

    private fun ensureNotRateLimited(canonicalUrl: String): MediaDownloadException? {
        val key = cooldownKey(canonicalUrl)
        val until = rateLimitCooldownUntilByKey[key] ?: return null
        val remainingMs = until - clock()
        if (remainingMs <= 0L) {
            rateLimitCooldownUntilByKey.remove(key, until)
            return null
        }
        val remainingSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
        DownloaderLogger.warn(
            stage = "ig_video_rate_limit_cooldown",
            platform = platform,
            url = canonicalUrl,
            details = mapOf("remainingSec" to remainingSec)
        )
        return MediaDownloadException(
            DownloadFailureReason.RATE_LIMITED,
            "Instagram temporarily rate-limited this link (HTTP 429). Wait ${remainingSec}s before retrying."
        )
    }

    private fun recordRateLimitCooldown(canonicalUrl: String) {
        rateLimitCooldownUntilByKey[cooldownKey(canonicalUrl)] = clock() + RATE_LIMIT_COOLDOWN_MS
    }

    private fun cooldownKey(canonicalUrl: String): String {
        val shortcode = InstagramDownloaderProvider.extractShortcode(canonicalUrl)
        return shortcode?.let { "${it.first}:${it.second}" } ?: canonicalUrl.trim().trimEnd('/')
    }

    private fun singleFlightKey(canonicalUrl: String): String =
        "ig_video::${canonicalUrl.trim().trimEnd('/')}"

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

    private fun enrichDownloadedVideoArtifact(artifact: DownloadedFileArtifact): DownloadedFileArtifact {
        if (!artifact.mimeType.startsWith("video/", ignoreCase = true)) {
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

    private fun isRateLimitedError(error: Throwable?): Boolean {
        val reason = (error as? MediaDownloadException)?.reason
        if (reason == DownloadFailureReason.RATE_LIMITED) return true
        val msg = error?.message.orEmpty()
        return msg.contains("429") || msg.contains("rate-limit", ignoreCase = true) ||
            msg.contains("rate limit", ignoreCase = true)
    }

    private fun isTerminalPublicFailure(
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
                    RATE_LIMIT_MESSAGE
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
                    "No public downloadable video stream found on this Instagram Reel/video."
                )
        }
    }

    private fun mapFailureException(fallbackError: Exception, ytdlFailure: Throwable?): Exception {
        if (fallbackError is MediaDownloadException) return fallbackError
        if (fallbackError is IOException && fallbackError.message?.contains("429") == true) {
            return MediaDownloadException(
                DownloadFailureReason.RATE_LIMITED,
                RATE_LIMIT_MESSAGE,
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

    private fun ytDlpInstagramVideoOptions(): List<Pair<String, String?>> = listOf(
        "--no-check-formats" to null,
        "--socket-timeout" to "15",
        "--add-header" to "Referer:https://www.instagram.com/"
    )

    private fun sanitizeFileBase(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "instagram_media" }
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

    companion object {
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
        private const val FAST_PUBLIC_PRECHECK_TIMEOUT_MS = 2000L
        private const val RATE_LIMIT_COOLDOWN_MS = 45_000L
        private const val RATE_LIMIT_MESSAGE =
            "Instagram temporarily rate-limited requests (HTTP 429). Please wait and try again."
    }
}
