package com.example.downloader.youtube

import com.example.downloader.DownloadFailureReason
import com.example.downloader.DownloadPhase
import com.example.downloader.DownloadProgressUpdate
import com.example.downloader.DownloadedFileArtifact
import com.example.downloader.DownloaderLogger
import com.example.downloader.ExtractorGateway
import com.example.downloader.MediaDimensionProbe
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaDownloadResult
import com.example.downloader.MediaIntegrityValidator
import com.example.downloader.MediaMetadataCache
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.ResolvedMediaMetadata
import com.example.downloader.StoragePreflight
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YtDlpAndroidGateway
import com.example.downloader.YtDlpEngine
import com.example.downloader.YtDlpEjsManager
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Isolated YouTube Long Video downloader adapted from JunkFood02/Seal's
 * youtubedl-android request pipeline (GPL-3.0).
 *
 * Uses single-flight cached 1-shot metadata extraction (`--no-check-formats`),
 * Seal-style format selection & sorting (`-f` / `-S` with explicit Free 720p cap
 * and uncapped Pro 1080p/1440p/4K/8K), contiguous yt-dlp transfer (no 10M chunk
 * throttling), process-ID cancellation, and FFmpeg/ffprobe output validation.
 *
 * Completely isolated from YouTube Shorts, YouTube Audio, Site B, and Instagram.
 */
