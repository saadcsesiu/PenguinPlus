package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import java.io.File
import java.net.URI

/**
 * Facebook downloader provider backed by yt-dlp's Facebook extractor and FFmpeg
 * (modeled after JunkFood02/Seal's architecture). Supports public Reels, Watch,
 * and video posts; private groups/login-gated content and Stories fail honestly.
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
        val extracted = runCatching {
            ytDlpEngine.fetchMetadata(validation.normalizedUrl, platform, subCategory)
        }
        if (extracted.isSuccess) return extracted
        val extractorError = extracted.exceptionOrNull()
        if (extractorError is kotlinx.coroutines.CancellationException) throw extractorError

        // Facebook sometimes rejects the extractor request with a server-side HTTP error.
        // Try publicly exposed video streams, but never mistake an OG poster image for a video.
        return runCatching {
            val publicMeta = httpHelper.inspectPublicPage(validation.normalizedUrl, preferImage = false)
            val videoCandidates = publicMeta.mediaCandidates.filter { it.mimeType.startsWith("video/") }
            val first = videoCandidates.firstOrNull()
                ?: throw (extractorError ?: IllegalStateException(
                    "No public Facebook video stream was exposed. The post may require sign-in."
                ))
            ResolvedMediaMetadata(
                title = publicMeta.title ?: "Facebook Video",
                platform = platform,
                subCategory = subCategory,
                originalUrl = validation.normalizedUrl,
                thumbnailUrl = publicMeta.thumbnailUrl,
                directStreamUrl = first.url,
                mimeType = first.mimeType,
                mediaItems = videoCandidates.mapIndexed { index, candidate ->
                    ResolvedMediaItem(
                        title = "${publicMeta.title ?: "Facebook Video"} (${index + 1})",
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
            throw IllegalStateException(validation.errorMessage ?: "Unsupported Facebook link.")
        }

        val ytdlResult = runCatching {
            ytDlpEngine.download(
                taskId = taskId,
                url = validation.normalizedUrl,
                platform = platform,
                subCategory = subCategory,
                resolution = resolution,
                titleHint = titleHint,
                workDir = workDir,
                onProgress = onProgress
            )
        }
        if (ytdlResult.isSuccess) {
            return ytdlResult.getOrThrow()
        }
        val ytdlErr = ytdlResult.exceptionOrNull()
        if (ytdlErr is kotlinx.coroutines.CancellationException) throw ytdlErr

        val publicMeta = httpHelper.inspectPublicPage(validation.normalizedUrl, preferImage = false)
        val publicVideoCandidates = publicMeta.mediaCandidates.filter { it.mimeType.startsWith("video/") }
        if (publicVideoCandidates.isNotEmpty()) {
            val candidate = publicVideoCandidates.first()
            val ext = httpHelper.extensionForMime(candidate.mimeType)
            val artifact = httpHelper.downloadToFile(
                mediaUrl = candidate.url,
                destFile = File(workDir, "facebook_media.$ext"),
                expectedTitle = titleHint ?: publicMeta.title,
                fallbackMime = candidate.mimeType,
                onProgress = onProgress,
                isPaused = isPaused
            )
            return MediaDownloadResult(artifacts = listOf(artifact))
        }

        throw ytdlErr ?: IllegalStateException(
            "Unable to download this Facebook link. Only public Reels and videos are supported without login."
        )
    }

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
    }
}
