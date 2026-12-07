package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import java.io.File
import java.net.URI

/**
 * TikTok downloader provider.
 *
 * Research note: Audited https://tikdownloader.io/en — it is a consumer web tool with
 * no public developer API or official API documentation. Penguin Plus never fabricates
 * undocumented endpoints or scrapes third-party web tools; it resolves short share links
 * (vm.tiktok.com / vt.tiktok.com / /t/), uses yt-dlp's TikTok extractor for public videos
 * and audio, and falls back to public __UNIVERSAL_DATA_FOR_REHYDRATION__ / OpenGraph
 * metadata exposed without login or anti-bot bypass.
 */
class TikTokDownloaderProvider(
    private val ytDlpEngine: YtDlpEngine,
    private val httpHelper: HttpMediaHelper
) : MediaProvider {
    override val platform: PlatformType = PlatformType.TIKTOK

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        val host = extractHost(url)
        return host.endsWith("tiktok.com")
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val normalized = normalizeHttpUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return UrlValidationResult(false, normalized, "Invalid TikTok URL format.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalized, "Please enter a valid http/https TikTok link.")
        }
        val host = uri.host?.lowercase().orEmpty()
        if (!host.endsWith("tiktok.com")) {
            return UrlValidationResult(false, normalized, "Not a recognized TikTok domain.")
        }
        val path = uri.path.orEmpty()
        if (path.isBlank() || path == "/") {
            return UrlValidationResult(false, normalized, "Please paste a specific TikTok video or vm.tiktok.com share link.")
        }
        return UrlValidationResult(isValid = true, normalizedUrl = stripTrackingParams(uri))
    }

    override suspend fun fetchMetadata(url: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            return Result.failure(
                MediaDownloadException(DownloadFailureReason.INVALID_URL, validation.errorMessage ?: "Invalid TikTok link.")
            )
        }

        val resolvedUrl = resolveShortShareUrl(validation.normalizedUrl)
        val preferAudio = subCategory.contains("Audio", ignoreCase = true)
        val isPhoto = resolvedUrl.contains("/photo/", ignoreCase = true)

        var ytdlFailure: Throwable? = null
        if (!isPhoto) {
            val ytdlMeta = runCatching {
                ytDlpEngine.fetchMetadata(
                    url = resolvedUrl,
                    platform = platform,
                    subCategory = subCategory,
                    extraOptions = ytDlpTikTokOptions()
                )
            }
            if (ytdlMeta.isSuccess) return ytdlMeta
            val err = ytdlMeta.exceptionOrNull()
            if (err is CancellationException) throw err
            ytdlFailure = err
        }

        return runCatching {
            val publicMeta = httpHelper.inspectPublicPage(
                url = resolvedUrl,
                preferImage = isPhoto,
                extraHeaders = TIKTOK_HEADERS
            )
            val candidate = selectCandidate(publicMeta.mediaCandidates, preferAudio, isPhoto)
                ?: throw buildHelpfulFailure(publicMeta, ytdlFailure, isPhoto)

            ResolvedMediaMetadata(
                title = publicMeta.title ?: "TikTok Media",
                platform = platform,
                subCategory = subCategory,
                originalUrl = resolvedUrl,
                thumbnailUrl = publicMeta.thumbnailUrl,
                directStreamUrl = candidate.url,
                mimeType = candidate.mimeType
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
            throw MediaDownloadException(DownloadFailureReason.INVALID_URL, validation.errorMessage ?: "Invalid TikTok URL.")
        }

        val resolvedUrl = resolveShortShareUrl(validation.normalizedUrl)
        val preferAudio = subCategory.contains("Audio", ignoreCase = true)
        val isPhotoSlideshowUrl = resolvedUrl.contains("/photo/", ignoreCase = true)

        var ytdlFailure: Throwable? = null
        if (!isPhotoSlideshowUrl) {
            val ytdlResult = runCatching {
                ytDlpEngine.download(
                    taskId = taskId,
                    url = resolvedUrl,
                    platform = platform,
                    subCategory = subCategory,
                    resolution = resolution,
                    titleHint = titleHint,
                    workDir = workDir,
                    extraOptions = ytDlpTikTokOptions(),
                    onProgress = onProgress
                )
            }
            if (ytdlResult.isSuccess) {
                return ytdlResult.getOrThrow()
            }
            val err = ytdlResult.exceptionOrNull()
            if (err is CancellationException) throw err
            ytdlFailure = err
        }

        val pageMeta = runCatching {
            httpHelper.inspectPublicPage(
                url = resolvedUrl,
                preferImage = isPhotoSlideshowUrl,
                extraHeaders = TIKTOK_HEADERS
            )
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            throw buildHelpfulFailure(null, err, isPhotoSlideshowUrl, ytdlFailure)
        }

        val filteredCandidates = filterCandidates(pageMeta.mediaCandidates, preferAudio, isPhotoSlideshowUrl)
        if (filteredCandidates.isEmpty()) {
            throw buildHelpfulFailure(pageMeta, ytdlFailure, isPhotoSlideshowUrl)
        }

        val artifacts = mutableListOf<DownloadedFileArtifact>()
        filteredCandidates.take(if (isPhotoSlideshowUrl) 10 else 1).forEachIndexed { index, candidate ->
            val ext = httpHelper.extensionForMime(candidate.mimeType)
            val destFile = File(workDir, "tiktok_${index + 1}.$ext")
            val artifact = httpHelper.downloadToFile(
                mediaUrl = candidate.url,
                destFile = destFile,
                expectedTitle = titleHint ?: pageMeta.title,
                fallbackMime = candidate.mimeType,
                extraHeaders = TIKTOK_HEADERS,
                onProgress = onProgress,
                isPaused = isPaused
            )
            artifacts.add(artifact)
        }
        return MediaDownloadResult(artifacts = artifacts)
    }

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
    }

    internal suspend fun resolveShortShareUrl(normalizedUrl: String): String {
        val uri = runCatching { URI(normalizedUrl) }.getOrNull() ?: return normalizedUrl
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty().lowercase()
        val needsRedirect = host.startsWith("vm.") || host.startsWith("vt.") || path.startsWith("/t/")
        if (!needsRedirect) return normalizedUrl

        val resolved = runCatching { httpHelper.resolveRedirectUrl(normalizedUrl, TIKTOK_HEADERS) }.getOrNull()
            ?: return normalizedUrl
        val resolvedUri = runCatching { URI(resolved) }.getOrNull() ?: return resolved
        return stripTrackingParams(resolvedUri)
    }

    internal fun stripTrackingParams(uri: URI): String {
        val keptParams = uri.rawQuery
            ?.split("&")
            ?.filter { param ->
                val key = param.substringBefore("=").lowercase()
                key.isNotBlank() && key !in TRACKING_PARAMS
            }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString("&")
        val scheme = uri.scheme?.lowercase() ?: "https"
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        return buildString {
            append(scheme).append("://").append(host).append(path)
            if (!keptParams.isNullOrBlank()) {
                append("?").append(keptParams)
            }
        }
    }

    private fun selectCandidate(
        candidates: List<HttpMediaHelper.HttpStreamCandidate>,
        preferAudio: Boolean,
        isPhoto: Boolean
    ): HttpMediaHelper.HttpStreamCandidate? {
        return filterCandidates(candidates, preferAudio, isPhoto).firstOrNull()
    }

    private fun filterCandidates(
        candidates: List<HttpMediaHelper.HttpStreamCandidate>,
        preferAudio: Boolean,
        isPhoto: Boolean
    ): List<HttpMediaHelper.HttpStreamCandidate> {
        return when {
            preferAudio -> candidates.filter { it.mimeType.startsWith("audio/") }
            isPhoto -> candidates.filter { it.mimeType.startsWith("image/") }
            else -> {
                val videos = candidates.filter { it.mimeType.startsWith("video/") }
                if (videos.isNotEmpty()) videos else candidates.filter { it.mimeType.startsWith("image/") }
            }
        }
    }

    private fun ytDlpTikTokOptions(): List<Pair<String, String?>> = listOf(
        "--user-agent" to DESKTOP_USER_AGENT,
        "--add-header" to "Referer:https://www.tiktok.com/"
    )

    private fun buildHelpfulFailure(
        pageMeta: HttpMediaHelper.PublicPageMetadata?,
        primaryError: Throwable?,
        isPhoto: Boolean,
        secondaryError: Throwable? = null
    ): MediaDownloadException {
        val rawMsg = listOfNotNull(primaryError?.message, secondaryError?.message).joinToString(" | ")
        val lower = rawMsg.lowercase()
        return when {
            lower.contains("429") || lower.contains("rate") ->
                MediaDownloadException(
                    DownloadFailureReason.RATE_LIMITED,
                    "TikTok temporarily rate-limited anonymous requests (HTTP 429). Please wait and try again."
                )
            lower.contains("404") || lower.contains("unavailable") || lower.contains("removed") ->
                MediaDownloadException(
                    DownloadFailureReason.MEDIA_UNAVAILABLE,
                    "This TikTok post is unavailable or has been deleted."
                )
            pageMeta?.loginWallDetected == true || lower.contains("captcha") || lower.contains("login") ||
                lower.contains("impersonat") || lower.contains("403") ->
                MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    "TikTok blocked anonymous extraction (anti-bot verification, login requirement, or private/region restriction)."
                )
            isPhoto ->
                MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "TikTok photo slideshows require public image metadata exposed without anti-bot verification."
                )
            rawMsg.isNotBlank() ->
                classifyNetworkOrServerException("TikTok", primaryError ?: secondaryError!!)
            else ->
                MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "Unable to extract this TikTok media. It may be private, region-locked, or blocked by anti-bot protection."
                )
        }
    }

    companion object {
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        private val TIKTOK_HEADERS = mapOf(
            "Referer" to "https://www.tiktok.com/",
            "Origin" to "https://www.tiktok.com"
        )

        private val TRACKING_PARAMS = setOf(
            "_t", "_r", "is_from_webapp", "sender_device", "web_id", "u_code", "checksum", "sec_uid", "share_item_id"
        )
    }
}
