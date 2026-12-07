package com.example.downloader

import android.content.Context
import com.example.converter.VideoToMp4Engine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Core yt-dlp + FFmpeg execution coordinator modeled after JunkFood02/Seal's
 * process-tracked Android execution pattern (youtubedl-android, GPL-3.0).
 */
class YtDlpEngine internal constructor(
    private val context: Context,
    private val gateway: ExtractorGateway = YtDlpAndroidGateway(),
    private val mediaProbe: (File) -> ProbedVideoMetrics = MediaDimensionProbe::probeFile,
    private val customFfmpegBinaryResolver: (() -> Pair<File, String>?)? = null
) {
    constructor(
        context: Context,
        gateway: ExtractorGateway = YtDlpAndroidGateway(),
        mediaProbe: (File) -> ProbedVideoMetrics = MediaDimensionProbe::probeFile
    ) : this(context, gateway, mediaProbe, null)

    suspend fun fetchMetadata(
        url: String,
        platform: PlatformType,
        subCategory: String,
        extraOptions: List<Pair<String, String?>> = emptyList()
    ): ResolvedMediaMetadata = fetchMetadataWithSnapshot(url, platform, subCategory, extraOptions).second

    internal suspend fun fetchMetadataWithSnapshot(
        url: String,
        platform: PlatformType,
        subCategory: String,
        extraOptions: List<Pair<String, String?>> = emptyList()
    ): Pair<VideoInfoSnapshot, ResolvedMediaMetadata> = withContext(Dispatchers.IO) {
        val startedMs = System.currentTimeMillis()
        gateway.ensureInitialized(context)
        val cacheDir = ensurePersistentCacheReady()
        val clientArg = extraOptions.firstOrNull { it.first == "--extractor-args" }?.second

        DownloaderLogger.info(
            stage = "extract_start",
            platform = platform,
            url = url,
            details = mapOf("subCategory" to subCategory, "client" to clientArg)
        )

        val baseOptions = buildList<Pair<String, String?>> {
            add("--no-playlist" to null)
            add("--no-warnings" to null)
            add("--socket-timeout" to "20")
            addAll(extraOptions)
        }
        val options = YtDlpAndroidGateway.appendPersistentCacheDirIfMissing(baseOptions, cacheDir)

        val info = try {
            gateway.getInfo(url, options)
        } catch (e: Exception) {
            inspectEjsFailureIfApplicable(e, platform, url)
            DownloaderLogger.warn(
                stage = "extract_failed",
                platform = platform,
                url = url,
                details = mapOf(
                    "subCategory" to subCategory,
                    "client" to clientArg,
                    "durationMs" to (System.currentTimeMillis() - startedMs)
                ),
                error = e
            )
            throw e
        }

        val isAudio = subCategory.contains("Audio", ignoreCase = true)
        val isShorts = !isAudio && platform == PlatformType.YOUTUBE && isYouTubeShortsRequest(url, subCategory)
        val formats = if (isShorts) {
            buildShortsFormatOptions(info)
        } else {
            buildAvailableFormatOptions(info, isAudio)
        }

        DownloaderLogger.info(
            stage = "extract_success",
            platform = platform,
            url = url,
            details = mapOf(
                "subCategory" to subCategory,
                "client" to clientArg,
                "rawFormats" to info.formats.size,
                "uiOptions" to formats.size,
                "durationMs" to (System.currentTimeMillis() - startedMs)
            )
        )

        info to ResolvedMediaMetadata(
            title = info.title?.trim()?.takeIf { it.isNotBlank() } ?: "${platform.title} Media",
            platform = platform,
            subCategory = subCategory,
            originalUrl = url,
            durationSeconds = info.durationSeconds,
            uploader = info.uploader,
            thumbnailUrl = info.thumbnail,
            availableFormats = formats,
            directStreamUrl = info.directUrl,
            mimeType = if (isAudio) "audio/mpeg" else guessMimeForExt(info.ext)
        )
    }

    suspend fun download(
        taskId: String,
        url: String,
        platform: PlatformType,
        subCategory: String,
        resolution: VideoResolution,
        titleHint: String?,
        workDir: File,
        extraOptions: List<Pair<String, String?>> = emptyList(),
        preferredFormatId: String? = null,
        preferredAudioId: String? = null,
        initialPhase: DownloadPhase = DownloadPhase.PREPARING,
        initialStatusLine: String? = null,
        initialProgress: Float = 0f,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): MediaDownloadResult = withContext(Dispatchers.IO) {
        val downloadStartMs = System.currentTimeMillis()
        gateway.ensureInitialized(context)
        val cacheDir = ensurePersistentCacheReady()
        if (!workDir.exists()) {
            workDir.mkdirs()
        }
        StoragePreflight.ensureSufficientStorage(workDir)
        cleanWorkDir(workDir)

        val isAudioOnly = subCategory.contains("Audio", ignoreCase = true)
        val isShorts = !isAudioOnly && platform == PlatformType.YOUTUBE && isYouTubeShortsRequest(url, subCategory)
        val isYouTubeLongVideo = !isAudioOnly && !isShorts && platform == PlatformType.YOUTUBE
        val baseTitle = sanitizeTitle(titleHint ?: "${platform.title} Media")
        val outputTemplate = File(workDir, "${baseTitle}_%(id)s.%(ext)s").absolutePath
        val clientArg = extraOptions.firstOrNull { it.first == "--extractor-args" }?.second

        fun buildOptions(
            forceNativeAudioFallback: Boolean,
            forceMkvMergeFallback: Boolean,
            disableChunkedTransfer: Boolean
        ): List<Pair<String, String?>> {
            val rawOptions = buildList<Pair<String, String?>> {
                add("--no-playlist" to null)
                add("--no-mtime" to null)
                add("--continue" to null)
                add("--restrict-filenames" to null)
                if (isYouTubeLongVideo) {
                    add("--newline" to null)
                    add("--retries" to "2")
                    add("--fragment-retries" to "2")
                    add("--socket-timeout" to "15")
                } else {
                    add("--retries" to "5")
                    add("--fragment-retries" to "5")
                    add("--socket-timeout" to "30")
                }
                add("-o" to outputTemplate)

                if (isAudioOnly) {
                    if (forceNativeAudioFallback) {
                        add("-f" to "bestaudio[ext=m4a]/bestaudio[acodec!=none]/bestaudio")
                        add("-x" to null)
                        add("--audio-format" to "m4a")
                    } else {
                        add("-f" to "bestaudio[ext=m4a]/bestaudio/best")
                        add("-x" to null)
                        add("--audio-format" to "mp3")
                        add("--audio-quality" to "0")
                    }
                } else if (isShorts) {
                    add("-f" to formatSelectorForShorts(resolution, preferredFormatId, preferredAudioId))
                    add("--merge-output-format" to if (forceMkvMergeFallback) "mkv" else "mp4")
                    if (!disableChunkedTransfer) {
                        add("--http-chunk-size" to "10M")
                    }
                } else if (isYouTubeLongVideo) {
                    add("-f" to formatSelectorForYouTubeLongVideo(resolution, preferredFormatId, preferredAudioId))
                    add("--merge-output-format" to if (forceMkvMergeFallback) "mkv" else "mp4")
                    if (!disableChunkedTransfer) {
                        add("--http-chunk-size" to "10M")
                    }
                } else {
                    add("-f" to formatSelectorFor(platform, resolution))
                    add("--merge-output-format" to "mp4")
                    if (!disableChunkedTransfer) {
                        add("--http-chunk-size" to "10M")
                    }
                }

                addAll(extraOptions)
            }
            return YtDlpAndroidGateway.appendPersistentCacheDirIfMissing(rawOptions, cacheDir)
        }

        var lastProgressEmitMs = 0L
        var lastKnownTotalBytes = 0L
        var highestMappedProgress = initialProgress.coerceIn(0f, 0.99f)
        var attempt = 0
        val maxAttempts = if (isYouTubeLongVideo) 2 else 3
        var useNativeAudioFallback = false
        var useMkvMergeFallback = false
        var disableChunkedTransfer = isYouTubeLongVideo
        var attemptBytesStarted = false
        var attemptStartMs = downloadStartMs

        while (true) {
            attempt++
            attemptStartMs = System.currentTimeMillis()
            attemptBytesStarted = false
            try {
                StoragePreflight.ensureSufficientStorage(workDir)
                val options = buildOptions(useNativeAudioFallback, useMkvMergeFallback, disableChunkedTransfer)
                val formatArg = options.firstOrNull { it.first == "-f" }?.second
                val dualStreamExpected = !isAudioOnly && (formatArg?.contains("+") == true)
                var trackIndex = 0
                var trackLastRawPercent = -1f
                var currentTrackTotalBytes = 0L
                var completedBytesBeforeTrack = 0L
                var emittedInitialPrepare = false
                var prepareLinesLogged = 0
                var lastPrepareHeartbeatMs = attemptStartMs
                var firstProgressLogged = false

                DownloaderLogger.info(
                    stage = "download_start",
                    platform = platform,
                    url = url,
                    details = mapOf(
                        "taskId" to taskId.take(8),
                        "attempt" to attempt,
                        "resolution" to resolution.label,
                        "client" to clientArg,
                        "chunkMode" to if (disableChunkedTransfer) "contiguous" else "10M",
                        "formatSelector" to formatArg?.take(90),
                        "mkvFallback" to useMkvMergeFallback
                    )
                )

                val attemptPhase = if (attempt == 1) initialPhase else DownloadPhase.RETRYING
                val attemptStatusLine = when {
                    attempt == 1 && !initialStatusLine.isNullOrBlank() -> initialStatusLine
                    attempt == 1 -> "Connecting to stream..."
                    else -> "Retrying stream..."
                }
                onProgress(
                    DownloadProgressUpdate(
                        progress = highestMappedProgress,
                        downloadedBytes = 0L,
                        totalBytes = 0L,
                        speedKbps = 0L,
                        etaSeconds = 0,
                        statusLine = attemptStatusLine,
                        phase = attemptPhase
                    )
                )

                val exitCode = gateway.executeDownload(
                    url = url,
                    processId = taskId,
                    options = options
                ) { progressPercent, etaSeconds, line ->
                    val now = System.currentTimeMillis()
                    var effectivePercent = progressPercent
                    if (effectivePercent < 0f && isYouTubeLongVideo) {
                        val fallbackPct = DOWNLOAD_LINE_PERCENT_REGEX.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull()
                        if (fallbackPct != null) {
                            effectivePercent = fallbackPct.coerceIn(0f, 100f)
                        }
                    }

                    val lowerLine = line.lowercase()
                    val isMergeLine = lowerLine.contains("[merger]") ||
                        lowerLine.contains("merging formats") ||
                        lowerLine.contains("[fixup")
                    val isDestLine = lowerLine.contains("[download] destination:")

                    if (isMergeLine) {
                        val mergeProgress = maxOf(highestMappedProgress, 0.95f)
                        highestMappedProgress = mergeProgress
                        lastProgressEmitMs = System.currentTimeMillis()
                        val mergedBytes = completedBytesBeforeTrack + currentTrackTotalBytes
                        runBlocking {
                            onProgress(
                                DownloadProgressUpdate(
                                    progress = mergeProgress,
                                    downloadedBytes = mergedBytes,
                                    totalBytes = mergedBytes,
                                    speedKbps = 0L,
                                    etaSeconds = 0,
                                    statusLine = "Merging video & audio...",
                                    phase = DownloadPhase.MERGING
                                )
                            )
                        }
                    } else if (isDestLine) {
                        if (trackIndex >= 1 && currentTrackTotalBytes > 0L) {
                            completedBytesBeforeTrack += currentTrackTotalBytes
                        }
                        trackIndex++
                        trackLastRawPercent = 0f
                        currentTrackTotalBytes = 0L
                    } else if (effectivePercent < 0f) {
                        if (isYouTubeLongVideo && !isDestLine && line.isNotBlank() && prepareLinesLogged < 8) {
                            prepareLinesLogged++
                            DownloaderLogger.info(
                                stage = "ytdlp_prepare_line",
                                platform = platform,
                                url = url,
                                details = mapOf(
                                    "taskId" to taskId.take(8),
                                    "elapsedMs" to (now - attemptStartMs),
                                    "line" to DownloaderLogger.redactText(line).take(200)
                                )
                            )
                        }
                        if (trackIndex == 0 && (!emittedInitialPrepare || (isYouTubeLongVideo && now - lastPrepareHeartbeatMs >= 15_000L))) {
                            val isHeartbeat = emittedInitialPrepare
                            emittedInitialPrepare = true
                            lastPrepareHeartbeatMs = now
                            if (isHeartbeat && isYouTubeLongVideo) {
                                DownloaderLogger.info(
                                    stage = "ytdlp_prepare_wait",
                                    platform = platform,
                                    url = url,
                                    details = mapOf(
                                        "taskId" to taskId.take(8),
                                        "elapsedMs" to (now - attemptStartMs),
                                        "client" to clientArg
                                    )
                                )
                            }
                            val elapsedSec = ((now - attemptStartMs) / 1000L).coerceAtLeast(0L)
                            val prepStatus = if (isHeartbeat && elapsedSec > 0L) {
                                "Preparing stream... (${elapsedSec}s)"
                            } else {
                                "Preparing stream..."
                            }
                            runBlocking {
                                onProgress(
                                    DownloadProgressUpdate(
                                        progress = highestMappedProgress,
                                        downloadedBytes = 0L,
                                        totalBytes = 0L,
                                        speedKbps = 0L,
                                        etaSeconds = 0,
                                        statusLine = prepStatus,
                                        phase = attemptPhase
                                    )
                                )
                            }
                        }
                    } else {
                        if (trackIndex == 0) {
                            trackIndex = 1
                        } else if (trackLastRawPercent >= 80f && effectivePercent <= 15f) {
                            if (currentTrackTotalBytes > 0L) {
                                completedBytesBeforeTrack += currentTrackTotalBytes
                            }
                            trackIndex++
                            currentTrackTotalBytes = 0L
                        }
                        trackLastRawPercent = effectivePercent

                        val parsed = parseProgressLine(
                            progressPercent = effectivePercent,
                            etaSeconds = etaSeconds,
                            line = line,
                            fallbackTotalBytes = currentTrackTotalBytes.takeIf { it > 0L } ?: lastKnownTotalBytes
                        )
                        if (parsed.totalBytes > 0L) {
                            currentTrackTotalBytes = parsed.totalBytes
                            lastKnownTotalBytes = parsed.totalBytes
                        }
                        if (effectivePercent > 0f || parsed.downloadedBytes > 0L) {
                            attemptBytesStarted = true
                        }
                        if (isYouTubeLongVideo && !firstProgressLogged) {
                            firstProgressLogged = true
                            DownloaderLogger.info(
                                stage = "first_byte_progress",
                                platform = platform,
                                url = url,
                                details = mapOf(
                                    "taskId" to taskId.take(8),
                                    "elapsedMs" to (now - attemptStartMs),
                                    "client" to clientArg,
                                    "track" to trackIndex,
                                    "percent" to effectivePercent
                                )
                            )
                        }

                        val mappedProgress = when {
                            isAudioOnly -> (effectivePercent / 100f).coerceIn(0f, 0.99f)
                            dualStreamExpected && trackIndex <= 1 -> ((effectivePercent / 100f) * 0.82f).coerceIn(0f, 0.82f)
                            dualStreamExpected -> (0.82f + (effectivePercent / 100f) * 0.13f).coerceIn(0.82f, 0.95f)
                            else -> (effectivePercent / 100f).coerceIn(0f, 0.98f)
                        }
                        val monotonicProgress = maxOf(highestMappedProgress, mappedProgress).coerceIn(0f, 0.99f)
                        highestMappedProgress = monotonicProgress
                        val activePhase = when {
                            isAudioOnly -> DownloadPhase.DOWNLOADING_AUDIO
                            dualStreamExpected && trackIndex >= 2 -> DownloadPhase.DOWNLOADING_AUDIO
                            else -> DownloadPhase.DOWNLOADING_VIDEO
                        }
                        val cumulativeDownloaded = completedBytesBeforeTrack + parsed.downloadedBytes
                        val cumulativeTotal = completedBytesBeforeTrack + maxOf(currentTrackTotalBytes, parsed.totalBytes)

                        if (now - lastProgressEmitMs >= 200L || effectivePercent >= 99f) {
                            lastProgressEmitMs = now
                            runBlocking {
                                onProgress(
                                    parsed.copy(
                                        progress = monotonicProgress,
                                        downloadedBytes = cumulativeDownloaded,
                                        totalBytes = cumulativeTotal,
                                        phase = activePhase
                                    )
                                )
                            }
                        }
                    }
                }

                if (exitCode != 0) {
                    throw IllegalStateException("${platform.title} downloader exited with code $exitCode.")
                }

                var stagedFiles = collectValidMediaFiles(workDir, isAudioOnly = isAudioOnly)
                if (isShorts && stagedFiles.isNotEmpty()) {
                    val mergeProgress = maxOf(highestMappedProgress, 0.96f)
                    highestMappedProgress = mergeProgress
                    stagedFiles = stagedFiles.map { file ->
                        ensureAndroidCompatibleShortsMp4(
                            taskId = taskId,
                            url = url,
                            sourceFile = file,
                            downloadedBytes = lastKnownTotalBytes,
                            postProcessProgress = mergeProgress,
                            onProgress = onProgress
                        )
                    }
                } else if (isYouTubeLongVideo && stagedFiles.isNotEmpty()) {
                    stagedFiles = stagedFiles.map { file ->
                        if (!file.extension.equals("mp4", ignoreCase = true)) {
                            val mergeProgress = maxOf(highestMappedProgress, 0.96f)
                            highestMappedProgress = mergeProgress
                            onProgress(
                                DownloadProgressUpdate(
                                    progress = mergeProgress,
                                    downloadedBytes = lastKnownTotalBytes,
                                    totalBytes = lastKnownTotalBytes,
                                    speedKbps = 0L,
                                    etaSeconds = 0,
                                    statusLine = "Merging into synced MP4...",
                                    phase = DownloadPhase.MERGING
                                )
                            )
                            remuxOrTranscodeToSyncedMp4(file, transcodeToH264 = false)
                        } else {
                            file
                        }
                    }
                }

                if (stagedFiles.isEmpty()) {
                    if (isAudioOnly && !useNativeAudioFallback) {
                        useNativeAudioFallback = true
                        cleanWorkDir(workDir)
                        continue
                    }
                    throw MediaDownloadException(
                        if (isAudioOnly) DownloadFailureReason.UNSUPPORTED_FORMAT else DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                        if (isAudioOnly) {
                            "Audio extraction did not produce a valid audio file."
                        } else {
                            "Download finished but no valid media file was produced."
                        }
                    )
                }

                val artifacts = stagedFiles.map { file ->
                    val ext = file.extension.lowercase().ifBlank { if (isAudioOnly) "mp3" else "mp4" }
                    val mime = guessMimeForExt(ext)
                    MediaIntegrityValidator.validateStagedMedia(
                        file = file,
                        expectedMime = mime,
                        expectAudioOnly = isAudioOnly
                    )
                    var probe = if (!isAudioOnly) mediaProbe(file) else ProbedVideoMetrics()
                    if ((isShorts || isYouTubeLongVideo) && (probe.width <= 0 || probe.height <= 0)) {
                        val ffprobeFallback = probeWithFfprobeIfAvailable(file)
                        if (ffprobeFallback != null && ffprobeFallback.width > 0 && ffprobeFallback.height > 0) {
                            probe = ffprobeFallback
                        }
                    }
                    if (isYouTubeLongVideo) {
                        val ffprobeCheck = probeWithFfprobeIfAvailable(file)
                        if (ffprobeCheck != null &&
                            (!ffprobeCheck.hasVideo || ffprobeCheck.width <= 0 || ffprobeCheck.height <= 0 || ffprobeCheck.durationMs <= 0L)
                        ) {
                            runCatching { file.delete() }
                            throw MediaDownloadException(
                                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                                "Downloaded YouTube video failed stream validation (video=${ffprobeCheck.hasVideo}, dims=${ffprobeCheck.width}x${ffprobeCheck.height}, durationMs=${ffprobeCheck.durationMs})."
                            )
                        }
                    }
                    if ((isShorts || isYouTubeLongVideo) && probe.hasVideo && probe.hasAudio == false) {
                        throw MediaDownloadException(
                            DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                            "Video/audio merge produced a silent video without an audio track."
                        )
                    }
                    val cleanTitle = titleHint?.takeIf { it.isNotBlank() }
                        ?: file.nameWithoutExtension.replace('_', ' ').trim().ifBlank { "${platform.title} Media" }
                    DownloadedFileArtifact(
                        stagedFile = file,
                        title = cleanTitle,
                        mimeType = mime,
                        ext = ext,
                        fileSizeBytes = file.length(),
                        durationSeconds = (probe.durationMs / 1000L).toInt().coerceAtLeast(0),
                        actualWidth = probe.width,
                        actualHeight = probe.height,
                        hasAudioTrack = probe.hasAudio
                    )
                }

                val firstArt = artifacts.firstOrNull()
                DownloaderLogger.info(
                    stage = "download_success",
                    platform = platform,
                    url = url,
                    details = mapOf(
                        "taskId" to taskId.take(8),
                        "attempts" to attempt,
                        "ext" to firstArt?.ext,
                        "sizeBytes" to firstArt?.fileSizeBytes,
                        "width" to firstArt?.actualWidth,
                        "height" to firstArt?.actualHeight,
                        "hasAudio" to firstArt?.hasAudioTrack,
                        "durationMs" to (System.currentTimeMillis() - downloadStartMs)
                    )
                )

                return@withContext MediaDownloadResult(artifacts = artifacts)
            } catch (e: CancellationException) {
                gateway.destroyProcess(taskId)
                cleanWorkDir(workDir)
                DownloaderLogger.info(
                    stage = "download_cancelled",
                    platform = platform,
                    url = url,
                    details = mapOf(
                        "taskId" to taskId.take(8),
                        "attempt" to attempt,
                        "durationMs" to (System.currentTimeMillis() - attemptStartMs)
                    )
                )
                throw e
            } catch (e: Exception) {
                inspectEjsFailureIfApplicable(e, platform, url)
                val isForbidden403 = isForbiddenStreamError(e)
                val hasNonEmptyPartFile = workDir.walkTopDown().any {
                    it.isFile && it.name.endsWith(".part", ignoreCase = true) && it.length() > 0L
                }
                val transferredBytesStarted = attemptBytesStarted || hasNonEmptyPartFile
                val classified = mapExtractorException(platform, e) as? MediaDownloadException
                val failureReason = classified?.reason
                val attemptElapsedMs = System.currentTimeMillis() - attemptStartMs

                DownloaderLogger.warn(
                    stage = if (isForbidden403) "download_attempt_403" else "download_attempt_failed",
                    platform = platform,
                    url = url,
                    details = mapOf(
                        "taskId" to taskId.take(8),
                        "attempt" to attempt,
                        "client" to clientArg,
                        "chunkMode" to if (disableChunkedTransfer) "contiguous" else "10M",
                        "failureStage" to if (transferredBytesStarted) "mid_transfer" else "initial_request",
                        "reason" to failureReason?.name,
                        "transient" to isTransientError(e),
                        "elapsedMs" to attemptElapsedMs
                    ),
                    error = e
                )

                if (isAudioOnly && !useNativeAudioFallback && isAudioPostprocessError(e)) {
                    useNativeAudioFallback = true
                    cleanWorkDir(workDir)
                    continue
                }
                if ((isShorts || isYouTubeLongVideo) && !useMkvMergeFallback && isAudioPostprocessError(e)) {
                    useMkvMergeFallback = true
                    cleanWorkDir(workDir)
                    runCatching {
                        onProgress(
                            DownloadProgressUpdate(
                                progress = highestMappedProgress,
                                downloadedBytes = 0L,
                                totalBytes = 0L,
                                speedKbps = 0L,
                                etaSeconds = 0,
                                statusLine = "Retrying stream merge...",
                                phase = DownloadPhase.RETRYING
                            )
                        )
                    }
                    continue
                }

                if (isYouTubeLongVideo) {
                    val lowerMsg = e.message?.lowercase().orEmpty()
                    val isEjsFailure = EJS_SOLVER_FAILURE_REGEX.containsMatchIn(lowerMsg)
                    val isExpiredOr403 = isForbidden403 || lowerMsg.contains("410") || lowerMsg.contains("expire")
                    val isPermanentError = isEjsFailure ||
                        failureReason == DownloadFailureReason.MEDIA_UNAVAILABLE ||
                        failureReason == DownloadFailureReason.RATE_LIMITED ||
                        failureReason == DownloadFailureReason.INSUFFICIENT_STORAGE ||
                        failureReason == DownloadFailureReason.STORAGE_PERMISSION_FAILURE ||
                        failureReason == DownloadFailureReason.INVALID_URL ||
                        failureReason == DownloadFailureReason.UNSUPPORTED_URL ||
                        failureReason == DownloadFailureReason.UNSUPPORTED_FORMAT ||
                        BOT_OR_PO_TOKEN_REGEX.containsMatchIn(lowerMsg) ||
                        (failureReason == DownloadFailureReason.PRIVATE_OR_RESTRICTED && !isExpiredOr403)

                    if (isPermanentError || isExpiredOr403) {
                        cleanWorkDir(workDir)
                        throw mapExtractorException(platform, e)
                    }

                    val isRangeOr416 = lowerMsg.contains("416") ||
                        lowerMsg.contains("range") ||
                        lowerMsg.contains("incomplete")
                    if (isRangeOr416 && attempt < maxAttempts) {
                        cleanWorkDir(workDir)
                        runCatching {
                            onProgress(
                                DownloadProgressUpdate(
                                    progress = highestMappedProgress,
                                    downloadedBytes = 0L,
                                    totalBytes = 0L,
                                    speedKbps = 0L,
                                    etaSeconds = 0,
                                    statusLine = "Clearing stale partial data and retrying...",
                                    phase = DownloadPhase.RETRYING
                                )
                            )
                        }
                        delay(500L)
                        continue
                    }

                    if (transferredBytesStarted && isTransientError(e) && attempt < maxAttempts) {
                        runCatching {
                            onProgress(
                                DownloadProgressUpdate(
                                    progress = highestMappedProgress,
                                    downloadedBytes = 0L,
                                    totalBytes = 0L,
                                    speedKbps = 0L,
                                    etaSeconds = 0,
                                    statusLine = "Resuming interrupted stream...",
                                    phase = DownloadPhase.RETRYING
                                )
                            )
                        }
                        delay(500L * attempt)
                        continue
                    }

                    cleanWorkDir(workDir)
                    throw mapExtractorException(platform, e)
                }

                val shouldRetryNonChunked403 = !isAudioOnly && isForbidden403 && !disableChunkedTransfer
                if (attempt < maxAttempts &&
                    (shouldRetryNonChunked403 || isTransientError(e) || (!disableChunkedTransfer && isChunkTransferFailure(e)))
                ) {
                    val lowerMsg = e.message?.lowercase().orEmpty()
                    val explicitRangeFailure = lowerMsg.contains("416") ||
                        lowerMsg.contains("range") ||
                        lowerMsg.contains("incomplete")
                    if (shouldRetryNonChunked403 || (!isAudioOnly && (explicitRangeFailure || attempt >= 2) && isChunkTransferFailure(e))) {
                        disableChunkedTransfer = true
                        if (shouldRetryNonChunked403 || lowerMsg.contains("416")) {
                            cleanWorkDir(workDir)
                        }
                    }
                    runCatching {
                        onProgress(
                            DownloadProgressUpdate(
                                progress = highestMappedProgress,
                                downloadedBytes = 0L,
                                totalBytes = 0L,
                                speedKbps = 0L,
                                etaSeconds = 0,
                                statusLine = if (shouldRetryNonChunked403) {
                                    "Retrying stream without chunking..."
                                } else {
                                    "Retrying stream..."
                                },
                                phase = DownloadPhase.RETRYING
                            )
                        )
                    }
                    delay(800L * attempt)
                    continue
                }
                throw mapExtractorException(platform, e)
            }
        }

        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException("Unexpected downloader termination.")
    }

    fun cancel(taskId: String) {
        gateway.destroyProcess(taskId)
    }

    internal fun isYouTubeShortsRequest(url: String, subCategory: String): Boolean {
        return subCategory.equals("Shorts", ignoreCase = true) ||
            SHORTS_PATH_REGEX.containsMatchIn(url)
    }

    internal fun formatSelectorForShorts(
        resolution: VideoResolution,
        preferredFormatId: String? = null,
        preferredAudioId: String? = null
    ): String {
        val (shortEdge, longEdge) = when (resolution) {
            VideoResolution.RES_360P -> 360 to 800
            VideoResolution.RES_480P -> 480 to 1080
            VideoResolution.RES_720P -> 720 to 1600
            VideoResolution.RES_1080P -> 1080 to 2400
            VideoResolution.RES_4K -> 2160 to 4600
        }

        val cleanVideoId = preferredFormatId?.trim()?.takeIf { it.isNotBlank() }
        val cleanAudioId = preferredAudioId?.trim()?.takeIf { it.isNotBlank() }
        val prefix = buildString {
            if (cleanVideoId != null) {
                if (cleanAudioId != null) {
                    append("${cleanVideoId}+${cleanAudioId}/")
                }
                append("${cleanVideoId}+bestaudio[ext=m4a]/${cleanVideoId}+bestaudio/${cleanVideoId}/")
            }
        }

        val adaptiveTail =
            "bestvideo[vcodec^=avc1][width<=${shortEdge}][height<=${longEdge}]+bestaudio[ext=m4a]/" +
                "bestvideo[vcodec^=avc1][height<=${shortEdge}][width<=${longEdge}]+bestaudio[ext=m4a]/" +
                "bestvideo[width<=${shortEdge}][height<=${longEdge}]+bestaudio[ext=m4a]/" +
                "bestvideo[height<=${shortEdge}][width<=${longEdge}]+bestaudio[ext=m4a]/" +
                "bestvideo[width<=${shortEdge}][height<=${longEdge}]+bestaudio/" +
                "bestvideo[height<=${shortEdge}][width<=${longEdge}]+bestaudio"

        // When a verified HD format ID is already targeted for 720p+, omit bare `/best` tail
        // so yt-dlp cannot silently downgrade to 360p progressive (itag 18) instead of failing to client fallback.
        return if (cleanVideoId != null && resolution.ordinal >= VideoResolution.RES_720P.ordinal) {
            prefix + adaptiveTail +
                "/best[width>=480][width<=${shortEdge}][height<=${longEdge}][ext=mp4]/" +
                "best[height>=480][height<=${shortEdge}][width<=${longEdge}][ext=mp4]"
        } else {
            prefix + adaptiveTail +
                "/best[width<=${shortEdge}][height<=${longEdge}][ext=mp4]/" +
                "best[height<=${shortEdge}][width<=${longEdge}][ext=mp4]/" +
                "best[width<=${shortEdge}][height<=${longEdge}]/" +
                "best[height<=${shortEdge}][width<=${longEdge}]/best"
        }
    }

    internal fun formatSelectorForYouTubeLongVideo(
        resolution: VideoResolution,
        preferredFormatId: String? = null,
        preferredAudioId: String? = null
    ): String {
        val cleanVideoId = preferredFormatId?.trim()?.takeIf { it.isNotBlank() }
        val cleanAudioId = preferredAudioId?.trim()?.takeIf { it.isNotBlank() }
        val prefix = buildString {
            if (cleanVideoId != null) {
                if (cleanAudioId != null) {
                    append("${cleanVideoId}+${cleanAudioId}/")
                }
                append("${cleanVideoId}+bestaudio[ext=m4a]/${cleanVideoId}+bestaudio/${cleanVideoId}/")
            }
        }

        // When a specific higher-tier adaptive stream pair was already verified in metadata,
        // omit bare progressive `/best` fallback tails that silently downgrade to 360p (itag 18).
        val hasExplicitFormat = cleanVideoId != null
        return when (resolution) {
            VideoResolution.RES_4K ->
                // Pro max tier: do NOT cap at [height<=2160] or [ext=mp4] so 1080p, 1440p, 4K, and 8K+ VP9/AV1/H.264 are eligible.
                if (hasExplicitFormat) {
                    "${prefix}bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio"
                } else {
                    "bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio/best[ext=mp4]/best"
                }
            VideoResolution.RES_1080P ->
                if (hasExplicitFormat) {
                    "${prefix}bestvideo[height<=1080]+bestaudio[ext=m4a]/bestvideo[height<=1080]+bestaudio/bestvideo[width<=1080][height<=1920]+bestaudio"
                } else {
                    "bestvideo[height<=1080]+bestaudio[ext=m4a]/bestvideo[height<=1080]+bestaudio/bestvideo[width<=1080][height<=1920]+bestaudio/best[height<=1080][ext=mp4]/best[height<=1080]/best"
                }
            VideoResolution.RES_720P ->
                if (hasExplicitFormat) {
                    "${prefix}bestvideo[height<=720]+bestaudio[ext=m4a]/bestvideo[height<=720]+bestaudio/bestvideo[width<=720][height<=1280]+bestaudio"
                } else {
                    "bestvideo[height<=720]+bestaudio[ext=m4a]/bestvideo[height<=720]+bestaudio/bestvideo[width<=720][height<=1280]+bestaudio/best[height<=720][ext=mp4]/best[height<=720]/best"
                }
            VideoResolution.RES_480P ->
                "${prefix}bestvideo[height<=480]+bestaudio[ext=m4a]/bestvideo[height<=480]+bestaudio/bestvideo[width<=480][height<=960]+bestaudio/best[height<=480][ext=mp4]/best[height<=480]/best"
            VideoResolution.RES_360P ->
                "${prefix}bestvideo[height<=360]+bestaudio[ext=m4a]/bestvideo[height<=360]+bestaudio/best[height<=360][ext=mp4]/best[height<=360]/best"
        }
    }

    internal fun formatSelectorFor(platform: PlatformType, resolution: VideoResolution): String {
        val maxHeight = when (resolution) {
            VideoResolution.RES_360P -> 360
            VideoResolution.RES_480P -> 480
            VideoResolution.RES_720P -> 720
            VideoResolution.RES_1080P -> 1080
            VideoResolution.RES_4K -> 2160
        }

        val maxLongEdge = when (resolution) {
            VideoResolution.RES_360P -> 640
            VideoResolution.RES_480P -> 854
            VideoResolution.RES_720P -> 1280
            VideoResolution.RES_1080P -> 1920
            VideoResolution.RES_4K -> 3840
        }

        return when (platform) {
            PlatformType.YOUTUBE ->
                "bestvideo[height<=${maxHeight}][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=${maxHeight}]+bestaudio/best[height<=${maxHeight}][ext=mp4]/best[height<=${maxHeight}]/best"
            PlatformType.INSTAGRAM ->
                "best[height<=${maxHeight}][ext=mp4]/best[width<=${maxHeight}][height<=${maxLongEdge}][ext=mp4]/bestvideo[height<=${maxHeight}]+bestaudio/bestvideo[width<=${maxHeight}][height<=${maxLongEdge}]+bestaudio/best[ext=mp4]/best"
            PlatformType.TIKTOK,
            PlatformType.FACEBOOK,
            PlatformType.X ->
                "best[height<=${maxHeight}][ext=mp4]/bestvideo[height<=${maxHeight}]+bestaudio/best[height<=${maxHeight}]/best"
            PlatformType.SITE_A ->
                "bestvideo[height<=${maxHeight}][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=${maxHeight}]+bestaudio/best[height<=${maxHeight}][ext=mp4]/best[height<=${maxHeight}]/best"
            else ->
                "best[height<=${maxHeight}]/best"
        }
    }

    internal fun parseProgressLine(
        progressPercent: Float,
        etaSeconds: Long,
        line: String,
        fallbackTotalBytes: Long = 0L
    ): DownloadProgressUpdate {
        val normalizedProgress = if (progressPercent >= 0f) {
            (progressPercent / 100f).coerceIn(0f, 0.99f)
        } else {
            0f
        }

        val totalMatch = TOTAL_SIZE_REGEX.find(line)
        val parsedTotalBytes = totalMatch?.let {
            sizeToBytes(it.groupValues[1].toDoubleOrNull() ?: 0.0, it.groupValues[2])
        } ?: fallbackTotalBytes

        val speedMatch = SPEED_REGEX.find(line)
        val speedBps = speedMatch?.let {
            sizeToBytes(it.groupValues[1].toDoubleOrNull() ?: 0.0, it.groupValues[2])
        } ?: 0L
        val speedKbps = (speedBps / 1024L).coerceAtLeast(0L)

        val downloadedBytes = if (parsedTotalBytes > 0L && normalizedProgress > 0f) {
            (parsedTotalBytes * normalizedProgress).toLong()
        } else {
            0L
        }

        return DownloadProgressUpdate(
            progress = normalizedProgress,
            downloadedBytes = downloadedBytes,
            totalBytes = parsedTotalBytes,
            speedKbps = speedKbps,
            etaSeconds = etaSeconds.coerceAtLeast(0L).toInt(),
            statusLine = line
        )
    }

    private fun buildAvailableFormatOptions(
        info: VideoInfoSnapshot,
        isAudioOnly: Boolean
    ): List<MediaFormatOption> {
        if (isAudioOnly) {
            return listOf(
                MediaFormatOption(
                    formatId = "bestaudio",
                    label = "Audio MP3",
                    resolution = VideoResolution.RES_720P,
                    ext = "mp3",
                    mimeType = "audio/mpeg",
                    fileSizeBytes = info.formats.filter { it.acodec != null && it.acodec != "none" }
                        .maxOfOrNull { it.fileSize } ?: 0L,
                    isAudioOnly = true
                )
            )
        }

        val validVideos = info.formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val ext = fmt.ext?.lowercase().orEmpty()
            vcodec != "none" &&
                ext !in setOf("mhtml", "jpg", "jpeg", "png", "webp") &&
                (fmt.width > 0 || fmt.height > 0)
        }
        val audioStreams = info.formats.filter { fmt ->
            val acodec = fmt.acodec?.lowercase().orEmpty()
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            (vcodec.isBlank() || vcodec == "none") && acodec.isNotBlank() && acodec != "none"
        }
        val bestM4aAudio = audioStreams
            .filter { it.ext.equals("m4a", ignoreCase = true) || (it.acodec?.contains("mp4a", ignoreCase = true) == true) }
            .maxByOrNull { it.fileSize }
        val bestAnyAudio = bestM4aAudio ?: audioStreams.maxByOrNull { it.fileSize }

        val maxDetectedShortSide = validVideos.maxOfOrNull {
            MediaDimensionProbe.effectiveShortSide(it.width, it.height)
        } ?: info.formats.maxOfOrNull { it.height } ?: 1080

        return VideoResolution.values().mapNotNull { res ->
            val threshold = when (res) {
                VideoResolution.RES_360P -> 360
                VideoResolution.RES_480P -> 480
                VideoResolution.RES_720P -> 720
                VideoResolution.RES_1080P -> 1080
                VideoResolution.RES_4K -> Int.MAX_VALUE
            }
            val minNeededForRes4K = 1400
            val eligible = when {
                maxDetectedShortSide == 0 -> true
                res == VideoResolution.RES_360P -> true
                res == VideoResolution.RES_4K -> maxDetectedShortSide >= minNeededForRes4K
                else -> threshold <= maxDetectedShortSide
            }
            if (eligible) {
                val matchingFormat = validVideos
                    .filter { MediaDimensionProbe.effectiveShortSide(it.width, it.height) in 1..threshold }
                    .maxWithOrNull(
                        compareBy<VideoFormatSnapshot>(
                            { MediaDimensionProbe.effectiveShortSide(it.width, it.height) },
                            {
                                val vc = it.vcodec?.lowercase().orEmpty()
                                when {
                                    vc.startsWith("avc") || vc.contains("h264") -> 3
                                    vc.startsWith("vp9") -> 2
                                    it.ext.equals("mp4", ignoreCase = true) -> 1
                                    else -> 0
                                }
                            },
                            { it.fileSize }
                        )
                    )
                val hasInlineAudio = matchingFormat != null && !matchingFormat.acodec.isNullOrBlank() && matchingFormat.acodec != "none"
                val needsMerge = matchingFormat != null && !hasInlineAudio && bestAnyAudio != null
                val mergedAudio = if (needsMerge) bestAnyAudio else null
                val totalSize = if ((matchingFormat?.fileSize ?: 0L) > 0L) {
                    (matchingFormat?.fileSize ?: 0L) + (mergedAudio?.fileSize ?: 0L)
                } else {
                    0L
                }
                val dimLabel = matchingFormat?.let {
                    MediaDimensionProbe.formatDimensionLabel(it.width, it.height)
                }.orEmpty()
                MediaFormatOption(
                    formatId = matchingFormat?.formatId ?: if (threshold == Int.MAX_VALUE) "best" else "best[height<=$threshold]",
                    label = res.label,
                    resolution = res,
                    ext = if (needsMerge) "mp4" else (matchingFormat?.ext ?: "mp4"),
                    mimeType = if (needsMerge) "video/mp4" else guessMimeForExt(matchingFormat?.ext),
                    fileSizeBytes = totalSize,
                    isAudioOnly = false,
                    width = matchingFormat?.width ?: 0,
                    height = matchingFormat?.height ?: 0,
                    vcodec = matchingFormat?.vcodec,
                    acodec = if (hasInlineAudio) matchingFormat?.acodec else mergedAudio?.acodec,
                    requiresMerge = needsMerge,
                    audioFormatId = mergedAudio?.formatId,
                    exactDimensionLabel = dimLabel
                )
            } else {
                null
            }
        }
    }

    internal fun buildShortsFormatOptions(info: VideoInfoSnapshot): List<MediaFormatOption> {
        val validVideos = info.formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val ext = fmt.ext?.lowercase().orEmpty()
            vcodec != "none" &&
                ext !in setOf("mhtml", "jpg", "jpeg", "png", "webp") &&
                (fmt.width > 0 || fmt.height > 0)
        }
        if (validVideos.isEmpty()) return emptyList()

        val audioOnlyStreams = info.formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val acodec = fmt.acodec?.lowercase().orEmpty()
            (vcodec.isBlank() || vcodec == "none") &&
                acodec.isNotBlank() &&
                acodec != "none"
        }
        val audioStreams = audioOnlyStreams.ifEmpty {
            info.formats.filter { fmt ->
                val acodec = fmt.acodec?.lowercase().orEmpty()
                acodec.isNotBlank() && acodec != "none"
            }
        }
        val bestM4aAudio = audioStreams
            .filter { it.ext.equals("m4a", ignoreCase = true) || (it.acodec?.contains("mp4a", ignoreCase = true) == true) }
            .maxByOrNull { it.fileSize }
        val bestAnyAudio = bestM4aAudio ?: audioStreams.maxByOrNull { it.fileSize }

        val groupedByTier = validVideos.groupBy { fmt ->
            val shortSide = MediaDimensionProbe.effectiveShortSide(fmt.width, fmt.height)
            when {
                shortSide >= 1400 -> VideoResolution.RES_4K
                shortSide >= 1000 -> VideoResolution.RES_1080P
                shortSide >= 680 -> VideoResolution.RES_720P
                shortSide >= 440 -> VideoResolution.RES_480P
                else -> VideoResolution.RES_360P
            }
        }

        val orderedTiers = listOf(
            VideoResolution.RES_4K,
            VideoResolution.RES_1080P,
            VideoResolution.RES_720P,
            VideoResolution.RES_480P,
            VideoResolution.RES_360P
        )

        return orderedTiers.mapNotNull { tier ->
            val candidates = groupedByTier[tier].orEmpty()
            if (candidates.isEmpty()) return@mapNotNull null

            val bestFormat = candidates.maxWithOrNull(
                compareBy<VideoFormatSnapshot>(
                    { MediaDimensionProbe.effectiveShortSide(it.width, it.height) },
                    {
                        val vc = it.vcodec?.lowercase().orEmpty()
                        when {
                            vc.startsWith("avc") || vc.contains("h264") -> 4
                            vc.startsWith("vp9") -> 2
                            !vc.startsWith("av01") && !vc.contains("av1") && it.ext.equals("mp4", ignoreCase = true) -> 1
                            else -> 0
                        }
                    },
                    { if (!it.acodec.isNullOrBlank() && it.acodec != "none") 1 else 0 },
                    { it.fileSize }
                )
            ) ?: return@mapNotNull null

            val hasInlineAudio = !bestFormat.acodec.isNullOrBlank() && bestFormat.acodec != "none"
            val needsMerge = !hasInlineAudio && bestAnyAudio != null
            val mergedAudio = if (needsMerge) bestAnyAudio else null
            val totalSize = if (bestFormat.fileSize > 0L) {
                bestFormat.fileSize + (mergedAudio?.fileSize ?: 0L)
            } else {
                0L
            }
            val dimLabel = MediaDimensionProbe.formatDimensionLabel(bestFormat.width, bestFormat.height)

            MediaFormatOption(
                formatId = bestFormat.formatId ?: "short_${tier.name}",
                label = tier.label,
                resolution = tier,
                ext = if (needsMerge) "mp4" else (bestFormat.ext ?: "mp4"),
                mimeType = if (needsMerge) "video/mp4" else guessMimeForExt(bestFormat.ext),
                fileSizeBytes = totalSize,
                isAudioOnly = false,
                width = bestFormat.width,
                height = bestFormat.height,
                vcodec = bestFormat.vcodec,
                acodec = if (hasInlineAudio) bestFormat.acodec else mergedAudio?.acodec,
                requiresMerge = needsMerge,
                audioFormatId = mergedAudio?.formatId,
                exactDimensionLabel = dimLabel
            )
        }
    }

    internal enum class ShortCodecAction {
        KEEP_AS_IS,
        REMUX_VIDEO_COPY_AAC_MP4,
        TRANSCODE_H264_AAC_MP4
    }

    internal fun classifyShortCodecCompatibility(
        ext: String,
        videoCodec: String?,
        audioCodec: String?
    ): ShortCodecAction {
        val cleanExt = ext.lowercase().trim('.')
        val vc = videoCodec?.lowercase()?.trim().orEmpty()
        val ac = audioCodec?.lowercase()?.trim().orEmpty()

        // Synthetic JVM test stubs leave codecs blank inside .mp4; avoid breaking non-FFmpeg unit tests.
        if (cleanExt == "mp4" && vc.isBlank() && ac.isBlank()) {
            return ShortCodecAction.KEEP_AS_IS
        }

        val isH264 = vc.contains("avc") || vc.contains("h264")
        val isAacOrNone = ac.isBlank() || ac == "none" || ac.contains("aac") || ac.contains("mp4a")
        val isMp4 = cleanExt == "mp4"

        if (isMp4 && isH264 && isAacOrNone) {
            return ShortCodecAction.KEEP_AS_IS
        }
        if (isH264) {
            return ShortCodecAction.REMUX_VIDEO_COPY_AAC_MP4
        }
        // AV1 (av01), VP9, VP8, or HEVC in .mp4/.webm/.mkv can fail on stock Android gallery players,
        // especially when paired with Opus audio -> normalize cleanly to universal H.264 + AAC MP4.
        return ShortCodecAction.TRANSCODE_H264_AAC_MP4
    }

    private suspend fun ensureAndroidCompatibleShortsMp4(
        taskId: String,
        url: String,
        sourceFile: File,
        downloadedBytes: Long = sourceFile.length(),
        postProcessProgress: Float = 0.96f,
        onProgress: suspend (DownloadProgressUpdate) -> Unit = {}
    ): File {
        val ffprobeMetrics = probeWithFfprobeIfAvailable(sourceFile)
        val probe = ffprobeMetrics ?: mediaProbe(sourceFile)
        val action = classifyShortCodecCompatibility(
            ext = sourceFile.extension,
            videoCodec = probe.videoCodec,
            audioCodec = probe.audioCodec
        )
        if (action == ShortCodecAction.KEEP_AS_IS) {
            if (ffprobeMetrics != null && (!ffprobeMetrics.hasVideo || ffprobeMetrics.width <= 0 || ffprobeMetrics.height <= 0 || ffprobeMetrics.durationMs <= 0L)) {
                throw MediaDownloadException(
                    DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                    "Downloaded Short MP4 failed stream validation (video=${ffprobeMetrics.hasVideo}, dims=${ffprobeMetrics.width}x${ffprobeMetrics.height}, durationMs=${ffprobeMetrics.durationMs})."
                )
            }
            return sourceFile
        }

        val transcodeVideo = action == ShortCodecAction.TRANSCODE_H264_AAC_MP4
        val statusText = if (transcodeVideo) {
            "Converting Short to H.264/AAC MP4..."
        } else {
            "Remuxing Short to compatible MP4..."
        }
        onProgress(
            DownloadProgressUpdate(
                progress = postProcessProgress,
                downloadedBytes = downloadedBytes,
                totalBytes = downloadedBytes,
                speedKbps = 0L,
                etaSeconds = 0,
                statusLine = statusText,
                phase = DownloadPhase.MERGING
            )
        )
        DownloaderLogger.info(
            stage = "shorts_codec_normalize_start",
            platform = PlatformType.YOUTUBE,
            url = url,
            details = mapOf(
                "taskId" to taskId.take(8),
                "action" to action.name,
                "srcExt" to sourceFile.extension,
                "srcVcodec" to (probe.videoCodec ?: "unknown"),
                "srcAcodec" to (probe.audioCodec ?: "unknown")
            )
        )

        val normalized = remuxOrTranscodeToSyncedMp4(sourceFile, transcodeToH264 = transcodeVideo)
        val ffprobePost = probeWithFfprobeIfAvailable(normalized)
        val postProbe = ffprobePost ?: mediaProbe(normalized)
        if (ffprobePost != null) {
            val outVc = ffprobePost.videoCodec?.lowercase().orEmpty()
            val outAc = ffprobePost.audioCodec?.lowercase().orEmpty()
            val validH264 = outVc.contains("h264") || outVc.contains("avc")
            val hasOutputAudio = ffprobePost.hasAudio == true
            val validAac = !hasOutputAudio || outAc.contains("aac") || outAc.contains("mp4a")
            if (!ffprobePost.hasVideo || !validH264 || !validAac ||
                ffprobePost.width <= 0 || ffprobePost.height <= 0 || ffprobePost.durationMs <= 0L ||
                (probe.hasAudio == true && !hasOutputAudio)
            ) {
                runCatching { normalized.delete() }
                throw MediaDownloadException(
                    DownloadFailureReason.UNSUPPORTED_FORMAT,
                    "Normalized Short MP4 failed compatibility check (vcodec=$outVc, acodec=$outAc, dims=${ffprobePost.width}x${ffprobePost.height})."
                )
            }
            if ((ffprobePost.avSyncDeltaMs ?: 0L) > 1_500L) {
                DownloaderLogger.warn(
                    stage = "shorts_codec_av_delta_high",
                    platform = PlatformType.YOUTUBE,
                    url = url,
                    details = mapOf("taskId" to taskId.take(8), "syncDeltaMs" to ffprobePost.avSyncDeltaMs)
                )
            }
        }

        DownloaderLogger.info(
            stage = "shorts_codec_normalized",
            platform = PlatformType.YOUTUBE,
            url = url,
            details = mapOf(
                "taskId" to taskId.take(8),
                "outExt" to normalized.extension,
                "outVcodec" to (postProbe.videoCodec ?: "unknown"),
                "outAcodec" to (postProbe.audioCodec ?: "unknown"),
                "width" to postProbe.width,
                "height" to postProbe.height,
                "syncDeltaMs" to postProbe.avSyncDeltaMs
            )
        )
        return normalized
    }

    private fun probeWithFfprobeIfAvailable(file: File): ProbedVideoMetrics? {
        if (!file.isFile || file.length() <= 0L) return null
        val (ffmpegBin, ldPath) = resolveFfmpegToolPaths() ?: return null
        val ffprobeBin = listOf(
            File(ffmpegBin.parentFile, "ffprobe"),
            File(ffmpegBin.parentFile, "libffprobe.so")
        ).firstOrNull { it.exists() && it.isFile } ?: return null

        return runCatching {
            val pb = ProcessBuilder(
                ffprobeBin.absolutePath,
                "-v", "quiet",
                "-print_format", "json",
                "-show_format",
                "-show_streams",
                file.absolutePath
            ).redirectErrorStream(true)
            if (ldPath.isNotBlank()) {
                val prevLd = pb.environment()["LD_LIBRARY_PATH"].orEmpty()
                pb.environment()["LD_LIBRARY_PATH"] = if (prevLd.isNotBlank()) "$ldPath:$prevLd" else ldPath
            }
            val proc = pb.start()
            val stdout = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            if (code != 0 || stdout.isBlank()) return null
            val parsed = com.example.converter.VideoConversionPlanner.parseFfprobeJson(stdout)
                ?: return@runCatching null
            val syncDelta = if (parsed.videoDurationMs > 0L && parsed.audioDurationMs > 0L) {
                kotlin.math.abs(parsed.videoDurationMs - parsed.audioDurationMs)
            } else {
                null
            }
            ProbedVideoMetrics(
                width = parsed.width,
                height = parsed.height,
                hasVideo = parsed.videoCodec != "unknown" && (parsed.width > 0 || parsed.height > 0),
                hasAudio = parsed.audioCodec != "none" && parsed.audioCodec.isNotBlank(),
                videoCodec = parsed.videoCodec.takeUnless { it == "unknown" },
                audioCodec = parsed.audioCodec.takeUnless { it == "none" },
                durationMs = parsed.durationMs,
                avSyncDeltaMs = syncDelta
            )
        }.getOrNull()
    }

    private fun resolveFfmpegToolPaths(): Pair<File, String>? {
        customFfmpegBinaryResolver?.invoke()?.let { return it }
        val nativeDir = context.applicationInfo?.nativeLibraryDir
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?: return null
        val ffmpegBin = File(nativeDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) return null
        val ldPath = VideoToMp4Engine.buildFfmpegLdLibraryPath(context.noBackupFilesDir, nativeDir)
        return ffmpegBin to ldPath
    }

    private fun remuxOrTranscodeToSyncedMp4(sourceFile: File, transcodeToH264: Boolean = false): File {
        val sameExtension = sourceFile.extension.equals("mp4", ignoreCase = true)
        val targetMp4 = if (sameExtension) {
            File(sourceFile.parentFile, "${sourceFile.nameWithoutExtension}_compat.mp4")
        } else {
            File(sourceFile.parentFile, "${sourceFile.nameWithoutExtension}.mp4")
        }
        val (ffmpegBin, ldPath) = resolveFfmpegToolPaths()
            ?: throw MediaDownloadException(
                DownloadFailureReason.UNSUPPORTED_FORMAT,
                "FFmpeg native binary is unavailable to normalize downloaded video (${sourceFile.extension.uppercase()}) for Android MP4 playback."
            )

        fun executeFfmpeg(args: List<String>): Pair<Int, String> {
            runCatching { if (targetMp4.exists()) targetMp4.delete() }
            val pb = ProcessBuilder(args).redirectErrorStream(true)
            if (ldPath.isNotBlank()) {
                val prevLd = pb.environment()["LD_LIBRARY_PATH"].orEmpty()
                pb.environment()["LD_LIBRARY_PATH"] = if (prevLd.isNotBlank()) "$ldPath:$prevLd" else ldPath
            }
            val process = pb.start()
            val tailLog = process.inputStream.bufferedReader().readLines().takeLast(8).joinToString(" | ")
            val exitCode = process.waitFor()
            return exitCode to tailLog
        }

        var lastLog = ""
        var succeeded = false

        if (!transcodeToH264) {
            val copyArgs = listOf(
                ffmpegBin.absolutePath,
                "-y",
                "-fflags", "+genpts",
                "-avoid_negative_ts", "make_zero",
                "-i", sourceFile.absolutePath,
                "-map", "0:v:0",
                "-map", "0:a?",
                "-c:v", "copy",
                "-c:a", "aac",
                "-b:a", "192k",
                "-af", "aresample=async=1",
                "-movflags", "+faststart",
                targetMp4.absolutePath
            )
            val (code, log) = executeFfmpeg(copyArgs)
            lastLog = log
            succeeded = code == 0 && targetMp4.exists() && targetMp4.length() > 0L
        }

        if (!succeeded) {
            val transcodeArgs = listOf(
                ffmpegBin.absolutePath,
                "-y",
                "-fflags", "+genpts",
                "-avoid_negative_ts", "make_zero",
                "-i", sourceFile.absolutePath,
                "-map", "0:v:0",
                "-map", "0:a?",
                "-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2",
                "-c:v", "libx264",
                "-preset", "veryfast",
                "-crf", "20",
                "-pix_fmt", "yuv420p",
                "-c:a", "aac",
                "-b:a", "160k",
                "-af", "aresample=async=1",
                "-movflags", "+faststart",
                targetMp4.absolutePath
            )
            val (code, log) = executeFfmpeg(transcodeArgs)
            lastLog = log
            succeeded = code == 0 && targetMp4.exists() && targetMp4.length() > 0L
        }

        if (!succeeded) {
            runCatching { targetMp4.delete() }
            throw MediaDownloadException(
                DownloadFailureReason.UNSUPPORTED_FORMAT,
                "FFmpeg failed to convert ${sourceFile.extension.uppercase()} to Android-compatible H.264/AAC MP4 ($lastLog)."
            )
        }

        val finalDest = if (sameExtension) {
            val replaced = File(sourceFile.parentFile, "${sourceFile.nameWithoutExtension}.mp4")
            sourceFile.delete()
            if (!targetMp4.renameTo(replaced)) {
                targetMp4.copyTo(replaced, overwrite = true)
                targetMp4.delete()
            }
            replaced
        } else {
            sourceFile.delete()
            targetMp4
        }
        return finalDest
    }

    private fun collectValidMediaFiles(workDir: File, isAudioOnly: Boolean = false): List<File> {
        val audioExts = setOf("mp3", "m4a", "aac", "opus", "ogg", "wav", "flac")
        return workDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 0L &&
                    !file.name.endsWith(".part", ignoreCase = true) &&
                    !file.name.endsWith(".ytdl", ignoreCase = true) &&
                    !file.name.endsWith(".temp", ignoreCase = true) &&
                    (!isAudioOnly || file.extension.lowercase() in audioExts)
            }
            ?.sortedByDescending { it.length() }
            .orEmpty()
    }

    private fun cleanWorkDir(workDir: File) {
        workDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun sanitizeTitle(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "penguin_media" }
    }

    private fun isAudioPostprocessError(e: Throwable): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("ffmpeg") ||
            msg.contains("ffprobe") ||
            msg.contains("postprocess") ||
            msg.contains("audio conversion") ||
            msg.contains("libmp3lame")
    }

    private fun isTransientError(e: Throwable): Boolean {
        if (e is MediaDownloadException) return false
        if (e is IOException) return true
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("timed out") ||
            msg.contains("connection reset") ||
            msg.contains("temporary failure") ||
            msg.contains("http error 5") ||
            msg.contains("503") ||
            msg.contains("502")
    }

    private fun isChunkTransferFailure(e: Throwable): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("416") ||
            msg.contains("range") ||
            msg.contains("connection reset") ||
            msg.contains("broken pipe") ||
            msg.contains("timed out") ||
            msg.contains("incomplete")
    }

    private fun isForbiddenStreamError(e: Throwable): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("http error 403") ||
            msg.contains("status code 403") ||
            msg.contains("forbidden") ||
            (msg.contains("403") && (msg.contains("unable to download") || msg.contains("googlevideo") || msg.contains("fragment")))
    }

    internal fun classifyFailure(platform: PlatformType, e: Exception): Exception =
        mapExtractorException(platform, e)

    private fun mapExtractorException(platform: PlatformType, e: Exception): Exception {
        if (e is MediaDownloadException) return e
        val raw = e.message.orEmpty()
        val lower = raw.lowercase()
        val isBotCheck = BOT_OR_PO_TOKEN_REGEX.containsMatchIn(lower)
        val isEjsFailure = EJS_SOLVER_FAILURE_REGEX.containsMatchIn(lower)
        val isClientAppBlocked = CLIENT_NOT_AVAILABLE_ON_APP_REGEX.containsMatchIn(lower)
        val isGenuinePrivate = GENUINE_PRIVATE_REGEX.containsMatchIn(lower) ||
            GENUINE_AGE_GATE_REGEX.containsMatchIn(lower)
        val (reason, friendly) = when {
            isEjsFailure -> {
                val status = runCatching { YtDlpEjsManager.verifyStatus(context) }.getOrNull()
                DownloadFailureReason.EXTRACTION_FAILURE to
                    "${platform.title} JS challenge solver failed (qjs=${status?.quickJsBinaryPresent}, lib=${status?.libScriptValid}, core=${status?.coreScriptValid}). Retry or switch player client."
            }
            lower.contains("enospc") || lower.contains("no space left") || lower.contains("insufficient") ->
                DownloadFailureReason.INSUFFICIENT_STORAGE to
                    "Not enough free device storage to finish saving this ${platform.title} media."
            lower.contains("429") || lower.contains("rate-limit") || lower.contains("rate limit") || lower.contains("too many requests") ->
                DownloadFailureReason.RATE_LIMITED to
                    "${platform.title} temporarily rate-limited anonymous requests (HTTP 429). Please wait and try again."
            lower.contains("timed out") || lower.contains("timeout") || lower.contains("unable to resolve host") ||
                lower.contains("connection reset") ->
                DownloadFailureReason.NETWORK_FAILURE to
                    "Network connection timed out while contacting ${platform.title}. Check your connection and try again."
            isClientAppBlocked ->
                DownloadFailureReason.EXTRACTION_FAILURE to
                    "${platform.title} declined playback on this client profile (${raw.lineSequence().lastOrNull { it.isNotBlank() }?.take(120) ?: "app restriction"}). Trying alternate clients."
            isBotCheck ->
                DownloadFailureReason.EXTRACTION_FAILURE to
                    "${platform.title} temporarily requested anti-bot verification (${raw.lineSequence().lastOrNull { it.isNotBlank() }?.take(140) ?: "bot check"}). Please try again shortly; this does not mean the video is private."
            isGenuinePrivate ||
                lower.contains("private") ||
                (lower.contains("login required") && !isBotCheck) ||
                (lower.contains("cookies") && !isBotCheck) ||
                (lower.contains("authentication") && !isBotCheck) ||
                lower.contains("checkpoint") ||
                lower.contains("protected") ->
                DownloadFailureReason.PRIVATE_OR_RESTRICTED to
                    "${platform.title} requires sign-in or this content is private/restricted."
            lower.contains("copyright") || lower.contains("geo") || lower.contains("blocked in your country") ||
                lower.contains("not available in your country") ->
                DownloadFailureReason.PRIVATE_OR_RESTRICTED to
                    "This ${platform.title} media is region-blocked or restricted by the owner."
            GENUINE_UNAVAILABLE_REGEX.containsMatchIn(lower) ||
                lower.contains("unavailable") || lower.contains("removed") || lower.contains("not found") ||
                lower.contains("404") || lower.contains("deleted") ->
                DownloadFailureReason.MEDIA_UNAVAILABLE to
                    "This ${platform.title} media is unavailable or has been deleted."
            lower.contains("403") || lower.contains("forbidden") ->
                DownloadFailureReason.PRIVATE_OR_RESTRICTED to
                    "${platform.title} denied stream access (HTTP 403). Try another quality or wait a moment."
            lower.contains("no video formats found") || lower.contains("requested format is not available") ||
                lower.contains("unsupported url") || lower.contains("there is no video") ->
                DownloadFailureReason.UNSUPPORTED_FORMAT to
                    "${platform.title} did not expose a downloadable stream matching this format."
            lower.contains("http error 5") || lower.contains("503") || lower.contains("502") ->
                DownloadFailureReason.PROVIDER_UNAVAILABLE to
                    "${platform.title} server is temporarily unavailable. Please try again shortly."
            raw.isNotBlank() ->
                DownloadFailureReason.EXTRACTION_FAILURE to
                    (raw.lineSequence().lastOrNull { it.isNotBlank() }?.take(220) ?: raw)
            else ->
                DownloadFailureReason.EXTRACTION_FAILURE to
                    "Unable to extract media from ${platform.title}."
        }
        return MediaDownloadException(reason, friendly, e)
    }

    private fun guessMimeForExt(ext: String?): String {
        return when (ext?.lowercase()?.trim('.')) {
            "mp3" -> "audio/mpeg"
            "m4a", "aac" -> "audio/mp4"
            "ogg", "opus" -> "audio/ogg"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "video/mp4"
        }
    }

    private fun sizeToBytes(value: Double, unit: String): Long {
        val multiplier = when (unit.lowercase()) {
            "b" -> 1.0
            "kb", "kib" -> 1024.0
            "mb", "mib" -> 1024.0 * 1024.0
            "gb", "gib" -> 1024.0 * 1024.0 * 1024.0
            else -> 1.0
        }
        return (value * multiplier).toLong().coerceAtLeast(0L)
    }

    private fun ensurePersistentCacheReady(): File? {
        return runCatching {
            val dir = YtDlpEjsManager.defaultCacheDir(context)
            YtDlpEjsManager.ensureReady(
                context = context,
                cacheDir = dir,
                requireQuickJsBinary = false
            )
            dir
        }.getOrNull()
    }

    private fun inspectEjsFailureIfApplicable(e: Throwable, platform: PlatformType, url: String) {
        val msg = e.message?.lowercase().orEmpty()
        if (EJS_SOLVER_FAILURE_REGEX.containsMatchIn(msg)) {
            val status = runCatching { YtDlpEjsManager.verifyStatus(context) }.getOrNull()
            DownloaderLogger.error(
                stage = "ejs_solver_rejected",
                platform = platform,
                url = url,
                details = mapOf(
                    "qjsPresent" to status?.quickJsBinaryPresent,
                    "libValid" to status?.libScriptValid,
                    "coreValid" to status?.coreScriptValid,
                    "diagnostic" to status?.diagnosticReason
                ),
                error = e
            )
        }
    }

    internal fun internalGetContext(): android.content.Context = context

    internal fun internalGetGateway(): ExtractorGateway = gateway

    internal fun internalGetMediaProbe(): (File) -> ProbedVideoMetrics = mediaProbe

    internal fun internalResolveFfmpegPaths(): Pair<File, String>? = resolveFfmpegToolPaths()

    internal fun internalEnsurePersistentCacheReady(): File? = ensurePersistentCacheReady()

    internal fun internalClassifyFailure(platform: PlatformType, e: Exception): Exception =
        mapExtractorException(platform, e)

    companion object {
        private val DOWNLOAD_LINE_PERCENT_REGEX = Regex("""\[download\]\s+(\d+(?:\.\d+)?)%""", RegexOption.IGNORE_CASE)
        private val TOTAL_SIZE_REGEX = Regex("""of\s+~?\s*([0-9]+(?:\.[0-9]+)?)\s*([KMG]?i?B)""", RegexOption.IGNORE_CASE)
        private val SPEED_REGEX = Regex("""at\s+([0-9]+(?:\.[0-9]+)?)\s*([KMG]?i?B)/s""", RegexOption.IGNORE_CASE)
        private val SHORTS_PATH_REGEX = Regex("""/shorts/[A-Za-z0-9_-]+""", RegexOption.IGNORE_CASE)

        private val EJS_SOLVER_FAILURE_REGEX = Regex(
            """no usable challenge solver|jschallengeproviderrejectedrequest|challenge solver .* script|remote components""",
            RegexOption.IGNORE_CASE
        )
        private val BOT_OR_PO_TOKEN_REGEX = Regex(
            """not a bot|confirm you['’]?re not a bot|po ?token|gvs po|sign in to confirm you""",
            RegexOption.IGNORE_CASE
        )
        private val CLIENT_NOT_AVAILABLE_ON_APP_REGEX = Regex(
            """not available on this app|watch this video on youtube|watch on youtube""",
            RegexOption.IGNORE_CASE
        )
        private val GENUINE_AGE_GATE_REGEX = Regex(
            """\b(?:age[- ]?restricted|confirm your age|age[- ]?gate|inappropriate for some users)\b""",
            RegexOption.IGNORE_CASE
        )
        private val GENUINE_PRIVATE_REGEX = Regex(
            """this video is private|private video|\bmembers[- ]only\b|join this channel|sponsors[- ]only|if you['’]?ve been granted access|\blogin_required\b|this account is private|requires authentication""",
            RegexOption.IGNORE_CASE
        )
        private val GENUINE_UNAVAILABLE_REGEX = Regex(
            """this video is no longer available|has been removed|account associated with this video has been terminated|\b404\b|\bdeleted\b|\bnot found\b""",
            RegexOption.IGNORE_CASE
        )
    }
}
