package com.example.downloader.youtube.longvideo

import com.example.downloader.DownloaderLogger
import com.example.downloader.ExtractorGateway
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaMetadataCache
import com.example.downloader.ResolvedMediaMetadata
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YtDlpAndroidGateway
import com.example.downloader.YtDlpEngine
import com.example.model.PlatformType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal class YouTubeLongVideoExtractor(
    private val ytDlpEngine: YtDlpEngine,
    private val metadataCache: MediaMetadataCache,
    private val sessionCache: YouTubeLongVideoSessionCache
) {
    private val gateway: ExtractorGateway get() = ytDlpEngine.internalGetGateway()

    suspend fun extractMetadata(
        canonicalUrl: String,
        subCategory: String,
        forceRefresh: Boolean = false,
        preferredProfiles: List<String?> = DEFAULT_CLIENT_PROFILES
    ): Result<ResolvedMediaMetadata> {
        val videoId = YouTubeLongVideoUrlParser.extractVideoId(canonicalUrl)
            ?: return Result.failure(
                MediaDownloadException(
                    com.example.downloader.DownloadFailureReason.INVALID_URL,
                    "Unable to determine YouTube video ID from URL."
                )
            )

        if (forceRefresh) {
            sessionCache.invalidateVideo(videoId, canonicalUrl)
        }

        return extractSnapshots(
            videoId = videoId,
            canonicalUrl = canonicalUrl,
            subCategory = subCategory,
            forceRefresh = forceRefresh,
            preferredProfiles = preferredProfiles
        ).map { entries -> entries.first().second }
    }

    suspend fun extractSnapshots(
        videoId: String,
        canonicalUrl: String,
        subCategory: String,
        forceRefresh: Boolean = false,
        preferredProfiles: List<String?> = DEFAULT_CLIENT_PROFILES
    ): Result<List<Pair<YouTubeLongVideoSnapshot, ResolvedMediaMetadata>>> = withContext(Dispatchers.IO) {
        if (forceRefresh) {
            sessionCache.invalidateVideo(videoId, canonicalUrl)
        }

        sessionCache.runSingleFlight("yt_long_extract::$videoId") {
            if (!forceRefresh) {
                val cached = sessionCache.getValidSnapshots(videoId, canonicalUrl, subCategory)
                if (cached.isNotEmpty()) {
                    DownloaderLogger.info(
                        stage = "yt_long_v4_cache_hit",
                        platform = PlatformType.YOUTUBE,
                        url = canonicalUrl,
                        details = mapOf(
                            "videoId" to videoId,
                            "profiles" to cached.size,
                            "hasLiveUrls" to cached.any { pair -> pair.first.formats.any { !it.streamUrl.isNullOrBlank() } }
                        )
                    )
                    return@runSingleFlight Result.success(cached)
                }
            }

            gateway.ensureInitialized(ytDlpEngine.internalGetContext())
            val cacheDir = ytDlpEngine.internalEnsurePersistentCacheReady()
            val collected = mutableListOf<Pair<YouTubeLongVideoSnapshot, ResolvedMediaMetadata>>()
            var lastError: Throwable? = null

            for (profile in preferredProfiles) {
                val startedMs = System.currentTimeMillis()
                val options = buildExtractionOptions(profile, cacheDir)

                DownloaderLogger.info(
                    stage = "yt_long_v4_extract_start",
                    platform = PlatformType.YOUTUBE,
                    url = canonicalUrl,
                    details = mapOf("videoId" to videoId, "client" to (profile ?: "default"))
                )

                val attempt = runCatching { gateway.getInfo(canonicalUrl, options) }
                if (attempt.isSuccess) {
                    val info = attempt.getOrThrow()
                    val longSnapshot = toLongSnapshot(
                        videoId = videoId,
                        canonicalUrl = canonicalUrl,
                        info = info,
                        clientProfile = profile
                    )
                    val uiFormats = YouTubeLongVideoFormatSelector.buildUiFormatOptions(longSnapshot.formats)
                    val resolvedMeta = ResolvedMediaMetadata(
                        title = longSnapshot.title,
                        platform = PlatformType.YOUTUBE,
                        subCategory = subCategory,
                        originalUrl = canonicalUrl,
                        durationSeconds = longSnapshot.durationSeconds,
                        uploader = longSnapshot.uploader,
                        thumbnailUrl = longSnapshot.thumbnailUrl,
                        availableFormats = uiFormats,
                        directStreamUrl = null,
                        mimeType = "video/mp4"
                    )

                    sessionCache.put(
                        videoKey = videoId,
                        canonicalUrl = canonicalUrl,
                        subCategory = subCategory,
                        snapshot = longSnapshot,
                        rawVideoInfo = info,
                        resolvedMetadata = resolvedMeta
                    )
                    collected.add(longSnapshot to resolvedMeta)

                    val maxShort = longSnapshot.formats
                        .filter { it.hasVideo }
                        .maxOfOrNull { it.effectiveShortSide } ?: 0
                    val hasAudio = longSnapshot.formats.any { it.hasAudio }

                    DownloaderLogger.info(
                        stage = "yt_long_v4_extract_ok",
                        platform = PlatformType.YOUTUBE,
                        url = canonicalUrl,
                        details = mapOf(
                            "videoId" to videoId,
                            "client" to (profile ?: "default"),
                            "formats" to longSnapshot.formats.size,
                            "maxP" to maxShort,
                            "hasAudio" to hasAudio,
                            "liveUrlCount" to longSnapshot.formats.count { !it.streamUrl.isNullOrBlank() },
                            "durationMs" to (System.currentTimeMillis() - startedMs)
                        )
                    )

                    // 1-shot extraction fast path: stop immediately if usable formats were returned,
                    // avoiding expensive duplicate Python subprocess probes unless video streams were missing.
                    val usableStreams = longSnapshot.formats.isEmpty() || (maxShort >= 360 && hasAudio)
                    if (usableStreams) {
                        break
                    }
                } else {
                    val rawErr = attempt.exceptionOrNull()
                    if (rawErr is CancellationException) throw rawErr
                    val classified = (rawErr as? Exception)?.let { ytDlpEngine.internalClassifyFailure(PlatformType.YOUTUBE, it) } ?: rawErr
                    lastError = classified
                    DownloaderLogger.warn(
                        stage = "yt_long_v4_extract_fail",
                        platform = PlatformType.YOUTUBE,
                        url = canonicalUrl,
                        details = mapOf(
                            "videoId" to videoId,
                            "client" to (profile ?: "default"),
                            "durationMs" to (System.currentTimeMillis() - startedMs)
                        ),
                        error = classified
                    )
                    if (isFatalExtractionError(classified) && collected.isEmpty()) {
                        break
                    }
                }
            }

            if (collected.isNotEmpty()) {
                Result.success(collected)
            } else {
                Result.failure(
                    lastError ?: MediaDownloadException(
                        com.example.downloader.DownloadFailureReason.EXTRACTION_FAILURE,
                        "Unable to extract downloadable formats from YouTube."
                    )
                )
            }
        }
    }

    internal fun buildExtractionOptions(
        clientProfile: String?,
        cacheDir: File?
    ): List<Pair<String, String?>> {
        val base = buildList<Pair<String, String?>> {
            add("--no-playlist" to null)
            add("--no-warnings" to null)
            add("--no-check-formats" to null)
            add("--socket-timeout" to "12")
            if (!clientProfile.isNullOrBlank()) {
                add("--extractor-args" to "youtube:player_client=$clientProfile")
            }
        }
        return YtDlpAndroidGateway.appendPersistentCacheDirIfMissing(base, cacheDir)
    }

    private fun toLongSnapshot(
        videoId: String,
        canonicalUrl: String,
        info: VideoInfoSnapshot,
        clientProfile: String?
    ): YouTubeLongVideoSnapshot {
        val formats = info.formats.mapIndexedNotNull { idx, fmt ->
            val fmtId = fmt.formatId?.trim()?.takeIf { it.isNotBlank() } ?: "fmt_$idx"
            val protocol = StreamTransportProtocol.classify(fmt.protocol, fmt.url, fmt.manifestUrl, fmt.ext)
            YouTubeLongVideoFormat(
                formatId = fmtId,
                ext = fmt.ext?.lowercase()?.trim().orEmpty().ifBlank { "mp4" },
                width = fmt.width,
                height = fmt.height,
                fileSizeBytes = fmt.fileSize.coerceAtLeast(0L),
                tbr = fmt.tbr.coerceAtLeast(0),
                vcodec = fmt.vcodec,
                acodec = fmt.acodec,
                streamUrl = fmt.url?.takeIf { it.isNotBlank() },
                manifestUrl = fmt.manifestUrl?.takeIf { it.isNotBlank() },
                protocol = protocol,
                rawProtocolLabel = fmt.protocol,
                httpHeaders = fmt.httpHeaders
            )
        }
        return YouTubeLongVideoSnapshot(
            videoId = info.id?.takeIf { it.isNotBlank() } ?: videoId,
            canonicalUrl = canonicalUrl,
            title = info.title?.trim()?.takeIf { it.isNotBlank() } ?: "YouTube Video",
            durationSeconds = info.durationSeconds,
            uploader = info.uploader,
            thumbnailUrl = info.thumbnail,
            defaultExt = info.ext?.takeIf { it.isNotBlank() } ?: "mp4",
            clientProfile = clientProfile,
            formats = formats,
            extractedAtMillis = System.currentTimeMillis()
        )
    }

    private fun isFatalExtractionError(error: Throwable?): Boolean {
        if (error == null) return false
        val msg = error.message?.lowercase().orEmpty()
        if (error is MediaDownloadException) {
            return when (error.reason) {
                com.example.downloader.DownloadFailureReason.MEDIA_UNAVAILABLE,
                com.example.downloader.DownloadFailureReason.RATE_LIMITED,
                com.example.downloader.DownloadFailureReason.INVALID_URL,
                com.example.downloader.DownloadFailureReason.UNSUPPORTED_URL,
                com.example.downloader.DownloadFailureReason.INSUFFICIENT_STORAGE,
                com.example.downloader.DownloadFailureReason.STORAGE_PERMISSION_FAILURE -> true
                com.example.downloader.DownloadFailureReason.PRIVATE_OR_RESTRICTED ->
                    !msg.contains("403") && !msg.contains("forbidden")
                else -> false
            }
        }
        return false
    }

    companion object {
        val DEFAULT_CLIENT_PROFILES: List<String?> = listOf(
            "android_vr,android_sdkless",
            "tv,android_sdkless",
            null
        )
    }
}
