package com.example.downloader

import android.content.Context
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
 * Core yt-dlp execution coordinator modeled after JunkFood02/Seal's
 * process-tracked Android execution pattern (youtubedl-android, GPL-3.0).
 */
class YtDlpEngine(
    private val context: Context,
    private val gateway: ExtractorGateway = YtDlpAndroidGateway(),
    private val mediaProbe: (File) -> ProbedVideoMetrics = MediaDimensionProbe::probeFile
) {

    internal val appContext: Context get() = context
    internal val extractorGateway: ExtractorGateway get() = gateway
    internal val probeMedia: (File) -> ProbedVideoMetrics get() = mediaProbe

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
            add("--no-check-formats" to null)
            add("--socket-timeout" to "20")
            addAll(extraOptions)
        }
        val options = YtDlpAndroidGateway.appendPersistentCacheDirIfMissing(baseOptions, cacheDir)

        val info = try {
            gateway.getInfo(url, options)
        } catch (e: Exception) {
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
        val formats = buildAvailableFormatOptions(info, isAudio)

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
        val lowerUrl = url.lowercase().substringBefore("?").substringBefore("#")
        val isAdaptiveStream = subCategory.contains("HLS", ignoreCase = true) ||
            subCategory.contains("DASH", ignoreCase = true) ||
            lowerUrl.endsWith(".m3u8") ||
            lowerUrl.endsWith(".mpd")
        val baseTitle = sanitizeTitle(titleHint ?: "${platform.title} Media")
        val outputTemplate = File(workDir, "${baseTitle}_%(id)s.%(ext)s").absolutePath
        val clientArg = extraOptions.firstOrNull { it.first == "--extractor-args" }?.second

        fun buildOptions(
            forceNativeAudioFallback: Boolean,
            disableChunkedTransfer: Boolean
        ): List<Pair<String, String?>> {
            val rawOptions = buildList<Pair<String, String?>> {
                add("--no-playlist" to null)
                add("--no-mtime" to null)
                add("--continue" to null)
                add("--restrict-filenames" to null)
                add("--retries" to "5")
                add("--fragment-retries" to "5")
                add("--socket-timeout" to "30")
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
                } else {
                    val customSelector = when {
                        !preferredFormatId.isNullOrBlank() && !preferredAudioId.isNullOrBlank() ->
                            "$preferredFormatId+$preferredAudioId/$preferredFormatId/${formatSelectorFor(platform, resolution)}"
                        !preferredFormatId.isNullOrBlank() ->
                            "$preferredFormatId/${formatSelectorFor(platform, resolution)}"
                        else -> formatSelectorFor(platform, resolution)
                    }
                    add("-f" to customSelector)
                    add("--merge-output-format" to "mp4")
                    if (isAdaptiveStream) {
                        add("--concurrent-fragments" to "4")
                    }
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
        val maxAttempts = 3
        var useNativeAudioFallback = false
        var disableChunkedTransfer = isAdaptiveStream || platform == PlatformType.FACEBOOK
        var attemptStartMs = downloadStartMs

        while (true) {
            attempt++
            attemptStartMs = System.currentTimeMillis()
            try {
                StoragePreflight.ensureSufficientStorage(workDir)
                val options = buildOptions(useNativeAudioFallback, disableChunkedTransfer)
                val formatArg = options.firstOrNull { it.first == "-f" }?.second
                val dualStreamExpected = !isAudioOnly && (formatArg?.contains("+") == true)
                var trackIndex = 0
                var trackLastRawPercent = -1f
                var currentTrackTotalBytes = 0L
                var completedBytesBeforeTrack = 0L
                var emittedInitialPrepare = false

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
                        "formatSelector" to formatArg?.take(90)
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
                    } else if (progressPercent < 0f) {
                        if (trackIndex == 0 && !emittedInitialPrepare) {
                            emittedInitialPrepare = true
                            runBlocking {
                                onProgress(
                                    DownloadProgressUpdate(
                                        progress = highestMappedProgress,
                                        downloadedBytes = 0L,
                                        totalBytes = 0L,
                                        speedKbps = 0L,
                                        etaSeconds = 0,
                                        statusLine = "Preparing stream...",
                                        phase = attemptPhase
                                    )
                                )
                            }
                        }
                    } else {
                        if (trackIndex == 0) {
                            trackIndex = 1
                        } else if (trackLastRawPercent >= 80f && progressPercent <= 15f) {
                            if (currentTrackTotalBytes > 0L) {
                                completedBytesBeforeTrack += currentTrackTotalBytes
                            }
                            trackIndex++
                            currentTrackTotalBytes = 0L
                        }
                        trackLastRawPercent = progressPercent

                        val parsed = parseProgressLine(
                            progressPercent = progressPercent,
                            etaSeconds = etaSeconds,
                            line = line,
                            fallbackTotalBytes = currentTrackTotalBytes.takeIf { it > 0L } ?: lastKnownTotalBytes
                        )
                        if (parsed.totalBytes > 0L) {
                            currentTrackTotalBytes = parsed.totalBytes
                            lastKnownTotalBytes = parsed.totalBytes
                        }
                        val effectivePercent = progressPercent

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

                val stagedFiles = collectValidMediaFiles(workDir, isAudioOnly = isAudioOnly)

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
                    val probe = if (!isAudioOnly) mediaProbe(file) else ProbedVideoMetrics()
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
                val isForbidden403 = isForbiddenStreamError(e)
                val isBadRequest400 = isBadRequest400Error(e)
                val hasNonEmptyPartFile = workDir.walkTopDown().any {
                    it.isFile && it.name.endsWith(".part", ignoreCase = true) && it.length() > 0L
                }
                val transferredBytesStarted = hasNonEmptyPartFile
                val classified = mapExtractorException(platform, e) as? MediaDownloadException
                val failureReason = classified?.reason
                val attemptElapsedMs = System.currentTimeMillis() - attemptStartMs

                DownloaderLogger.warn(
                    stage = when {
                        isForbidden403 -> "download_attempt_403"
                        isBadRequest400 -> "download_attempt_400"
                        else -> "download_attempt_failed"
                    },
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

                val shouldRetryNonChunked = !isAudioOnly && (isForbidden403 || isBadRequest400) && !disableChunkedTransfer
                if (attempt < maxAttempts &&
                    (shouldRetryNonChunked || isTransientError(e) || (!disableChunkedTransfer && isChunkTransferFailure(e)))
                ) {
                    val lowerMsg = e.message?.lowercase().orEmpty()
                    val explicitRangeFailure = lowerMsg.contains("416") ||
                        lowerMsg.contains("range") ||
                        lowerMsg.contains("incomplete")
                    if (shouldRetryNonChunked || (!isAudioOnly && (explicitRangeFailure || attempt >= 2) && isChunkTransferFailure(e))) {
                        disableChunkedTransfer = true
                        if (shouldRetryNonChunked || lowerMsg.contains("416")) {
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
                                statusLine = if (shouldRetryNonChunked) {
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

    internal fun formatSelectorFor(platform: PlatformType, resolution: VideoResolution): String {
        val maxHeight = when (resolution) {
            VideoResolution.RES_360P -> 360
            VideoResolution.RES_480P -> 480
            VideoResolution.RES_720P -> 720
            VideoResolution.RES_1080P -> 1080
            VideoResolution.RES_4K -> 2160
        }

        return when (platform) {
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

    private fun isBadRequest400Error(e: Throwable): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("http error 400") ||
            msg.contains("status code 400") ||
            msg.contains("bad request")
    }

    internal fun classifyFailure(platform: PlatformType, e: Exception): Exception =
        mapExtractorException(platform, e)

    private fun mapExtractorException(platform: PlatformType, e: Exception): Exception {
        if (e is MediaDownloadException) return e
        val raw = e.message.orEmpty()
        val lower = raw.lowercase()
        val isBotCheck = BOT_OR_PO_TOKEN_REGEX.containsMatchIn(lower)
        val isGenuinePrivate = GENUINE_PRIVATE_REGEX.containsMatchIn(lower) ||
            GENUINE_AGE_GATE_REGEX.containsMatchIn(lower)
        val (reason, friendly) = when {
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
            lower.contains("http error 400") || lower.contains("status code 400") || lower.contains("bad request") ->
                DownloadFailureReason.PROVIDER_UNAVAILABLE to
                    "${platform.title} rejected the stream request (HTTP 400). Try pasting the canonical video URL or try again shortly."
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

    internal fun guessMimeForExt(ext: String?): String {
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
            File(context.cacheDir, "ytdlp_cache").apply { mkdirs() }
        }.getOrNull()
    }

    companion object {
        private val TOTAL_SIZE_REGEX = Regex("""of\s+~?\s*([0-9]+(?:\.[0-9]+)?)\s*([KMG]?i?B)""", RegexOption.IGNORE_CASE)
        private val SPEED_REGEX = Regex("""at\s+([0-9]+(?:\.[0-9]+)?)\s*([KMG]?i?B)/s""", RegexOption.IGNORE_CASE)

        private val BOT_OR_PO_TOKEN_REGEX = Regex(
            """not a bot|confirm you['’]?re not a bot|po ?token|gvs po|sign in to confirm you""",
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
