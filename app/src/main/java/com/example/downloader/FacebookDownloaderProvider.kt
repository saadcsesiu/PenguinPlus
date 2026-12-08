package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import java.io.File
import java.net.URI

/**
 * Facebook downloader provider backed by yt-dlp's Facebook extractor, FFmpeg,
 * canonical share-link resolution, and public HTML/Relay video extraction fallback.
 */
class FacebookDownloaderProvider(
    private val ytDlpEngine: YtDlpEngine,
    private val httpHelper: HttpMediaHelper
) : MediaProvider {
    override val platform: PlatformType = PlatformType.FACEBOOK

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        val host = extractHost(url)
        return host.endsWith("facebook.com") || host.endsWith("fb.watch") || host.endsWith("fb.com")
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val normalized = normalizeHttpUrl(url)
        if (subCategory.equals("Stories", ignoreCase = true) ||
            normalized.contains("/stories/", ignoreCase = true)
        ) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalized,
                errorMessage = "Facebook Stories require an authenticated account session and cannot be downloaded without login.",
                isUnsupportedReason = true
            )
        }

        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return UrlValidationResult(false, normalized, "Invalid Facebook URL format.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalized, "Please enter a valid http/https Facebook link.")
        }
        val host = uri.host?.lowercase().orEmpty()
        if (!host.endsWith("facebook.com") && !host.endsWith("fb.watch") && !host.endsWith("fb.com")) {
            return UrlValidationResult(false, normalized, "Not a recognized Facebook domain.")
        }
        val path = uri.path.orEmpty()
        if ((path.isBlank() || path == "/") && uri.query.isNullOrBlank()) {
            return UrlValidationResult(false, normalized, "Please paste a specific Facebook Reel, Watch, or public video link.")
        }
        return UrlValidationResult(isValid = true, normalizedUrl = normalized)
    }

    override suspend fun fetchMetadata(url: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            return Result.failure(IllegalStateException(validation.errorMessage ?: "Invalid Facebook link."))
        }
        val canonicalUrl = resolveCanonicalFacebookUrl(validation.normalizedUrl)
        val primary = runCatching {
            ytDlpEngine.fetchMetadata(
                url = canonicalUrl,
                platform = platform,
                subCategory = subCategory,
                extraOptions = ytDlpFacebookOptions(desktopUa = true)
            )
        }
        if (primary.isSuccess) return primary
        val err = primary.exceptionOrNull()
        if (err is CancellationException) throw err

        // Fallback to public HTML/Relay video extraction when yt-dlp encounters HTTP 400 or extraction failure
        return runCatching {
            val htmlMeta = extractPublicFacebookVideoMetadata(canonicalUrl, subCategory)
            htmlMeta ?: throw (err ?: IllegalStateException("Unable to inspect Facebook video link."))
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
            throw IllegalStateException(validation.errorMessage ?: "Unsupported Facebook link.")
        }

        val canonicalUrl = resolveCanonicalFacebookUrl(validation.normalizedUrl)

        val ytdlResult = runCatching {
            ytDlpEngine.download(
                taskId = taskId,
                url = canonicalUrl,
                platform = platform,
                subCategory = subCategory,
                resolution = resolution,
                titleHint = titleHint,
                workDir = workDir,
                extraOptions = ytDlpFacebookOptions(desktopUa = true),
                onProgress = onProgress
            )
        }
        if (ytdlResult.isSuccess) {
            return ytdlResult.getOrThrow()
        }
        var ytdlErr = ytdlResult.exceptionOrNull()
        if (ytdlErr is CancellationException) throw ytdlErr

        // If Meta rejected with HTTP 400/403 or format mismatch, retry once with Mobile Chrome UA & direct format fallback
        if (ytdlErr != null && isHttp400OrFormatFailure(ytdlErr)) {
            workDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            val mobileRetry = runCatching {
                ytDlpEngine.download(
                    taskId = taskId,
                    url = canonicalUrl,
                    platform = platform,
                    subCategory = subCategory,
                    resolution = resolution,
                    titleHint = titleHint,
                    workDir = workDir,
                    extraOptions = ytDlpFacebookOptions(desktopUa = false),
                    onProgress = onProgress
                )
            }
            if (mobileRetry.isSuccess) {
                return mobileRetry.getOrThrow()
            }
            val retryErr = mobileRetry.exceptionOrNull()
            if (retryErr is CancellationException) throw retryErr
            if (retryErr != null) ytdlErr = retryErr
        }

        // Public HTML / Relay JSON video fallback (accepts video/* streams only; never saves thumbnails as videos)
        val videoCandidate = findPublicFacebookVideoCandidate(canonicalUrl)
        if (videoCandidate != null) {
            val (candidate, pageTitle) = videoCandidate
            val ext = httpHelper.extensionForMime(candidate.mimeType)
            val artifact = httpHelper.downloadToFile(
                mediaUrl = candidate.url,
                destFile = File(workDir, "facebook_media.$ext"),
                expectedTitle = titleHint ?: pageTitle,
                fallbackMime = candidate.mimeType,
                extraHeaders = FACEBOOK_DOWNLOAD_HEADERS,
                onProgress = onProgress,
                isPaused = isPaused
            )
            return MediaDownloadResult(artifacts = listOf(artifact))
        }

        throw ytdlErr ?: MediaDownloadException(
            DownloadFailureReason.EXTRACTION_FAILURE,
            "Unable to download this Facebook link. Only public Reels and videos are supported without login."
        )
    }

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
    }

    internal suspend fun resolveCanonicalFacebookUrl(normalizedUrl: String): String {
        val uri = runCatching { URI(normalizedUrl) }.getOrNull() ?: return normalizedUrl
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        val shouldResolveRedirect = host.endsWith("fb.watch") ||
            host.endsWith("fb.com") ||
            path.contains("/share/", ignoreCase = true)

        val effectiveUrl = if (shouldResolveRedirect) {
            runCatching {
                httpHelper.resolveRedirectUrl(
                    normalizedUrl,
                    mapOf(
                        "User-Agent" to HttpMediaHelper.DESKTOP_USER_AGENT,
                        "Referer" to "https://www.facebook.com/"
                    )
                )
            }.getOrDefault(normalizedUrl)
        } else {
            normalizedUrl
        }

        return canonicalizeFacebookHost(effectiveUrl)
    }

    internal fun canonicalizeFacebookHost(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val host = uri.host?.lowercase().orEmpty()
        val targetHost = when {
            host == "m.facebook.com" || host == "mbasic.facebook.com" || host == "touch.facebook.com" || host == "web.facebook.com" ->
                "www.facebook.com"
            else -> return url
        }
        return runCatching {
            URI(
                uri.scheme ?: "https",
                uri.userInfo,
                targetHost,
                uri.port,
                uri.path,
                uri.query,
                null
            ).toString()
        }.getOrDefault(url)
    }

    internal fun extractVideoCandidatesFromFacebookHtml(html: String): List<HttpMediaHelper.HttpStreamCandidate> {
        val candidates = mutableListOf<HttpMediaHelper.HttpStreamCandidate>()
        val seen = mutableSetOf<String>()

        fun addVideoUrl(raw: String?) {
            val cleaned = httpHelper.cleanExtractedUrl(raw)
            if ((cleaned.startsWith("https://") || cleaned.startsWith("http://")) &&
                !isImageAssetUrl(cleaned) &&
                seen.add(cleaned)
            ) {
                candidates.add(HttpMediaHelper.HttpStreamCandidate(cleaned, "video/mp4"))
            }
        }

        // Priority order: HD Relay -> browser_native_hd -> hd_src -> playable_url -> browser_native_sd -> sd_src -> og:video
        FACEBOOK_RELAY_VIDEO_PATTERNS.forEach { regex ->
            regex.findAll(html).forEach { m ->
                addVideoUrl(m.groupValues.getOrNull(1))
            }
        }
        httpHelper.extractMediaCandidatesFromHtml(html, preferImage = false)
            .filter { it.mimeType.startsWith("video/") }
            .forEach { addVideoUrl(it.url) }

        return candidates
    }

    private suspend fun findPublicFacebookVideoCandidate(
        canonicalUrl: String
    ): Pair<HttpMediaHelper.HttpStreamCandidate, String?>? {
        val headerSets = listOf(
            mapOf(
                "User-Agent" to HttpMediaHelper.DESKTOP_USER_AGENT,
                "Referer" to "https://www.facebook.com/",
                "Sec-Fetch-Dest" to "document",
                "Sec-Fetch-Mode" to "navigate"
            ),
            mapOf(
                "User-Agent" to HttpMediaHelper.MOBILE_USER_AGENT,
                "Referer" to "https://m.facebook.com/"
            )
        )

        for (headers in headerSets) {
            val resp = runCatching {
                httpHelper.fetchTextWithHeaders(
                    url = canonicalUrl,
                    userAgent = headers["User-Agent"] ?: HttpMediaHelper.DESKTOP_USER_AGENT,
                    headers = headers
                )
            }.getOrNull() ?: continue
            if (resp.code !in 200..299 || resp.body.isBlank()) continue

            val videoCandidates = extractVideoCandidatesFromFacebookHtml(resp.body)
            if (videoCandidates.isNotEmpty()) {
                val title = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .find(resp.body)?.groupValues?.getOrNull(1)?.trim()
                return videoCandidates.first() to title
            }
        }

        val publicMeta = runCatching {
            httpHelper.inspectPublicPage(canonicalUrl, preferImage = false, extraHeaders = FACEBOOK_DOWNLOAD_HEADERS)
        }.getOrNull() ?: return null

        val firstVideo = publicMeta.mediaCandidates.firstOrNull { candidate ->
            candidate.mimeType.startsWith("video/") && !isImageAssetUrl(candidate.url)
        } ?: return null
        return firstVideo to publicMeta.title
    }

    private suspend fun extractPublicFacebookVideoMetadata(
        canonicalUrl: String,
        subCategory: String
    ): ResolvedMediaMetadata? {
        val found = findPublicFacebookVideoCandidate(canonicalUrl) ?: return null
        val (candidate, title) = found
        return ResolvedMediaMetadata(
            title = title ?: "Facebook $subCategory",
            platform = platform,
            subCategory = subCategory,
            originalUrl = canonicalUrl,
            directStreamUrl = candidate.url,
            mimeType = candidate.mimeType,
            mediaItems = listOf(
                ResolvedMediaItem(
                    title = title ?: "Facebook $subCategory",
                    url = candidate.url,
                    mimeType = candidate.mimeType,
                    ext = "mp4"
                )
            )
        )
    }

    private fun ytDlpFacebookOptions(desktopUa: Boolean): List<Pair<String, String?>> = listOf(
        "--user-agent" to if (desktopUa) HttpMediaHelper.DESKTOP_USER_AGENT else HttpMediaHelper.MOBILE_USER_AGENT,
        "--add-header" to "Referer:https://www.facebook.com/",
        "--add-header" to "Accept-Language:en-US,en;q=0.9"
    )

    private fun isHttp400OrFormatFailure(err: Throwable): Boolean {
        val msg = err.message?.lowercase().orEmpty()
        return msg.contains("400") ||
            msg.contains("bad request") ||
            msg.contains("403") ||
            msg.contains("format") ||
            msg.contains("extract")
    }

    private fun isImageAssetUrl(url: String): Boolean {
        val lowerPath = url.lowercase().substringBefore("?").substringBefore("#")
        return lowerPath.endsWith(".jpg") ||
            lowerPath.endsWith(".jpeg") ||
            lowerPath.endsWith(".png") ||
            lowerPath.endsWith(".webp") ||
            lowerPath.endsWith(".gif")
    }

    companion object {
        private val FACEBOOK_DOWNLOAD_HEADERS = mapOf(
            "User-Agent" to HttpMediaHelper.DESKTOP_USER_AGENT,
            "Referer" to "https://www.facebook.com/",
            "Origin" to "https://www.facebook.com"
        )

        private val FACEBOOK_RELAY_VIDEO_PATTERNS = listOf(
            Regex(""""playable_url_quality_hd"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""browser_native_hd_url"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""hd_src_no_ratelimit"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""hd_src"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""playable_url"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""browser_native_sd_url"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""sd_src_no_ratelimit"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""sd_src"\s*:\s*"(https?:[^"]+)"""")
        )
    }
}