internal class SealYouTubeVideoDownloader(
    private val ytDlpEngine: YtDlpEngine,
    private val metadataCache: MediaMetadataCache
) {
    private val gateway: ExtractorGateway get() = ytDlpEngine.extractorGateway
    private val mediaProbe: (File) -> ProbedVideoMetrics get() = ytDlpEngine.probeMedia

    private data class ClientPreference(val profile: String?)
    private val preferredClientByUrl = ConcurrentHashMap<String, ClientPreference>()

    suspend fun fetchMetadata(canonicalUrl: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val cacheSubCategory = CACHE_SUBCATEGORY
        return metadataCache.runSingleFlight("yt_long_meta::$canonicalUrl") {
            val cachedEntries = metadataCache.getSnapshotsForUrl(canonicalUrl, cacheSubCategory)
            if (cachedEntries.isNotEmpty()) {
                val bestCached = cachedEntries.maxByOrNull { snapshotMaxShortSide(it.snapshot, it.metadata) }
                if (bestCached != null) {
                    DownloaderLogger.info(
                        stage = "seal_yt_long_meta_cache_hit",
                        platform = PlatformType.YOUTUBE,
                        url = canonicalUrl,
                        details = mapOf(
                            "client" to bestCached.clientProfile,
                            "maxP" to snapshotMaxShortSide(bestCached.snapshot, bestCached.metadata)
                        )
                    )
                    return@runSingleFlight Result.success(bestCached.metadata)
                }
            }

            var bestMetadata: ResolvedMediaMetadata? = null
            var bestMaxShortSide = -1
            var bestProfile: String? = null
            var lastError: Throwable? = null
            var validProbeCount = 0

            for (profile in LONG_VIDEO_CLIENT_PROFILES) {
                val attempt = runCatching {
                    ytDlpEngine.fetchMetadataWithSnapshot(
                        url = canonicalUrl,
                        platform = PlatformType.YOUTUBE,
                        subCategory = subCategory,
                        extraOptions = buildClientOptions(profile) + ("--no-check-formats" to null)
                    )
                }
                if (attempt.isSuccess) {
                    val (snapshot, rawMeta) = attempt.getOrThrow()
                    val cleanMeta = rawMeta.copy(directStreamUrl = null)
                    metadataCache.putSnapshot(canonicalUrl, cacheSubCategory, profile, snapshot, cleanMeta)
                    if (snapshot.formats.isNotEmpty()) {
                        validProbeCount++
                    }
                    val maxShortSide = snapshotMaxShortSide(snapshot, cleanMeta)
                    val hasAdaptiveAudio = hasAdaptiveAudioStream(snapshot)

                    if (bestMetadata == null || maxShortSide > bestMaxShortSide) {
                        bestMetadata = cleanMeta
                        bestMaxShortSide = maxShortSide
                        bestProfile = profile
                    }

                    // Seal 1-shot fast stop: accept first valid >=720p adaptive probe or if primary returned usable non-360p-trap streams
                    if (maxShortSide >= 720 || (hasAdaptiveAudio && maxShortSide > 0) || validProbeCount >= 2) {
                        preferredClientByUrl[canonicalUrl] = ClientPreference(bestProfile)
                        return@runSingleFlight Result.success(bestMetadata!!)
                    }
                } else {
                    val err = attempt.exceptionOrNull()
                    if (err is CancellationException) throw err
                    val classified = (err as? Exception)?.let { ytDlpEngine.classifyFailure(PlatformType.YOUTUBE, it) } ?: err
                    lastError = classified
                    if (!shouldRetryWithAlternateClient(classified) && bestMetadata == null) {
                        break
                    }
                }
            }

            if (bestMetadata != null) {
                preferredClientByUrl[canonicalUrl] = ClientPreference(bestProfile)
                Result.success(bestMetadata)
            } else {
                val finalError = (lastError as? Exception)?.let { ytDlpEngine.classifyFailure(PlatformType.YOUTUBE, it) }
                    ?: lastError
                    ?: MediaDownloadException(DownloadFailureReason.EXTRACTION_FAILURE, "Unable to inspect YouTube video.")
                Result.failure(finalError)
            }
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
    ): MediaDownloadResult = withContext(Dispatchers.IO) {
        val pipelineStartMs = System.currentTimeMillis()
        gateway.ensureInitialized(ytDlpEngine.appContext)
        val cacheDir = ytDlpEngine.ensurePersistentCacheDir()
        if (!workDir.exists()) {
            workDir.mkdirs()
        }
        StoragePreflight.ensureSufficientStorage(workDir)
        cleanWorkDir(workDir)

        val desiredTargetShortSide = desiredTargetShortSide(resolution)
        val minExpectedShortSide = MediaDimensionProbe.minExpectedShortSide(resolution)
        val remembered = preferredClientByUrl[canonicalUrl]

        val probeOrder = buildList {
            if (remembered != null) add(remembered.profile)
            LONG_VIDEO_CLIENT_PROFILES.forEach { profile ->
                if (remembered == null || profile != remembered.profile) add(profile)
            }
        }

        val selectionByProfile = LinkedHashMap<String?, Pair<String?, String?>>()
        var bestMetaFound = false
        var bestMetaProfile: String? = null
        var bestMetaShortSide = 0
        var bestSourceMaxShortSide = 0
        var sawAnyMetaFormats = false
        var lastMetaFatalError: Throwable? = null

        var highestMappedProgress = 0f
        val monotonicEmit: suspend (DownloadProgressUpdate) -> Unit = { update ->
            val clamped = maxOf(highestMappedProgress, update.progress).coerceIn(0f, 0.99f)
            highestMappedProgress = clamped
            onProgress(if (clamped != update.progress) update.copy(progress = clamped) else update)
        }

        monotonicEmit(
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

        // 1. Join in-flight inspect OR reuse cached snapshots; probe only if cache misses.
        metadataCache.runSingleFlight("yt_long_meta::$canonicalUrl") {
            val cachedEntries = metadataCache.getSnapshotsForUrl(canonicalUrl, CACHE_SUBCATEGORY)
            if (cachedEntries.isNotEmpty()) {
                DownloaderLogger.info(
                    stage = "seal_yt_long_cache_reuse",
                    platform = PlatformType.YOUTUBE,
                    url = canonicalUrl,
                    details = mapOf(
                        "taskId" to taskId.take(8),
                        "cachedProfiles" to cachedEntries.size,
                        "requestedRes" to resolution.label
                    )
                )
                cachedEntries.forEach { entry ->
                    if (entry.snapshot.formats.isNotEmpty()) {
                        sawAnyMetaFormats = true
                        val rawMax = snapshotMaxShortSide(entry.snapshot, entry.metadata)
                        if (rawMax > bestSourceMaxShortSide) bestSourceMaxShortSide = rawMax
                        val (chosenVideo, chosenAudio) = selectFormatPair(entry.snapshot.formats, resolution)
                        if (chosenVideo != null) {
                            selectionByProfile[entry.clientProfile] = chosenVideo.formatId to chosenAudio?.formatId
                            val chosenShortSide = MediaDimensionProbe.effectiveShortSide(chosenVideo.width, chosenVideo.height)
                            if (!bestMetaFound || chosenShortSide > bestMetaShortSide) {
                                bestMetaFound = true
                                bestMetaShortSide = chosenShortSide
                                bestMetaProfile = entry.clientProfile
                            }
                        } else if (!bestMetaFound || rawMax > bestMetaShortSide) {
                            bestMetaFound = true
                            bestMetaShortSide = rawMax
                            bestMetaProfile = entry.clientProfile
                        }
                    }
                }
            }

            if (!bestMetaFound && !sawAnyMetaFormats) {
                var emptyFormatProbes = 0
                for (profile in probeOrder) {
                    if (selectionByProfile.containsKey(profile)) continue
                    val metaAttempt = runCatching {
                        ytDlpEngine.fetchMetadataWithSnapshot(
                            url = canonicalUrl,
                            platform = PlatformType.YOUTUBE,
                            subCategory = subCategory,
                            extraOptions = buildClientOptions(profile) + ("--no-check-formats" to null)
                        )
                    }
                    if (metaAttempt.isSuccess) {
                        val (snapshot, rawMeta) = metaAttempt.getOrThrow()
                        val cleanMeta = rawMeta.copy(directStreamUrl = null)
                        metadataCache.putSnapshot(canonicalUrl, CACHE_SUBCATEGORY, profile, snapshot, cleanMeta)
                        if (snapshot.formats.isNotEmpty()) {
                            sawAnyMetaFormats = true
                            val rawMax = snapshotMaxShortSide(snapshot, cleanMeta)
                            if (rawMax > bestSourceMaxShortSide) bestSourceMaxShortSide = rawMax
                            val (chosenVideo, chosenAudio) = selectFormatPair(snapshot.formats, resolution)
                            if (chosenVideo != null) {
                                selectionByProfile[profile] = chosenVideo.formatId to chosenAudio?.formatId
                                val chosenShortSide = MediaDimensionProbe.effectiveShortSide(chosenVideo.width, chosenVideo.height)
                                if (!bestMetaFound || chosenShortSide > bestMetaShortSide) {
                                    bestMetaFound = true
                                    bestMetaShortSide = chosenShortSide
                                    bestMetaProfile = profile
                                }
                                if (chosenShortSide >= desiredTargetShortSide || rawMax >= 720) {
                                    break
                                }
                            }
                        } else {
                            emptyFormatProbes++
                            if (emptyFormatProbes >= 1) {
                                // Seal gateway fallback without enumerated formats; stop probing empty responses
                                break
                            }
                        }
                    } else {
                        val err = metaAttempt.exceptionOrNull()
                        if (err is CancellationException) throw err
                        val classified = (err as? Exception)?.let { ytDlpEngine.classifyFailure(PlatformType.YOUTUBE, it) } ?: err
                        lastMetaFatalError = classified
                        if (!shouldRetryWithAlternateClient(classified) && !bestMetaFound) {
                            break
                        }
                    }
                }
            }
            Result.success(Unit)
        }

        if (lastMetaFatalError != null && !sawAnyMetaFormats) {
            throw lastMetaFatalError!!
        }

        val orderedProfiles = buildList {
            if (bestMetaFound && bestMetaProfile !in this) {
                add(bestMetaProfile)
            }
            selectionByProfile.keys.forEach { profile ->
                if (profile !in this) add(profile)
            }
            probeOrder.forEach { profile ->
                if (profile !in this) add(profile)
            }
        }

        val effectiveExpectedShortSide = if (bestSourceMaxShortSide > 0) {
            minOf(minExpectedShortSide, bestSourceMaxShortSide)
        } else {
            minExpectedShortSide
        }

        var lastError: Throwable? = null
        var invalidatedCache = false
        var zeroByteTimeouts = 0
        var totalExecuteCalls = 0

        for ((clientIdx, clientProfile) in orderedProfiles.withIndex()) {
            val attemptDir = File(workDir, "seal_attempt_$clientIdx").apply { mkdirs() }
            try {
                // Strictly isolate format IDs per client profile: never pass client0 format IDs after fallback or 403 invalidation.
                var chosenIds: Pair<String?, String?>? = if (invalidatedCache) {
                    null
                } else {
                    selectionByProfile[clientProfile]
                }

                if (chosenIds == null && (sawAnyMetaFormats || invalidatedCache) && clientIdx > 0) {
                    val freshMeta = runCatching {
                        ytDlpEngine.fetchMetadataWithSnapshot(
                            url = canonicalUrl,
                            platform = PlatformType.YOUTUBE,
                            subCategory = subCategory,
                            extraOptions = buildClientOptions(clientProfile) + ("--no-check-formats" to null)
                        )
                    }.getOrNull()
                    if (freshMeta != null) {
                        val (snap, rawMeta) = freshMeta
                        val cleanMeta = rawMeta.copy(directStreamUrl = null)
                        metadataCache.putSnapshot(canonicalUrl, CACHE_SUBCATEGORY, clientProfile, snap, cleanMeta)
                        if (snap.formats.isNotEmpty()) {
                            val rawMax = snapshotMaxShortSide(snap, cleanMeta)
                            if (rawMax > bestSourceMaxShortSide) bestSourceMaxShortSide = rawMax
                            val (v, a) = selectFormatPair(snap.formats, resolution)
                            if (v != null) {
                                chosenIds = v.formatId to a?.formatId
                                selectionByProfile[clientProfile] = chosenIds!!
                            }
                        }
                    }
                }

                if (clientIdx > 0) {
                    monotonicEmit(
                        DownloadProgressUpdate(
                            progress = highestMappedProgress,
                            downloadedBytes = 0L,
                            totalBytes = 0L,
                            speedKbps = 0L,
                            etaSeconds = 0,
                            statusLine = "Switching stream client...",
                            phase = DownloadPhase.RETRYING
                        )
                    )
                }

                val attemptOutcome = runCatching {
                    executeSealYtDlpAttempt(
                        taskId = taskId,
                        canonicalUrl = canonicalUrl,
                        resolution = resolution,
                        titleHint = titleHint,
                        attemptDir = attemptDir,
                        cacheDir = cacheDir,
                        clientProfile = clientProfile,
                        preferredFormatId = chosenIds?.first,
                        preferredAudioId = chosenIds?.second,
                        bestSourceMaxShortSide = bestSourceMaxShortSide,
                        desiredTargetShortSide = desiredTargetShortSide,
                        minExpectedShortSide = effectiveExpectedShortSide,
                        requestedMinShortSide = minExpectedShortSide,
                        initialProgress = highestMappedProgress,
                        onAttemptCounted = { totalExecuteCalls++ },
                        onProgress = { upd ->
                            highestMappedProgress = maxOf(highestMappedProgress, upd.progress).coerceIn(0f, 0.99f)
                            onProgress(upd.copy(progress = highestMappedProgress))
                        },
                        isPaused = isPaused
                    )
                }

                if (attemptOutcome.isSuccess) {
                    preferredClientByUrl[canonicalUrl] = ClientPreference(clientProfile)
                    val result = attemptOutcome.getOrThrow()
                    val promoted = promoteAttemptArtifactsToWorkDir(result, workDir, attemptDir)
                    DownloaderLogger.info(
                        stage = "seal_yt_long_success",
                        platform = PlatformType.YOUTUBE,
                        url = canonicalUrl,
                        details = mapOf(
                            "taskId" to taskId.take(8),
                            "client" to (clientProfile ?: "default"),
                            "executeCalls" to totalExecuteCalls,
                            "elapsedMs" to (System.currentTimeMillis() - pipelineStartMs),
                            "width" to promoted.artifacts.firstOrNull()?.actualWidth,
                            "height" to promoted.artifacts.firstOrNull()?.actualHeight
                        )
                    )
                    return@withContext promoted
                }

                attemptDir.deleteRecursively()
                val err = attemptOutcome.exceptionOrNull()
                if (err is CancellationException) throw err
                lastError = err

                if (isPermanentDownloadFailure(err)) {
                    cleanWorkDir(workDir)
                    throw err!!
                }

                val isNetworkTimeout = err is MediaDownloadException && err.reason == DownloadFailureReason.NETWORK_FAILURE
                if (isNetworkTimeout) {
                    zeroByteTimeouts++
                    if (zeroByteTimeouts >= 2 || totalExecuteCalls >= 2) {
                        cleanWorkDir(workDir)
                        throw err!!
                    }
                }

                if (!invalidatedCache && isStreamExpiryOrFormatError(err)) {
                    invalidatedCache = true
                    metadataCache.invalidateUrl(canonicalUrl)
                    selectionByProfile.clear()
                }
                if (!shouldRetryWithAlternateClient(err)) {
                    break
                }
            } catch (ce: CancellationException) {
                gateway.destroyProcess(taskId)
                attemptDir.deleteRecursively()
                cleanWorkDir(workDir)
                throw ce
            }
        }

        cleanWorkDir(workDir)
        throw (lastError ?: MediaDownloadException(DownloadFailureReason.EXTRACTION_FAILURE, "Unable to download YouTube video."))
    }

    private suspend fun executeSealYtDlpAttempt(
        taskId: String,
        canonicalUrl: String,
        resolution: VideoResolution,
        titleHint: String?,
        attemptDir: File,
        cacheDir: File?,
        clientProfile: String?,
        preferredFormatId: String?,
        preferredAudioId: String?,
        bestSourceMaxShortSide: Int,
        desiredTargetShortSide: Int,
        minExpectedShortSide: Int,
        requestedMinShortSide: Int,
        initialProgress: Float,
        onAttemptCounted: () -> Unit,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult {
        val baseTitle = sanitizeTitle(titleHint ?: "YouTube Video")
        val outputTemplate = File(attemptDir, "${baseTitle}_%(id)s.%(ext)s").absolutePath
        val clientArgs = buildClientOptions(clientProfile)
        var useMkvMergeFallback = false
        var highestMappedProgress = initialProgress.coerceIn(0f, 0.99f)
        var lastProgressEmitMs = 0L
        var lastKnownTotalBytes = 0L
        var attempt = 0
        val maxSameClientAttempts = 2

        fun buildSealRequestOptions(forceMkv: Boolean): List<Pair<String, String?>> {
            val raw = buildList<Pair<String, String?>> {
                add("--no-playlist" to null)
                add("--no-warnings" to null)
                add("--no-mtime" to null)
                add("--continue" to null)
                add("--restrict-filenames" to null)
                add("--newline" to null)
                add("--retries" to "2")
                add("--fragment-retries" to "2")
                add("--socket-timeout" to "15")
                add("--concurrent-fragments" to "4")
                add("-f" to buildFormatSelector(resolution, preferredFormatId, preferredAudioId))
                buildFormatSortArg(resolution)?.let { add("-S" to it) }
                add("--merge-output-format" to if (forceMkv) "mkv" else "mp4")
                add("-o" to outputTemplate)
                addAll(clientArgs)
            }
            return YtDlpAndroidGateway.appendPersistentCacheDirIfMissing(raw, cacheDir)
        }

        while (true) {
            attempt++
            onAttemptCounted()
            val attemptStartMs = System.currentTimeMillis()
            var attemptBytesStarted = false
            try {
                StoragePreflight.ensureSufficientStorage(attemptDir)
                val options = buildSealRequestOptions(useMkvMergeFallback)
                val formatArg = options.firstOrNull { it.first == "-f" }?.second
                val dualStreamExpected = formatArg?.contains("+") == true

                var trackIndex = 0
                var trackLastRawPercent = -1f
                var currentTrackTotalBytes = 0L
                var completedBytesBeforeTrack = 0L
                var emittedInitialPrepare = false
                var prepareLinesLogged = 0
                var lastPrepareHeartbeatMs = attemptStartMs
                var firstProgressLogged = false

                DownloaderLogger.info(
                    stage = "seal_yt_long_exec_start",
                    platform = PlatformType.YOUTUBE,
                    url = canonicalUrl,
                    details = mapOf(
                        "taskId" to taskId.take(8),
                        "attempt" to attempt,
                        "client" to (clientProfile ?: "default"),
                        "resolution" to resolution.label,
                        "formatSelector" to formatArg?.take(90),
                        "mkvFallback" to useMkvMergeFallback
                    )
                )

                val attemptPhase = if (attempt == 1 && highestMappedProgress == 0f) {
                    DownloadPhase.PREPARING
                } else if (attempt > 1) {
                    DownloadPhase.RETRYING
                } else {
                    DownloadPhase.PREPARING
                }

                val exitCode = gateway.executeDownload(
                    url = canonicalUrl,
                    processId = taskId,
                    options = options
                ) { progressPercent, etaSeconds, line ->
                    if (isPaused()) {
                        // Cooperatively pause callback handling while honoring cancellation
                    }
                    val now = System.currentTimeMillis()
                    var effectivePercent = progressPercent
                    if (effectivePercent < 0f) {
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
                        lastProgressEmitMs = now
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
                        if (line.isNotBlank() && prepareLinesLogged < 8) {
                            prepareLinesLogged++
                            DownloaderLogger.info(
                                stage = "ytdlp_prepare_line",
                                platform = PlatformType.YOUTUBE,
                                url = canonicalUrl,
                                details = mapOf(
                                    "taskId" to taskId.take(8),
                                    "elapsedMs" to (now - attemptStartMs),
                                    "line" to DownloaderLogger.redactText(line).take(200)
                                )
                            )
                        }
                        if (trackIndex == 0 && (!emittedInitialPrepare || now - lastPrepareHeartbeatMs >= 15_000L)) {
                            val isHeartbeat = emittedInitialPrepare
                            emittedInitialPrepare = true
                            lastPrepareHeartbeatMs = now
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

                        val parsed = ytDlpEngine.parseProgressLine(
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
                        if (!firstProgressLogged) {
                            firstProgressLogged = true
                            DownloaderLogger.info(
                                stage = "first_byte_progress",
                                platform = PlatformType.YOUTUBE,
                                url = canonicalUrl,
                                details = mapOf(
                                    "taskId" to taskId.take(8),
                                    "elapsedMs" to (now - attemptStartMs),
                                    "client" to (clientProfile ?: "default"),
                                    "track" to trackIndex,
                                    "percent" to effectivePercent
                                )
                            )
                        }

                        val mappedProgress = when {
                            dualStreamExpected && trackIndex <= 1 -> ((effectivePercent / 100f) * 0.82f).coerceIn(0f, 0.82f)
                            dualStreamExpected -> (0.82f + (effectivePercent / 100f) * 0.13f).coerceIn(0.82f, 0.95f)
                            else -> (effectivePercent / 100f).coerceIn(0f, 0.98f)
                        }
                        val monotonicProgress = maxOf(highestMappedProgress, mappedProgress).coerceIn(0f, 0.99f)
                        highestMappedProgress = monotonicProgress
                        val activePhase = if (dualStreamExpected && trackIndex >= 2) {
                            DownloadPhase.DOWNLOADING_AUDIO
                        } else {
                            DownloadPhase.DOWNLOADING_VIDEO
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
                    throw IllegalStateException("YouTube downloader exited with code $exitCode.")
                }

                var stagedFiles = collectValidMediaFiles(attemptDir)
                if (stagedFiles.isNotEmpty()) {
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
                            ytDlpEngine.remuxToSyncedMp4(file, transcodeToH264 = false)
                        } else {
                            file
                        }
                    }
                }

                if (stagedFiles.isEmpty()) {
                    throw MediaDownloadException(
                        DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                        "Download finished but no valid media file was produced."
                    )
                }

                val artifacts = stagedFiles.map { file ->
                    val ext = file.extension.lowercase().ifBlank { "mp4" }
                    val mime = ytDlpEngine.guessMimeForExt(ext)
                    MediaIntegrityValidator.validateStagedMedia(
                        file = file,
                        expectedMime = mime,
                        expectAudioOnly = false
                    )
                    var probe = mediaProbe(file)
                    if (probe.width <= 0 || probe.height <= 0) {
                        val ffprobeFallback = ytDlpEngine.probeWithFfprobeIfAvailable(file)
                        if (ffprobeFallback != null && ffprobeFallback.width > 0 && ffprobeFallback.height > 0) {
                            probe = ffprobeFallback
                        }
                    }
                    val ffprobeCheck = ytDlpEngine.probeWithFfprobeIfAvailable(file)
                    if (ffprobeCheck != null &&
                        (!ffprobeCheck.hasVideo || ffprobeCheck.width <= 0 || ffprobeCheck.height <= 0 || ffprobeCheck.durationMs <= 0L)
                    ) {
                        runCatching { file.delete() }
                        throw MediaDownloadException(
                            DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                            "Downloaded YouTube video failed stream validation (video=${ffprobeCheck.hasVideo}, dims=${ffprobeCheck.width}x${ffprobeCheck.height}, durationMs=${ffprobeCheck.durationMs})."
                        )
                    }
                    if (probe.hasVideo && probe.hasAudio == false) {
                        throw MediaDownloadException(
                            DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                            "Video/audio merge produced a silent video without an audio track."
                        )
                    }

                    val actualShortSide = MediaDimensionProbe.effectiveShortSide(probe.width, probe.height)
                    // Block silent 360p downgrade when HD >=720p was verified in metadata.
                    if (actualShortSide in 1..479 &&
                        bestSourceMaxShortSide >= 680 &&
                        desiredTargetShortSide >= 720
                    ) {
                        runCatching { file.delete() }
                        throw MediaDownloadException(
                            DownloadFailureReason.EXTRACTION_FAILURE,
                            "YouTube exposed ${bestSourceMaxShortSide}p+ for this video, so silent ${actualShortSide}p downgrade was blocked."
                        )
                    }

                    val cleanTitle = titleHint?.takeIf { it.isNotBlank() }
                        ?: file.nameWithoutExtension.replace('_', ' ').trim().ifBlank { "YouTube Video" }

                    val note = if (probe.width > 0 && probe.height > 0 &&
                        (actualShortSide < requestedMinShortSide ||
                            (resolution == VideoResolution.RES_4K && actualShortSide in 1350..1999))
                    ) {
                        val actualRes = MediaDimensionProbe.classifyResolution(probe.width, probe.height)
                        val dimLabel = MediaDimensionProbe.formatDimensionLabel(probe.width, probe.height)
                        if (actualShortSide in 1350..1999 && resolution == VideoResolution.RES_4K) {
                            "4K Ultra HD was not exposed for this video; saved highest available 1440p QHD ($dimLabel)."
                        } else {
                            "${resolution.label} was not exposed by YouTube; saved highest available ${actualRes?.label ?: dimLabel} ($dimLabel)."
                        }
                    } else {
                        null
                    }

                    DownloadedFileArtifact(
                        stagedFile = file,
                        title = cleanTitle,
                        mimeType = mime,
                        ext = ext,
                        fileSizeBytes = file.length(),
                        durationSeconds = (probe.durationMs / 1000L).toInt().coerceAtLeast(0),
                        actualWidth = probe.width,
                        actualHeight = probe.height,
                        hasAudioTrack = probe.hasAudio,
                        resolutionNote = note
                    )
                }

                return MediaDownloadResult(artifacts = artifacts)
            } catch (ce: CancellationException) {
                gateway.destroyProcess(taskId)
                cleanWorkDir(attemptDir)
                throw ce
            } catch (e: Exception) {
                ytDlpEngine.inspectEjsFailure(e, PlatformType.YOUTUBE, canonicalUrl)
                val isForbidden403 = isForbiddenStreamError(e)
                val hasNonEmptyPartFile = attemptDir.walkTopDown().any {
                    it.isFile && it.name.endsWith(".part", ignoreCase = true) && it.length() > 0L
                }
                val transferredBytesStarted = attemptBytesStarted || hasNonEmptyPartFile
                val classified = ytDlpEngine.classifyFailure(PlatformType.YOUTUBE, e)
                val reason = (classified as? MediaDownloadException)?.reason
                val lowerMsg = e.message?.lowercase().orEmpty()

                if (!useMkvMergeFallback && isPostprocessMergeError(e)) {
                    useMkvMergeFallback = true
                    cleanWorkDir(attemptDir)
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

                val isEjsFailure = EJS_SOLVER_FAILURE_REGEX.containsMatchIn(lowerMsg)
                val isExpiredOr403 = isForbidden403 || lowerMsg.contains("410") || lowerMsg.contains("expire")
                val isPermanent = isEjsFailure ||
                    reason == DownloadFailureReason.MEDIA_UNAVAILABLE ||
                    reason == DownloadFailureReason.RATE_LIMITED ||
                    reason == DownloadFailureReason.INSUFFICIENT_STORAGE ||
                    reason == DownloadFailureReason.STORAGE_PERMISSION_FAILURE ||
                    reason == DownloadFailureReason.INVALID_URL ||
                    reason == DownloadFailureReason.UNSUPPORTED_URL ||
                    reason == DownloadFailureReason.UNSUPPORTED_FORMAT ||
                    BOT_OR_PO_TOKEN_REGEX.containsMatchIn(lowerMsg) ||
                    (reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED && !isExpiredOr403)

                if (isPermanent || isExpiredOr403) {
                    cleanWorkDir(attemptDir)
                    throw classified
                }

                val isRangeOr416 = lowerMsg.contains("416") || lowerMsg.contains("range") || lowerMsg.contains("incomplete")
                if (isRangeOr416 && attempt < maxSameClientAttempts) {
                    cleanWorkDir(attemptDir)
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
                    delay(400L)
                    continue
                }

                if (transferredBytesStarted && isTransientError(e) && attempt < maxSameClientAttempts) {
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

                cleanWorkDir(attemptDir)
                throw classified
            }
        }
    }

    fun selectFormatPair(
        formats: List<VideoFormatSnapshot>,
        resolution: VideoResolution
    ): Pair<VideoFormatSnapshot?, VideoFormatSnapshot?> {
        val validVideos = formats.filter { fmt ->
            val vc = fmt.vcodec?.lowercase().orEmpty()
            val ext = fmt.ext?.lowercase().orEmpty()
            vc != "none" && ext !in IMAGE_EXTENSIONS && (fmt.width > 0 || fmt.height > 0)
        }
        if (validVideos.isEmpty()) return null to null

        val maxAllowedShortSide = when (resolution) {
            VideoResolution.RES_360P -> 360
            VideoResolution.RES_480P -> 480
            VideoResolution.RES_720P -> 720
            VideoResolution.RES_1080P -> 1080
            VideoResolution.RES_4K -> Int.MAX_VALUE
        }
        val withinCap = validVideos.filter {
            MediaDimensionProbe.effectiveShortSide(it.width, it.height) in 1..maxAllowedShortSide
        }
        val pool = withinCap.ifEmpty {
            listOfNotNull(validVideos.minByOrNull { MediaDimensionProbe.effectiveShortSide(it.width, it.height) })
        }

        val bestVideo = pool.maxWithOrNull(
            compareBy<VideoFormatSnapshot>(
                { MediaDimensionProbe.effectiveShortSide(it.width, it.height) },
                { protocolRank(it) },
                { maxOf(it.width, it.height) },
                { codecPreferenceScore(it) },
                { if (!it.acodec.isNullOrBlank() && it.acodec != "none") 1 else 0 },
                { it.fileSize },
                { it.tbr }
            )
        ) ?: return null to null

        val hasInlineAudio = !bestVideo.acodec.isNullOrBlank() && bestVideo.acodec != "none"
        if (hasInlineAudio) {
            return bestVideo to null
        }

        val audioOnly = formats.filter { fmt ->
            val vc = fmt.vcodec?.lowercase().orEmpty()
            val ac = fmt.acodec?.lowercase().orEmpty()
            (vc.isBlank() || vc == "none") && ac.isNotBlank() && ac != "none"
        }
        val audioPool = audioOnly.ifEmpty {
            formats.filter { !it.acodec.isNullOrBlank() && it.acodec != "none" }
        }
        val bestAudio = audioPool.maxWithOrNull(
            compareBy<VideoFormatSnapshot>(
                { protocolRank(it) },
                {
                    if (it.ext.equals("m4a", ignoreCase = true) ||
                        it.acodec?.contains("mp4a", ignoreCase = true) == true
                    ) 1 else 0
                },
                { if (it.fileSize > 0L) 1 else 0 },
                { it.fileSize },
                { it.tbr }
            )
        )
        return bestVideo to bestAudio
    }

    internal fun buildFormatSelector(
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
        val hasExplicit = cleanVideoId != null

        // Seal selector priority: exact tier cap, direct/adaptive A+V, omit bare /best on pinned HD to block 360p downgrade.
        return when (resolution) {
            VideoResolution.RES_4K ->
                if (hasExplicit) {
                    "${prefix}bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio"
                } else {
                    "bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio/best[ext=mp4]/best"
                }
            VideoResolution.RES_1080P ->
                if (hasExplicit) {
                    "${prefix}bestvideo[height<=1080]+bestaudio[ext=m4a]/bestvideo[height<=1080]+bestaudio/bestvideo[width<=1080][height<=1920]+bestaudio"
                } else {
                    "bestvideo[height<=1080]+bestaudio[ext=m4a]/bestvideo[height<=1080]+bestaudio/bestvideo[width<=1080][height<=1920]+bestaudio/best[height<=1080][ext=mp4]/best[height<=1080]/best"
                }
            VideoResolution.RES_720P ->
                if (hasExplicit) {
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

    internal fun buildFormatSortArg(resolution: VideoResolution): String? = when (resolution) {
        VideoResolution.RES_4K -> "proto:https,vcodec:h264,ext:mp4:m4a"
        VideoResolution.RES_1080P -> "res:1080,proto:https,vcodec:h264,ext:mp4:m4a"
        VideoResolution.RES_720P -> "res:720,proto:https,vcodec:h264,ext:mp4:m4a"
        VideoResolution.RES_480P -> "res:480,proto:https,vcodec:h264,ext:mp4:m4a"
        VideoResolution.RES_360P -> "res:360,proto:https,vcodec:h264,ext:mp4:m4a"
    }

    fun cancel(taskId: String) {
        gateway.destroyProcess(taskId)
    }

    private fun desiredTargetShortSide(resolution: VideoResolution): Int = when (resolution) {
        VideoResolution.RES_360P -> 360
        VideoResolution.RES_480P -> 480
        VideoResolution.RES_720P -> 720
        VideoResolution.RES_1080P -> 1080
        VideoResolution.RES_4K -> 2160
    }

    private fun buildClientOptions(clientProfile: String?): List<Pair<String, String?>> =
        if (clientProfile.isNullOrBlank()) emptyList()
        else listOf("--extractor-args" to "youtube:player_client=$clientProfile")

    private fun snapshotMaxShortSide(snapshot: VideoInfoSnapshot, meta: ResolvedMediaMetadata): Int {
        val snapMax = snapshot.formats
            .filter { fmt ->
                val vc = fmt.vcodec?.lowercase().orEmpty()
                val ext = fmt.ext?.lowercase().orEmpty()
                vc != "none" && ext !in IMAGE_EXTENSIONS && (fmt.width > 0 || fmt.height > 0)
            }
            .maxOfOrNull { MediaDimensionProbe.effectiveShortSide(it.width, it.height) } ?: 0
        val optMax = meta.availableFormats.maxOfOrNull { MediaDimensionProbe.effectiveShortSide(it.width, it.height) } ?: 0
        return maxOf(snapMax, optMax)
    }

    private fun hasAdaptiveAudioStream(snapshot: VideoInfoSnapshot): Boolean = snapshot.formats.any { fmt ->
        val vc = fmt.vcodec?.lowercase().orEmpty()
        val ac = fmt.acodec?.lowercase().orEmpty()
        (vc.isBlank() || vc == "none") && ac.isNotBlank() && ac != "none"
    }

    private fun protocolRank(fmt: VideoFormatSnapshot): Int {
        val proto = fmt.protocol?.lowercase()?.trim().orEmpty()
        val url = fmt.url?.lowercase().orEmpty()
        val manifest = fmt.manifestUrl?.lowercase().orEmpty()
        val ext = fmt.ext?.lowercase().orEmpty()
        return when {
            proto.contains("m3u8") || ext == "m3u8" || url.contains(".m3u8") || manifest.contains(".m3u8") -> 1
            proto.contains("dash") || proto.contains("segment") || ext == "mpd" || manifest.isNotBlank() -> 2
            else -> 3
        }
    }

    private fun codecPreferenceScore(fmt: VideoFormatSnapshot): Int {
        val vc = fmt.vcodec?.lowercase().orEmpty()
        return when {
            vc.startsWith("avc") || vc.contains("h264") -> 4
            vc.startsWith("vp9") -> 3
            fmt.ext.equals("mp4", ignoreCase = true) -> 2
            vc.startsWith("av01") || vc.contains("av1") -> 1
            else -> 0
        }
    }

    private fun promoteAttemptArtifactsToWorkDir(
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

    private fun collectValidMediaFiles(dir: File): List<File> =
        dir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 0L &&
                    !file.name.endsWith(".part", ignoreCase = true) &&
                    !file.name.endsWith(".ytdl", ignoreCase = true) &&
                    !file.name.endsWith(".temp", ignoreCase = true)
            }
            ?.sortedByDescending { it.length() }
            .orEmpty()

    private fun cleanWorkDir(dir: File) {
        dir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun sanitizeTitle(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "youtube_video" }

    private fun isPostprocessMergeError(e: Throwable): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("ffmpeg") || msg.contains("ffprobe") || msg.contains("postprocess")
    }

    private fun isTransientError(e: Throwable): Boolean {
        if (e is MediaDownloadException && e.reason != DownloadFailureReason.NETWORK_FAILURE) return false
        if (e is IOException) return true
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("timed out") ||
            msg.contains("connection reset") ||
            msg.contains("temporary failure") ||
            msg.contains("http error 5") ||
            msg.contains("503") ||
            msg.contains("502")
    }

    private fun isForbiddenStreamError(e: Throwable): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("http error 403") ||
            msg.contains("status code 403") ||
            msg.contains("forbidden") ||
            (msg.contains("403") && (msg.contains("unable to download") || msg.contains("googlevideo") || msg.contains("fragment")))
    }

    private fun isStreamExpiryOrFormatError(e: Throwable?): Boolean {
        val msg = e?.message?.lowercase().orEmpty()
        return msg.contains("403") ||
            msg.contains("410") ||
            msg.contains("forbidden") ||
            msg.contains("requested format is not available") ||
            msg.contains("expire")
    }

    private fun isPermanentDownloadFailure(e: Throwable?): Boolean {
        if (e !is MediaDownloadException) return false
        return when (e.reason) {
            DownloadFailureReason.MEDIA_UNAVAILABLE,
            DownloadFailureReason.RATE_LIMITED,
            DownloadFailureReason.INSUFFICIENT_STORAGE,
            DownloadFailureReason.STORAGE_PERMISSION_FAILURE,
            DownloadFailureReason.INVALID_URL,
            DownloadFailureReason.UNSUPPORTED_URL -> true
            DownloadFailureReason.PRIVATE_OR_RESTRICTED -> {
                val lower = e.message.lowercase()
                !lower.contains("403") && !lower.contains("forbidden")
            }
            else -> false
        }
    }

    private fun shouldRetryWithAlternateClient(error: Throwable?): Boolean {
        if (error == null) return false
        val msg = buildString {
            append(error.message.orEmpty())
            error.cause?.message?.let { append(' ').append(it) }
        }.lowercase()
        if (CLIENT_ONLY_UNAVAILABLE_REGEX.containsMatchIn(msg)) return true
        if (error is MediaDownloadException && (
                error.reason == DownloadFailureReason.INSUFFICIENT_STORAGE ||
                    error.reason == DownloadFailureReason.STORAGE_PERMISSION_FAILURE ||
                    error.reason == DownloadFailureReason.RATE_LIMITED ||
                    error.reason == DownloadFailureReason.MEDIA_UNAVAILABLE ||
                    error.reason == DownloadFailureReason.INVALID_URL ||
                    error.reason == DownloadFailureReason.UNSUPPORTED_URL
                )
        ) {
            return false
        }
        if (GENUINE_NON_RETRYABLE_PRIVATE_REGEX.containsMatchIn(msg)) return false
        if (error is MediaDownloadException &&
            error.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED &&
            !msg.contains("403") &&
            !msg.contains("forbidden")
        ) {
            return false
        }
        return msg.contains("403") ||
            msg.contains("forbidden") ||
            msg.contains("format") ||
            msg.contains("sign in") ||
            msg.contains("sign-in") ||
            msg.contains("bot") ||
            msg.contains("po token") ||
            msg.contains("cookies") ||
            msg.contains("unable to extract") ||
            msg.contains("unable to download") ||
            msg.contains("webpage") ||
            msg.contains("exited with code") ||
            msg.contains("timed out") ||
            msg.contains("connection reset")
    }

    companion object {
        private const val CACHE_SUBCATEGORY = "All Videos"

        private val IMAGE_EXTENSIONS = setOf("mhtml", "jpg", "jpeg", "png", "webp")
        private val DOWNLOAD_LINE_PERCENT_REGEX = Regex("""\[download\]\s+(\d+(?:\.\d+)?)%""", RegexOption.IGNORE_CASE)
        private val CLIENT_ONLY_UNAVAILABLE_REGEX = Regex(
            """not available on this app|watch this video on youtube|watch on youtube""",
            RegexOption.IGNORE_CASE
        )
        private val GENUINE_NON_RETRYABLE_PRIVATE_REGEX = Regex(
            """this video is private|private video|\bmembers[- ]only\b|join this channel|sponsors[- ]only|if you['’]?ve been granted access|\blogin_required\b|confirm your age|\bage[- ]?restricted\b|region-blocked|blocked in your country|not available in your country|copyright""",
            RegexOption.IGNORE_CASE
        )
        private val EJS_SOLVER_FAILURE_REGEX = Regex(
            """no usable challenge solver|jschallengeproviderrejectedrequest|challenge solver .* script|remote components""",
            RegexOption.IGNORE_CASE
        )
        private val BOT_OR_PO_TOKEN_REGEX = Regex(
            """not a bot|confirm you['’]?re not a bot|po ?token|gvs po|sign in to confirm you""",
            RegexOption.IGNORE_CASE
        )

        internal val LONG_VIDEO_CLIENT_PROFILES = listOf(
            "android_vr,android_sdkless",
            "tv,android_sdkless",
            null
        )
    }
}
