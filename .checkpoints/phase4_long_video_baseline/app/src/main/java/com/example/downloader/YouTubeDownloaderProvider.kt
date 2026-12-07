package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * YouTube downloader provider backed by youtubedl-android (yt-dlp + FFmpeg, GPL-3.0).
 * Supports regular videos, individual Shorts, live VODs, and verified MP3/M4A audio extraction.
 * Uses multi-profile YouTube player-client fallback to handle client-specific 403 or missing format errors.
 */
class YouTubeDownloaderProvider(
    private val ytDlpEngine: YtDlpEngine,
    private val metadataCache: MediaMetadataCache = MediaMetadataCache()
) : MediaProvider {
    override val platform: PlatformType = PlatformType.YOUTUBE

    private data class ShortsClientChoice(val profile: String?)
    private val preferredShortsClientByUrl = ConcurrentHashMap<String, ShortsClientChoice>()
    private val preferredLongVideoClientByUrl = ConcurrentHashMap<String, ShortsClientChoice>()

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        val host = extractHost(url)
        return host.endsWith("youtube.com") ||
            host.endsWith("youtu.be") ||
            host.endsWith("youtube-nocookie.com")
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val normalized = normalizeHttpUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return UrlValidationResult(false, normalized, "Invalid YouTube URL format.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalized, "Please enter a valid http/https YouTube link.")
        }
        val host = uri.host?.lowercase().orEmpty()
        if (!host.endsWith("youtube.com") && !host.endsWith("youtu.be") && !host.endsWith("youtube-nocookie.com")) {
            return UrlValidationResult(false, normalized, "Not a recognized YouTube domain.")
        }
        val path = uri.path.orEmpty()
        val query = uri.query.orEmpty()

        // Explicitly diagnose channel/profile Shorts or Videos feed tabs (e.g. youtube.com/@handle/shorts)
        val isChannelFeedUrl = CHANNEL_FEED_REGEX.containsMatchIn(path)
        if (isChannelFeedUrl) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalized,
                errorMessage = "Channel or Shorts feed URLs (such as /@username/shorts) list multiple videos. Open a specific Short and copy its individual link (/shorts/VIDEO_ID).",
                isUnsupportedReason = true
            )
        }

        val hasShortsId = SHORTS_ID_REGEX.containsMatchIn(path)
        val hasVideoQuery = Regex("""(?:^|&)v=[A-Za-z0-9_-]+""").containsMatchIn(query)
        val hasVideoTarget = (host.endsWith("youtu.be") && path.trim('/').isNotBlank()) ||
            hasVideoQuery ||
            hasShortsId ||
            LIVE_OR_EMBED_REGEX.containsMatchIn(path)

        if (!hasVideoTarget) {
            return UrlValidationResult(
                isValid = false,
                normalizedUrl = normalized,
                errorMessage = "Please paste a specific YouTube video, individual Short (/shorts/VIDEO_ID), or live link."
            )
        }

        val canonical = canonicalizeYouTubeUrl(uri)
        return UrlValidationResult(isValid = true, normalizedUrl = canonical)
    }

    override suspend fun fetchMetadata(url: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            return Result.failure(
                MediaDownloadException(
                    if (validation.isUnsupportedReason) DownloadFailureReason.UNSUPPORTED_URL else DownloadFailureReason.INVALID_URL,
                    validation.errorMessage ?: "Invalid YouTube link."
                )
            )
        }

        val isAudio = subCategory.contains("Audio", ignoreCase = true)
        val isShorts = !isAudio && ytDlpEngine.isYouTubeShortsRequest(validation.normalizedUrl, subCategory)
        if (isShorts) {
            return fetchShortsMetadataWithHighestFormats(validation.normalizedUrl, subCategory)
        }
        if (!isAudio) {
            return fetchLongVideoMetadataWithHighestFormats(validation.normalizedUrl, subCategory)
        }

        var lastError: Throwable? = null
        for (clientArgs in CLIENT_PROFILES) {
            val attempt = runCatching {
                ytDlpEngine.fetchMetadata(
                    url = validation.normalizedUrl,
                    platform = platform,
                    subCategory = subCategory,
                    extraOptions = buildClientOptions(clientArgs)
                )
            }
            if (attempt.isSuccess) return attempt
            val err = attempt.exceptionOrNull()
            if (err is CancellationException) throw err
            lastError = err
            if (!shouldRetryWithAlternateClient(err)) break
        }

        val finalError = (lastError as? Exception)?.let { ytDlpEngine.classifyFailure(platform, it) }
            ?: lastError
            ?: IllegalStateException("Unable to inspect YouTube media.")
        return Result.failure(finalError)
    }

    private fun snapshotMaxShortSide(snapshot: VideoInfoSnapshot, meta: ResolvedMediaMetadata): Int {
        val snapshotMax = snapshot.formats
            .filter { fmt ->
                val vc = fmt.vcodec?.lowercase().orEmpty()
                val ext = fmt.ext?.lowercase().orEmpty()
                vc != "none" && ext !in IMAGE_EXTENSIONS && (fmt.width > 0 || fmt.height > 0)
            }
            .maxOfOrNull { MediaDimensionProbe.effectiveShortSide(it.width, it.height) }
            ?: 0
        val optionMax = meta.availableFormats.maxOfOrNull {
            MediaDimensionProbe.effectiveShortSide(it.width, it.height)
        } ?: 0
        return maxOf(snapshotMax, optionMax)
    }

    private suspend fun fetchLongVideoMetadataWithHighestFormats(
        canonicalUrl: String,
        subCategory: String
    ): Result<ResolvedMediaMetadata> {
        return metadataCache.runSingleFlight("yt_long_meta::$canonicalUrl") {
            val cachedEntries = metadataCache.getSnapshotsForUrl(canonicalUrl, subCategory)
            if (cachedEntries.isNotEmpty()) {
                val bestCached = cachedEntries.maxByOrNull { snapshotMaxShortSide(it.snapshot, it.metadata) }
                if (bestCached != null) {
                    DownloaderLogger.info(
                        stage = "yt_long_meta_cache_hit",
                        platform = platform,
                        url = canonicalUrl,
                        details = mapOf("client" to bestCached.clientProfile, "maxP" to snapshotMaxShortSide(bestCached.snapshot, bestCached.metadata))
                    )
                    return@runSingleFlight Result.success(bestCached.metadata)
                }
            }

            var bestMetadata: ResolvedMediaMetadata? = null
            var bestMaxShortSide = -1
            var bestProfile: String? = null
            var bestHasAdaptiveHd = false
            var lastError: Throwable? = null
            var validProbeCount = 0

            for (clientProfile in LONG_VIDEO_CLIENT_PROFILES) {
                val attempt = runCatching {
                    ytDlpEngine.fetchMetadataWithSnapshot(
                        url = canonicalUrl,
                        platform = platform,
                        subCategory = subCategory,
                        extraOptions = buildClientOptions(clientProfile)
                    )
                }
                if (attempt.isSuccess) {
                    val (snapshot, rawMeta) = attempt.getOrThrow()
                    val cleanMeta = rawMeta.copy(directStreamUrl = null)
                    metadataCache.putSnapshot(canonicalUrl, subCategory, clientProfile, snapshot, cleanMeta)
                    if (snapshot.formats.isNotEmpty()) {
                        validProbeCount++
                    }
                    val maxShortSide = snapshotMaxShortSide(snapshot, cleanMeta)
                    val hasAdaptiveAudio = snapshot.formats.any { fmt ->
                        val vc = fmt.vcodec?.lowercase().orEmpty()
                        val ac = fmt.acodec?.lowercase().orEmpty()
                        (vc.isBlank() || vc == "none") && ac.isNotBlank() && ac != "none"
                    }

                    val improved = bestMetadata == null || maxShortSide > bestMaxShortSide
                    if (improved) {
                        bestMetadata = cleanMeta
                        bestMaxShortSide = maxShortSide
                        bestProfile = clientProfile
                        bestHasAdaptiveHd = hasAdaptiveAudio && maxShortSide >= 720
                    }

                    // Avoid launching extra Python processes once 1080p+ adaptive streams exist, or after secondary probe didn't improve, or max 2 valid probes
                    val primaryEnough = hasAdaptiveAudio && maxShortSide >= 1080
                    if (maxShortSide >= 2160 ||
                        primaryEnough ||
                        (bestHasAdaptiveHd && clientProfile != LONG_VIDEO_CLIENT_PROFILES.firstOrNull() && !improved) ||
                        validProbeCount >= 2
                    ) {
                        preferredLongVideoClientByUrl[canonicalUrl] = ShortsClientChoice(bestProfile)
                        return@runSingleFlight Result.success(bestMetadata!!)
                    }
                } else {
                    val err = attempt.exceptionOrNull()
                    if (err is CancellationException) throw err
                    val classified = (err as? Exception)?.let { ytDlpEngine.classifyFailure(platform, it) } ?: err
                    lastError = classified
                    if (!shouldRetryWithAlternateClient(classified) && bestMetadata == null) {
                        break
                    }
                }
            }

            if (bestMetadata != null) {
                preferredLongVideoClientByUrl[canonicalUrl] = ShortsClientChoice(bestProfile)
                Result.success(bestMetadata)
            } else {
                val finalError = (lastError as? Exception)?.let { ytDlpEngine.classifyFailure(platform, it) }
                    ?: lastError
                    ?: IllegalStateException("Unable to inspect YouTube video qualities.")
                Result.failure(finalError)
            }
        }
    }

    private suspend fun fetchShortsMetadataWithHighestFormats(
        canonicalUrl: String,
        subCategory: String
    ): Result<ResolvedMediaMetadata> {
        val cacheSubCategory = "Shorts"
        return metadataCache.runSingleFlight("yt_shorts_meta::$canonicalUrl") {
            val cachedEntries = metadataCache.getSnapshotsForUrl(canonicalUrl, cacheSubCategory)
            if (cachedEntries.isNotEmpty()) {
                val bestCached = cachedEntries.maxByOrNull { snapshotMaxShortSide(it.snapshot, it.metadata) }
                if (bestCached != null) {
                    DownloaderLogger.info(
                        stage = "yt_shorts_meta_cache_hit",
                        platform = platform,
                        url = canonicalUrl,
                        details = mapOf("client" to bestCached.clientProfile, "maxP" to snapshotMaxShortSide(bestCached.snapshot, bestCached.metadata))
                    )
                    return@runSingleFlight Result.success(bestCached.metadata)
                }
            }

            var bestMetadata: ResolvedMediaMetadata? = null
            var bestMaxShortSide = -1
            var bestProfile: String? = null
            var bestHasAdaptiveHd = false
            var lastError: Throwable? = null
            var validProbeCount = 0

            for (clientProfile in SHORTS_CLIENT_PROFILES) {
                val attempt = runCatching {
                    ytDlpEngine.fetchMetadataWithSnapshot(
                        url = canonicalUrl,
                        platform = platform,
                        subCategory = subCategory,
                        extraOptions = buildClientOptions(clientProfile)
                    )
                }
                if (attempt.isSuccess) {
                    val (snapshot, rawMeta) = attempt.getOrThrow()
                    val cleanMeta = rawMeta.copy(directStreamUrl = null)
                    metadataCache.putSnapshot(canonicalUrl, cacheSubCategory, clientProfile, snapshot, cleanMeta)
                    if (snapshot.formats.isNotEmpty()) {
                        validProbeCount++
                    }
                    val maxShortSide = snapshotMaxShortSide(snapshot, cleanMeta)
                    val hasAdaptiveAudio = snapshot.formats.any { fmt ->
                        val vc = fmt.vcodec?.lowercase().orEmpty()
                        val ac = fmt.acodec?.lowercase().orEmpty()
                        (vc.isBlank() || vc == "none") && ac.isNotBlank() && ac != "none"
                    }

                    val improved = bestMetadata == null || maxShortSide > bestMaxShortSide
                    if (improved) {
                        bestMetadata = cleanMeta
                        bestMaxShortSide = maxShortSide
                        bestProfile = clientProfile
                        bestHasAdaptiveHd = hasAdaptiveAudio && maxShortSide >= 720
                    }

                    // Stop probing once Full HD (>=1080p short-side) is found, secondary probe didn't improve HD, or max 2 valid probes
                    if (maxShortSide >= 1080 ||
                        (bestHasAdaptiveHd && clientProfile != SHORTS_CLIENT_PROFILES.firstOrNull() && !improved) ||
                        validProbeCount >= 2
                    ) {
                        preferredShortsClientByUrl[canonicalUrl] = ShortsClientChoice(bestProfile)
                        return@runSingleFlight Result.success(bestMetadata!!)
                    }
                } else {
                    val err = attempt.exceptionOrNull()
                    if (err is CancellationException) throw err
                    val classified = (err as? Exception)?.let { ytDlpEngine.classifyFailure(platform, it) } ?: err
                    lastError = classified
                    if (!shouldRetryWithAlternateClient(classified) && bestMetadata == null) {
                        break
                    }
                }
            }

            if (bestMetadata != null) {
                preferredShortsClientByUrl[canonicalUrl] = ShortsClientChoice(bestProfile)
                Result.success(bestMetadata)
            } else {
                val finalError = (lastError as? Exception)?.let { ytDlpEngine.classifyFailure(platform, it) }
                    ?: lastError
                    ?: IllegalStateException("Unable to inspect YouTube Short qualities.")
                Result.failure(finalError)
            }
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
                validation.errorMessage ?: "Invalid YouTube URL."
            )
        }

        val isAudio = subCategory.contains("Audio", ignoreCase = true)
        val isShorts = !isAudio && ytDlpEngine.isYouTubeShortsRequest(validation.normalizedUrl, subCategory)
        if (isShorts) {
            return downloadShortsWithProfileFallback(
                taskId = taskId,
                canonicalUrl = validation.normalizedUrl,
                resolution = resolution,
                titleHint = titleHint,
                preferredFormatId = null,
                preferredAudioId = null,
                workDir = workDir,
                onProgress = onProgress
            )
        }
        if (!isAudio) {
            return downloadLongVideoWithQualitySelection(
                taskId = taskId,
                canonicalUrl = validation.normalizedUrl,
                subCategory = subCategory,
                resolution = resolution,
                titleHint = titleHint,
                workDir = workDir,
                onProgress = onProgress
            )
        }

        var lastError: Throwable? = null
        for (clientArgs in CLIENT_PROFILES) {
            val attempt = runCatching {
                ytDlpEngine.download(
                    taskId = taskId,
                    url = validation.normalizedUrl,
                    platform = platform,
                    subCategory = subCategory,
                    resolution = resolution,
                    titleHint = titleHint,
                    workDir = workDir,
                    extraOptions = buildClientOptions(clientArgs),
                    onProgress = onProgress
                )
            }
            if (attempt.isSuccess) return attempt.getOrThrow()
            val err = attempt.exceptionOrNull()
            if (err is CancellationException) throw err
            lastError = err
            if (!shouldRetryWithAlternateClient(err)) break
        }

        throw (lastError ?: IllegalStateException("Unable to download YouTube media."))
    }

    private suspend fun downloadLongVideoWithQualitySelection(
        taskId: String,
        canonicalUrl: String,
        subCategory: String,
        resolution: VideoResolution,
        titleHint: String?,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): MediaDownloadResult {
        val pipelineStartMs = System.currentTimeMillis()
        val desiredTargetShortSide = desiredTargetShortSideForLongVideo(resolution)
        val maxAllowedShortSide = maxAllowedShortSideForLongVideo(resolution)
        val minExpectedShortSide = minExpectedShortSideForLongVideo(resolution)

        val remembered = preferredLongVideoClientByUrl[canonicalUrl]
        val metadataProbeOrder = buildList {
            if (remembered != null) add(remembered.profile)
            LONG_VIDEO_CLIENT_PROFILES.forEach { profile ->
                if (remembered == null || profile != remembered.profile) add(profile)
            }
        }

        val selectionByProfile = LinkedHashMap<String?, Pair<String?, String?>>()
        var bestMetaProfile: String? = null
        var bestMetaShortSide = 0
        var bestSourceMaxShortSide = 0
        var lastMetaFatalError: Throwable? = null
        var sawAnyMetaFormats = false
        var bestHadAdaptiveAudio = false

        onProgress(
            DownloadProgressUpdate(
                progress = 0f,
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedKbps = 0L,
                etaSeconds = 0,
                statusLine = "Resolving stream formats...",
                phase = DownloadPhase.PREPARING
            )
        )

        // 1. Join any in-flight inspect extraction OR reuse cached snapshots; probe only if cache misses
        metadataCache.runSingleFlight("yt_long_meta::$canonicalUrl") {
            val cachedEntries = metadataCache.getSnapshotsForUrl(canonicalUrl, subCategory)
            if (cachedEntries.isNotEmpty()) {
                DownloaderLogger.info(
                    stage = "long_video_cache_reuse",
                    platform = platform,
                    url = canonicalUrl,
                    details = mapOf(
                        "taskId" to taskId.take(8),
                        "cachedProfiles" to cachedEntries.size,
                        "requestedRes" to resolution.label,
                        "elapsedMs" to (System.currentTimeMillis() - pipelineStartMs)
                    )
                )
                cachedEntries.forEach { entry ->
                    if (entry.snapshot.formats.isNotEmpty()) {
                        sawAnyMetaFormats = true
                        val rawMax = snapshotMaxShortSide(entry.snapshot, entry.metadata)
                        if (rawMax > bestSourceMaxShortSide) bestSourceMaxShortSide = rawMax
                        val (chosenVideo, chosenAudio) = selectLongVideoFormatPair(entry.snapshot.formats, resolution)
                        if (chosenVideo != null) {
                            selectionByProfile[entry.clientProfile] = chosenVideo.formatId to chosenAudio?.formatId
                            DownloaderLogger.info(
                                stage = "long_video_format_selected",
                                platform = platform,
                                url = canonicalUrl,
                                details = mapOf(
                                    "taskId" to taskId.take(8),
                                    "client" to (entry.clientProfile ?: "default"),
                                    "res" to resolution.label,
                                    "videoId" to chosenVideo.formatId,
                                    "audioId" to chosenAudio?.formatId,
                                    "vProtocol" to (chosenVideo.protocol ?: "unknown"),
                                    "aProtocol" to (chosenAudio?.protocol ?: "none"),
                                    "source" to "cache",
                                    "elapsedMs" to (System.currentTimeMillis() - pipelineStartMs)
                                )
                            )
                            val chosenShortSide = MediaDimensionProbe.effectiveShortSide(chosenVideo.width, chosenVideo.height)
                            if (chosenShortSide > bestMetaShortSide) {
                                bestMetaShortSide = chosenShortSide
                                bestMetaProfile = entry.clientProfile
                            }
                        }
                    }
                }
            }

            if (bestMetaShortSide < desiredTargetShortSide && !(sawAnyMetaFormats && bestMetaProfile != null)) {
                var validProbes = selectionByProfile.size
                for (profile in metadataProbeOrder) {
                    if (selectionByProfile.containsKey(profile)) continue
                    val metaAttempt = runCatching {
                        ytDlpEngine.fetchMetadataWithSnapshot(
                            url = canonicalUrl,
                            platform = platform,
                            subCategory = subCategory,
                            extraOptions = buildClientOptions(profile)
                        )
                    }
                    if (metaAttempt.isSuccess) {
                        val (snapshot, rawMeta) = metaAttempt.getOrThrow()
                        val cleanMeta = rawMeta.copy(directStreamUrl = null)
                        metadataCache.putSnapshot(canonicalUrl, subCategory, profile, snapshot, cleanMeta)
                        if (snapshot.formats.isNotEmpty()) {
                            sawAnyMetaFormats = true
                            validProbes++
                            val rawMax = snapshotMaxShortSide(snapshot, cleanMeta)
                            if (rawMax > bestSourceMaxShortSide) bestSourceMaxShortSide = rawMax
                            val hasAdaptiveAudio = snapshot.formats.any { fmt ->
                                val vc = fmt.vcodec?.lowercase().orEmpty()
                                val ac = fmt.acodec?.lowercase().orEmpty()
                                (vc.isBlank() || vc == "none") && ac.isNotBlank() && ac != "none"
                            }
                            val (chosenVideo, chosenAudio) = selectLongVideoFormatPair(snapshot.formats, resolution)
                            if (chosenVideo != null) {
                                selectionByProfile[profile] = chosenVideo.formatId to chosenAudio?.formatId
                                DownloaderLogger.info(
                                    stage = "long_video_format_selected",
                                    platform = platform,
                                    url = canonicalUrl,
                                    details = mapOf(
                                        "taskId" to taskId.take(8),
                                        "client" to (profile ?: "default"),
                                        "res" to resolution.label,
                                        "videoId" to chosenVideo.formatId,
                                        "audioId" to chosenAudio?.formatId,
                                        "vProtocol" to (chosenVideo.protocol ?: "unknown"),
                                        "aProtocol" to (chosenAudio?.protocol ?: "none"),
                                        "source" to "probe",
                                        "elapsedMs" to (System.currentTimeMillis() - pipelineStartMs)
                                    )
                                )
                                val chosenShortSide = MediaDimensionProbe.effectiveShortSide(chosenVideo.width, chosenVideo.height)
                                val improved = chosenShortSide > bestMetaShortSide
                                if (improved) {
                                    bestMetaShortSide = chosenShortSide
                                    bestMetaProfile = profile
                                    bestHadAdaptiveAudio = hasAdaptiveAudio && chosenShortSide >= 720
                                }
                                if (chosenShortSide >= desiredTargetShortSide ||
                                    (hasAdaptiveAudio && chosenShortSide >= 1080 && desiredTargetShortSide <= 1080) ||
                                    (bestHadAdaptiveAudio && profile != LONG_VIDEO_CLIENT_PROFILES.firstOrNull() && !improved) ||
                                    validProbes >= 2
                                ) {
                                    break
                                }
                            }
                        }
                    } else {
                        val err = metaAttempt.exceptionOrNull()
                        if (err is CancellationException) throw err
                        val classified = (err as? Exception)?.let { ytDlpEngine.classifyFailure(platform, it) } ?: err
                        if (!shouldRetryWithAlternateClient(classified) && classified is MediaDownloadException && (
                                classified.reason == DownloadFailureReason.MEDIA_UNAVAILABLE ||
                                    classified.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED ||
                                    classified.reason == DownloadFailureReason.RATE_LIMITED ||
                                    classified.reason == DownloadFailureReason.INVALID_URL
                                )
                        ) {
                            lastMetaFatalError = classified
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

        val orderedDownloadProfiles = buildList {
            if (bestMetaProfile != null || selectionByProfile.containsKey(bestMetaProfile)) {
                add(bestMetaProfile)
            }
            selectionByProfile.keys.forEach { profile ->
                if (profile !in this) add(profile)
            }
            metadataProbeOrder.forEach { profile ->
                if (profile !in this) add(profile)
            }
        }

        val targetThreshold = if (bestMetaShortSide > 0) {
            minOf(minExpectedShortSide, bestMetaShortSide)
        } else {
            minExpectedShortSide
        }

        var bestResult: MediaDownloadResult? = null
        var bestShortSide = -1
        var bestWasWithinCap = false
        var lastError: Throwable? = null
        var cacheInvalidatedForExpiredStream = false
        var currentTrackedProgress = 0f
        var consecutiveNetworkFailures = 0

        val trackedOnProgress: suspend (DownloadProgressUpdate) -> Unit = { update ->
            val clamped = maxOf(currentTrackedProgress, update.progress).coerceIn(0f, 0.99f)
            currentTrackedProgress = clamped
            onProgress(if (clamped != update.progress) update.copy(progress = clamped) else update)
        }

        for ((index, clientArgs) in orderedDownloadProfiles.withIndex()) {
            val attemptDir = File(workDir, "long_attempt_$index").apply { mkdirs() }
            // Never pass cached format IDs from before an expired/403 invalidation onto alternate profiles
            var chosenIds = if (cacheInvalidatedForExpiredStream) null else selectionByProfile[clientArgs]

            // If fallback profile lacks selection (or stale cache was invalidated after 403), resolve cleanly for THIS client only
            if (chosenIds == null && (sawAnyMetaFormats || cacheInvalidatedForExpiredStream) && index > 0) {
                runCatching {
                    ytDlpEngine.fetchMetadataWithSnapshot(
                        url = canonicalUrl,
                        platform = platform,
                        subCategory = subCategory,
                        extraOptions = buildClientOptions(clientArgs)
                    )
                }.onSuccess { (snap, rawMeta) ->
                    val cleanMeta = rawMeta.copy(directStreamUrl = null)
                    metadataCache.putSnapshot(canonicalUrl, subCategory, clientArgs, snap, cleanMeta)
                    if (snap.formats.isNotEmpty()) {
                        val rawMax = snapshotMaxShortSide(snap, cleanMeta)
                        if (rawMax > bestSourceMaxShortSide) bestSourceMaxShortSide = rawMax
                        val (v, a) = selectLongVideoFormatPair(snap.formats, resolution)
                        if (v != null) {
                            chosenIds = v.formatId to a?.formatId
                            selectionByProfile[clientArgs] = chosenIds!!
                            DownloaderLogger.info(
                                stage = "long_video_format_selected",
                                platform = platform,
                                url = canonicalUrl,
                                details = mapOf(
                                    "taskId" to taskId.take(8),
                                    "client" to (clientArgs ?: "default"),
                                    "res" to resolution.label,
                                    "videoId" to v.formatId,
                                    "audioId" to a?.formatId,
                                    "vProtocol" to (v.protocol ?: "unknown"),
                                    "aProtocol" to (a?.protocol ?: "none"),
                                    "source" to "fallback_probe",
                                    "elapsedMs" to (System.currentTimeMillis() - pipelineStartMs)
                                )
                            )
                        }
                    }
                }
            }

            val attemptPhase = if (index == 0) DownloadPhase.PREPARING else DownloadPhase.RETRYING
            val attemptStatusLine = if (index == 0) {
                "Connecting to stream..."
            } else {
                "Switching stream client (${index + 1}/${orderedDownloadProfiles.size})..."
            }
            DownloaderLogger.info(
                stage = "long_video_client_attempt",
                platform = platform,
                url = canonicalUrl,
                details = mapOf(
                    "taskId" to taskId.take(8),
                    "attemptIndex" to (index + 1),
                    "totalClients" to orderedDownloadProfiles.size,
                    "client" to (clientArgs ?: "default"),
                    "videoId" to chosenIds?.first,
                    "audioId" to chosenIds?.second,
                    "elapsedMs" to (System.currentTimeMillis() - pipelineStartMs)
                )
            )

            val attempt = runCatching {
                ytDlpEngine.download(
                    taskId = taskId,
                    url = canonicalUrl,
                    platform = platform,
                    subCategory = subCategory,
                    resolution = resolution,
                    titleHint = titleHint,
                    workDir = attemptDir,
                    extraOptions = buildClientOptions(clientArgs),
                    preferredFormatId = chosenIds?.first,
                    preferredAudioId = chosenIds?.second,
                    initialPhase = attemptPhase,
                    initialStatusLine = attemptStatusLine,
                    initialProgress = currentTrackedProgress,
                    onProgress = trackedOnProgress
                )
            }

            if (attempt.isSuccess) {
                consecutiveNetworkFailures = 0
                val result = attempt.getOrThrow()
                val primaryArtifact = result.artifacts.firstOrNull()
                val actualShortSide = if (primaryArtifact != null) {
                    MediaDimensionProbe.effectiveShortSide(primaryArtifact.actualWidth, primaryArtifact.actualHeight)
                } else {
                    0
                }
                val withinCap = actualShortSide <= 0 ||
                    maxAllowedShortSide == Int.MAX_VALUE ||
                    actualShortSide <= maxAllowedShortSide + 40

                // Prevent silent 360p downgrade when higher-quality adaptive streams were genuinely available
                val wasSilentLowResDowngrade = actualShortSide in 1..479 &&
                    bestMetaShortSide >= 680 &&
                    desiredTargetShortSide >= 720
                if (wasSilentLowResDowngrade) {
                    DownloaderLogger.warn(
                        stage = "long_video_rejected_downgrade",
                        platform = platform,
                        url = canonicalUrl,
                        details = mapOf(
                            "taskId" to taskId.take(8),
                            "client" to clientArgs,
                            "actualP" to actualShortSide,
                            "expectedMinP" to bestMetaShortSide
                        )
                    )
                    attemptDir.deleteRecursively()
                    lastError = MediaDownloadException(
                        DownloadFailureReason.EXTRACTION_FAILURE,
                        "YouTube exposed ${bestMetaShortSide}p+, so silent ${actualShortSide}p downgrade was blocked. Unable to fetch requested ${resolution.label} stream."
                    )
                    continue
                }

                if (actualShortSide <= 0 || (withinCap && actualShortSide >= targetThreshold)) {
                    preferredLongVideoClientByUrl[canonicalUrl] = ShortsClientChoice(clientArgs)
                    val promoted = promoteAttemptArtifactsToWorkDir(result, workDir, attemptDir)
                    return attachLongVideoResolutionNotes(promoted, resolution, minExpectedShortSide)
                }

                val isBetterThanBest = when {
                    bestResult == null -> true
                    withinCap && !bestWasWithinCap -> true
                    withinCap == bestWasWithinCap && actualShortSide > bestShortSide -> true
                    else -> false
                }
                if (isBetterThanBest) {
                    bestResult?.artifacts?.forEach { it.stagedFile.parentFile?.deleteRecursively() }
                    bestResult = result
                    bestShortSide = actualShortSide
                    bestWasWithinCap = withinCap
                } else {
                    attemptDir.deleteRecursively()
                }
            } else {
                attemptDir.deleteRecursively()
                val err = attempt.exceptionOrNull()
                if (err is CancellationException) throw err
                val classified = (err as? Exception)?.let { ytDlpEngine.classifyFailure(platform, it) } ?: err
                lastError = classified
                if (isStreamExpiryOrFormatError(classified)) {
                    cacheInvalidatedForExpiredStream = true
                    metadataCache.invalidateUrl(canonicalUrl)
                    selectionByProfile.clear()
                }
                val isNetworkFailure = classified is MediaDownloadException &&
                    classified.reason == DownloadFailureReason.NETWORK_FAILURE
                consecutiveNetworkFailures = if (isNetworkFailure) consecutiveNetworkFailures + 1 else 0
                val allowOneNetworkFallback = isNetworkFailure && consecutiveNetworkFailures < 2
                if (!allowOneNetworkFallback && !shouldRetryWithAlternateClient(classified) && bestResult == null) {
                    break
                }
            }
        }

        if (bestResult != null) {
            val winningDir = bestResult.artifacts.firstOrNull()?.stagedFile?.parentFile
            val promoted = promoteAttemptArtifactsToWorkDir(bestResult, workDir, winningDir)
            return attachLongVideoResolutionNotes(promoted, resolution, minExpectedShortSide)
        }

        throw (lastError ?: IllegalStateException("Unable to download YouTube video."))
    }

    private fun protocolPriority(fmt: VideoFormatSnapshot): Int {
        val p = fmt.protocol?.lowercase()?.trim().orEmpty()
        val urlLower = fmt.url?.lowercase().orEmpty()
        return when {
            p == "m3u8" || p == "m3u8_native" || urlLower.contains(".m3u8") -> 0
            p == "http_dash_segments" || p.contains("dash") -> 1
            p == "https" -> 3
            p == "http" -> 2
            p.isBlank() -> 2
            else -> 2
        }
    }

    internal fun selectLongVideoFormatPair(
        formats: List<VideoFormatSnapshot>,
        resolution: VideoResolution
    ): Pair<VideoFormatSnapshot?, VideoFormatSnapshot?> {
        val validVideos = formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val ext = fmt.ext?.lowercase().orEmpty()
            vcodec != "none" &&
                ext !in IMAGE_EXTENSIONS &&
                (fmt.width > 0 || fmt.height > 0)
        }
        if (validVideos.isEmpty()) return null to null

        val audioOnlyStreams = formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val acodec = fmt.acodec?.lowercase().orEmpty()
            (vcodec.isBlank() || vcodec == "none") &&
                acodec.isNotBlank() &&
                acodec != "none"
        }
        val audioStreams = audioOnlyStreams.ifEmpty {
            formats.filter { fmt ->
                val acodec = fmt.acodec?.lowercase().orEmpty()
                acodec.isNotBlank() && acodec != "none"
            }
        }
        val bestM4aAudio = audioStreams
            .filter { it.ext.equals("m4a", ignoreCase = true) || (it.acodec?.contains("mp4a", ignoreCase = true) == true) }
            .maxWithOrNull(compareBy<VideoFormatSnapshot>({ protocolPriority(it) }, { it.fileSize }, { it.tbr }))
        val bestAnyAudio = bestM4aAudio ?: audioStreams
            .maxWithOrNull(compareBy<VideoFormatSnapshot>({ protocolPriority(it) }, { it.fileSize }, { it.tbr }))

        val maxAllowedShortSide = maxAllowedShortSideForLongVideo(resolution)
        val withinCap = validVideos.filter {
            MediaDimensionProbe.effectiveShortSide(it.width, it.height) <= maxAllowedShortSide
        }
        val pool = withinCap.ifEmpty {
            // If all available formats exceed cap, pick the lowest resolution available
            listOfNotNull(
                validVideos.minByOrNull { MediaDimensionProbe.effectiveShortSide(it.width, it.height) }
            )
        }

        val bestVideo = pool.maxWithOrNull(
            compareBy<VideoFormatSnapshot>(
                { MediaDimensionProbe.effectiveShortSide(it.width, it.height) },
                { protocolPriority(it) },
                { maxOf(it.width, it.height) },
                {
                    val vc = it.vcodec?.lowercase().orEmpty()
                    when {
                        vc.startsWith("avc") || vc.contains("h264") -> 4
                        vc.startsWith("vp9") -> 3
                        it.ext.equals("mp4", ignoreCase = true) -> 2
                        vc.startsWith("av01") || vc.contains("av1") -> 1
                        else -> 0
                    }
                },
                { if (!it.acodec.isNullOrBlank() && it.acodec != "none") 1 else 0 },
                { it.fileSize },
                { it.tbr }
            )
        )

        val hasInlineAudio = bestVideo != null && !bestVideo.acodec.isNullOrBlank() && bestVideo.acodec != "none"
        val pairedAudio = if (bestVideo != null && !hasInlineAudio) bestAnyAudio else null
        return bestVideo to pairedAudio
    }

    private fun attachLongVideoResolutionNotes(
        result: MediaDownloadResult,
        requestedResolution: VideoResolution,
        minExpectedShortSide: Int
    ): MediaDownloadResult {
        val updated = result.artifacts.map { artifact ->
            if (artifact.actualWidth > 0 && artifact.actualHeight > 0) {
                val shortSide = MediaDimensionProbe.effectiveShortSide(artifact.actualWidth, artifact.actualHeight)
                val dimLabel = MediaDimensionProbe.formatDimensionLabel(artifact.actualWidth, artifact.actualHeight)
                val note = when {
                    shortSide >= 4000 ->
                        "Saved master ${shortSide}p Ultra HD ($dimLabel)."
                    shortSide in 1360..1999 && requestedResolution == VideoResolution.RES_4K ->
                        "4K Ultra HD was not available from YouTube; saved highest available 1440p QHD ($dimLabel)."
                    shortSide < minExpectedShortSide -> {
                        val actualRes = MediaDimensionProbe.classifyResolution(artifact.actualWidth, artifact.actualHeight)
                        "${requestedResolution.label} was not exposed by YouTube for this video; saved highest available ${actualRes?.label ?: dimLabel} ($dimLabel)."
                    }
                    else -> null
                }
                if (note != null) artifact.copy(resolutionNote = note) else artifact
            } else {
                artifact
            }
        }
        return result.copy(artifacts = updated)
    }

    private fun desiredTargetShortSideForLongVideo(resolution: VideoResolution): Int = when (resolution) {
        VideoResolution.RES_360P -> 360
        VideoResolution.RES_480P -> 480
        VideoResolution.RES_720P -> 720
        VideoResolution.RES_1080P -> 1080
        VideoResolution.RES_4K -> 2160
    }

    private fun maxAllowedShortSideForLongVideo(resolution: VideoResolution): Int = when (resolution) {
        VideoResolution.RES_360P -> 360
        VideoResolution.RES_480P -> 480
        VideoResolution.RES_720P -> 720
        VideoResolution.RES_1080P -> 1080
        VideoResolution.RES_4K -> Int.MAX_VALUE
    }

    private fun minExpectedShortSideForLongVideo(resolution: VideoResolution): Int = when (resolution) {
        VideoResolution.RES_360P -> 320
        VideoResolution.RES_480P -> 440
        VideoResolution.RES_720P -> 680
        VideoResolution.RES_1080P -> 1000
        VideoResolution.RES_4K -> 2000
    }

    suspend fun downloadShort(
        taskId: String,
        url: String,
        resolution: VideoResolution,
        titleHint: String?,
        preferredFormatId: String?,
        preferredAudioId: String?,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult {
        val validation = validateUrl(url, "Shorts")
        if (!validation.isValid) {
            throw MediaDownloadException(
                if (validation.isUnsupportedReason) DownloadFailureReason.UNSUPPORTED_URL else DownloadFailureReason.INVALID_URL,
                validation.errorMessage ?: "Invalid YouTube Short URL."
            )
        }
        return downloadShortsWithProfileFallback(
            taskId = taskId,
            canonicalUrl = validation.normalizedUrl,
            resolution = resolution,
            titleHint = titleHint,
            preferredFormatId = preferredFormatId,
            preferredAudioId = preferredAudioId,
            workDir = workDir,
            onProgress = onProgress
        )
    }

    internal fun selectShortsFormatPair(
        formats: List<VideoFormatSnapshot>,
        resolution: VideoResolution
    ): Pair<VideoFormatSnapshot?, VideoFormatSnapshot?> {
        val validVideos = formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val ext = fmt.ext?.lowercase().orEmpty()
            vcodec != "none" &&
                ext !in IMAGE_EXTENSIONS &&
                (fmt.width > 0 || fmt.height > 0)
        }
        if (validVideos.isEmpty()) return null to null

        val audioOnlyStreams = formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val acodec = fmt.acodec?.lowercase().orEmpty()
            (vcodec.isBlank() || vcodec == "none") &&
                acodec.isNotBlank() &&
                acodec != "none"
        }
        val audioStreams = audioOnlyStreams.ifEmpty {
            formats.filter { fmt ->
                val acodec = fmt.acodec?.lowercase().orEmpty()
                acodec.isNotBlank() && acodec != "none"
            }
        }
        val bestM4aAudio = audioStreams
            .filter { it.ext.equals("m4a", ignoreCase = true) || (it.acodec?.contains("mp4a", ignoreCase = true) == true) }
            .maxByOrNull { it.fileSize }
        val bestAnyAudio = bestM4aAudio ?: audioStreams.maxByOrNull { it.fileSize }

        val maxAllowedShortSide = when (resolution) {
            VideoResolution.RES_360P -> 439
            VideoResolution.RES_480P -> 679
            VideoResolution.RES_720P -> 999
            VideoResolution.RES_1080P -> 1399
            VideoResolution.RES_4K -> Int.MAX_VALUE
        }

        val withinCap = validVideos.filter {
            MediaDimensionProbe.effectiveShortSide(it.width, it.height) in 1..maxAllowedShortSide
        }
        val pool = withinCap.ifEmpty {
            listOfNotNull(
                validVideos.minByOrNull { MediaDimensionProbe.effectiveShortSide(it.width, it.height) }
            )
        }

        val bestVideo = pool.maxWithOrNull(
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
        )

        val hasInlineAudio = bestVideo != null && !bestVideo.acodec.isNullOrBlank() && bestVideo.acodec != "none"
        val pairedAudio = if (bestVideo != null && !hasInlineAudio) bestAnyAudio else null
        return bestVideo to pairedAudio
    }

    private suspend fun downloadShortsWithProfileFallback(
        taskId: String,
        canonicalUrl: String,
        resolution: VideoResolution,
        titleHint: String?,
        preferredFormatId: String?,
        preferredAudioId: String?,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): MediaDownloadResult {
        val cacheSubCategory = "Shorts"
        val desiredTargetShortSide = desiredTargetShortSideForLongVideo(resolution)
        val minExpectedShortSide = MediaDimensionProbe.minExpectedShortSide(resolution)
        val remembered = preferredShortsClientByUrl[canonicalUrl]

        val metadataProbeOrder = buildList {
            if (remembered != null) add(remembered.profile)
            SHORTS_CLIENT_PROFILES.forEach { profile ->
                if (remembered == null || profile != remembered.profile) add(profile)
            }
        }

        val selectionByProfile = LinkedHashMap<String?, Pair<String?, String?>>()
        var bestMetaFound = false
        var bestMetaProfile: String? = null
        var bestMetaShortSide = 0
        var bestSourceMaxShortSide = 0
        var sawAnyMetaFormats = false
        var bestHadAdaptiveAudio = false
        var lastMetaFatalError: Throwable? = null
        var callerPreferredFound = false
        var callerPreferredSourceProfile: String? = null

        onProgress(
            DownloadProgressUpdate(
                progress = 0f,
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedKbps = 0L,
                etaSeconds = 0,
                statusLine = "Resolving Short formats...",
                phase = DownloadPhase.PREPARING
            )
        )

        // 1. Join any in-flight inspect extraction OR reuse cached snapshots; probe only if cache misses.
        metadataCache.runSingleFlight("yt_shorts_meta::$canonicalUrl") {
            val cachedEntries = metadataCache.getSnapshotsForUrl(canonicalUrl, cacheSubCategory)
            if (cachedEntries.isNotEmpty()) {
                DownloaderLogger.info(
                    stage = "yt_shorts_cache_reuse",
                    platform = platform,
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
                        val matchesCallerPref = !preferredFormatId.isNullOrBlank() && (
                            entry.snapshot.formats.any { it.formatId == preferredFormatId } ||
                                entry.metadata.availableFormats.any { it.formatId == preferredFormatId }
                            )
                        if (matchesCallerPref && !callerPreferredFound) {
                            callerPreferredFound = true
                            callerPreferredSourceProfile = entry.clientProfile
                            selectionByProfile[entry.clientProfile] = preferredFormatId to preferredAudioId
                        }
                        val (chosenVideo, chosenAudio) = selectShortsFormatPair(entry.snapshot.formats, resolution)
                        if (chosenVideo != null) {
                            if (!matchesCallerPref) {
                                selectionByProfile[entry.clientProfile] = chosenVideo.formatId to chosenAudio?.formatId
                            }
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

            if (bestMetaShortSide < desiredTargetShortSide && !(sawAnyMetaFormats && bestMetaFound)) {
                var validProbes = selectionByProfile.size
                var emptyFormatProbes = 0
                for (profile in metadataProbeOrder) {
                    if (selectionByProfile.containsKey(profile)) continue
                    val metaAttempt = runCatching {
                        ytDlpEngine.fetchMetadataWithSnapshot(
                            url = canonicalUrl,
                            platform = platform,
                            subCategory = cacheSubCategory,
                            extraOptions = buildClientOptions(profile)
                        )
                    }
                    if (metaAttempt.isSuccess) {
                        val (snapshot, rawMeta) = metaAttempt.getOrThrow()
                        val cleanMeta = rawMeta.copy(directStreamUrl = null)
                        metadataCache.putSnapshot(canonicalUrl, cacheSubCategory, profile, snapshot, cleanMeta)
                        if (snapshot.formats.isNotEmpty()) {
                            sawAnyMetaFormats = true
                            validProbes++
                            val rawMax = snapshotMaxShortSide(snapshot, cleanMeta)
                            if (rawMax > bestSourceMaxShortSide) bestSourceMaxShortSide = rawMax
                            val hasAdaptiveAudio = snapshot.formats.any { fmt ->
                                val vc = fmt.vcodec?.lowercase().orEmpty()
                                val ac = fmt.acodec?.lowercase().orEmpty()
                                (vc.isBlank() || vc == "none") && ac.isNotBlank() && ac != "none"
                            }
                            val (chosenVideo, chosenAudio) = selectShortsFormatPair(snapshot.formats, resolution)
                            if (chosenVideo != null) {
                                selectionByProfile[profile] = chosenVideo.formatId to chosenAudio?.formatId
                                val chosenShortSide = MediaDimensionProbe.effectiveShortSide(chosenVideo.width, chosenVideo.height)
                                val improved = !bestMetaFound || chosenShortSide > bestMetaShortSide
                                if (improved) {
                                    bestMetaFound = true
                                    bestMetaShortSide = chosenShortSide
                                    bestMetaProfile = profile
                                    bestHadAdaptiveAudio = hasAdaptiveAudio && chosenShortSide >= 720
                                }
                                if (chosenShortSide >= desiredTargetShortSide ||
                                    (hasAdaptiveAudio && chosenShortSide >= 1080) ||
                                    (bestHadAdaptiveAudio && profile != SHORTS_CLIENT_PROFILES.firstOrNull() && !improved) ||
                                    validProbes >= 2
                                ) {
                                    break
                                }
                            }
                        } else {
                            emptyFormatProbes++
                            // Avoid repeated empty metadata calls when gateway/client omits format list
                            if (emptyFormatProbes >= 1 && !bestMetaFound) {
                                break
                            }
                        }
                    } else {
                        val err = metaAttempt.exceptionOrNull()
                        if (err is CancellationException) throw err
                        val classified = (err as? Exception)?.let { ytDlpEngine.classifyFailure(platform, it) } ?: err
                        if (!shouldRetryWithAlternateClient(classified) && classified is MediaDownloadException && (
                                classified.reason == DownloadFailureReason.MEDIA_UNAVAILABLE ||
                                    classified.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED ||
                                    classified.reason == DownloadFailureReason.RATE_LIMITED ||
                                    classified.reason == DownloadFailureReason.INVALID_URL
                                )
                        ) {
                            lastMetaFatalError = classified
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
            if (callerPreferredFound) {
                add(callerPreferredSourceProfile)
            }
            if (bestMetaFound && bestMetaProfile !in this) {
                add(bestMetaProfile)
            }
            selectionByProfile.keys.forEach { profile ->
                if (profile !in this) add(profile)
            }
            metadataProbeOrder.forEach { profile ->
                if (profile !in this) add(profile)
            }
        }

        val effectiveExpectedShortSide = if (bestSourceMaxShortSide > 0) {
            minOf(minExpectedShortSide, bestSourceMaxShortSide)
        } else {
            minExpectedShortSide
        }

        var bestResult: MediaDownloadResult? = null
        var bestShortSide = -1
        var lastError: Throwable? = null
        var invalidatedCache = false

        for ((index, clientArgs) in orderedProfiles.withIndex()) {
            val attemptDir = File(workDir, "short_attempt_$index").apply { mkdirs() }

            // Strictly isolate format IDs per client profile: never pass another client's format ID on fallback or after 403/expiry invalidation.
            var chosenIds: Pair<String?, String?>? = if (invalidatedCache) {
                null
            } else {
                selectionByProfile[clientArgs] ?: if (
                    !sawAnyMetaFormats &&
                    index == 0 &&
                    !preferredFormatId.isNullOrBlank() &&
                    (remembered == null || remembered.profile == clientArgs)
                ) {
                    preferredFormatId to preferredAudioId
                } else {
                    null
                }
            }

            // On fallback profiles (or after stream-expiry invalidation), resolve clean format IDs for THIS specific client only.
            if (chosenIds == null && (sawAnyMetaFormats || invalidatedCache) && index > 0) {
                runCatching {
                    ytDlpEngine.fetchMetadataWithSnapshot(
                        url = canonicalUrl,
                        platform = platform,
                        subCategory = cacheSubCategory,
                        extraOptions = buildClientOptions(clientArgs)
                    )
                }.onSuccess { (snap, rawMeta) ->
                    val cleanMeta = rawMeta.copy(directStreamUrl = null)
                    metadataCache.putSnapshot(canonicalUrl, cacheSubCategory, clientArgs, snap, cleanMeta)
                    if (snap.formats.isNotEmpty()) {
                        val rawMax = snapshotMaxShortSide(snap, cleanMeta)
                        if (rawMax > bestSourceMaxShortSide) bestSourceMaxShortSide = rawMax
                        val (v, a) = selectShortsFormatPair(snap.formats, resolution)
                        if (v != null) {
                            chosenIds = v.formatId to a?.formatId
                            selectionByProfile[clientArgs] = chosenIds!!
                        }
                    }
                }
            }

            val attempt = runCatching {
                ytDlpEngine.download(
                    taskId = taskId,
                    url = canonicalUrl,
                    platform = platform,
                    subCategory = "Shorts",
                    resolution = resolution,
                    titleHint = titleHint,
                    workDir = attemptDir,
                    extraOptions = buildClientOptions(clientArgs),
                    preferredFormatId = chosenIds?.first,
                    preferredAudioId = chosenIds?.second,
                    onProgress = onProgress
                )
            }

            if (attempt.isSuccess) {
                val result = attempt.getOrThrow()
                val primaryArtifact = result.artifacts.firstOrNull()
                val actualShortSide = if (primaryArtifact != null) {
                    MediaDimensionProbe.effectiveShortSide(primaryArtifact.actualWidth, primaryArtifact.actualHeight)
                } else {
                    0
                }

                // Prevent artificial silent 360p downgrade when higher-quality adaptive streams (>=720p) were verified in metadata.
                val wasSilentLowResDowngrade = actualShortSide in 1..479 &&
                    bestSourceMaxShortSide >= 680 &&
                    desiredTargetShortSide >= 720
                if (wasSilentLowResDowngrade) {
                    DownloaderLogger.warn(
                        stage = "shorts_rejected_downgrade",
                        platform = platform,
                        url = canonicalUrl,
                        details = mapOf(
                            "taskId" to taskId.take(8),
                            "client" to clientArgs,
                            "actualP" to actualShortSide,
                            "expectedMinP" to bestSourceMaxShortSide
                        )
                    )
                    attemptDir.deleteRecursively()
                    lastError = MediaDownloadException(
                        DownloadFailureReason.EXTRACTION_FAILURE,
                        "YouTube exposed ${bestSourceMaxShortSide}p+ for this Short, so silent ${actualShortSide}p downgrade was blocked. Unable to fetch requested ${resolution.label} stream."
                    )
                    continue
                }

                // If container probe returned 0x0 (e.g. non-media synthetic bytes in JVM tests),
                // accept immediately rather than triggering redundant client retries.
                if (actualShortSide <= 0 || actualShortSide >= effectiveExpectedShortSide) {
                    preferredShortsClientByUrl[canonicalUrl] = ShortsClientChoice(clientArgs)
                    val promoted = promoteAttemptArtifactsToWorkDir(result, workDir, attemptDir)
                    val updatedArtifacts = promoted.artifacts.map { artifact ->
                        if (artifact.actualWidth > 0 && artifact.actualHeight > 0 && actualShortSide < minExpectedShortSide) {
                            val actualRes = MediaDimensionProbe.classifyResolution(artifact.actualWidth, artifact.actualHeight)
                            val dimLabel = MediaDimensionProbe.formatDimensionLabel(artifact.actualWidth, artifact.actualHeight)
                            val note = "${resolution.label} was not exposed by YouTube for this Short; saved highest available ${actualRes?.label ?: dimLabel} ($dimLabel)."
                            artifact.copy(resolutionNote = note)
                        } else {
                            artifact
                        }
                    }
                    return promoted.copy(artifacts = updatedArtifacts)
                }

                // Client succeeded below expected resolution: retain best fallback only if not an artificial 360p downgrade.
                if (bestResult == null || actualShortSide > bestShortSide) {
                    bestResult?.artifacts?.forEach { it.stagedFile.parentFile?.deleteRecursively() }
                    bestResult = result
                    bestShortSide = actualShortSide
                } else {
                    attemptDir.deleteRecursively()
                }
            } else {
                attemptDir.deleteRecursively()
                val err = attempt.exceptionOrNull()
                if (err is CancellationException) throw err
                lastError = err
                if (!invalidatedCache && isStreamExpiryOrFormatError(err)) {
                    invalidatedCache = true
                    metadataCache.invalidateUrl(canonicalUrl)
                    selectionByProfile.clear()
                }
                if (!shouldRetryWithAlternateClient(err) && bestResult == null) {
                    break
                }
            }
        }

        if (bestResult != null) {
            val winningDir = bestResult.artifacts.firstOrNull()?.stagedFile?.parentFile
            val promoted = promoteAttemptArtifactsToWorkDir(bestResult, workDir, winningDir)
            val updatedArtifacts = promoted.artifacts.map { artifact ->
                if (artifact.actualWidth > 0 && artifact.actualHeight > 0 && bestShortSide < minExpectedShortSide) {
                    val actualRes = MediaDimensionProbe.classifyResolution(artifact.actualWidth, artifact.actualHeight)
                    val dimLabel = MediaDimensionProbe.formatDimensionLabel(artifact.actualWidth, artifact.actualHeight)
                    val note = "${resolution.label} was not exposed by YouTube for this Short; saved highest available ${actualRes?.label ?: dimLabel} ($dimLabel)."
                    artifact.copy(resolutionNote = note)
                } else {
                    artifact
                }
            }
            return promoted.copy(artifacts = updatedArtifacts)
        }

        throw (lastError ?: IllegalStateException("Unable to download YouTube Short."))
    }

    private fun isStreamExpiryOrFormatError(error: Throwable?): Boolean {
        val msg = error?.message?.lowercase().orEmpty()
        return msg.contains("403") ||
            msg.contains("410") ||
            msg.contains("forbidden") ||
            msg.contains("requested format is not available") ||
            msg.contains("expire")
    }

    private fun promoteAttemptArtifactsToWorkDir(
        result: MediaDownloadResult,
        workDir: File,
        attemptDir: File?
    ): MediaDownloadResult {
        if (attemptDir == null || attemptDir == workDir) return result
        val movedArtifacts = result.artifacts.map { artifact ->
            val src = artifact.stagedFile
            val dest = File(workDir, src.name)
            if (src.absolutePath != dest.absolutePath) {
                if (dest.exists()) dest.delete()
                val moved = src.renameTo(dest)
                if (!moved) {
                    src.copyTo(dest, overwrite = true)
                    src.delete()
                }
            }
            artifact.copy(stagedFile = dest)
        }
        runCatching { attemptDir.deleteRecursively() }
        return result.copy(artifacts = movedArtifacts)
    }

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
    }

    internal fun canonicalizeYouTubeUrl(uri: URI): String {
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        val shortsMatch = SHORTS_ID_REGEX.find(path)
        if (shortsMatch != null) {
            val id = shortsMatch.groupValues[1]
            return "https://www.youtube.com/shorts/$id"
        }

        val cleanedHost = if (host == "m.youtube.com") "www.youtube.com" else host
        val keptParams = uri.rawQuery
            ?.split("&")
            ?.filter { param ->
                val key = param.substringBefore("=").lowercase()
                key.isNotBlank() && key !in TRACKING_PARAMS
            }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString("&")

        val scheme = uri.scheme?.lowercase() ?: "https"
        return buildString {
            append(scheme).append("://").append(cleanedHost).append(path)
            if (!keptParams.isNullOrBlank()) {
                append("?").append(keptParams)
            }
        }
    }

    private fun buildClientOptions(clientProfile: String?): List<Pair<String, String?>> {
        return if (clientProfile.isNullOrBlank()) {
            emptyList()
        } else {
            listOf("--extractor-args" to "youtube:player_client=$clientProfile")
        }
    }

    private fun shouldRetryWithAlternateClient(error: Throwable?): Boolean {
        if (error == null) return false
        val msg = buildString {
            append(error.message.orEmpty())
            error.cause?.message?.let { causeMsg ->
                append(' ')
                append(causeMsg)
            }
        }.lowercase()
        if (CLIENT_ONLY_UNAVAILABLE_REGEX.containsMatchIn(msg)) {
            return true
        }
        if (error is MediaDownloadException && (
                error.reason == DownloadFailureReason.INSUFFICIENT_STORAGE ||
                    error.reason == DownloadFailureReason.STORAGE_PERMISSION_FAILURE ||
                    error.reason == DownloadFailureReason.RATE_LIMITED ||
                    error.reason == DownloadFailureReason.MEDIA_UNAVAILABLE
                )
        ) {
            return false
        }
        if (GENUINE_NON_RETRYABLE_PRIVATE_REGEX.containsMatchIn(msg)) {
            return false
        }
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
            msg.contains("exited with code")
    }

    companion object {
        private val SHORTS_ID_REGEX = Regex("""^/shorts/([A-Za-z0-9_-]+)(?:/.*)?$""", RegexOption.IGNORE_CASE)
        private val LIVE_OR_EMBED_REGEX = Regex("""^/(?:live|embed)/([A-Za-z0-9_-]+)(?:/.*)?$""", RegexOption.IGNORE_CASE)
        private val CHANNEL_FEED_REGEX = Regex(
            """^/(?:@[^/]+|channel/[^/]+|c/[^/]+|user/[^/]+)(?:/(?:shorts|videos|streams|playlists|featured))?/?$""",
            RegexOption.IGNORE_CASE
        )
        private val TRACKING_PARAMS = setOf("si", "feature", "pp", "ab_channel")
        private val IMAGE_EXTENSIONS = setOf("mhtml", "jpg", "jpeg", "png", "webp")

        private val CLIENT_ONLY_UNAVAILABLE_REGEX = Regex(
            """not available on this app|watch this video on youtube|watch on youtube""",
            RegexOption.IGNORE_CASE
        )
        private val GENUINE_NON_RETRYABLE_PRIVATE_REGEX = Regex(
            """this video is private|private video|\bmembers[- ]only\b|join this channel|sponsors[- ]only|if you['’]?ve been granted access|\blogin_required\b|confirm your age|\bage[- ]?restricted\b|region-blocked|blocked in your country|not available in your country|copyright""",
            RegexOption.IGNORE_CASE
        )

        // Ordered for Audio MP3 extraction
        private val CLIENT_PROFILES = listOf(
            "android,web",
            "tv,mweb",
            null
        )

        // Long-video profiles prioritize PO-tokenless adaptive clients first (delivering 720p/1080p/1440p/4K+)
        // and fall back cleanly to TV/SDK-less and yt-dlp default (tv,android_sdkless,web with QuickJS EJS), avoiding PO-token-gated android/mweb.
        private val LONG_VIDEO_CLIENT_PROFILES = listOf(
            "android_vr,android_sdkless",
            "tv,android_sdkless",
            null
        )

        // Shorts profile chain prioritizes PO-tokenless VR/TV SDK-less clients so 1080p/720p adaptive streams
        // succeed quickly without GVS PO-token 360p/403 walls, while preserving fallback to TV/mweb/default.
        private val SHORTS_CLIENT_PROFILES = listOf(
            "android_vr,android_sdkless",
            "tv,android_sdkless",
            "tv,mweb",
            "android,web",
            null
        )
    }
}
