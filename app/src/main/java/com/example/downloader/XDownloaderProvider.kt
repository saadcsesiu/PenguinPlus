package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.net.URI
import kotlin.math.PI
import kotlin.math.floor

/**
 * X (formerly Twitter) downloader provider.
 *
 * Extraction order (never bypasses protected accounts, login gates, or DRM):
 * 1. Optional backend X API v2 proxy (GET /2/tweets/:id) when configured with an official Developer Bearer Token.
 * 2. yt-dlp's X/Twitter extractor via YtDlpEngine (default + syndication extractor fallback).
 * 3. Public X syndication endpoint (cdn.syndication.twimg.com/tweet-result) to extract real video_info MP4/HLS streams.
 * 4. Public OpenGraph/canonical media fallback — strictly rejecting video thumbnails when videos are requested.
 */
class XDownloaderProvider(
    private val ytDlpEngine: YtDlpEngine,
    private val httpHelper: HttpMediaHelper,
    private val backendTweetLookup: (suspend (tweetId: String) -> Result<String>)? = null
) : MediaProvider {
    override val platform: PlatformType = PlatformType.X

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        val host = extractHost(url)
        return isXHost(host)
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val normalized = normalizeHttpUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return UrlValidationResult(false, normalized, "Invalid X (Twitter) URL format.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalized, "Please enter a valid http/https X link.")
        }
        val host = uri.host?.lowercase().orEmpty()
        if (!isXHost(host)) {
            return UrlValidationResult(false, normalized, "Not a recognized X / Twitter domain.")
        }

        val path = uri.path.orEmpty()
        if (host == "t.co" || host.endsWith(".t.co")) {
            if (path.trim('/').isBlank()) {
                return UrlValidationResult(false, normalized, "Invalid t.co short link.")
            }
            return UrlValidationResult(isValid = true, normalizedUrl = normalized)
        }

        val statusMatch = STATUS_PATH_REGEX.find(path)
        if (statusMatch == null) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalized,
                errorMessage = "Please paste a specific X (Twitter) post link containing /status/ID.",
                isUnsupportedReason = true
            )
        }

        return UrlValidationResult(isValid = true, normalizedUrl = canonicalizeXUri(uri))
    }

    override suspend fun fetchMetadata(url: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            return Result.failure(
                MediaDownloadException(
                    if (validation.isUnsupportedReason) DownloadFailureReason.UNSUPPORTED_URL else DownloadFailureReason.INVALID_URL,
                    validation.errorMessage ?: "Invalid X URL."
                )
            )
        }

        val canonicalUrl = resolveShortXUrl(validation.normalizedUrl)
        val tweetId = extractTweetId(canonicalUrl)
        val preferPhotosOnly = subCategory.equals("Photos", ignoreCase = true)

        // 1. Try optional server-side X API v2 proxy if configured
        if (tweetId != null && backendTweetLookup != null) {
            val apiJson = backendTweetLookup.invoke(tweetId)
            if (apiJson.isSuccess) {
                val parsed = parseXApiV2Metadata(apiJson.getOrThrow(), canonicalUrl, subCategory)
                if (parsed != null) return Result.success(parsed)
            }
        }

        // 2. Try yt-dlp for public video / GIF posts (default + syndication extractor fallback)
        var ytdlError: Throwable? = null
        if (!preferPhotosOnly) {
            val ytdlMeta = runCatching {
                ytDlpEngine.fetchMetadata(
                    url = canonicalUrl,
                    platform = platform,
                    subCategory = subCategory,
                    extraOptions = ytDlpXOptions()
                )
            }
            if (ytdlMeta.isSuccess) return ytdlMeta
            val firstErr = ytdlMeta.exceptionOrNull()
            if (firstErr is CancellationException) throw firstErr

            val ytdlSyndication = runCatching {
                ytDlpEngine.fetchMetadata(
                    url = canonicalUrl,
                    platform = platform,
                    subCategory = subCategory,
                    extraOptions = ytDlpXSyndicationOptions()
                )
            }
            if (ytdlSyndication.isSuccess) return ytdlSyndication
            val secondErr = ytdlSyndication.exceptionOrNull()
            if (secondErr is CancellationException) throw secondErr
            ytdlError = secondErr ?: firstErr
        }

        // 3. Direct public X syndication JSON endpoint (extracts real video_info MP4/HLS variants)
        if (tweetId != null) {
            val syndicationJson = fetchSyndicationTweetJson(tweetId)
            if (syndicationJson != null) {
                val parsed = parseSyndicationTweetMetadata(syndicationJson, canonicalUrl, subCategory)
                if (parsed != null) return Result.success(parsed)
            }
        }

        // 4. Public OpenGraph fallback (never returns video thumbnails as video metadata)
        return runCatching {
            val publicMeta = httpHelper.inspectPublicPage(
                url = canonicalUrl,
                preferImage = preferPhotosOnly,
                extraHeaders = X_HEADERS
            )
            val filtered = filterPublicPageCandidates(publicMeta.mediaCandidates, subCategory)
            val first = filtered.firstOrNull()
                ?: throw buildHelpfulFailure(publicMeta, ytdlError)
            ResolvedMediaMetadata(
                title = publicMeta.title ?: "X Post Media",
                platform = platform,
                subCategory = subCategory,
                originalUrl = canonicalUrl,
                thumbnailUrl = publicMeta.thumbnailUrl,
                directStreamUrl = first.url,
                mimeType = first.mimeType,
                mediaItems = filtered.mapIndexed { idx, candidate ->
                    ResolvedMediaItem(
                        title = "${publicMeta.title ?: "X Media"} (${idx + 1})",
                        url = candidate.url,
                        mimeType = candidate.mimeType,
                        ext = httpHelper.extensionForMime(candidate.mimeType)
                    )
                }
            )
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
            throw MediaDownloadException(
                if (validation.isUnsupportedReason) DownloadFailureReason.UNSUPPORTED_URL else DownloadFailureReason.INVALID_URL,
                validation.errorMessage ?: "Invalid X URL."
            )
        }

        val canonicalUrl = resolveShortXUrl(validation.normalizedUrl)
        val tweetId = extractTweetId(canonicalUrl)
        val preferPhotosOnly = subCategory.equals("Photos", ignoreCase = true)

        // 1. Optional backend X API v2 proxy (supports multi-media tweets & quality selection)
        if (tweetId != null && backendTweetLookup != null) {
            val apiJson = backendTweetLookup.invoke(tweetId)
            if (apiJson.isSuccess) {
                val items = extractXApiV2MediaItems(apiJson.getOrThrow(), resolution, subCategory)
                if (items.isNotEmpty()) {
                    return downloadResolvedItems(
                        taskId = taskId,
                        items = items,
                        resolution = resolution,
                        titleHint = titleHint,
                        workDir = workDir,
                        onProgress = onProgress,
                        isPaused = isPaused
                    )
                }
            }
        }

        // 2. yt-dlp public X/Twitter video & GIF extraction (default + syndication extractor fallback)
        var ytdlError: Throwable? = null
        if (!preferPhotosOnly) {
            val ytdlResult = runCatching {
                ytDlpEngine.download(
                    taskId = taskId,
                    url = canonicalUrl,
                    platform = platform,
                    subCategory = subCategory,
                    resolution = resolution,
                    titleHint = titleHint,
                    workDir = workDir,
                    extraOptions = ytDlpXOptions(),
                    onProgress = onProgress
                )
            }
            if (ytdlResult.isSuccess) return ytdlResult.getOrThrow()
            val firstErr = ytdlResult.exceptionOrNull()
            if (firstErr is CancellationException) throw firstErr

            // Clean any partial artifacts and retry using yt-dlp's syndication API extractor
            workDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            val syndicationYtdlResult = runCatching {
                ytDlpEngine.download(
                    taskId = taskId,
                    url = canonicalUrl,
                    platform = platform,
                    subCategory = subCategory,
                    resolution = resolution,
                    titleHint = titleHint,
                    workDir = workDir,
                    extraOptions = ytDlpXSyndicationOptions(),
                    onProgress = onProgress
                )
            }
            if (syndicationYtdlResult.isSuccess) return syndicationYtdlResult.getOrThrow()
            val secondErr = syndicationYtdlResult.exceptionOrNull()
            if (secondErr is CancellationException) throw secondErr
            ytdlError = secondErr ?: firstErr
        }

        // 3. Direct public X syndication endpoint (extracts real video_info MP4/HLS variants)
        if (tweetId != null) {
            val syndicationJson = fetchSyndicationTweetJson(tweetId)
            if (syndicationJson != null) {
                val items = extractSyndicationMediaItems(syndicationJson, resolution, subCategory)
                if (items.isNotEmpty()) {
                    return downloadResolvedItems(
                        taskId = taskId,
                        items = items,
                        resolution = resolution,
                        titleHint = titleHint,
                        workDir = workDir,
                        onProgress = onProgress,
                        isPaused = isPaused
                    )
                }
            }
        }

        // 4. Public OpenGraph fallback (strictly filters out video thumbnails when videos are requested)
        val pageMeta = runCatching {
            httpHelper.inspectPublicPage(
                url = canonicalUrl,
                preferImage = preferPhotosOnly,
                extraHeaders = X_HEADERS
            )
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            throw buildHelpfulFailure(null, err, ytdlError)
        }

        val candidates = filterPublicPageCandidates(pageMeta.mediaCandidates, subCategory)
        if (candidates.isEmpty()) {
            throw buildHelpfulFailure(pageMeta, ytdlError)
        }

        val artifacts = candidates.take(4).mapIndexed { index, candidate ->
            val ext = httpHelper.extensionForMime(candidate.mimeType)
            val destFile = File(workDir, "x_media_${index + 1}.$ext")
            httpHelper.downloadToFile(
                mediaUrl = candidate.url,
                destFile = destFile,
                expectedTitle = titleHint ?: pageMeta.title ?: "X Media",
                fallbackMime = candidate.mimeType,
                extraHeaders = X_HEADERS,
                onProgress = onProgress,
                isPaused = isPaused
            )
        }
        return MediaDownloadResult(artifacts = artifacts)
    }

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
    }

    private suspend fun downloadResolvedItems(
        taskId: String,
        items: List<ResolvedMediaItem>,
        resolution: VideoResolution,
        titleHint: String?,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult {
        val artifacts = mutableListOf<DownloadedFileArtifact>()
        items.take(4).forEachIndexed { index, item ->
            val itemTitle = if (items.size > 1) "${titleHint ?: item.title} #${index + 1}" else (titleHint ?: item.title)
            val isHls = item.ext.equals("m3u8", ignoreCase = true) ||
                item.url.substringBefore("?").lowercase().endsWith(".m3u8")
            if (isHls) {
                val hlsDir = File(workDir, "hls_${index + 1}").apply { mkdirs() }
                val hlsRes = ytDlpEngine.download(
                    taskId = taskId,
                    url = item.url,
                    platform = platform,
                    subCategory = "Videos & GIFs",
                    resolution = resolution,
                    titleHint = itemTitle,
                    workDir = hlsDir,
                    extraOptions = ytDlpXOptions(),
                    onProgress = onProgress
                )
                artifacts.addAll(hlsRes.artifacts)
            } else {
                val destFile = File(workDir, "x_media_${index + 1}.${item.ext}")
                val art = httpHelper.downloadToFile(
                    mediaUrl = item.url,
                    destFile = destFile,
                    expectedTitle = itemTitle,
                    fallbackMime = item.mimeType,
                    extraHeaders = X_HEADERS,
                    onProgress = onProgress,
                    isPaused = isPaused
                )
                artifacts.add(art)
            }
        }
        return MediaDownloadResult(artifacts = artifacts)
    }

    private suspend fun fetchSyndicationTweetJson(tweetId: String): String? {
        val token = computeSyndicationToken(tweetId)
        val url = "https://cdn.syndication.twimg.com/tweet-result?id=$tweetId&lang=en&token=$token"
        val response = runCatching {
            httpHelper.fetchTextWithHeaders(
                url = url,
                userAgent = HttpMediaHelper.DESKTOP_USER_AGENT,
                headers = mapOf(
                    "Accept" to "application/json",
                    "Referer" to "https://platform.twitter.com/",
                    "Origin" to "https://platform.twitter.com"
                )
            )
        }.getOrNull() ?: return null
        if (response.code !in 200..299 || !response.body.trimStart().startsWith("{")) {
            return null
        }
        return response.body
    }

    internal fun computeSyndicationToken(tweetId: String): String {
        val idNum = tweetId.toDoubleOrNull() ?: return "x"
        val value = (idNum / 1e15) * PI
        if (value.isNaN() || value.isInfinite() || value <= 0.0) return "x"
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        var intPart = floor(value).toLong()
        var fracPart = value - intPart.toDouble()
        val sb = StringBuilder()
        if (intPart == 0L) {
            sb.append('0')
        } else {
            val intBuf = StringBuilder()
            while (intPart > 0L) {
                intBuf.append(digits[(intPart % 36L).toInt()])
                intPart /= 36L
            }
            sb.append(intBuf.reverse())
        }
        if (fracPart > 0.0) {
            repeat(12) {
                fracPart *= 36.0
                val d = floor(fracPart).toInt().coerceIn(0, 35)
                sb.append(digits[d])
                fracPart -= d.toDouble()
            }
        }
        return sb.toString().replace("0", "").ifBlank { "1" }
    }

    internal fun parseSyndicationTweetMetadata(
        rawJson: String,
        originalUrl: String,
        subCategory: String
    ): ResolvedMediaMetadata? {
        val items = extractSyndicationMediaItems(rawJson, VideoResolution.RES_1080P, subCategory)
        if (items.isEmpty()) return null
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val text = root.optString("text").trim().takeIf { it.isNotBlank() } ?: "X Post"
        val first = items.first()
        val formats = if (first.mimeType.startsWith("video/")) {
            listOf(
                VideoResolution.RES_360P,
                VideoResolution.RES_480P,
                VideoResolution.RES_720P,
                VideoResolution.RES_1080P
            ).map { res ->
                MediaFormatOption(
                    formatId = res.name,
                    label = res.label,
                    resolution = res,
                    ext = "mp4",
                    mimeType = "video/mp4"
                )
            }
        } else {
            emptyList()
        }
        return ResolvedMediaMetadata(
            title = text.take(80),
            platform = platform,
            subCategory = subCategory,
            originalUrl = originalUrl,
            availableFormats = formats,
            directStreamUrl = first.url,
            mimeType = first.mimeType,
            mediaItems = items
        )
    }

    internal fun extractSyndicationMediaItems(
        rawJson: String,
        resolution: VideoResolution,
        subCategory: String
    ): List<ResolvedMediaItem> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val tweetText = root.optString("text").trim().takeIf { it.isNotBlank() } ?: "X Media"
        val mediaArray = root.optJSONArray("mediaDetails") ?: return emptyList()

        val preferPhotosOnly = subCategory.equals("Photos", ignoreCase = true)
        val preferVideosOnly = subCategory.contains("Video", ignoreCase = true) || subCategory.contains("GIF", ignoreCase = true)
        val maxBitrate = maxBitrateFor(resolution)

        val items = mutableListOf<ResolvedMediaItem>()
        for (i in 0 until mediaArray.length()) {
            val mediaObj = mediaArray.optJSONObject(i) ?: continue
            val type = mediaObj.optString("type").lowercase()
            if (type == "photo" && !preferVideosOnly) {
                val photoUrl = mediaObj.optString("media_url_https").takeIf { it.startsWith("http") } ?: continue
                items.add(
                    ResolvedMediaItem(
                        title = tweetText.take(60),
                        url = photoUrl,
                        mimeType = "image/jpeg",
                        ext = "jpg"
                    )
                )
            } else if (!preferPhotosOnly && (type == "video" || type == "animated_gif")) {
                val variants = mediaObj.optJSONObject("video_info")?.optJSONArray("variants") ?: continue
                val mp4Variants = mutableListOf<Pair<Long, String>>()
                var hlsUrl: String? = null
                for (v in 0 until variants.length()) {
                    val variant = variants.optJSONObject(v) ?: continue
                    val contentType = variant.optString("content_type")
                    val vUrl = variant.optString("url").takeIf { it.startsWith("http") } ?: continue
                    if (contentType.equals("video/mp4", ignoreCase = true)) {
                        val bitrate = variant.optLong("bitrate", 0L)
                        mp4Variants.add(bitrate to vUrl)
                    } else if (contentType.contains("mpegurl", ignoreCase = true) && hlsUrl == null) {
                        hlsUrl = vUrl
                    }
                }
                val chosen = mp4Variants
                    .filter { it.first <= maxBitrate }
                    .maxByOrNull { it.first }
                    ?: mp4Variants.minByOrNull { it.first }
                if (chosen != null) {
                    items.add(
                        ResolvedMediaItem(
                            title = tweetText.take(60),
                            url = chosen.second,
                            mimeType = "video/mp4",
                            ext = "mp4"
                        )
                    )
                } else if (hlsUrl != null) {
                    items.add(
                        ResolvedMediaItem(
                            title = tweetText.take(60),
                            url = hlsUrl,
                            mimeType = "application/x-mpegURL",
                            ext = "m3u8"
                        )
                    )
                }
            }
        }
        return items
    }

    internal fun filterPublicPageCandidates(
        candidates: List<HttpMediaHelper.HttpStreamCandidate>,
        subCategory: String
    ): List<HttpMediaHelper.HttpStreamCandidate> {
        val preferPhotosOnly = subCategory.equals("Photos", ignoreCase = true)
        val preferVideosOnly = subCategory.contains("Video", ignoreCase = true) || subCategory.contains("GIF", ignoreCase = true)

        return when {
            preferPhotosOnly -> {
                val nonThumbImages = candidates.filter {
                    it.mimeType.startsWith("image/") && !isVideoThumbnailUrl(it.url)
                }
                nonThumbImages.ifEmpty { candidates.filter { it.mimeType.startsWith("image/") } }
            }
            preferVideosOnly -> {
                // Never fall back to video thumbnails (.jpg/.png poster frames) when downloading X videos/GIFs
                candidates.filter { isVideoCandidate(it) }
            }
            else -> {
                val videos = candidates.filter { isVideoCandidate(it) }
                if (videos.isNotEmpty()) {
                    videos
                } else {
                    candidates.filter { !isVideoThumbnailUrl(it.url) }
                }
            }
        }
    }

    private fun isVideoCandidate(candidate: HttpMediaHelper.HttpStreamCandidate): Boolean {
        if (isVideoThumbnailUrl(candidate.url)) return false
        val path = candidate.url.lowercase().substringBefore("?").substringBefore("#")
        return candidate.mimeType.startsWith("video/") ||
            candidate.mimeType.contains("mpegurl", ignoreCase = true) ||
            path.endsWith(".mp4") ||
            path.endsWith(".m3u8") ||
            path.endsWith(".webm")
    }

    private fun isVideoThumbnailUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("ext_tw_video_thumb") ||
            lower.contains("amplify_video_thumb") ||
            lower.contains("tweet_video_thumb")
    }

    internal suspend fun resolveShortXUrl(normalizedUrl: String): String {
        val uri = runCatching { URI(normalizedUrl) }.getOrNull() ?: return normalizedUrl
        val host = uri.host?.lowercase().orEmpty()
        if (host != "t.co" && !host.endsWith(".t.co")) return normalizedUrl

        val resolved = runCatching { httpHelper.resolveRedirectUrl(normalizedUrl, X_HEADERS) }.getOrNull()
            ?: return normalizedUrl
        val resolvedUri = runCatching { URI(resolved) }.getOrNull() ?: return resolved
        if (!isXHost(resolvedUri.host?.lowercase().orEmpty())) {
            throw MediaDownloadException(
                DownloadFailureReason.UNSUPPORTED_URL,
                "Short t.co link redirected outside X (Twitter)."
            )
        }
        return canonicalizeXUri(resolvedUri)
    }

    internal fun canonicalizeXUri(uri: URI): String {
        val path = uri.path.orEmpty()
        return "https://x.com$path"
    }

    internal fun extractTweetId(url: String): String? {
        return STATUS_PATH_REGEX.find(url)?.groupValues?.getOrNull(1)
    }

    internal fun parseXApiV2Metadata(
        rawJson: String,
        originalUrl: String,
        subCategory: String
    ): ResolvedMediaMetadata? {
        val items = extractXApiV2MediaItems(rawJson, VideoResolution.RES_1080P, subCategory)
        if (items.isEmpty()) return null
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val text = root.optJSONObject("data")?.optString("text")?.trim()?.takeIf { it.isNotBlank() } ?: "X Post"
        val first = items.first()
        val formats = if (first.mimeType.startsWith("video/")) {
            listOf(
                VideoResolution.RES_360P,
                VideoResolution.RES_480P,
                VideoResolution.RES_720P,
                VideoResolution.RES_1080P
            ).map { res ->
                MediaFormatOption(
                    formatId = res.name,
                    label = res.label,
                    resolution = res,
                    ext = "mp4",
                    mimeType = "video/mp4"
                )
            }
        } else {
            emptyList()
        }
        return ResolvedMediaMetadata(
            title = text.take(80),
            platform = platform,
            subCategory = subCategory,
            originalUrl = originalUrl,
            availableFormats = formats,
            directStreamUrl = first.url,
            mimeType = first.mimeType,
            mediaItems = items
        )
    }

    internal fun extractXApiV2MediaItems(
        rawJson: String,
        resolution: VideoResolution,
        subCategory: String
    ): List<ResolvedMediaItem> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val tweetText = root.optJSONObject("data")?.optString("text")?.trim()?.takeIf { it.isNotBlank() } ?: "X Media"
        val mediaArray = root.optJSONObject("includes")?.optJSONArray("media") ?: return emptyList()

        val preferPhotosOnly = subCategory.equals("Photos", ignoreCase = true)
        val preferVideosOnly = subCategory.contains("Video", ignoreCase = true) || subCategory.contains("GIF", ignoreCase = true)
        val maxBitrate = maxBitrateFor(resolution)

        val items = mutableListOf<ResolvedMediaItem>()
        for (i in 0 until mediaArray.length()) {
            val mediaObj = mediaArray.optJSONObject(i) ?: continue
            val type = mediaObj.optString("type").lowercase()
            if (type == "photo" && !preferVideosOnly) {
                val photoUrl = mediaObj.optString("url").takeIf { it.startsWith("http") } ?: continue
                items.add(
                    ResolvedMediaItem(
                        title = tweetText.take(60),
                        url = photoUrl,
                        mimeType = "image/jpeg",
                        ext = "jpg"
                    )
                )
            } else if (!preferPhotosOnly && (type == "video" || type == "animated_gif")) {
                val variants = mediaObj.optJSONArray("variants") ?: continue
                val mp4Variants = mutableListOf<Pair<Long, String>>()
                for (v in 0 until variants.length()) {
                    val variant = variants.optJSONObject(v) ?: continue
                    if (variant.optString("content_type").equals("video/mp4", ignoreCase = true)) {
                        val vUrl = variant.optString("url").takeIf { it.startsWith("http") } ?: continue
                        val bitrate = variant.optLong("bitrate", 0L)
                        mp4Variants.add(bitrate to vUrl)
                    }
                }
                val chosen = mp4Variants
                    .filter { it.first <= maxBitrate }
                    .maxByOrNull { it.first }
                    ?: mp4Variants.minByOrNull { it.first }
                if (chosen != null) {
                    items.add(
                        ResolvedMediaItem(
                            title = tweetText.take(60),
                            url = chosen.second,
                            mimeType = "video/mp4",
                            ext = "mp4"
                        )
                    )
                }
            }
        }
        return items
    }

    private fun maxBitrateFor(resolution: VideoResolution): Long {
        return when (resolution) {
            VideoResolution.RES_360P -> 900_000L
            VideoResolution.RES_480P -> 1_500_000L
            VideoResolution.RES_720P -> 2_600_000L
            VideoResolution.RES_1080P, VideoResolution.RES_4K -> Long.MAX_VALUE
        }
    }

    private fun ytDlpXOptions(): List<Pair<String, String?>> = listOf(
        "--user-agent" to HttpMediaHelper.MOBILE_USER_AGENT,
        "--add-header" to "Referer:https://x.com/"
    )

    private fun ytDlpXSyndicationOptions(): List<Pair<String, String?>> = listOf(
        "--user-agent" to HttpMediaHelper.DESKTOP_USER_AGENT,
        "--add-header" to "Referer:https://x.com/",
        "--extractor-args" to "twitter:api=syndication"
    )

    private fun isXHost(host: String): Boolean {
        return host == "x.com" ||
            host.endsWith(".x.com") ||
            host == "twitter.com" ||
            host.endsWith(".twitter.com") ||
            host == "t.co" ||
            host.endsWith(".t.co") ||
            host == "fxtwitter.com" ||
            host.endsWith(".fxtwitter.com") ||
            host == "vxtwitter.com" ||
            host.endsWith(".vxtwitter.com")
    }

    private fun buildHelpfulFailure(
        pageMeta: HttpMediaHelper.PublicPageMetadata?,
        primaryError: Throwable?,
        secondaryError: Throwable? = null
    ): MediaDownloadException {
        val raw = listOfNotNull(primaryError?.message, secondaryError?.message).joinToString(" | ")
        val lower = raw.lowercase()
        return when {
            lower.contains("429") || lower.contains("rate") ->
                MediaDownloadException(
                    DownloadFailureReason.RATE_LIMITED,
                    "X temporarily rate-limited anonymous requests (HTTP 429). Please wait and try again."
                )
            lower.contains("404") || lower.contains("not found") || lower.contains("deleted") ->
                MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    "This X post is unavailable or has been deleted."
                )
            lower.contains("protected") || lower.contains("private") || lower.contains("nsfw") ||
                lower.contains("sensitive") || lower.contains("suspended") ->
                MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    "This X post is protected, restricted by the author, or requires account sign-in."
                )
            pageMeta?.loginWallDetected == true || lower.contains("login") || lower.contains("401") ||
                lower.contains("403") || lower.contains("bearer") || lower.contains("cookie") ->
                MediaDownloadException(
                    DownloadFailureReason.API_AUTH_OR_CREDENTIAL_REQUIRED,
                    "X blocked anonymous extraction. Official X API v2 requires a Developer Bearer Token configured on a backend proxy, or a public post accessible without login."
                )
            raw.isNotBlank() ->
                classifyNetworkOrServerException("X", primaryError ?: secondaryError!!)
            else ->
                MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "No downloadable video, GIF, or photo was exposed on this X post."
                )
        }
    }

    companion object {
        private val STATUS_PATH_REGEX = Regex("""/(?:[^/]+/)?status(?:es)?/(\d{5,25})""", RegexOption.IGNORE_CASE)
        private val X_HEADERS = mapOf(
            "Referer" to "https://x.com/",
            "Origin" to "https://x.com"
        )
    }
}
