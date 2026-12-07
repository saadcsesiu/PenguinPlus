package com.example.downloader

import com.example.converter.VideoToMp4Engine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import java.io.File
import java.net.URI

/**
 * Site A universal media & document downloader provider.
 * Supports direct media/documents with HTTP Range resume, webpage inspection,
 * HLS (.m3u8) & MPEG-DASH (.mpd) non-DRM manifest parsing & FFmpeg/yt-dlp muxing,
 * and optional Video-to-MP4 post-conversion for non-MP4 direct videos.
 */
class SiteADownloaderProvider(
    private val ytDlpEngine: YtDlpEngine,
    private val httpHelper: HttpMediaHelper,
    private val videoConverter: VideoToMp4Engine? = null
) : MediaProvider {

    val inspector = SiteAMediaInspector(httpHelper)

    override val platform: PlatformType = PlatformType.SITE_A

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        if (platformHint == PlatformType.SITE_A) return true
        val lower = url.lowercase().substringBefore("?").substringBefore("#")
        return lower.endsWith(".m3u8") ||
            lower.endsWith(".mpd") ||
            HttpMediaHelper.DIRECT_EXTENSIONS.any { lower.endsWith(it) }
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val normalized = normalizeHttpUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return UrlValidationResult(false, normalized, "Please enter a valid website or media URL.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalized, "Only http:// and https:// URLs are supported.")
        }
        if (uri.host.isNullOrBlank()) {
            return UrlValidationResult(false, normalized, "URL is missing a valid domain name.")
        }
        return UrlValidationResult(isValid = true, normalizedUrl = normalized)
    }

    suspend fun inspectSiteUrl(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): Result<List<SiteADetectedMedia>> {
        return inspectSiteUrlDetailed(url, headers).map { it.items }
    }

    suspend fun inspectSiteUrlDetailed(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): Result<SiteAInspectionOutcome> {
        val validation = validateUrl(url)
        if (!validation.isValid) {
            return Result.failure(
                MediaDownloadException(
                    DownloadFailureReason.INVALID_URL,
                    validation.errorMessage ?: "Invalid URL."
                )
            )
        }
        return runCatching {
            inspector.inspectUrlDetailed(validation.normalizedUrl, refererHeaders = headers)
        }
    }

    suspend fun enrichDetectedMedia(item: SiteADetectedMedia): List<SiteADetectedMedia> {
        return when (item.kind) {
            SiteAMediaKind.HLS_STREAM, SiteAMediaKind.DASH_STREAM -> {
                runCatching { inspector.expandAdaptiveManifest(item) }.getOrDefault(listOf(item))
            }
            SiteAMediaKind.VIDEO, SiteAMediaKind.AUDIO -> {
                val dropIfHtml = item.sourceDetail?.contains("unverified", ignoreCase = true) == true
                val probed = runCatching {
                    inspector.probeDetectedCandidate(item, dropIfHtmlOrMissing = dropIfHtml)
                }.getOrDefault(item)
                listOfNotNull(probed)
            }
            else -> listOf(item)
        }
    }

    override suspend fun fetchMetadata(url: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            return Result.failure(IllegalArgumentException(validation.errorMessage ?: "Invalid URL."))
        }

        return runCatching {
            val detected = inspector.inspectUrl(validation.normalizedUrl)
            if (detected.isEmpty()) {
                throw MediaDownloadException(
                    DownloadFailureReason.EXTRACTION_FAILURE,
                    "No downloadable video, audio, image, manifest, or document found at this URL."
                )
            }
            val drmOnly = detected.all { it.isDrmProtected }
            if (drmOnly) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    detected.first().drmMessage ?: "Detected stream is DRM-protected and cannot be downloaded."
                )
            }
            val playable = detected.filter { !it.isDrmProtected }
            val primary = pickBestCandidate(playable, subCategory)
            ResolvedMediaMetadata(
                title = primary.title,
                platform = platform,
                subCategory = subCategory,
                originalUrl = validation.normalizedUrl,
                thumbnailUrl = playable.firstOrNull { it.kind == SiteAMediaKind.IMAGE }?.url,
                directStreamUrl = primary.url,
                mimeType = primary.mimeType,
                mediaItems = playable.map { item ->
                    ResolvedMediaItem(
                        title = item.title,
                        url = item.url,
                        mimeType = item.mimeType,
                        ext = httpHelper.extensionForMime(item.mimeType)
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
                DownloadFailureReason.INVALID_URL,
                validation.errorMessage ?: "Invalid URL."
            )
        }

        val detected = inspector.inspectUrl(validation.normalizedUrl)
        if (detected.isEmpty()) {
            throw MediaDownloadException(
                DownloadFailureReason.EXTRACTION_FAILURE,
                "No downloadable media, stream, or document found at this URL."
            )
        }
        val playable = detected.filter { !it.isDrmProtected }
        if (playable.isEmpty()) {
            throw MediaDownloadException(
                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                detected.first().drmMessage ?: "This stream is DRM-protected and cannot be downloaded."
            )
        }

        val target = pickBestCandidate(playable, subCategory)
        val convertToMp4 = subCategory.contains("MP4", ignoreCase = true)
        return downloadDetectedMedia(
            taskId = taskId,
            media = target,
            resolution = resolution,
            titleHint = titleHint ?: target.title,
            convertToMp4 = convertToMp4,
            workDir = workDir,
            onProgress = onProgress,
            isPaused = isPaused
        )
    }

    suspend fun downloadDetectedMedia(
        taskId: String,
        media: SiteADetectedMedia,
        resolution: VideoResolution,
        titleHint: String?,
        convertToMp4: Boolean,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult {
        if (media.isDrmProtected) {
            throw MediaDownloadException(
                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                media.drmMessage ?: "DRM-protected streams cannot be downloaded."
            )
        }

        // Verify HLS/DASH manifest right before download so DRM protection is never bypassed
        if (media.kind == SiteAMediaKind.HLS_STREAM) {
            val checked = inspector.inspectHlsManifest(media.url, media.headers, media.title)
            val drm = checked.firstOrNull { it.isDrmProtected }
            if (drm != null) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    drm.drmMessage ?: "HLS stream is DRM-protected."
                )
            }
            return downloadAdaptiveStream(
                taskId = taskId,
                streamUrl = media.url,
                resolution = resolution,
                titleHint = titleHint ?: media.title,
                headers = media.headers,
                workDir = workDir,
                onProgress = onProgress
            )
        }

        if (media.kind == SiteAMediaKind.DASH_STREAM) {
            val checked = inspector.inspectDashManifest(media.url, media.headers, media.title)
            val drm = checked.firstOrNull { it.isDrmProtected }
            if (drm != null) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    drm.drmMessage ?: "MPEG-DASH stream is DRM-protected."
                )
            }
            return downloadAdaptiveStream(
                taskId = taskId,
                streamUrl = media.url,
                resolution = resolution,
                titleHint = titleHint ?: media.title,
                headers = media.headers,
                workDir = workDir,
                onProgress = onProgress
            )
        }

        // Direct media or document download with Range resume + retry + integrity check
        val ext = httpHelper.extensionForMime(media.mimeType)
        val safeBase = (titleHint ?: media.title)
            .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "site_a_media" }
        val destFile = File(workDir, "$safeBase.$ext")

        val artifact = httpHelper.downloadToFile(
            mediaUrl = media.url,
            destFile = destFile,
            expectedTitle = titleHint ?: media.title,
            fallbackMime = media.mimeType,
            extraHeaders = media.headers,
            onProgress = onProgress,
            isPaused = isPaused
        )

        // Optional local MP4 conversion for non-MP4 direct videos when requested
        if (convertToMp4 &&
            media.kind == SiteAMediaKind.VIDEO &&
            !artifact.ext.equals("mp4", ignoreCase = true) &&
            videoConverter != null
        ) {
            val convertedFile = File(workDir, "${safeBase}_converted.mp4")
            val convResult = videoConverter.convertFileToMp4(
                taskId = taskId,
                sourceFile = artifact.stagedFile,
                outputFile = convertedFile,
                onProgress = { convFraction, _ ->
                    onProgress(
                        DownloadProgressUpdate(
                            progress = (0.7f + convFraction * 0.29f).coerceIn(0.7f, 0.99f),
                            downloadedBytes = artifact.fileSizeBytes,
                            totalBytes = artifact.fileSizeBytes,
                            speedKbps = 0L,
                            etaSeconds = 0,
                            statusLine = "Converting ${artifact.ext.uppercase()} to MP4..."
                        )
                    )
                }
            )
            if (convResult.isSuccess) {
                val mp4File = convResult.getOrThrow().outputFile
                runCatching { artifact.stagedFile.delete() }
                MediaIntegrityValidator.validateStagedMedia(mp4File, "video/mp4", expectAudioOnly = false)
                return MediaDownloadResult(
                    artifacts = listOf(
                        DownloadedFileArtifact(
                            stagedFile = mp4File,
                            title = artifact.title,
                            mimeType = "video/mp4",
                            ext = "mp4",
                            fileSizeBytes = mp4File.length()
                        )
                    )
                )
            }
        }

        return MediaDownloadResult(artifacts = listOf(artifact))
    }

    private suspend fun downloadAdaptiveStream(
        taskId: String,
        streamUrl: String,
        resolution: VideoResolution,
        titleHint: String,
        headers: Map<String, String>,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): MediaDownloadResult {
        val extraOpts = buildList {
            add("--user-agent" to HttpMediaHelper.MOBILE_USER_AGENT)
            headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true)) {
                    add("--add-header" to "$k:$v")
                }
            }
        }
        return ytDlpEngine.download(
            taskId = taskId,
            url = streamUrl,
            platform = platform,
            subCategory = "HLS / DASH",
            resolution = resolution,
            titleHint = titleHint,
            workDir = workDir,
            extraOptions = extraOpts,
            onProgress = onProgress
        )
    }

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
        videoConverter?.cancel(taskId)
    }

    private fun pickBestCandidate(
        items: List<SiteADetectedMedia>,
        subCategory: String
    ): SiteADetectedMedia {
        if (subCategory.contains("Audio", ignoreCase = true)) {
            items.firstOrNull { it.kind == SiteAMediaKind.AUDIO }?.let { return it }
        }
        if (subCategory.contains("HLS", ignoreCase = true) || subCategory.contains("DASH", ignoreCase = true)) {
            items.firstOrNull { it.kind == SiteAMediaKind.HLS_STREAM || it.kind == SiteAMediaKind.DASH_STREAM }?.let { return it }
        }
        return items.firstOrNull { it.kind == SiteAMediaKind.VIDEO }
            ?: items.firstOrNull { it.kind == SiteAMediaKind.HLS_STREAM }
            ?: items.firstOrNull { it.kind == SiteAMediaKind.DASH_STREAM }
            ?: items.firstOrNull { it.kind == SiteAMediaKind.AUDIO }
            ?: items.firstOrNull { it.kind == SiteAMediaKind.DOCUMENT }
            ?: items.first()
    }
}
