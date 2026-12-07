package com.example.downloader.youtube.longvideo

import com.example.downloader.DownloadFailureReason
import com.example.downloader.DownloadPhase
import com.example.downloader.DownloadProgressUpdate
import com.example.downloader.DownloaderLogger
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaDownloadResult
import com.example.downloader.MediaMetadataCache
import com.example.downloader.ResolvedMediaMetadata
import com.example.downloader.UrlValidationResult
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.YtDlpEngine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.io.File

/**
 * Independent Phase 4 engine for YouTube Long Videos.
 *
 * Separates fast 1-shot format extraction & memory-only session URL caching from
 * pure-Kotlin OkHttp resumable stream transfer and native FFmpeg muxing/validation,
 * completely isolated from Shorts, Audio, Site B, Instagram, and Video-to-MP4.
 */
internal class YouTubeLongVideoEngine(
    ytDlpEngine: YtDlpEngine,
    private val metadataCache: MediaMetadataCache,
    httpClient: OkHttpClient = YouTubeLongVideoTransferManager.defaultHttpClient()
) {
    private val sessionCache = YouTubeLongVideoSessionCache(metadataCache)
    private val extractor = YouTubeLongVideoExtractor(ytDlpEngine, metadataCache, sessionCache)
    private val transferManager = YouTubeLongVideoTransferManager(ytDlpEngine, httpClient)
    private val muxerAndValidator = YouTubeLongVideoMuxerAndValidator(ytDlpEngine)

    fun validateUrl(url: String): UrlValidationResult =
        YouTubeLongVideoUrlParser.validateAndCanonicalize(url)

    suspend fun fetchMetadata(canonicalUrl: String, subCategory: String): Result<ResolvedMediaMetadata> =
        extractor.extractMetadata(canonicalUrl, subCategory)

    fun selectFormatPair(
        formats: List<VideoFormatSnapshot>,
        resolution: VideoResolution
    ): Pair<VideoFormatSnapshot?, VideoFormatSnapshot?> =
        YouTubeLongVideoFormatSelector.selectFromSnapshots(formats, resolution)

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
        val pipelineStartMs = System.currentTimeMillis()
        val videoId = YouTubeLongVideoUrlParser.extractVideoId(canonicalUrl)
            ?: throw MediaDownloadException(
                DownloadFailureReason.INVALID_URL,
                "Invalid YouTube video URL."
            )

        var highestProgress = 0f
        val monotonicOnProgress: suspend (DownloadProgressUpdate) -> Unit = { update ->
            val clamped = maxOf(highestProgress, update.progress).coerceIn(0f, 0.99f)
            highestProgress = clamped
            onProgress(if (clamped != update.progress) update.copy(progress = clamped) else update)
        }

        onProgress(
            DownloadProgressUpdate(
                progress = 0f,
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedKbps = 0L,
                etaSeconds = 0,
                statusLine = "Preparing stream...",
                phase = DownloadPhase.PREPARING
            )
        )

        var forceRefresh = false
        var profileChain = YouTubeLongVideoExtractor.DEFAULT_CLIENT_PROFILES
        var lastError: Throwable? = null

        try {
            for (cycle in 0..1) {
                val snapshotsResult = extractor.extractSnapshots(
                    videoId = videoId,
                    canonicalUrl = canonicalUrl,
                    subCategory = subCategory,
                    forceRefresh = forceRefresh,
                    preferredProfiles = profileChain
                )

                val snapshots = snapshotsResult.getOrElse { throw it }
                val primaryPair = snapshots.first()
                val snapshot = primaryPair.first
                val title = titleHint?.takeIf { it.isNotBlank() } ?: snapshot.title

                val plan = YouTubeLongVideoFormatSelector.selectStreamPlan(snapshot.formats, resolution)
                    ?: buildSyntheticFallbackPlan(snapshot, resolution)

                DownloaderLogger.info(
                    stage = "yt_long_v4_plan_selected",
                    platform = PlatformType.YOUTUBE,
                    url = canonicalUrl,
                    details = mapOf(
                        "taskId" to taskId.take(8),
                        "cycle" to cycle,
                        "client" to (snapshot.clientProfile ?: "default"),
                        "videoId" to plan.videoFormat.formatId,
                        "audioId" to plan.audioFormat?.formatId,
                        "proto" to plan.videoFormat.protocol.name,
                        "res" to resolution.label,
                        "hasLiveUrl" to !plan.videoFormat.streamUrl.isNullOrBlank(),
                        "elapsedMs" to (System.currentTimeMillis() - pipelineStartMs)
                    )
                )

                val attemptDir = File(workDir, "v4_attempt_$cycle").apply { mkdirs() }
                try {
                    val tracks = transferManager.downloadTracks(
                        taskId = taskId,
                        canonicalUrl = canonicalUrl,
                        snapshot = snapshot,
                        plan = plan,
                        titleHint = title,
                        workDir = attemptDir,
                        initialProgress = highestProgress,
                        onProgress = monotonicOnProgress,
                        isPaused = isPaused
                    )

                    val result = muxerAndValidator.muxAndValidate(
                        taskId = taskId,
                        canonicalUrl = canonicalUrl,
                        tracks = tracks,
                        plan = plan,
                        title = title,
                        workDir = attemptDir,
                        currentProgress = highestProgress,
                        onProgress = monotonicOnProgress
                    )

                    return promoteToWorkDir(result, workDir, attemptDir)
                } catch (ce: CancellationException) {
                    attemptDir.deleteRecursively()
                    throw ce
                } catch (expired: StreamExpiredOrForbiddenException) {
                    lastError = MediaDownloadException(
                        DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                        expired.message ?: "YouTube denied stream access (HTTP ${expired.httpCode}).",
                        expired
                    )
                    attemptDir.deleteRecursively()
                    sessionCache.invalidateVideo(videoId, canonicalUrl)

                    if (cycle == 0) {
                        val remainingProfiles = YouTubeLongVideoExtractor.DEFAULT_CLIENT_PROFILES
                            .filter { it != snapshot.clientProfile }
                            .ifEmpty { listOf("tv,android_sdkless", null) }
                        profileChain = remainingProfiles
                        forceRefresh = true
                        monotonicOnProgress(
                            DownloadProgressUpdate(
                                progress = highestProgress,
                                downloadedBytes = 0L,
                                totalBytes = 0L,
                                speedKbps = 0L,
                                etaSeconds = 0,
                                statusLine = "Refreshing stream link...",
                                phase = DownloadPhase.RETRYING
                            )
                        )
                        continue
                    }
                    throw lastError!!
                } catch (err: Throwable) {
                    attemptDir.deleteRecursively()
                    lastError = err
                    val isRetryableNetwork = err is MediaDownloadException &&
                        err.reason == DownloadFailureReason.NETWORK_FAILURE
                    if (cycle == 0 && isRetryableNetwork) {
                        val remainingProfiles = YouTubeLongVideoExtractor.DEFAULT_CLIENT_PROFILES
                            .filter { it != snapshot.clientProfile }
                            .ifEmpty { listOf("tv,android_sdkless", null) }
                        profileChain = remainingProfiles
                        forceRefresh = true
                        monotonicOnProgress(
                            DownloadProgressUpdate(
                                progress = highestProgress,
                                downloadedBytes = 0L,
                                totalBytes = 0L,
                                speedKbps = 0L,
                                etaSeconds = 0,
                                statusLine = "Switching stream source...",
                                phase = DownloadPhase.RETRYING
                            )
                        )
                        continue
                    }
                    throw err
                }
            }
            throw (lastError ?: MediaDownloadException(DownloadFailureReason.EXTRACTION_FAILURE, "Unable to download YouTube video."))
        } catch (ce: CancellationException) {
            workDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            throw ce
        } catch (e: Throwable) {
            workDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            throw e
        }
    }

    fun cancel(taskId: String) {
        transferManager.cancel(taskId)
        muxerAndValidator.cancel(taskId)
    }

    private fun buildSyntheticFallbackPlan(
        snapshot: YouTubeLongVideoSnapshot,
        resolution: VideoResolution
    ): YouTubeLongVideoStreamPlan {
        val threshold = YouTubeLongVideoFormatSelector.maxAllowedShortSideFor(resolution)
        val placeholderId = if (threshold == Int.MAX_VALUE) "bestvideo+bestaudio" else "bestvideo[height<=$threshold]+bestaudio"
        return YouTubeLongVideoStreamPlan(
            videoFormat = YouTubeLongVideoFormat(
                formatId = placeholderId,
                ext = "mp4",
                width = 0,
                height = 0,
                fileSizeBytes = 0L,
                tbr = 0,
                vcodec = null,
                acodec = null,
                streamUrl = null
            ),
            audioFormat = null,
            requiresMux = false,
            targetResolution = resolution,
            maxSourceShortSide = 0
        )
    }

    private fun promoteToWorkDir(
        result: MediaDownloadResult,
        workDir: File,
        attemptDir: File
    ): MediaDownloadResult {
        if (attemptDir == workDir) return result
        val moved = result.artifacts.map { artifact ->
            val src = artifact.stagedFile
            val dest = File(workDir, src.name)
            if (src.absolutePath != dest.absolutePath) {
                if (dest.exists()) dest.delete()
                if (!src.renameTo(dest)) {
                    src.copyTo(dest, overwrite = true)
                    src.delete()
                }
            }
            artifact.copy(stagedFile = dest)
        }
        runCatching { attemptDir.deleteRecursively() }
        return result.copy(artifacts = moved)
    }
}
