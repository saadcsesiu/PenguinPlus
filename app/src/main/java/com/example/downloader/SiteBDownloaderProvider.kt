package com.example.downloader

import android.content.Context
import com.example.converter.VideoConversionPlanner
import com.example.converter.VideoToMp4Engine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

/**
 * Dedicated Site B downloader & multi-quality resolver.
 *
 * Fixes the 480p quality lock by:
 * 1. Extracting all available progressive, adaptive video+audio, HLS (.m3u8), MPEG-DASH (.mpd),
 *    HTML <video>/<source>, and JSON quality streams rather than picking only the first/lowest tag.
 * 2. Selecting the highest genuinely available resolution within the caller's tier cap:
 *    - Non-Pro (max RES_720P): highest stream up to 720p (downscales to 720p if source only has 1080p+).
 *    - Pro (RES_4K / max available): highest genuinely available quality including 1080p, 1440p, 4K+.
 * 3. Merging separate video + audio streams cleanly via yt-dlp/FFmpeg with A/V sync preservation.
 * 4. Probing actual output dimensions so reported quality always matches the saved file.
 */
class SiteBDownloaderProvider internal constructor(
    private val context: Context,
    private val ytDlpEngine: YtDlpEngine,
    private val extractorGateway: ExtractorGateway,
    private val httpHelper: HttpMediaHelper,
    private val mediaProbe: (File) -> ProbedVideoMetrics = MediaDimensionProbe::probeFile,
    private val customFfmpegResolver: (() -> VideoToMp4Engine.FfmpegPaths?)? = null,
    private val metadataCache: MediaMetadataCache = MediaMetadataCache()
) : MediaProvider {

    constructor(
        context: Context,
        ytDlpEngine: YtDlpEngine,
        extractorGateway: ExtractorGateway,
        httpHelper: HttpMediaHelper,
        mediaProbe: (File) -> ProbedVideoMetrics = MediaDimensionProbe::probeFile
    ) : this(context, ytDlpEngine, extractorGateway, httpHelper, mediaProbe, null, MediaMetadataCache())

    override val platform: PlatformType = PlatformType.SITE_B

    private val activeFfmpegProcesses = ConcurrentHashMap<String, Process>()

    private data class CachedSiteBExtraction(
        val snapshot: VideoInfoSnapshot? = null,
        val inspection: SiteBPageInspection? = null,
        val cachedAtMs: Long = System.currentTimeMillis()
    )

    private val extractionCache = ConcurrentHashMap<String, CachedSiteBExtraction>()

    internal enum class StreamSourceKind {
        YT_DLP_FORMAT,
        DIRECT_HTTP,
        HLS_VARIANT,
        DASH_REPRESENTATION,
        HTML_OR_JSON
    }

    internal data class SiteBStreamCandidate(
        val id: String,
        val url: String,
        val width: Int = 0,
        val height: Int = 0,
        val ext: String = "mp4",
        val mimeType: String = "video/mp4",
        val vcodec: String? = null,
        val acodec: String? = null,
        val hasVideo: Boolean = true,
        val hasInlineAudio: Boolean = false,
        val isAudioOnly: Boolean = false,
        val fileSizeBytes: Long = 0L,
        val bandwidth: Long = 0L,
        val sourceKind: StreamSourceKind = StreamSourceKind.DIRECT_HTTP,
        val pairedAudioUrl: String? = null,
        val pairedAudioMime: String? = null,
        val pairedAudioId: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val qualityLabel: String? = null
    ) {
        val shortSide: Int
            get() = MediaDimensionProbe.effectiveShortSide(width, height)

        val pixelArea: Long
            get() = if (width > 0 && height > 0) width.toLong() * height.toLong() else 0L
    }

    internal data class SiteBSelectionResult(
        val selectedVideo: SiteBStreamCandidate,
        val pairedAudio: SiteBStreamCandidate?,
        val needsAudioMerge: Boolean,
        val needsDownscaleToHeight: Int? = null,
        val allCandidates: List<SiteBStreamCandidate>
    )

    internal data class SiteBPageInspection(
        val title: String?,
        val thumbnailUrl: String?,
        val candidates: List<SiteBStreamCandidate>,
        val loginWallDetected: Boolean = false
    )

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        if (platformHint == PlatformType.SITE_B) return true
        val host = extractHost(url)
        return host.contains("site-b") || url.contains("site-b", ignoreCase = true)
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val normalized = normalizeHttpUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return UrlValidationResult(false, normalized, "Please enter a valid Site B media URL.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return UrlValidationResult(false, normalized, "Only http:// and https:// URLs are supported.")
        }
        if (uri.host.isNullOrBlank()) {
            return UrlValidationResult(false, normalized, "URL is missing a valid host.")
        }
        return UrlValidationResult(isValid = true, normalizedUrl = normalized)
    }

    override suspend fun fetchMetadata(url: String, subCategory: String): Result<ResolvedMediaMetadata> {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            return Result.failure(IllegalArgumentException(validation.errorMessage ?: "Invalid URL."))
        }

        val normalizedUrl = validation.normalizedUrl
        val isAudioOnly = subCategory.contains("Audio", ignoreCase = true)

        if (isDirectMediaAssetUrl(normalizedUrl)) {
            val mime = guessDirectMediaMime(normalizedUrl, isAudioOnly)
            val title = extractTitleFromUrl(normalizedUrl)
            return Result.success(
                ResolvedMediaMetadata(
                    title = title,
                    platform = platform,
                    subCategory = subCategory,
                    originalUrl = normalizedUrl,
                    mimeType = mime,
                    directStreamUrl = normalizedUrl
                )
            )
        }

        return metadataCache.runSingleFlight("siteb_meta::$normalizedUrl") {
            runCatching {
                val snapshot = queryExtractorInfoOrCached(normalizedUrl)
                if (snapshot != null && snapshot.formats.isNotEmpty()) {
                    val candidates = candidatesFromSnapshot(snapshot, normalizedUrl)
                    val formats = buildAvailableFormatOptions(candidates, isAudioOnly)
                    val best = if (isAudioOnly) {
                        pickBestAudioCandidate(candidates) ?: candidates.firstOrNull()
                    } else {
                        selectBestCandidateForResolution(candidates, VideoResolution.RES_4K)?.selectedVideo
                            ?: candidates.firstOrNull()
                    }
                    return@runCatching ResolvedMediaMetadata(
                        title = snapshot.title?.trim()?.takeIf { it.isNotBlank() } ?: "Site B Media",
                        platform = platform,
                        subCategory = subCategory,
                        originalUrl = normalizedUrl,
                        durationSeconds = snapshot.durationSeconds,
                        uploader = snapshot.uploader,
                        thumbnailUrl = snapshot.thumbnail,
                        availableFormats = formats,
                        directStreamUrl = best?.url ?: snapshot.directUrl,
                        mimeType = if (isAudioOnly) "audio/mpeg" else (best?.mimeType ?: "video/mp4")
                    )
                }

                val inspection = inspectHttpSourcesOrCached(normalizedUrl)
                if (inspection.loginWallDetected && inspection.candidates.isEmpty()) {
                    throw MediaDownloadException(
                        DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                        "This Site B link requires login or restricted access."
                    )
                }
                if (inspection.candidates.isEmpty()) {
                    throw MediaDownloadException(
                        DownloadFailureReason.EXTRACTION_FAILURE,
                        "No downloadable video or audio stream found at this Site B link."
                    )
                }
                val formats = buildAvailableFormatOptions(inspection.candidates, isAudioOnly)
                val best = if (isAudioOnly) {
                    pickBestAudioCandidate(inspection.candidates) ?: inspection.candidates.first()
                } else {
                    selectBestCandidateForResolution(inspection.candidates, VideoResolution.RES_4K)?.selectedVideo
                        ?: inspection.candidates.first()
                }
                ResolvedMediaMetadata(
                    title = inspection.title ?: "Site B Media",
                    platform = platform,
                    subCategory = subCategory,
                    originalUrl = normalizedUrl,
                    thumbnailUrl = inspection.thumbnailUrl,
                    availableFormats = formats,
                    directStreamUrl = best.url,
                    mimeType = if (isAudioOnly) "audio/mpeg" else best.mimeType
                )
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
    ): MediaDownloadResult = withContext(Dispatchers.IO) {
        val validation = validateUrl(url, subCategory)
        if (!validation.isValid) {
            throw MediaDownloadException(
                DownloadFailureReason.INVALID_URL,
                validation.errorMessage ?: "Invalid Site B URL."
            )
        }

        if (!workDir.exists()) {
            workDir.mkdirs()
        }
        StoragePreflight.ensureSufficientStorage(workDir)

        val normalizedUrl = validation.normalizedUrl
        val isAudioOnly = subCategory.contains("Audio", ignoreCase = true)

        // Direct media asset fast path (skip cold yt-dlp subprocess & probe)
        if (isDirectMediaAssetUrl(normalizedUrl)) {
            val mime = guessDirectMediaMime(normalizedUrl, isAudioOnly)
            val ext = httpHelper.extensionForMime(mime)
            val resolvedTitle = titleHint?.takeIf { it.isNotBlank() } ?: extractTitleFromUrl(normalizedUrl)
            val destFile = File(workDir, "${sanitizeTitle(resolvedTitle)}.$ext")
            val artifact = httpHelper.downloadToFile(
                mediaUrl = normalizedUrl,
                destFile = destFile,
                expectedTitle = resolvedTitle,
                fallbackMime = mime,
                onProgress = onProgress,
                isPaused = isPaused,
                enableSegmentedRange = true
            )
            if (isAudioOnly && !artifact.mimeType.startsWith("audio/")) {
                val paths = resolveFfmpegPaths()
                if (paths != null) {
                    val mp3Out = File(workDir, "${sanitizeTitle(resolvedTitle)}.mp3")
                    val (exit, _) = runFfmpeg(
                        taskId = taskId,
                        paths = paths,
                        args = listOf("-i", artifact.stagedFile.absolutePath, "-vn", "-c:a", "libmp3lame", "-q:a", "2", mp3Out.absolutePath)
                    )
                    if (exit == 0 && mp3Out.exists() && mp3Out.length() > 0L) {
                        runCatching { artifact.stagedFile.delete() }
                        return@withContext MediaDownloadResult(
                            artifacts = listOf(
                                DownloadedFileArtifact(
                                    stagedFile = mp3Out,
                                    title = resolvedTitle,
                                    mimeType = "audio/mpeg",
                                    ext = "mp3",
                                    fileSizeBytes = mp3Out.length()
                                )
                            )
                        )
                    }
                }
            }
            val verified = finalizeVerifiedArtifact(
                taskId = taskId,
                stagedFile = artifact.stagedFile,
                title = resolvedTitle,
                requestedResolution = resolution,
                isAudioOnly = artifact.mimeType.startsWith("audio/"),
                expectAudioTrack = false,
                workDir = workDir
            )
            return@withContext MediaDownloadResult(artifacts = listOf(verified))
        }

        // 1. Reuse recent single-flight snapshot or query yt-dlp once
        val extractorAttempt = queryExtractorInfoWithErrorOrCached(normalizedUrl)
        val snapshot = extractorAttempt.getOrNull()
        var lastExtractorError: Throwable? = extractorAttempt.exceptionOrNull()
        if (snapshot != null && (snapshot.formats.isNotEmpty() || !snapshot.directUrl.isNullOrBlank())) {
            val ytResult = runCatching {
                downloadViaExtractorGateway(
                    taskId = taskId,
                    url = normalizedUrl,
                    snapshot = snapshot,
                    isAudioOnly = isAudioOnly,
                    resolution = resolution,
                    titleHint = titleHint ?: snapshot.title,
                    workDir = workDir,
                    onProgress = onProgress
                )
            }
            if (ytResult.isSuccess) {
                return@withContext ytResult.getOrThrow()
            }
            val err = ytResult.exceptionOrNull()
            if (err is CancellationException) throw err
            if (err is MediaDownloadException && isFatalNonFallbackError(err)) {
                throw err
            }
            lastExtractorError = err
            extractionCache.remove(normalizedUrl)
            cleanWorkDir(workDir)
        }

        // 2. HTTP / HTML / JSON / HLS / DASH multi-quality inspector & fast parallel/segmented downloader
        val inspectionResult = runCatching { inspectHttpSourcesOrCached(normalizedUrl) }
        val inspection = inspectionResult.getOrNull()
        if (inspection != null && inspection.loginWallDetected && inspection.candidates.isEmpty()) {
            throw MediaDownloadException(
                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                "Site B requires sign-in or access is restricted for this media."
            )
        }
        if (inspection == null || inspection.candidates.isEmpty()) {
            // Final attempt: let ytDlpEngine run a direct generic download in case getInfo(--no-check-formats) failed transiently
            if (snapshot == null) {
                cleanWorkDir(workDir)
                val directYtFallback = runCatching {
                    ytDlpEngine.download(
                        taskId = taskId,
                        url = normalizedUrl,
                        platform = platform,
                        subCategory = subCategory,
                        resolution = resolution,
                        titleHint = titleHint,
                        workDir = workDir,
                        extraOptions = listOf(
                            "--user-agent" to HttpMediaHelper.MOBILE_USER_AGENT,
                            "--concurrent-fragments" to "4"
                        ),
                        onProgress = onProgress
                    )
                }
                if (directYtFallback.isSuccess) {
                    return@withContext directYtFallback.getOrThrow()
                }
            }
            val httpErr = inspectionResult.exceptionOrNull()
            if (httpErr is CancellationException) throw httpErr
            if (httpErr is MediaDownloadException) throw httpErr
            val causeErr = lastExtractorError ?: httpErr
            throw MediaDownloadException(
                DownloadFailureReason.EXTRACTION_FAILURE,
                causeErr?.message?.takeIf { it.isNotBlank() && !it.contains("unavailable", ignoreCase = true) }
                    ?: "No downloadable video or audio stream found at this Site B link.",
                causeErr
            )
        }

        val resolvedTitle = titleHint?.takeIf { it.isNotBlank() } ?: inspection.title ?: "Site B Media"

        if (isAudioOnly) {
            return@withContext downloadAudioFromCandidates(
                taskId = taskId,
                candidates = inspection.candidates,
                title = resolvedTitle,
                workDir = workDir,
                onProgress = onProgress,
                isPaused = isPaused
            )
        }

        val selection = selectBestCandidateForResolution(inspection.candidates, resolution)
            ?: throw MediaDownloadException(
                DownloadFailureReason.UNSUPPORTED_FORMAT,
                "No playable video stream was found in this Site B source."
            )

        downloadSelectedHttpCandidate(
            taskId = taskId,
            selection = selection,
            requestedResolution = resolution,
            title = resolvedTitle,
            workDir = workDir,
            onProgress = onProgress,
            isPaused = isPaused
        )
    }

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
        activeFfmpegProcesses.remove(taskId)?.let { proc ->
            runCatching { proc.destroy() }
            runCatching { proc.destroyForcibly() }
        }
    }

    private suspend fun queryExtractorInfoOrCached(url: String): VideoInfoSnapshot? {
        return queryExtractorInfoWithErrorOrCached(url).getOrNull()
    }

    private fun queryExtractorInfoWithErrorOrCached(url: String): Result<VideoInfoSnapshot?> {
        val cached = extractionCache[url]
        val now = System.currentTimeMillis()
        if (cached?.snapshot != null && now - cached.cachedAtMs <= EXTRACTION_CACHE_TTL_MS) {
            return Result.success(cached.snapshot)
        }
        val freshResult = runCatching { queryExtractorInfoThrowing(url) }
        val fresh = freshResult.getOrNull()
        if (fresh != null) {
            extractionCache[url] = CachedSiteBExtraction(
                snapshot = fresh,
                inspection = cached?.inspection,
                cachedAtMs = now
            )
        }
        return freshResult
    }

    private suspend fun inspectHttpSourcesOrCached(url: String): SiteBPageInspection {
        val cached = extractionCache[url]
        val now = System.currentTimeMillis()
        if (cached?.inspection != null &&
            cached.inspection.candidates.isNotEmpty() &&
            now - cached.cachedAtMs <= EXTRACTION_CACHE_TTL_MS
        ) {
            return cached.inspection
        }
        val fresh = inspectHttpSources(url)
        if (fresh.candidates.isNotEmpty()) {
            extractionCache[url] = CachedSiteBExtraction(
                snapshot = cached?.snapshot,
                inspection = fresh,
                cachedAtMs = now
            )
        }
        return fresh
    }

    private fun queryExtractorInfoThrowing(url: String): VideoInfoSnapshot {
        extractorGateway.ensureInitialized(context)
        return extractorGateway.getInfo(
            url = url,
            options = listOf(
                "--no-playlist" to null,
                "--no-warnings" to null,
                "--no-check-formats" to null,
                "--socket-timeout" to "15",
                "--user-agent" to HttpMediaHelper.MOBILE_USER_AGENT
            )
        )
    }

    private suspend fun downloadViaExtractorGateway(
        taskId: String,
        url: String,
        snapshot: VideoInfoSnapshot,
        isAudioOnly: Boolean,
        resolution: VideoResolution,
        titleHint: String?,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): MediaDownloadResult {
        cleanWorkDir(workDir)
        val candidates = candidatesFromSnapshot(snapshot, url)
        val selection = if (!isAudioOnly) {
            selectBestCandidateForResolution(candidates, resolution)
        } else {
            null
        }
        val selectedHeaders = selection?.selectedVideo?.headers
            ?: candidates.firstOrNull { it.headers.isNotEmpty() }?.headers
            ?: emptyMap()

        val safeTitle = sanitizeTitle(titleHint ?: snapshot.title ?: "Site_B_Media")
        val outputTemplate = File(workDir, "${safeTitle}_%(id)s.%(ext)s").absolutePath

        fun buildOptions(forceNativeAudioFallback: Boolean, forceMkvMergeFallback: Boolean): List<Pair<String, String?>> = buildList {
            add("--no-playlist" to null)
            add("--no-mtime" to null)
            add("--continue" to null)
            add("--restrict-filenames" to null)
            add("--newline" to null)
            add("--retries" to "3")
            add("--fragment-retries" to "3")
            add("--socket-timeout" to "15")
            val ua = selectedHeaders.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                ?.takeIf { it.isNotBlank() }
                ?: HttpMediaHelper.MOBILE_USER_AGENT
            add("--user-agent" to ua)
            selectedHeaders.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true) && v.isNotBlank()) {
                    add("--add-header" to "$k:$v")
                }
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
            } else {
                add("-f" to buildYtDlpFormatSelector(resolution, selection))
                add("--merge-output-format" to if (forceMkvMergeFallback) "mkv" else "mp4")
                add("--concurrent-fragments" to "4")
            }
        }

        var attempt = 0
        val maxAttempts = 2
        var useNativeAudioFallback = false
        var useMkvMergeFallback = false
        var lastKnownTotalBytes = 0L
        var lastEmitMs = 0L

        while (true) {
            attempt++
            try {
                StoragePreflight.ensureSufficientStorage(workDir)
                val options = buildOptions(useNativeAudioFallback, useMkvMergeFallback)
                val exitCode = extractorGateway.executeDownload(
                    url = url,
                    processId = taskId,
                    options = options
                ) { progressPercent, etaSeconds, line ->
                    val parsed = ytDlpEngine.parseProgressLine(
                        progressPercent = progressPercent,
                        etaSeconds = etaSeconds,
                        line = line,
                        fallbackTotalBytes = lastKnownTotalBytes
                    )
                    if (parsed.totalBytes > 0L) {
                        lastKnownTotalBytes = parsed.totalBytes
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 180L || progressPercent >= 99f) {
                        lastEmitMs = now
                        runBlocking { onProgress(parsed) }
                    }
                }

                if (exitCode != 0) {
                    throw IllegalStateException("Site B extractor exited with code $exitCode.")
                }

                var stagedFiles = collectValidMediaFiles(workDir, isAudioOnly = isAudioOnly)
                if (stagedFiles.isEmpty()) {
                    if (isAudioOnly && !useNativeAudioFallback) {
                        useNativeAudioFallback = true
                        cleanWorkDir(workDir)
                        continue
                    }
                    throw MediaDownloadException(
                        DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                        "Site B extractor finished without producing a valid media file."
                    )
                }

                if (!isAudioOnly) {
                    stagedFiles = stagedFiles.map { file ->
                        val ext = file.extension.lowercase()
                        if (ext != "mp4" && ext != "mov" && ext != "m4v") {
                            remuxToSyncedMp4(taskId, file) ?: file
                        } else {
                            file
                        }
                    }
                }

                val artifacts = stagedFiles.map { file ->
                    finalizeVerifiedArtifact(
                        taskId = taskId,
                        stagedFile = file,
                        title = titleHint?.takeIf { it.isNotBlank() }
                            ?: snapshot.title?.takeIf { it.isNotBlank() }
                            ?: "Site B Media",
                        requestedResolution = resolution,
                        isAudioOnly = isAudioOnly,
                        expectAudioTrack = selection?.needsAudioMerge == true,
                        workDir = workDir
                    )
                }
                return MediaDownloadResult(artifacts = artifacts)
            } catch (e: CancellationException) {
                extractorGateway.destroyProcess(taskId)
                throw e
            } catch (e: Exception) {
                if (isAudioOnly && !useNativeAudioFallback && isAudioOrMergeError(e)) {
                    useNativeAudioFallback = true
                    cleanWorkDir(workDir)
                    continue
                }
                if (!isAudioOnly && !useMkvMergeFallback && isAudioOrMergeError(e)) {
                    useMkvMergeFallback = true
                    cleanWorkDir(workDir)
                    continue
                }
                if (attempt < maxAttempts && isTransientNetworkError(e)) {
                    delay(800L * attempt)
                    continue
                }
                throw e
            }
        }
    }

    private suspend fun downloadSelectedHttpCandidate(
        taskId: String,
        selection: SiteBSelectionResult,
        requestedResolution: VideoResolution,
        title: String,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult {
        val chosen = selection.selectedVideo
        val safeBase = sanitizeTitle(title)
        val mergedFile = File(workDir, "${safeBase}_merged.mp4")

        var mergedExternalAudio = false
        val stagedVideoFile: File = when {
            chosen.sourceKind == StreamSourceKind.HLS_VARIANT ||
                chosen.url.lowercase().substringBefore("?").endsWith(".m3u8") -> {
                downloadHlsOrDashWithFfmpeg(
                    taskId = taskId,
                    videoUrl = chosen.url,
                    audioUrl = chosen.pairedAudioUrl ?: selection.pairedAudio?.url,
                    outputFile = mergedFile,
                    headers = chosen.headers,
                    onProgress = onProgress
                )
            }

            chosen.sourceKind == StreamSourceKind.DASH_REPRESENTATION ||
                chosen.url.lowercase().substringBefore("?").endsWith(".mpd") -> {
                val baseAudioUrl = chosen.pairedAudioUrl ?: selection.pairedAudio?.url
                if (!baseAudioUrl.isNullOrBlank() &&
                    !chosen.url.lowercase().substringBefore("?").endsWith(".mpd")
                ) {
                    mergedExternalAudio = true
                    downloadSeparateVideoAndAudioAndMerge(
                        taskId = taskId,
                        videoUrl = chosen.url,
                        videoMime = chosen.mimeType,
                        audioUrl = baseAudioUrl,
                        audioMime = chosen.pairedAudioMime ?: selection.pairedAudio?.mimeType ?: "audio/mp4",
                        headers = chosen.headers,
                        outputFile = mergedFile,
                        workDir = workDir,
                        onProgress = onProgress,
                        isPaused = isPaused
                    )
                } else {
                    downloadHlsOrDashWithFfmpeg(
                        taskId = taskId,
                        videoUrl = chosen.url,
                        audioUrl = null,
                        outputFile = mergedFile,
                        headers = chosen.headers,
                        onProgress = onProgress
                    )
                }
            }

            selection.needsAudioMerge && selection.pairedAudio != null -> {
                mergedExternalAudio = true
                downloadSeparateVideoAndAudioAndMerge(
                    taskId = taskId,
                    videoUrl = chosen.url,
                    videoMime = chosen.mimeType,
                    audioUrl = selection.pairedAudio.url,
                    audioMime = selection.pairedAudio.mimeType,
                    headers = chosen.headers,
                    outputFile = mergedFile,
                    workDir = workDir,
                    onProgress = onProgress,
                    isPaused = isPaused
                )
            }

            else -> {
                val ext = httpHelper.extensionForMime(chosen.mimeType)
                val directDest = File(workDir, "${safeBase}_raw.$ext")
                val artifact = httpHelper.downloadToFile(
                    mediaUrl = chosen.url,
                    destFile = directDest,
                    expectedTitle = title,
                    fallbackMime = chosen.mimeType,
                    extraHeaders = chosen.headers,
                    onProgress = onProgress,
                    isPaused = isPaused,
                    enableSegmentedRange = true
                )
                // If progressive stream turned out silent and page also offered an audio track, merge it cleanly
                val initialProbe = probeVideoWithFallback(artifact.stagedFile, checkAudio = selection.pairedAudio != null)
                val fallbackAudio = selection.pairedAudio
                if (initialProbe.hasVideo && initialProbe.hasAudio == false && fallbackAudio != null) {
                    val audioExt = httpHelper.extensionForMime(fallbackAudio.mimeType)
                    val audioDest = File(workDir, "${safeBase}_audio.$audioExt")
                    val audioArt = httpHelper.downloadToFile(
                        mediaUrl = fallbackAudio.url,
                        destFile = audioDest,
                        expectedTitle = title,
                        fallbackMime = fallbackAudio.mimeType,
                        extraHeaders = fallbackAudio.headers,
                        onProgress = { },
                        isPaused = isPaused,
                        enableSegmentedRange = true
                    )
                    val ok = mergeVideoAndAudioFiles(taskId, artifact.stagedFile, audioArt.stagedFile, mergedFile)
                    runCatching { audioArt.stagedFile.delete() }
                    if (ok && mergedFile.exists() && mergedFile.length() > 0L) {
                        runCatching { artifact.stagedFile.delete() }
                        mergedExternalAudio = true
                        mergedFile
                    } else {
                        artifact.stagedFile
                    }
                } else {
                    artifact.stagedFile
                }
            }
        }

        val verified = finalizeVerifiedArtifact(
            taskId = taskId,
            stagedFile = stagedVideoFile,
            title = title,
            requestedResolution = requestedResolution,
            isAudioOnly = false,
            expectAudioTrack = selection.needsAudioMerge || mergedExternalAudio,
            workDir = workDir,
            forcedSourceNote = if (selection.needsDownscaleToHeight != null) {
                "Source only offered higher resolutions; saved at ${requestedResolution.label}."
            } else {
                null
            }
        )
        return MediaDownloadResult(artifacts = listOf(verified))
    }

    private suspend fun downloadSeparateVideoAndAudioAndMerge(
        taskId: String,
        videoUrl: String,
        videoMime: String,
        audioUrl: String,
        audioMime: String,
        headers: Map<String, String>,
        outputFile: File,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): File {
        val vExt = httpHelper.extensionForMime(videoMime)
        val aExt = httpHelper.extensionForMime(audioMime)
        val videoFile = File(workDir, "video_stream.$vExt")
        val audioFile = File(workDir, "audio_stream.$aExt")

        val (videoArt, audioArt) = coroutineScope {
            val videoDeferred = async {
                httpHelper.downloadToFile(
                    mediaUrl = videoUrl,
                    destFile = videoFile,
                    expectedTitle = outputFile.nameWithoutExtension,
                    fallbackMime = videoMime,
                    extraHeaders = headers,
                    onProgress = { upd ->
                        onProgress(upd.copy(progress = (upd.progress * 0.65f).coerceIn(0f, 0.65f)))
                    },
                    isPaused = isPaused,
                    enableSegmentedRange = true
                )
            }
            val audioDeferred = async {
                httpHelper.downloadToFile(
                    mediaUrl = audioUrl,
                    destFile = audioFile,
                    expectedTitle = outputFile.nameWithoutExtension,
                    fallbackMime = audioMime,
                    extraHeaders = headers,
                    onProgress = {},
                    isPaused = isPaused,
                    enableSegmentedRange = true
                )
            }
            videoDeferred.await() to audioDeferred.await()
        }

        onProgress(
            DownloadProgressUpdate(
                progress = 0.86f,
                downloadedBytes = videoArt.fileSizeBytes + audioArt.fileSizeBytes,
                totalBytes = videoArt.fileSizeBytes + audioArt.fileSizeBytes,
                speedKbps = 0L,
                etaSeconds = 0,
                statusLine = "Merging video & audio streams..."
            )
        )

        val merged = mergeVideoAndAudioFiles(taskId, videoArt.stagedFile, audioArt.stagedFile, outputFile)
        runCatching { videoArt.stagedFile.delete() }
        runCatching { audioArt.stagedFile.delete() }

        if (!merged || !outputFile.exists() || outputFile.length() <= 0L) {
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "Failed to merge Site B high-resolution video and audio tracks cleanly."
            )
        }
        return outputFile
    }

    private suspend fun downloadHlsOrDashWithFfmpeg(
        taskId: String,
        videoUrl: String,
        audioUrl: String?,
        outputFile: File,
        headers: Map<String, String>,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): File {
        val paths = resolveFfmpegPaths() ?: throw MediaDownloadException(
            DownloadFailureReason.UNSUPPORTED_FORMAT,
            "FFmpeg stream processor is unavailable for adaptive Site B stream."
        )
        onProgress(
            DownloadProgressUpdate(
                progress = 0.25f,
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedKbps = 0L,
                etaSeconds = 0,
                statusLine = "Downloading & muxing adaptive stream..."
            )
        )

        val headerArg = buildString {
            if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                append("User-Agent: ").append(HttpMediaHelper.MOBILE_USER_AGENT).append("\r\n")
            }
            headers.forEach { (k, v) ->
                if (v.isNotBlank()) {
                    append(k).append(": ").append(v).append("\r\n")
                }
            }
        }.takeIf { it.isNotBlank() }

        val copyArgs = buildList {
            if (headerArg != null) {
                add("-headers")
                add(headerArg)
            }
            add("-i")
            add(videoUrl)
            if (!audioUrl.isNullOrBlank()) {
                if (headerArg != null) {
                    add("-headers")
                    add(headerArg)
                }
                add("-i")
                add(audioUrl)
                add("-map")
                add("0:v:0")
                add("-map")
                add("1:a:0")
                add("-c:v")
                add("copy")
                add("-c:a")
                add("aac")
                add("-b:a")
                add("192k")
                add("-af")
                add("aresample=async=1")
                add("-shortest")
            } else {
                add("-c")
                add("copy")
                add("-bsf:a")
                add("aac_adtstoasc")
            }
            add("-movflags")
            add("+faststart")
            add(outputFile.absolutePath)
        }

        var (exit, _) = runFfmpeg(taskId, paths, copyArgs)
        if (exit != 0 || !outputFile.exists() || outputFile.length() <= 0L) {
            runCatching { outputFile.delete() }
            val fallbackArgs = buildList {
                if (headerArg != null) {
                    add("-headers")
                    add(headerArg)
                }
                add("-i")
                add(videoUrl)
                if (!audioUrl.isNullOrBlank()) {
                    if (headerArg != null) {
                        add("-headers")
                        add(headerArg)
                    }
                    add("-i")
                    add(audioUrl)
                    add("-map")
                    add("0:v:0")
                    add("-map")
                    add("1:a:0")
                } else {
                    add("-map")
                    add("0:v:0")
                    add("-map")
                    add("0:a?")
                }
                add("-c:v")
                add("libx264")
                add("-preset")
                add("veryfast")
                add("-crf")
                add("20")
                add("-pix_fmt")
                add("yuv420p")
                add("-c:a")
                add("aac")
                add("-b:a")
                add("192k")
                add("-af")
                add("aresample=async=1")
                add("-shortest")
                add("-movflags")
                add("+faststart")
                add(outputFile.absolutePath)
            }
            val retry = runFfmpeg(taskId, paths, fallbackArgs)
            exit = retry.first
        }

        if (exit != 0 || !outputFile.exists() || outputFile.length() <= 0L) {
            throw MediaDownloadException(
                DownloadFailureReason.EXTRACTION_FAILURE,
                "Adaptive stream muxing failed (exit code $exit)."
            )
        }
        return outputFile
    }

    private suspend fun downloadAudioFromCandidates(
        taskId: String,
        candidates: List<SiteBStreamCandidate>,
        title: String,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult {
        val audioCandidate = pickBestAudioCandidate(candidates)
        if (audioCandidate != null && !isManifestUrl(audioCandidate.url)) {
            val ext = httpHelper.extensionForMime(audioCandidate.mimeType)
            val dest = File(workDir, "${sanitizeTitle(title)}.$ext")
            val artifact = httpHelper.downloadToFile(
                mediaUrl = audioCandidate.url,
                destFile = dest,
                expectedTitle = title,
                fallbackMime = audioCandidate.mimeType,
                extraHeaders = audioCandidate.headers,
                onProgress = onProgress,
                isPaused = isPaused
            )
            return MediaDownloadResult(artifacts = listOf(artifact))
        }

        // Fall back to audio track or best video stream; handle adaptive .m3u8/.mpd directly via FFmpeg
        val sourceCandidate = audioCandidate
            ?: selectBestCandidateForResolution(candidates, VideoResolution.RES_720P)?.selectedVideo
            ?: candidates.first()

        val paths = resolveFfmpegPaths() ?: throw MediaDownloadException(
            DownloadFailureReason.UNSUPPORTED_FORMAT,
            "FFmpeg audio extractor is unavailable."
        )

        val ffmpegInputUrl: String
        val inputHeaders: Map<String, String>
        var tempDownloadedFile: File? = null

        if (isManifestUrl(sourceCandidate.url) ||
            sourceCandidate.sourceKind == StreamSourceKind.HLS_VARIANT ||
            sourceCandidate.sourceKind == StreamSourceKind.DASH_REPRESENTATION
        ) {
            onProgress(
                DownloadProgressUpdate(
                    progress = 0.25f,
                    downloadedBytes = 0L,
                    totalBytes = 0L,
                    speedKbps = 0L,
                    etaSeconds = 0,
                    statusLine = "Extracting audio from adaptive stream...",
                    phase = DownloadPhase.DOWNLOADING_AUDIO
                )
            )
            ffmpegInputUrl = sourceCandidate.url
            inputHeaders = sourceCandidate.headers
        } else {
            val rawExt = httpHelper.extensionForMime(sourceCandidate.mimeType)
            val rawDest = File(workDir, "audio_extract_src.$rawExt")
            val downloaded = httpHelper.downloadToFile(
                mediaUrl = sourceCandidate.url,
                destFile = rawDest,
                expectedTitle = title,
                fallbackMime = sourceCandidate.mimeType,
                extraHeaders = sourceCandidate.headers,
                onProgress = { upd -> onProgress(upd.copy(progress = (upd.progress * 0.75f).coerceIn(0f, 0.75f))) },
                isPaused = isPaused
            )
            tempDownloadedFile = downloaded.stagedFile
            ffmpegInputUrl = downloaded.stagedFile.absolutePath
            inputHeaders = emptyMap()
        }

        val headerArg = if (tempDownloadedFile == null) {
            buildString {
                if (inputHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                    append("User-Agent: ").append(HttpMediaHelper.MOBILE_USER_AGENT).append("\r\n")
                }
                inputHeaders.forEach { (k, v) ->
                    if (v.isNotBlank()) append(k).append(": ").append(v).append("\r\n")
                }
            }
        } else {
            null
        }

        val mp3Out = File(workDir, "${sanitizeTitle(title)}.mp3")
        val mp3Args = buildList {
            if (!headerArg.isNullOrBlank()) {
                add("-headers")
                add(headerArg)
            }
            add("-i")
            add(ffmpegInputUrl)
            add("-vn")
            add("-c:a")
            add("libmp3lame")
            add("-q:a")
            add("2")
            add(mp3Out.absolutePath)
        }
        val (mp3Exit, _) = runFfmpeg(taskId, paths, mp3Args)
        if (mp3Exit == 0 && mp3Out.exists() && mp3Out.length() > 0L) {
            tempDownloadedFile?.let { runCatching { it.delete() } }
            MediaIntegrityValidator.validateStagedMedia(mp3Out, "audio/mpeg", expectAudioOnly = true)
            return MediaDownloadResult(
                artifacts = listOf(
                    DownloadedFileArtifact(
                        stagedFile = mp3Out,
                        title = title,
                        mimeType = "audio/mpeg",
                        ext = "mp3",
                        fileSizeBytes = mp3Out.length()
                    )
                )
            )
        }
        runCatching { mp3Out.delete() }
        val m4aOut = File(workDir, "${sanitizeTitle(title)}.m4a")
        val m4aArgs = buildList {
            if (!headerArg.isNullOrBlank()) {
                add("-headers")
                add(headerArg)
            }
            add("-i")
            add(ffmpegInputUrl)
            add("-vn")
            add("-c:a")
            add("aac")
            add("-b:a")
            add("192k")
            add(m4aOut.absolutePath)
        }
        val (m4aExit, _) = runFfmpeg(taskId, paths, m4aArgs)
        tempDownloadedFile?.let { runCatching { it.delete() } }
        if (m4aExit == 0 && m4aOut.exists() && m4aOut.length() > 0L) {
            MediaIntegrityValidator.validateStagedMedia(m4aOut, "audio/mp4", expectAudioOnly = true)
            return MediaDownloadResult(
                artifacts = listOf(
                    DownloadedFileArtifact(
                        stagedFile = m4aOut,
                        title = title,
                        mimeType = "audio/mp4",
                        ext = "m4a",
                        fileSizeBytes = m4aOut.length()
                    )
                )
            )
        }
        throw MediaDownloadException(
            DownloadFailureReason.UNSUPPORTED_FORMAT,
            "Audio extraction failed for this Site B media."
        )
    }

    private fun isManifestUrl(url: String): Boolean {
        val clean = url.lowercase().substringBefore("?").substringBefore("#")
        return clean.endsWith(".m3u8") || clean.endsWith(".mpd")
    }

    /**
     * Verifies staged media dimensions and audio sync, enforces Non-Pro upper resolution caps
     * (by downscaling if a source only supplied 1080p/4K), and populates accurate dimensions
     * and honest resolution notes.
     */
    private suspend fun finalizeVerifiedArtifact(
        taskId: String,
        stagedFile: File,
        title: String,
        requestedResolution: VideoResolution,
        isAudioOnly: Boolean,
        expectAudioTrack: Boolean,
        workDir: File,
        forcedSourceNote: String? = null
    ): DownloadedFileArtifact {
        var currentFile = stagedFile
        var ext = currentFile.extension.lowercase().ifBlank { if (isAudioOnly) "mp3" else "mp4" }
        var mime = guessMimeForExt(ext)

        MediaIntegrityValidator.validateStagedMedia(
            file = currentFile,
            expectedMime = mime,
            expectAudioOnly = isAudioOnly
        )

        if (isAudioOnly) {
            return DownloadedFileArtifact(
                stagedFile = currentFile,
                title = title,
                mimeType = mime,
                ext = ext,
                fileSizeBytes = currentFile.length()
            )
        }

        var probe = probeVideoWithFallback(currentFile, checkAudio = expectAudioTrack)
        val maxShortSide = maxShortSideFor(requestedResolution)
        val targetCapHeight = targetHeightFor(requestedResolution)
        var wasCappedDown = false

        // Enforce Non-Pro / requested resolution ceiling if source only supplied higher quality
        if (maxShortSide < Int.MAX_VALUE && probe.shortSide > maxShortSide && probe.width > 0 && probe.height > 0) {
            val downscaled = File(workDir, "${currentFile.nameWithoutExtension}_${targetCapHeight}p.mp4")
            if (downscaleVideoToMaxShortSide(taskId, currentFile, downscaled, probe.width, probe.height, targetCapHeight)) {
                runCatching { currentFile.delete() }
                currentFile = downscaled
                ext = "mp4"
                mime = "video/mp4"
                wasCappedDown = true
                probe = probeVideoWithFallback(currentFile, checkAudio = expectAudioTrack)
            }
        }

        // Repair A/V sync drift if merged output shows noticeable desync
        if (probe.avSyncDeltaMs != null && probe.avSyncDeltaMs > 1500L && probe.hasAudio == true) {
            val synced = remuxToSyncedMp4(taskId, currentFile)
            if (synced != null && synced.exists() && synced.length() > 0L) {
                currentFile = synced
                ext = "mp4"
                mime = "video/mp4"
                probe = probeVideoWithFallback(currentFile, checkAudio = expectAudioTrack)
            }
        }

        if (expectAudioTrack && probe.hasVideo && probe.hasAudio == false) {
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "Video/audio merge produced a silent video without an audio track."
            )
        }

        MediaIntegrityValidator.validateStagedMedia(
            file = currentFile,
            expectedMime = mime,
            expectAudioOnly = false
        )

        val actualRes = if (probe.width > 0 && probe.height > 0) {
            MediaDimensionProbe.classifyResolution(probe.width, probe.height)
        } else {
            null
        }
        val dimLabel = MediaDimensionProbe.formatDimensionLabel(probe.width, probe.height)
        val note = when {
            wasCappedDown && dimLabel.isNotBlank() ->
                "Source only offered higher resolution; saved at ${requestedResolution.label} ($dimLabel)."
            probe.shortSide in 1350..1999 && dimLabel.isNotBlank() ->
                if (requestedResolution == VideoResolution.RES_4K) {
                    "4K Ultra HD was unavailable; saved highest available 1440p QHD ($dimLabel)."
                } else {
                    "Saved 1440p QHD ($dimLabel)."
                }
            actualRes != null && actualRes.ordinal < requestedResolution.ordinal && dimLabel.isNotBlank() ->
                "${requestedResolution.label} was unavailable; saved actual ${actualRes.label} ($dimLabel)."
            else -> forcedSourceNote
        }

        return DownloadedFileArtifact(
            stagedFile = currentFile,
            title = title,
            mimeType = mime,
            ext = ext,
            fileSizeBytes = currentFile.length(),
            durationSeconds = (probe.durationMs / 1000L).toInt().coerceAtLeast(0),
            actualWidth = probe.width,
            actualHeight = probe.height,
            hasAudioTrack = probe.hasAudio,
            resolutionNote = note
        )
    }

    private fun probeVideoWithFallback(file: File, checkAudio: Boolean = false): ProbedVideoMetrics {
        val primary = mediaProbe(file)
        if (primary.width > 0 && primary.height > 0 && (!checkAudio || primary.hasAudio == true)) {
            return primary
        }
        val paths = resolveFfmpegPaths() ?: return primary
        if (!paths.ffprobeBin.exists()) return primary
        val detailed = runCatching {
            val pb = ProcessBuilder(
                paths.ffprobeBin.absolutePath,
                "-v", "quiet",
                "-print_format", "json",
                "-show_format",
                "-show_streams",
                file.absolutePath
            )
            applyFfmpegEnvironment(pb.environment(), paths)
            val proc = pb.start()
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            if (proc.waitFor(15, TimeUnit.SECONDS) && proc.exitValue() == 0 && stdout.isNotBlank()) {
                VideoConversionPlanner.parseFfprobeJson(stdout)
            } else {
                null
            }
        }.getOrNull() ?: return primary

        val syncDelta = if (detailed.videoDurationMs > 0L && detailed.audioDurationMs > 0L) {
            kotlin.math.abs(detailed.videoDurationMs - detailed.audioDurationMs)
        } else {
            primary.avSyncDeltaMs
        }
        return ProbedVideoMetrics(
            width = if (detailed.width > 0) detailed.width else primary.width,
            height = if (detailed.height > 0) detailed.height else primary.height,
            hasVideo = detailed.width > 0 && detailed.height > 0,
            hasAudio = detailed.audioCodec.isNotBlank() && detailed.audioCodec != "none",
            videoCodec = detailed.videoCodec,
            audioCodec = detailed.audioCodec,
            durationMs = if (detailed.durationMs > 0L) detailed.durationMs else primary.durationMs,
            avSyncDeltaMs = syncDelta
        )
    }

    private suspend fun mergeVideoAndAudioFiles(
        taskId: String,
        videoFile: File,
        audioFile: File,
        outputFile: File
    ): Boolean {
        val paths = resolveFfmpegPaths() ?: return false
        val copyArgs = listOf(
            "-i", videoFile.absolutePath,
            "-i", audioFile.absolutePath,
            "-map", "0:v:0",
            "-map", "1:a:0",
            "-c:v", "copy",
            "-c:a", "aac",
            "-b:a", "192k",
            "-af", "aresample=async=1",
            "-shortest",
            "-movflags", "+faststart",
            outputFile.absolutePath
        )
        val (copyExit, _) = runFfmpeg(taskId, paths, copyArgs)
        if (copyExit == 0 && outputFile.exists() && outputFile.length() > 0L) {
            return true
        }
        runCatching { outputFile.delete() }

        val transcodeArgs = listOf(
            "-i", videoFile.absolutePath,
            "-i", audioFile.absolutePath,
            "-map", "0:v:0",
            "-map", "1:a:0",
            "-c:v", "libx264",
            "-preset", "veryfast",
            "-crf", "20",
            "-pix_fmt", "yuv420p",
            "-c:a", "aac",
            "-b:a", "192k",
            "-af", "aresample=async=1",
            "-shortest",
            "-movflags", "+faststart",
            outputFile.absolutePath
        )
        val (txExit, _) = runFfmpeg(taskId, paths, transcodeArgs)
        return txExit == 0 && outputFile.exists() && outputFile.length() > 0L
    }

    private suspend fun downscaleVideoToMaxShortSide(
        taskId: String,
        sourceFile: File,
        outputFile: File,
        srcWidth: Int,
        srcHeight: Int,
        targetShortSide: Int
    ): Boolean {
        val paths = resolveFfmpegPaths() ?: return false
        val (targetW, targetH) = computeAspectPreservingDimensions(srcWidth, srcHeight, targetShortSide)
        val args = listOf(
            "-i", sourceFile.absolutePath,
            "-map", "0:v:0",
            "-map", "0:a?",
            "-vf", "scale=${targetW}:${targetH}:flags=lanczos",
            "-c:v", "libx264",
            "-preset", "veryfast",
            "-crf", "20",
            "-pix_fmt", "yuv420p",
            "-c:a", "aac",
            "-b:a", "192k",
            "-af", "aresample=async=1",
            "-movflags", "+faststart",
            outputFile.absolutePath
        )
        val (exit, _) = runFfmpeg(taskId, paths, args)
        return exit == 0 && outputFile.exists() && outputFile.length() > 0L
    }

    private suspend fun remuxToSyncedMp4(taskId: String, sourceFile: File): File? {
        val paths = resolveFfmpegPaths() ?: return null
        val target = File(sourceFile.parentFile, "${sourceFile.nameWithoutExtension}_synced.mp4")
        val copyArgs = listOf(
            "-i", sourceFile.absolutePath,
            "-map", "0:v:0",
            "-map", "0:a?",
            "-c:v", "copy",
            "-c:a", "aac",
            "-b:a", "192k",
            "-af", "aresample=async=1",
            "-movflags", "+faststart",
            target.absolutePath
        )
        val (exit, _) = runFfmpeg(taskId, paths, copyArgs)
        if (exit == 0 && target.exists() && target.length() > 0L) {
            runCatching { sourceFile.delete() }
            return target
        }
        runCatching { target.delete() }
        return null
    }

    private suspend fun runFfmpeg(
        taskId: String,
        paths: VideoToMp4Engine.FfmpegPaths,
        args: List<String>
    ): Pair<Int, List<String>> {
        val cmd = listOf(paths.ffmpegBin.absolutePath, "-y") + args
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        applyFfmpegEnvironment(pb.environment(), paths)

        val process = pb.start()
        activeFfmpegProcesses[taskId] = process
        val tail = ArrayDeque<String>(24)
        return try {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (coroutineContext.isActive) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) {
                        if (tail.size >= 20) tail.removeFirst()
                        tail.addLast(line.trim().take(200))
                    }
                }
            }
            if (!coroutineContext.isActive) {
                process.destroyForcibly()
                throw CancellationException("Download cancelled")
            }
            process.waitFor() to tail.toList()
        } finally {
            activeFfmpegProcesses.remove(taskId)
        }
    }

    private fun resolveFfmpegPaths(): VideoToMp4Engine.FfmpegPaths? {
        customFfmpegResolver?.let { return it() }
        return runCatching {
            val appContext = context.applicationContext
            val packagesRoot = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
            val pythonDir = File(packagesRoot, "python")
            val ffmpegDir = File(packagesRoot, "ffmpeg")

            if (pythonDir.exists() && !hasAllFiles(pythonDir, VideoToMp4Engine.PYTHON_SHARED_DEP_PATHS)) {
                runCatching { pythonDir.deleteRecursively() }
            }
            if (ffmpegDir.exists() && !hasAllFiles(ffmpegDir, VideoToMp4Engine.FFMPEG_SHARED_DEP_PATHS)) {
                runCatching { ffmpegDir.deleteRecursively() }
            }

            runCatching { YoutubeDL.getInstance().init(appContext) }
            FFmpeg.getInstance().init(appContext)

            if (!hasAllFiles(pythonDir, VideoToMp4Engine.PYTHON_SHARED_DEP_PATHS)) {
                runCatching { pythonDir.deleteRecursively() }
                runCatching { YoutubeDL.getInstance().initPython(appContext, pythonDir) }
            }

            val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
            val ffmpegBin = File(nativeDir, "libffmpeg.so")
            val ffprobeBin = File(nativeDir, "libffprobe.so")
            val cxxRuntime = File(nativeDir, "libc++_shared.so")

            // youtubedl-android 0.18.1 ships librubberband.so inside the extracted FFmpeg
            // package, but that payload does not include its libc++_shared.so dependency.
            // Keep a matching copy beside those package libraries so the child-process linker
            // can resolve it through the FFmpeg package's usr/lib search path.
            val ffmpegPackageLibDir = File(ffmpegDir, "usr/lib")
            val packageCxxRuntime = File(ffmpegPackageLibDir, "libc++_shared.so")
            if (cxxRuntime.isFile &&
                (!packageCxxRuntime.isFile || packageCxxRuntime.length() != cxxRuntime.length())
            ) {
                ffmpegPackageLibDir.mkdirs()
                cxxRuntime.copyTo(packageCxxRuntime, overwrite = true)
            }

            // Do not launch native FFmpeg unless its executable and required C++ runtime exist.
            if (!ffmpegBin.isFile || !cxxRuntime.isFile || !packageCxxRuntime.isFile) return null

            VideoToMp4Engine.FfmpegPaths(
                ffmpegBin = ffmpegBin,
                ffprobeBin = ffprobeBin,
                ldLibraryPath = VideoToMp4Engine.buildFfmpegLdLibraryPath(appContext.noBackupFilesDir, nativeDir),
                allowHardwareCodec = true,
                useModernFpsModeFlag = true
            )
        }.getOrNull()
    }

    private fun hasAllFiles(baseDir: File, relativePaths: List<String>): Boolean {
        return relativePaths.all { rel ->
            val f = File(baseDir, rel)
            f.exists() && f.length() > 0L
        }
    }

    private fun applyFfmpegEnvironment(
        env: MutableMap<String, String>,
        paths: VideoToMp4Engine.FfmpegPaths
    ) {
        if (paths.ldLibraryPath.isNotBlank()) {
            val prev = env["LD_LIBRARY_PATH"].orEmpty()
            env["LD_LIBRARY_PATH"] = if (prev.isNotBlank()) "${paths.ldLibraryPath}:$prev" else paths.ldLibraryPath
        }
        if (customFfmpegResolver == null) {
            context.cacheDir.absolutePath.takeIf { it.isNotBlank() }?.let { env["TMPDIR"] = it }
            context.filesDir.absolutePath.takeIf { it.isNotBlank() }?.let { env["HOME"] = it }
            paths.ffmpegBin.parentFile?.absolutePath?.takeIf { it.isNotBlank() }?.let { nativePath ->
                val prevPath = env["PATH"].orEmpty()
                env["PATH"] = if (prevPath.isNotBlank()) "$prevPath:$nativePath" else nativePath
            }
        }
    }

    // ------------------------------------------------------------------------
    // Multi-source inspection: Extractor snapshots, Direct, HLS, DASH, HTML, JSON
    // ------------------------------------------------------------------------

    internal fun candidatesFromSnapshot(
        snapshot: VideoInfoSnapshot,
        fallbackUrl: String
    ): List<SiteBStreamCandidate> {
        val hasSeparateAudioFormats = snapshot.formats.any {
            it.vcodec.equals("none", ignoreCase = true) &&
                !it.acodec.isNullOrBlank() &&
                !it.acodec.equals("none", ignoreCase = true)
        }
        val mapped = snapshot.formats.mapNotNull { fmt ->
            val ext = fmt.ext?.lowercase()?.ifBlank { "mp4" } ?: "mp4"
            val vcodec = fmt.vcodec?.trim()?.takeIf { it.isNotBlank() }
            val acodec = fmt.acodec?.trim()?.takeIf { it.isNotBlank() }
            val isExplicitAudioNone = acodec.equals("none", ignoreCase = true)
            val isAudioKnownPresent = !acodec.isNullOrBlank() && !isExplicitAudioNone
            val isStoryboardOrImage = ext in setOf("mhtml", "jpg", "jpeg", "png", "webp") ||
                fmt.formatId?.startsWith("sb", ignoreCase = true) == true
            if (isStoryboardOrImage) return@mapNotNull null

            val isVideoNone = vcodec.equals("none", ignoreCase = true)
            val isAudioOnly = isVideoNone && !isExplicitAudioNone
            val hasVideo = !isVideoNone && !isAudioOnly
            val hasAudio = when {
                isAudioKnownPresent -> true
                isExplicitAudioNone -> false
                fmt.protocol?.contains("m3u8", ignoreCase = true) == true -> true
                !hasSeparateAudioFormats -> true
                else -> false
            }

            var w = fmt.width.coerceAtLeast(0)
            var h = fmt.height.coerceAtLeast(0)
            if (hasVideo && w == 0 && h == 0) {
                val hint = inferDimensionsFromText("${fmt.formatId.orEmpty()} ${fmt.url.orEmpty()}")
                w = hint.first
                h = hint.second
            }

            SiteBStreamCandidate(
                id = fmt.formatId ?: "fmt_${w}x${h}",
                url = fmt.url ?: fallbackUrl,
                width = w,
                height = h,
                ext = ext,
                mimeType = if (isAudioOnly) guessAudioMimeForExt(ext) else guessMimeForExt(ext),
                vcodec = vcodec,
                acodec = acodec,
                hasVideo = hasVideo,
                hasInlineAudio = hasAudio,
                isAudioOnly = isAudioOnly,
                fileSizeBytes = fmt.fileSize.coerceAtLeast(0L),
                bandwidth = fmt.fileSize.coerceAtLeast(0L),
                sourceKind = StreamSourceKind.YT_DLP_FORMAT,
                headers = fmt.httpHeaders
            )
        }

        if (mapped.isNotEmpty()) return mapped

        val direct = snapshot.directUrl?.takeIf { it.isNotBlank() } ?: return emptyList()
        val ext = snapshot.ext?.lowercase()?.ifBlank { "mp4" } ?: "mp4"
        return listOf(
            SiteBStreamCandidate(
                id = "direct",
                url = direct,
                ext = ext,
                mimeType = guessMimeForExt(ext),
                hasVideo = true,
                hasInlineAudio = true,
                sourceKind = StreamSourceKind.YT_DLP_FORMAT
            )
        )
    }

    internal suspend fun inspectHttpSources(url: String): SiteBPageInspection {
        val probe = runCatching { httpHelper.probeRemoteResource(url) }.getOrNull()
        val finalTargetUrl = probe?.finalUrl ?: url
        val lowerUrl = finalTargetUrl.lowercase().substringBefore("?").substringBefore("#")
        val contentType = probe?.contentType?.lowercase().orEmpty()

        // Direct progressive video or audio resource
        if (probe != null && probe.statusCode in 200..299 &&
            !contentType.contains("html") &&
            !contentType.contains("json") &&
            !contentType.contains("xml") &&
            !contentType.contains("mpegurl") &&
            !lowerUrl.endsWith(".m3u8") &&
            !lowerUrl.endsWith(".mpd") &&
            httpHelper.isSupportedDirectMime(contentType, finalTargetUrl)
        ) {
            val mime = httpHelper.normalizeMimeType(contentType, finalTargetUrl)
            val isAudio = mime.startsWith("audio/")
            val (w, h) = if (isAudio) 0 to 0 else inferDimensionsFromText(finalTargetUrl)
            return SiteBPageInspection(
                title = probe.fileNameHint?.substringBeforeLast(".") ?: extractTitleFromUrl(finalTargetUrl),
                thumbnailUrl = null,
                candidates = listOf(
                    SiteBStreamCandidate(
                        id = "direct_${w}x$h",
                        url = finalTargetUrl,
                        width = w,
                        height = h,
                        ext = httpHelper.extensionForMime(mime),
                        mimeType = mime,
                        hasVideo = !isAudio,
                        hasInlineAudio = true,
                        isAudioOnly = isAudio,
                        fileSizeBytes = probe.contentLength.coerceAtLeast(0L),
                        sourceKind = StreamSourceKind.DIRECT_HTTP
                    )
                )
            )
        }

        val resp = httpHelper.fetchTextWithHeaders(finalTargetUrl)
        if (resp.code == 401 || resp.code == 403 ||
            resp.finalUrl.contains("/login", ignoreCase = true) ||
            resp.finalUrl.contains("/challenge", ignoreCase = true)
        ) {
            return SiteBPageInspection(title = null, thumbnailUrl = null, candidates = emptyList(), loginWallDetected = true)
        }
        if (resp.code !in 200..299) {
            if (resp.code == 404 || resp.code == 410) {
                throw MediaDownloadException(DownloadFailureReason.MEDIA_UNAVAILABLE, "Media not found (HTTP ${resp.code}).")
            }
            if (resp.code == 429) {
                throw MediaDownloadException(DownloadFailureReason.RATE_LIMITED, "Rate limit reached (HTTP 429).")
            }
            throw MediaDownloadException(DownloadFailureReason.PROVIDER_UNAVAILABLE, "Server returned HTTP ${resp.code}.")
        }

        val effectiveUrl = resp.finalUrl.ifBlank { finalTargetUrl }
        val body = resp.body
        val respMime = resp.contentType.lowercase()

        // Direct HLS playlist
        if (respMime.contains("mpegurl") ||
            effectiveUrl.lowercase().substringBefore("?").endsWith(".m3u8") ||
            body.trimStart().startsWith("#EXTM3U")
        ) {
            val hlsCandidates = expandHlsPlaylist(body, effectiveUrl)
            return SiteBPageInspection(
                title = extractTitleFromUrl(effectiveUrl),
                thumbnailUrl = null,
                candidates = hlsCandidates
            )
        }

        // Direct MPEG-DASH manifest
        if (respMime.contains("dash+xml") ||
            effectiveUrl.lowercase().substringBefore("?").endsWith(".mpd") ||
            body.contains("<MPD", ignoreCase = true)
        ) {
            val dashCandidates = expandDashManifest(body, effectiveUrl)
            return SiteBPageInspection(
                title = extractTitleFromUrl(effectiveUrl),
                thumbnailUrl = null,
                candidates = dashCandidates
            )
        }

        val candidates = mutableListOf<SiteBStreamCandidate>()
        val pageTitle = extractHtmlOrJsonTitle(body)
        val thumbUrl = extractOgImage(body, effectiveUrl)

        // JSON API payload
        val trimmed = body.trimStart()
        if (respMime.contains("json") || trimmed.startsWith("{") || trimmed.startsWith("[")) {
            extractCandidatesFromJsonText(body, effectiveUrl, candidates)
        }

        // HTML tags + embedded scripts + manifests
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            extractCandidatesFromHtml(body, effectiveUrl, candidates)
        }

        // Expand any discovered .m3u8 / .mpd manifest URLs into individual resolution variants
        val expanded = mutableListOf<SiteBStreamCandidate>()
        val visitedManifests = mutableSetOf<String>()
        for (cand in candidates) {
            val cleanLower = cand.url.lowercase().substringBefore("?").substringBefore("#")
            if ((cleanLower.endsWith(".m3u8") || cand.mimeType.contains("mpegurl")) &&
                visitedManifests.size < 5 &&
                visitedManifests.add(cand.url)
            ) {
                val manifestRes = runCatching { httpHelper.fetchTextWithHeaders(cand.url) }.getOrNull()
                if (manifestRes != null && manifestRes.code in 200..299 &&
                    manifestRes.body.trimStart().startsWith("#EXTM3U")
                ) {
                    val variants = runCatching { expandHlsPlaylist(manifestRes.body, manifestRes.finalUrl.ifBlank { cand.url }) }.getOrElse { emptyList() }
                    if (variants.isNotEmpty()) {
                        expanded.addAll(variants)
                        continue
                    }
                }
            } else if ((cleanLower.endsWith(".mpd") || cand.mimeType.contains("dash+xml")) &&
                visitedManifests.size < 5 &&
                visitedManifests.add(cand.url)
            ) {
                val manifestRes = runCatching { httpHelper.fetchTextWithHeaders(cand.url) }.getOrNull()
                if (manifestRes != null && manifestRes.code in 200..299 &&
                    manifestRes.body.contains("<MPD", ignoreCase = true)
                ) {
                    val reps = runCatching { expandDashManifest(manifestRes.body, manifestRes.finalUrl.ifBlank { cand.url }) }.getOrElse { emptyList() }
                    if (reps.isNotEmpty()) {
                        expanded.addAll(reps)
                        continue
                    }
                }
            }
            expanded.add(cand)
        }

        // Deduplicate by URL keeping the entry with richer dimension metadata
        val deduplicated = expanded
            .groupBy { it.url }
            .values
            .map { group ->
                group.maxWithOrNull(
                    compareBy<SiteBStreamCandidate>(
                        { it.shortSide },
                        { if (it.hasInlineAudio || it.pairedAudioUrl != null) 1 else 0 },
                        { it.bandwidth },
                        { it.fileSizeBytes }
                    )
                )!!
            }

        val loginWall = deduplicated.isEmpty() && (
            body.contains("loginForm", ignoreCase = true) ||
                body.contains("Sign in to watch", ignoreCase = true)
            )

        return SiteBPageInspection(
            title = pageTitle ?: extractTitleFromUrl(effectiveUrl),
            thumbnailUrl = thumbUrl,
            candidates = deduplicated,
            loginWallDetected = loginWall
        )
    }

    internal fun expandHlsPlaylist(manifestText: String, baseUrl: String): List<SiteBStreamCandidate> {
        val parsed = HlsDashManifestParser.parseHls(manifestText, baseUrl)
        if (parsed.isDrmProtected) {
            throw MediaDownloadException(
                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                parsed.drmReason ?: "This HLS stream is DRM-protected and cannot be downloaded."
            )
        }

        val out = mutableListOf<SiteBStreamCandidate>()
        // Expose audio tracks explicitly for Audio Extractor
        parsed.audioTracks.forEachIndexed { idx, track ->
            val trackUrl = track.uri ?: return@forEachIndexed
            out.add(
                SiteBStreamCandidate(
                    id = "hls_audio_${track.groupId}_$idx",
                    url = trackUrl,
                    ext = "m4a",
                    mimeType = "audio/mp4",
                    acodec = "mp4a",
                    hasVideo = false,
                    hasInlineAudio = true,
                    isAudioOnly = true,
                    sourceKind = StreamSourceKind.HLS_VARIANT
                )
            )
        }

        if (parsed.variants.isNotEmpty()) {
            parsed.variants.forEachIndexed { idx, variant ->
                val pairedTrack = parsed.audioTracks.firstOrNull {
                    it.groupId == variant.audioGroupId && !it.uri.isNullOrBlank()
                } ?: parsed.audioTracks.firstOrNull { !it.uri.isNullOrBlank() }

                var w = variant.width
                var h = variant.height
                if (w == 0 && h == 0) {
                    val hint = inferDimensionsFromText(variant.url)
                    w = hint.first
                    h = hint.second
                }
                val hasSeparateAudio = pairedTrack != null && !pairedTrack.uri.isNullOrBlank()
                out.add(
                    SiteBStreamCandidate(
                        id = "hls_${h}p_$idx",
                        url = variant.url,
                        width = w,
                        height = h,
                        ext = "mp4",
                        mimeType = "video/mp4",
                        vcodec = variant.codecs,
                        acodec = if (hasSeparateAudio) "mp4a" else variant.codecs,
                        hasVideo = true,
                        hasInlineAudio = !hasSeparateAudio,
                        isAudioOnly = false,
                        bandwidth = variant.bandwidth,
                        sourceKind = StreamSourceKind.HLS_VARIANT,
                        pairedAudioUrl = pairedTrack?.uri,
                        pairedAudioMime = "audio/mp4",
                        qualityLabel = variant.resolutionLabel
                    )
                )
            }
        } else if (parsed.segmentUrls.isNotEmpty()) {
            val (w, h) = inferDimensionsFromText(baseUrl)
            out.add(
                SiteBStreamCandidate(
                    id = "hls_media",
                    url = baseUrl,
                    width = w,
                    height = h,
                    ext = "mp4",
                    mimeType = "video/mp4",
                    hasVideo = true,
                    hasInlineAudio = true,
                    sourceKind = StreamSourceKind.HLS_VARIANT
                )
            )
        }
        return out
    }

    internal fun expandDashManifest(mpdXml: String, baseUrl: String): List<SiteBStreamCandidate> {
        val parsed = HlsDashManifestParser.parseDash(mpdXml, baseUrl)
        if (parsed.isDrmProtected) {
            throw MediaDownloadException(
                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                parsed.drmReason ?: "This MPEG-DASH stream is DRM-protected and cannot be downloaded."
            )
        }

        val out = mutableListOf<SiteBStreamCandidate>()
        val bestAudioRep = parsed.audioRepresentations.firstOrNull { !it.baseUrl.isNullOrBlank() }

        parsed.audioRepresentations.forEach { aud ->
            val audUrl = aud.baseUrl ?: return@forEach
            out.add(
                SiteBStreamCandidate(
                    id = "dash_audio_${aud.id}",
                    url = audUrl,
                    ext = if (aud.mimeType.contains("webm")) "webm" else "m4a",
                    mimeType = aud.mimeType,
                    acodec = aud.codecs ?: "mp4a",
                    hasVideo = false,
                    hasInlineAudio = true,
                    isAudioOnly = true,
                    bandwidth = aud.bandwidth,
                    sourceKind = StreamSourceKind.DASH_REPRESENTATION
                )
            )
        }

        parsed.videoRepresentations.forEach { vid ->
            val vidUrl = if (!vid.hasSegmentTemplate && !vid.baseUrl.isNullOrBlank()) vid.baseUrl else baseUrl
            val hasDirectBaseUrl = !vid.hasSegmentTemplate && !vid.baseUrl.isNullOrBlank()
            out.add(
                SiteBStreamCandidate(
                    id = "dash_${vid.id}",
                    url = vidUrl,
                    width = vid.width,
                    height = vid.height,
                    ext = if (vid.mimeType.contains("webm")) "webm" else "mp4",
                    mimeType = vid.mimeType,
                    vcodec = vid.codecs,
                    acodec = if (hasDirectBaseUrl) null else "mp4a",
                    hasVideo = true,
                    hasInlineAudio = !hasDirectBaseUrl, // SegmentTemplate MPD muxed via ffmpeg -i mpd
                    isAudioOnly = false,
                    bandwidth = vid.bandwidth,
                    sourceKind = StreamSourceKind.DASH_REPRESENTATION,
                    pairedAudioUrl = if (hasDirectBaseUrl) bestAudioRep?.baseUrl else null,
                    pairedAudioMime = if (hasDirectBaseUrl) bestAudioRep?.mimeType else null,
                    qualityLabel = vid.resolutionLabel
                )
            )
        }
        return out
    }

    private fun extractCandidatesFromHtml(
        html: String,
        baseUrl: String,
        out: MutableList<SiteBStreamCandidate>
    ) {
        // 1. <source ...> tags inside or outside <video>
        SOURCE_TAG_REGEX.findAll(html).forEachIndexed { idx, match ->
            val attrs = parseHtmlAttributes(match.value)
            val rawSrc = attrs["src"] ?: attrs["data-src"] ?: attrs["data-url"] ?: return@forEachIndexed
            val resolved = resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(rawSrc)) ?: return@forEachIndexed
            val typeAttr = attrs["type"]?.lowercase().orEmpty()
            if (typeAttr.startsWith("image/")) return@forEachIndexed

            val labelHint = listOfNotNull(
                attrs["data-quality"],
                attrs["data-res"],
                attrs["data-resolution"],
                attrs["data-label"],
                attrs["quality"],
                attrs["res"],
                attrs["label"],
                attrs["size"]
            ).joinToString(" ")

            val explicitW = attrs["width"]?.toIntOrNull() ?: 0
            val explicitH = attrs["height"]?.toIntOrNull()
                ?: attrs["res"]?.filter { it.isDigit() }?.toIntOrNull()
                ?: attrs["data-res"]?.filter { it.isDigit() }?.toIntOrNull()
                ?: 0

            val (w, h) = resolveDimensions(explicitW, explicitH, "$labelHint $resolved")
            val isAudio = typeAttr.startsWith("audio/") || isAudioExtension(resolved)
            val mime = when {
                typeAttr.isNotBlank() && !typeAttr.contains("mpegurl") && !typeAttr.contains("dash") -> typeAttr.substringBefore(";").trim()
                resolved.lowercase().substringBefore("?").endsWith(".m3u8") -> "application/x-mpegURL"
                resolved.lowercase().substringBefore("?").endsWith(".mpd") -> "application/dash+xml"
                else -> httpHelper.normalizeMimeType("", resolved)
            }
            val audioSrc = attrs["data-audio-src"]?.let { resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(it)) }
            val videoOnly = attrs["data-video-only"]?.equals("true", ignoreCase = true) == true || audioSrc != null

            out.add(
                SiteBStreamCandidate(
                    id = "source_${idx}_${h}p",
                    url = resolved,
                    width = w,
                    height = h,
                    ext = httpHelper.extensionForMime(mime),
                    mimeType = mime,
                    hasVideo = !isAudio,
                    hasInlineAudio = isAudio || !videoOnly,
                    isAudioOnly = isAudio,
                    sourceKind = StreamSourceKind.HTML_OR_JSON,
                    pairedAudioUrl = audioSrc,
                    pairedAudioMime = if (audioSrc != null) "audio/mp4" else null,
                    qualityLabel = labelHint.takeIf { it.isNotBlank() }
                )
            )
        }

        // 2. <video ...> attributes (src, data-src, data-hd-src, data-sd-src, data-4k-src, etc.)
        VIDEO_TAG_REGEX.findAll(html).forEachIndexed { idx, match ->
            val attrs = parseHtmlAttributes(match.value)
            val audioSrc = attrs["data-audio-src"]?.let { resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(it)) }
            val attrCandidates = listOf(
                "data-4k-src" to 2160,
                "data-2160-src" to 2160,
                "data-1440-src" to 1440,
                "data-1080-src" to 1080,
                "data-fhd-src" to 1080,
                "data-hd-src" to 720,
                "data-720-src" to 720,
                "data-sd-src" to 480,
                "data-480-src" to 480,
                "src" to 0,
                "data-src" to 0
            )
            for ((attrKey, hintH) in attrCandidates) {
                val raw = attrs[attrKey] ?: continue
                val resolved = resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(raw)) ?: continue
                val (w, h) = resolveDimensions(
                    attrs["width"]?.toIntOrNull() ?: 0,
                    attrs["height"]?.toIntOrNull() ?: hintH,
                    "$attrKey $resolved"
                )
                val mime = httpHelper.normalizeMimeType("", resolved)
                out.add(
                    SiteBStreamCandidate(
                        id = "video_${idx}_$attrKey",
                        url = resolved,
                        width = w,
                        height = h,
                        ext = httpHelper.extensionForMime(mime),
                        mimeType = mime,
                        hasVideo = true,
                        hasInlineAudio = audioSrc == null,
                        isAudioOnly = false,
                        sourceKind = StreamSourceKind.HTML_OR_JSON,
                        pairedAudioUrl = audioSrc,
                        pairedAudioMime = if (audioSrc != null) "audio/mp4" else null
                    )
                )
            }
        }

        // 3. <a href="...(.mp4|.webm|.mkv|.m3u8|.mpd|.mp3|.m4a)"> download links
        ANCHOR_MEDIA_REGEX.findAll(html).forEachIndexed { idx, match ->
            val attrs = parseHtmlAttributes(match.groupValues[1])
            val innerText = match.groupValues.getOrNull(2).orEmpty().replace(Regex("<[^>]+>"), " ").trim()
            val href = attrs["href"] ?: return@forEachIndexed
            val resolved = resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(href)) ?: return@forEachIndexed
            val label = "${attrs["data-quality"].orEmpty()} ${attrs["data-res"].orEmpty()} $innerText $resolved"
            val (w, h) = resolveDimensions(0, 0, label)
            val isAudio = isAudioExtension(resolved)
            val mime = httpHelper.normalizeMimeType("", resolved)
            out.add(
                SiteBStreamCandidate(
                    id = "anchor_${idx}_${h}p",
                    url = resolved,
                    width = w,
                    height = h,
                    ext = httpHelper.extensionForMime(mime),
                    mimeType = mime,
                    hasVideo = !isAudio,
                    hasInlineAudio = true,
                    isAudioOnly = isAudio,
                    sourceKind = StreamSourceKind.HTML_OR_JSON
                )
            )
        }

        // 4. Inline <script> JSON objects/arrays and quality-keyed assignments
        SCRIPT_BLOCK_REGEX.findAll(html).forEach { scriptMatch ->
            val scriptBody = scriptMatch.groupValues.getOrNull(1).orEmpty()
            if (scriptBody.isNotBlank()) {
                extractCandidatesFromJsonText(scriptBody, baseUrl, out)
            }
        }

        // 5. Manifest URLs (.m3u8 / .mpd) referenced anywhere in HTML/JS
        MANIFEST_URL_REGEX.findAll(html).forEachIndexed { idx, match ->
            val raw = httpHelper.cleanExtractedUrl(match.value)
            val resolved = resolveUrl(baseUrl, raw) ?: return@forEachIndexed
            val isMpd = resolved.lowercase().substringBefore("?").endsWith(".mpd")
            out.add(
                SiteBStreamCandidate(
                    id = "manifest_$idx",
                    url = resolved,
                    ext = "mp4",
                    mimeType = if (isMpd) "application/dash+xml" else "application/x-mpegURL",
                    hasVideo = true,
                    hasInlineAudio = true,
                    sourceKind = if (isMpd) StreamSourceKind.DASH_REPRESENTATION else StreamSourceKind.HLS_VARIANT
                )
            )
        }

        // 6. OpenGraph / Twitter meta fallbacks (ranked below higher-resolution matches naturally)
        META_VIDEO_REGEXES.forEachIndexed { idx, regex ->
            regex.findAll(html).forEach { match ->
                val raw = httpHelper.cleanExtractedUrl(match.groupValues.getOrNull(1))
                val resolved = resolveUrl(baseUrl, raw) ?: return@forEach
                val (w, h) = resolveDimensions(0, 0, resolved)
                val mime = httpHelper.normalizeMimeType("", resolved)
                out.add(
                    SiteBStreamCandidate(
                        id = "meta_video_$idx",
                        url = resolved,
                        width = w,
                        height = h,
                        ext = httpHelper.extensionForMime(mime),
                        mimeType = mime,
                        hasVideo = true,
                        hasInlineAudio = true,
                        sourceKind = StreamSourceKind.HTML_OR_JSON
                    )
                )
            }
        }

        // 7. Generic quoted quality fields anywhere in HTML/JS
        QUALITY_KEY_URL_REGEX.findAll(html).forEachIndexed { idx, match ->
            val keyHint = match.groupValues[1]
            val raw = httpHelper.cleanExtractedUrl(match.groupValues[2])
            val resolved = resolveUrl(baseUrl, raw) ?: return@forEachIndexed
            val (w, h) = resolveDimensions(0, 0, "$keyHint $resolved")
            val isAudio = keyHint.contains("audio", ignoreCase = true) || isAudioExtension(resolved)
            val mime = httpHelper.normalizeMimeType("", resolved)
            out.add(
                SiteBStreamCandidate(
                    id = "keyed_${idx}_$keyHint",
                    url = resolved,
                    width = w,
                    height = h,
                    ext = httpHelper.extensionForMime(mime),
                    mimeType = mime,
                    hasVideo = !isAudio,
                    hasInlineAudio = true,
                    isAudioOnly = isAudio,
                    sourceKind = StreamSourceKind.HTML_OR_JSON
                )
            )
        }
    }

    private fun extractCandidatesFromJsonText(
        rawText: String,
        baseUrl: String,
        out: MutableList<SiteBStreamCandidate>
    ) {
        val cleaned = httpHelper.cleanExtractedUrl(rawText)
        val trimmed = cleaned.trim()
        if (trimmed.startsWith("{")) {
            runCatching { walkJsonObject(JSONObject(trimmed), baseUrl, out, keyHint = "") }
        } else if (trimmed.startsWith("[")) {
            runCatching { walkJsonArray(JSONArray(trimmed), baseUrl, out, keyHint = "") }
        } else {
            // Find JSON arrays/objects assigned to common player keys inside JS scripts
            JSON_ASSIGNMENT_REGEX.findAll(cleaned).forEach { match ->
                val hint = match.groupValues[1]
                val literal = match.groupValues[2].trim()
                if (literal.startsWith("{")) {
                    runCatching { walkJsonObject(JSONObject(literal), baseUrl, out, keyHint = hint) }
                } else if (literal.startsWith("[")) {
                    runCatching { walkJsonArray(JSONArray(literal), baseUrl, out, keyHint = hint) }
                }
            }
            // Also pick standalone quality-url JSON pairs inside JS blobs
            QUALITY_KEY_URL_REGEX.findAll(cleaned).forEachIndexed { idx, match ->
                val keyHint = match.groupValues[1]
                val resolved = resolveUrl(baseUrl, match.groupValues[2]) ?: return@forEachIndexed
                val (w, h) = resolveDimensions(0, 0, "$keyHint $resolved")
                val isAudio = keyHint.contains("audio", ignoreCase = true) || isAudioExtension(resolved)
                val mime = httpHelper.normalizeMimeType("", resolved)
                out.add(
                    SiteBStreamCandidate(
                        id = "js_${idx}_$keyHint",
                        url = resolved,
                        width = w,
                        height = h,
                        ext = httpHelper.extensionForMime(mime),
                        mimeType = mime,
                        hasVideo = !isAudio,
                        hasInlineAudio = true,
                        isAudioOnly = isAudio,
                        sourceKind = StreamSourceKind.HTML_OR_JSON
                    )
                )
            }
        }
    }

    private fun walkJsonObject(
        obj: JSONObject,
        baseUrl: String,
        out: MutableList<SiteBStreamCandidate>,
        keyHint: String
    ) {
        val urlFields = listOf(
            "url", "src", "file", "video_url", "videoUrl", "stream_url", "streamUrl",
            "download_url", "downloadUrl", "mp4_url", "hls_url", "dash_url",
            "playable_url_quality_hd", "playable_url", "playAddr", "downloadAddr"
        )
        val explicitUrl = urlFields.firstNotNullOfOrNull { key ->
            obj.optString(key).takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        }

        if (explicitUrl != null) {
            val resolved = resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(explicitUrl))
            if (resolved != null && !isLikelyImageOrAsset(resolved, obj.optString("mime").ifBlank { obj.optString("type") })) {
                val siblingAudio = listOf("audio_url", "audioUrl", "audioSrc", "audio")
                    .firstNotNullOfOrNull { k ->
                        obj.optString(k).takeIf { it.startsWith("http") || it.startsWith("/") }
                    }
                    ?.let { resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(it)) }

                val labelHint = listOf(
                    keyHint,
                    obj.optString("quality"),
                    obj.optString("label"),
                    obj.optString("res"),
                    obj.optString("resolution"),
                    obj.optString("qualityLabel"),
                    obj.optString("format_id"),
                    obj.optString("id")
                ).filter { it.isNotBlank() }.joinToString(" ")

                val explicitW = obj.optInt("width", 0).coerceAtLeast(0)
                val explicitH = obj.optInt("height", 0).coerceAtLeast(0)
                val (w, h) = resolveDimensions(explicitW, explicitH, "$labelHint $resolved")

                val mimeRaw = obj.optString("mimeType").ifBlank { obj.optString("mime") }.ifBlank { obj.optString("type") }.lowercase()
                val vcodec = obj.optString("vcodec").takeIf { it.isNotBlank() }
                val acodec = obj.optString("acodec").takeIf { it.isNotBlank() }
                val isAudio = keyHint.contains("audio", ignoreCase = true) ||
                    mimeRaw.startsWith("audio/") ||
                    vcodec.equals("none", ignoreCase = true) ||
                    isAudioExtension(resolved)

                val explicitHasAudio = when {
                    obj.has("hasAudio") -> obj.optBoolean("hasAudio", true)
                    obj.has("has_audio") -> obj.optBoolean("has_audio", true)
                    obj.has("isVideoOnly") -> !obj.optBoolean("isVideoOnly", false)
                    obj.has("video_only") -> !obj.optBoolean("video_only", false)
                    acodec.equals("none", ignoreCase = true) -> false
                    else -> siblingAudio == null
                }

                val mime = when {
                    mimeRaw.startsWith("video/") || mimeRaw.startsWith("audio/") -> mimeRaw.substringBefore(";").trim()
                    resolved.lowercase().substringBefore("?").endsWith(".m3u8") -> "application/x-mpegURL"
                    resolved.lowercase().substringBefore("?").endsWith(".mpd") -> "application/dash+xml"
                    else -> httpHelper.normalizeMimeType("", resolved)
                }

                out.add(
                    SiteBStreamCandidate(
                        id = obj.optString("id").ifBlank { obj.optString("format_id") }.ifBlank { "json_${h}p_${out.size}" },
                        url = resolved,
                        width = w,
                        height = h,
                        ext = httpHelper.extensionForMime(mime),
                        mimeType = mime,
                        vcodec = vcodec,
                        acodec = acodec,
                        hasVideo = !isAudio,
                        hasInlineAudio = isAudio || explicitHasAudio,
                        isAudioOnly = isAudio,
                        fileSizeBytes = obj.optLong("fileSize", obj.optLong("size", 0L)).coerceAtLeast(0L),
                        bandwidth = obj.optLong("bandwidth", obj.optLong("bitrate", 0L)).coerceAtLeast(0L),
                        sourceKind = StreamSourceKind.HTML_OR_JSON,
                        pairedAudioUrl = siblingAudio,
                        pairedAudioMime = if (siblingAudio != null) "audio/mp4" else null,
                        qualityLabel = labelHint.takeIf { it.isNotBlank() }
                    )
                )
            }
        }

        // Recurse into all properties (including quality maps like "4k", "1080p", "720p", "hd_src", "sd_src", "audio_url")
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k)
            when (v) {
                is JSONObject -> walkJsonObject(v, baseUrl, out, keyHint = k)
                is JSONArray -> walkJsonArray(v, baseUrl, out, keyHint = k)
                is String -> {
                    val isDirectMediaKey = k !in urlFields && (
                        QUALITY_KEY_NAME_REGEX.containsMatchIn(k) ||
                            k.equals("hd_src", ignoreCase = true) ||
                            k.equals("sd_src", ignoreCase = true) ||
                            k.equals("audio_url", ignoreCase = true) ||
                            k.equals("audioUrl", ignoreCase = true) ||
                            k.equals("audioSrc", ignoreCase = true) ||
                            k.equals("hls", ignoreCase = true) ||
                            k.equals("dash", ignoreCase = true)
                        )
                    if (isDirectMediaKey && (v.startsWith("http") || v.startsWith("/"))) {
                        val resolved = resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(v))
                        if (resolved != null && !isLikelyImageOrAsset(resolved, "")) {
                            val isAudio = k.contains("audio", ignoreCase = true) || isAudioExtension(resolved)
                            val (w, h) = resolveDimensions(0, 0, "$k $resolved")
                            val mime = httpHelper.normalizeMimeType("", resolved)
                            out.add(
                                SiteBStreamCandidate(
                                    id = "json_map_${k}_${out.size}",
                                    url = resolved,
                                    width = w,
                                    height = h,
                                    ext = httpHelper.extensionForMime(mime),
                                    mimeType = mime,
                                    hasVideo = !isAudio,
                                    hasInlineAudio = true,
                                    isAudioOnly = isAudio,
                                    sourceKind = StreamSourceKind.HTML_OR_JSON,
                                    qualityLabel = k
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    private fun walkJsonArray(
        arr: JSONArray,
        baseUrl: String,
        out: MutableList<SiteBStreamCandidate>,
        keyHint: String
    ) {
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is JSONObject -> walkJsonObject(item, baseUrl, out, keyHint = keyHint)
                is JSONArray -> walkJsonArray(item, baseUrl, out, keyHint = keyHint)
            }
        }
    }

    // ------------------------------------------------------------------------
    // Core Quality Selection & Ranking Logic
    // ------------------------------------------------------------------------

    internal fun selectBestCandidateForResolution(
        candidates: List<SiteBStreamCandidate>,
        resolution: VideoResolution
    ): SiteBSelectionResult? {
        val videoCandidates = candidates.filter { it.hasVideo && !it.isAudioOnly }
        if (videoCandidates.isEmpty()) return null

        val bestAudio = pickBestAudioCandidate(candidates)
        val maxShortSide = maxShortSideFor(resolution)
        val targetCapHeight = targetHeightFor(resolution)

        val withinCap = videoCandidates.filter { it.shortSide in 1..maxShortSide }
        val aboveCap = videoCandidates.filter { it.shortSide > maxShortSide }
        val unknownDims = videoCandidates.filter { it.shortSide <= 0 }

        val comparator = candidateQualityComparator(hasSeparateAudio = bestAudio != null)

        var downscaleHeight: Int? = null
        val chosen = when {
            withinCap.isNotEmpty() -> withinCap.maxWithOrNull(comparator)!!
            aboveCap.isNotEmpty() -> {
                // Source has only higher qualities than Non-Pro cap (e.g. only 1080p & 4K when cap=720p):
                // pick the closest stream above cap and downscale cleanly via FFmpeg.
                downscaleHeight = targetCapHeight
                aboveCap.minWithOrNull(
                    compareBy<SiteBStreamCandidate>(
                        { it.shortSide },
                        { it.pixelArea },
                        { if (it.hasInlineAudio) 0 else 1 }
                    )
                )!!
            }
            else -> unknownDims.maxWithOrNull(comparator)!!
        }

        val hasUsablePairedUrl = !chosen.pairedAudioUrl.isNullOrBlank()
        val needsAudioMerge = !chosen.hasInlineAudio && (hasUsablePairedUrl || bestAudio != null)
        val effectiveAudio = if (needsAudioMerge) {
            if (hasUsablePairedUrl) {
                SiteBStreamCandidate(
                    id = chosen.pairedAudioId ?: "paired_audio",
                    url = chosen.pairedAudioUrl!!,
                    ext = "m4a",
                    mimeType = chosen.pairedAudioMime ?: "audio/mp4",
                    acodec = "mp4a",
                    hasVideo = false,
                    hasInlineAudio = true,
                    isAudioOnly = true,
                    headers = chosen.headers
                )
            } else {
                bestAudio
            }
        } else {
            null
        }

        return SiteBSelectionResult(
            selectedVideo = chosen,
            pairedAudio = effectiveAudio,
            needsAudioMerge = needsAudioMerge && effectiveAudio != null,
            needsDownscaleToHeight = downscaleHeight,
            allCandidates = candidates
        )
    }

    internal fun buildYtDlpFormatSelector(
        resolution: VideoResolution,
        selection: SiteBSelectionResult?
    ): String {
        val explicitPrefix = buildString {
            val vidId = selection?.selectedVideo?.id?.takeIf {
                it.isNotBlank() && !it.startsWith("fmt_") && selection.selectedVideo.sourceKind == StreamSourceKind.YT_DLP_FORMAT
            }
            val audId = selection?.pairedAudio?.id?.takeIf {
                it.isNotBlank() && !it.startsWith("fmt_")
            }
            if (vidId != null) {
                if (selection.needsAudioMerge) {
                    if (audId != null) {
                        append("$vidId+$audId/")
                    }
                    append("$vidId+bestaudio[ext=m4a]/$vidId+bestaudio/$vidId/")
                } else {
                    append("$vidId/")
                }
            }
        }

        val maxShort = targetHeightFor(resolution)
        if (maxShort == Int.MAX_VALUE) {
            // Pro / max available quality: NEVER cap at 480p or 2160p — grab highest available video+audio!
            return explicitPrefix +
                "bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio/best"
        }

        val maxLongEdge = when (resolution) {
            VideoResolution.RES_360P -> 800
            VideoResolution.RES_480P -> 1080
            VideoResolution.RES_720P -> 1600
            VideoResolution.RES_1080P -> 2400
            VideoResolution.RES_4K -> Int.MAX_VALUE
        }

        return explicitPrefix +
            "bestvideo[height<=$maxShort]+bestaudio[ext=m4a]/" +
            "bestvideo[width<=$maxShort][height<=$maxLongEdge]+bestaudio[ext=m4a]/" +
            "bestvideo[height<=$maxShort]+bestaudio/" +
            "bestvideo[width<=$maxShort][height<=$maxLongEdge]+bestaudio/" +
            "best[height<=$maxShort][ext=mp4]/" +
            "best[width<=$maxShort][height<=$maxLongEdge][ext=mp4]/" +
            "best[height<=$maxShort]/" +
            "bestvideo+bestaudio/best"
    }

    private fun candidateQualityComparator(hasSeparateAudio: Boolean): Comparator<SiteBStreamCandidate> {
        return compareBy<SiteBStreamCandidate>(
            // 1. Highest genuine resolution ALWAYS wins (720p/1080p/1440p/4K beats 480p muxed)
            { it.shortSide },
            // 2. Pixel area tie-breaker (e.g. 2560x1440 beats 1920x1080)
            { it.pixelArea },
            // 3. Can produce audio (inline OR mergeable external audio track)
            { if (it.hasInlineAudio || !it.pairedAudioUrl.isNullOrBlank() || hasSeparateAudio) 1 else 0 },
            // 4. Codec / MP4 compatibility tier
            { codecPreferenceScore(it) },
            // 5. At identical resolution & codec, prefer pre-muxed inline audio to avoid extra work
            { if (it.hasInlineAudio) 1 else 0 },
            // 6. Bitrate / size
            { maxOf(it.bandwidth, it.fileSizeBytes) }
        )
    }

    private fun codecPreferenceScore(candidate: SiteBStreamCandidate): Int {
        val vc = candidate.vcodec?.lowercase().orEmpty()
        return when {
            vc.startsWith("avc") || vc.contains("h264") -> 4
            candidate.ext.equals("mp4", ignoreCase = true) -> 3
            vc.contains("hevc") || vc.contains("h265") || vc.contains("vp9") -> 2
            vc.contains("av01") || vc.contains("av1") -> 1
            else -> 0
        }
    }

    private fun pickBestAudioCandidate(candidates: List<SiteBStreamCandidate>): SiteBStreamCandidate? {
        val audioOnly = candidates.filter { it.isAudioOnly }
        if (audioOnly.isNotEmpty()) {
            return audioOnly.maxWithOrNull(
                compareBy<SiteBStreamCandidate>(
                    {
                        val ac = it.acodec?.lowercase().orEmpty()
                        if (it.ext.equals("m4a", ignoreCase = true) || ac.contains("mp4a") || ac.contains("aac")) 1 else 0
                    },
                    { maxOf(it.bandwidth, it.fileSizeBytes) }
                )
            )
        }
        // Fallback: if no standalone audio-only stream exists, a combined stream can provide audio via FFmpeg -map 1:a:0
        return candidates
            .filter { it.hasInlineAudio && it.url.isNotBlank() }
            .maxByOrNull { maxOf(it.bandwidth, it.fileSizeBytes) }
    }

    private fun buildAvailableFormatOptions(
        candidates: List<SiteBStreamCandidate>,
        isAudioOnly: Boolean
    ): List<MediaFormatOption> {
        if (isAudioOnly) {
            val bestAud = pickBestAudioCandidate(candidates)
            return listOf(
                MediaFormatOption(
                    formatId = bestAud?.id ?: "bestaudio",
                    label = "Audio MP3",
                    resolution = VideoResolution.RES_720P,
                    ext = "mp3",
                    mimeType = "audio/mpeg",
                    fileSizeBytes = bestAud?.fileSizeBytes ?: 0L,
                    isAudioOnly = true
                )
            )
        }

        val bestAudio = pickBestAudioCandidate(candidates)
        val videos = candidates.filter { it.hasVideo && !it.isAudioOnly }
        val grouped = videos.groupBy { cand ->
            MediaDimensionProbe.classifyResolution(cand.width, cand.height) ?: VideoResolution.RES_720P
        }

        val orderedTiers = listOf(
            VideoResolution.RES_4K,
            VideoResolution.RES_1080P,
            VideoResolution.RES_720P,
            VideoResolution.RES_480P,
            VideoResolution.RES_360P
        )

        return orderedTiers.mapNotNull { tier ->
            val group = grouped[tier].orEmpty()
            if (group.isEmpty()) return@mapNotNull null
            val best = group.maxWithOrNull(candidateQualityComparator(bestAudio != null)) ?: return@mapNotNull null
            val needsMerge = !best.hasInlineAudio && bestAudio != null
            val totalSize = if (best.fileSizeBytes > 0L) {
                best.fileSizeBytes + if (needsMerge) (bestAudio?.fileSizeBytes ?: 0L) else 0L
            } else {
                0L
            }
            MediaFormatOption(
                formatId = best.id,
                label = tier.label,
                resolution = tier,
                ext = if (needsMerge) "mp4" else best.ext,
                mimeType = if (needsMerge) "video/mp4" else best.mimeType,
                fileSizeBytes = totalSize,
                isAudioOnly = false,
                width = best.width,
                height = best.height,
                vcodec = best.vcodec,
                acodec = if (best.hasInlineAudio) best.acodec else bestAudio?.acodec,
                requiresMerge = needsMerge,
                audioFormatId = if (needsMerge) bestAudio?.id else null,
                exactDimensionLabel = MediaDimensionProbe.formatDimensionLabel(best.width, best.height)
            )
        }
    }

    // ------------------------------------------------------------------------
    // Dimension & Utility Helpers
    // ------------------------------------------------------------------------

    internal fun inferDimensionsFromText(text: String): Pair<Int, Int> {
        val lower = text.lowercase()
        EXPLICIT_DIM_REGEX.find(lower)?.let { m ->
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            if (w >= 240 && h >= 240 && w <= 8192 && h <= 8192) {
                return w to h
            }
        }
        return when {
            RES_8K_REGEX.containsMatchIn(lower) -> 7680 to 4320
            RES_4K_REGEX.containsMatchIn(lower) -> 3840 to 2160
            RES_1440P_REGEX.containsMatchIn(lower) -> 2560 to 1440
            RES_1080P_REGEX.containsMatchIn(lower) -> 1920 to 1080
            RES_720P_REGEX.containsMatchIn(lower) -> 1280 to 720
            RES_540P_REGEX.containsMatchIn(lower) -> 960 to 540
            RES_480P_REGEX.containsMatchIn(lower) -> 854 to 480
            RES_360P_REGEX.containsMatchIn(lower) -> 640 to 360
            RES_240P_REGEX.containsMatchIn(lower) -> 426 to 240
            RES_HD_TOKEN_REGEX.containsMatchIn(lower) -> 1280 to 720
            RES_SD_TOKEN_REGEX.containsMatchIn(lower) -> 854 to 480
            else -> 0 to 0
        }
    }

    private fun resolveDimensions(explicitW: Int, explicitH: Int, hintText: String): Pair<Int, Int> {
        if (explicitW > 0 && explicitH > 0) return explicitW to explicitH
        if (explicitH > 0) {
            val w = when (explicitH) {
                2160 -> 3840
                1440 -> 2560
                1080 -> 1920
                720 -> 1280
                480 -> 854
                360 -> 640
                else -> makeEven((explicitH * 16.0 / 9.0).roundToInt())
            }
            return w to explicitH
        }
        return inferDimensionsFromText(hintText)
    }

    private fun computeAspectPreservingDimensions(
        srcW: Int,
        srcH: Int,
        maxShortSide: Int
    ): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return 1280 to 720
        val currentShort = minOf(srcW, srcH)
        if (currentShort <= maxShortSide) {
            return makeEven(srcW) to makeEven(srcH)
        }
        val ratio = maxShortSide.toDouble() / currentShort.toDouble()
        val w = makeEven((srcW * ratio).roundToInt())
        val h = makeEven((srcH * ratio).roundToInt())
        return w to h
    }

    private fun makeEven(v: Int): Int {
        if (v <= 2) return 2
        return (v / 2) * 2
    }

    private fun maxShortSideFor(resolution: VideoResolution): Int {
        return when (resolution) {
            VideoResolution.RES_360P -> 376
            VideoResolution.RES_480P -> 496
            VideoResolution.RES_720P -> 736
            VideoResolution.RES_1080P -> 1096
            VideoResolution.RES_4K -> Int.MAX_VALUE
        }
    }

    private fun targetHeightFor(resolution: VideoResolution): Int {
        return when (resolution) {
            VideoResolution.RES_360P -> 360
            VideoResolution.RES_480P -> 480
            VideoResolution.RES_720P -> 720
            VideoResolution.RES_1080P -> 1080
            VideoResolution.RES_4K -> Int.MAX_VALUE
        }
    }

    private fun parseHtmlAttributes(tag: String): Map<String, String> {
        val attrs = linkedMapOf<String, String>()
        HTML_ATTR_REGEX.findAll(tag).forEach { m ->
            val key = m.groupValues[1].lowercase()
            val value = (m.groupValues[2].ifEmpty { m.groupValues[3] }).trim()
            if (key.isNotBlank() && value.isNotBlank()) {
                attrs[key] = value.replace("&amp;", "&")
            }
        }
        return attrs
    }

    private fun resolveUrl(baseUrl: String, ref: String): String? {
        val trimmed = ref.trim()
        if (trimmed.isBlank() || trimmed.startsWith("blob:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true) || trimmed.startsWith("javascript:", ignoreCase = true)
        ) {
            return null
        }
        val resolved = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrDefault("")
        }
        return resolved.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
    }

    private fun isAudioExtension(url: String): Boolean {
        val lower = url.lowercase().substringBefore("?").substringBefore("#")
        return lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".aac") ||
            lower.endsWith(".opus") || lower.endsWith(".ogg") || lower.endsWith(".wav") || lower.endsWith(".flac")
    }

    private fun isLikelyImageOrAsset(url: String, mime: String): Boolean {
        val lowerUrl = url.lowercase().substringBefore("?").substringBefore("#")
        val lowerMime = mime.lowercase()
        return lowerMime.startsWith("image/") ||
            lowerUrl.endsWith(".jpg") || lowerUrl.endsWith(".jpeg") || lowerUrl.endsWith(".png") ||
            lowerUrl.endsWith(".webp") || lowerUrl.endsWith(".gif") || lowerUrl.endsWith(".svg") ||
            lowerUrl.endsWith(".js") || lowerUrl.endsWith(".css") || lowerUrl.endsWith(".vtt") ||
            lowerUrl.endsWith(".srt")
    }

    private fun extractHtmlOrJsonTitle(body: String): String? {
        val og = OG_TITLE_REGEX_1.find(body)?.groupValues?.getOrNull(1)
            ?: OG_TITLE_REGEX_2.find(body)?.groupValues?.getOrNull(1)
            ?: HTML_TITLE_REGEX.find(body)?.groupValues?.getOrNull(1)
        if (!og.isNullOrBlank()) return og.trim()
        val jsonTitle = JSON_TITLE_REGEX.find(body)?.groupValues?.getOrNull(1)?.trim()
        return jsonTitle?.takeIf { it.isNotBlank() }
    }

    private fun extractOgImage(body: String, baseUrl: String): String? {
        val raw = OG_IMAGE_REGEX_1.find(body)?.groupValues?.getOrNull(1)
            ?: OG_IMAGE_REGEX_2.find(body)?.groupValues?.getOrNull(1)
            ?: return null
        return resolveUrl(baseUrl, httpHelper.cleanExtractedUrl(raw))
    }

    private fun extractTitleFromUrl(url: String): String {
        val seg = runCatching {
            URI(url).path?.substringAfterLast("/")?.substringBeforeLast(".")
        }.getOrNull()?.replace('_', ' ')?.replace('-', ' ')?.trim()
        return seg?.takeIf { it.isNotBlank() && it.length > 2 } ?: "Site B Media"
    }

    private fun collectValidMediaFiles(workDir: File, isAudioOnly: Boolean): List<File> {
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
            .ifBlank { "site_b_media" }
    }

    private fun guessMimeForExt(ext: String?): String {
        return when (ext?.lowercase()?.trim('.')) {
            "mp3" -> "audio/mpeg"
            "m4a", "aac" -> "audio/mp4"
            "ogg", "opus" -> "audio/ogg"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            else -> "video/mp4"
        }
    }

    private fun guessAudioMimeForExt(ext: String?): String {
        return when (ext?.lowercase()?.trim('.')) {
            "mp3" -> "audio/mpeg"
            "ogg", "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            else -> "audio/mp4"
        }
    }

    private fun isAudioOrMergeError(e: Throwable): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("ffmpeg") || msg.contains("ffprobe") ||
            msg.contains("postprocess") || msg.contains("merge") ||
            msg.contains("audio") || msg.contains("mux")
    }

    private fun isTransientNetworkError(e: Throwable): Boolean {
        if (e is MediaDownloadException) return false
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("timed out") || msg.contains("connection reset") ||
            msg.contains("503") || msg.contains("502")
    }

    private fun isFatalNonFallbackError(e: MediaDownloadException): Boolean {
        return e.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED ||
            e.reason == DownloadFailureReason.INSUFFICIENT_STORAGE ||
            e.reason == DownloadFailureReason.STORAGE_PERMISSION_FAILURE ||
            e.reason == DownloadFailureReason.RATE_LIMITED ||
            e.reason == DownloadFailureReason.API_AUTH_OR_CREDENTIAL_REQUIRED
    }

    private fun isDirectMediaAssetUrl(url: String): Boolean {
        val path = url.substringBefore("?").substringBefore("#").lowercase()
        return DIRECT_ASSET_EXTS.any { path.endsWith(it) }
    }

    private fun guessDirectMediaMime(url: String, isAudioOnly: Boolean): String {
        val path = url.substringBefore("?").substringBefore("#").lowercase()
        val ext = path.substringAfterLast(".", "")
        return if (isAudioOnly) guessAudioMimeForExt(ext) else guessMimeForExt(ext)
    }

    companion object {
        private const val EXTRACTION_CACHE_TTL_MS = 60_000L
        private val DIRECT_ASSET_EXTS = setOf(".mp4", ".mkv", ".webm", ".mov", ".m4v", ".mp3", ".m4a", ".wav", ".flac", ".ogg", ".aac")
        private val EXPLICIT_DIM_REGEX = Regex("""(?<!\d)(\d{3,4})\s*[x×]\s*(\d{3,4})(?!\d)""")
        private val RES_8K_REGEX = Regex("""(?:^|[^a-z0-9])(4320p|8k|uhd8k)(?:$|[^a-z0-9])""")
        private val RES_4K_REGEX = Regex("""(?:^|[^a-z0-9])(2160p|2160|4k|uhd)(?:$|[^a-z0-9])""")
        private val RES_1440P_REGEX = Regex("""(?:^|[^a-z0-9])(1440p|1440|2k|qhd)(?:$|[^a-z0-9])""")
        private val RES_1080P_REGEX = Regex("""(?:^|[^a-z0-9])(1080p|1080|fhd|fullhd|full_hd|hd1080)(?:$|[^a-z0-9])""")
        private val RES_720P_REGEX = Regex("""(?:^|[^a-z0-9])(720p|720|hd720)(?:$|[^a-z0-9])""")
        private val RES_540P_REGEX = Regex("""(?:^|[^a-z0-9])(540p)(?:$|[^a-z0-9])""")
        private val RES_480P_REGEX = Regex("""(?:^|[^a-z0-9])(480p|480|sd480)(?:$|[^a-z0-9])""")
        private val RES_360P_REGEX = Regex("""(?:^|[^a-z0-9])(360p|360|sd360)(?:$|[^a-z0-9])""")
        private val RES_240P_REGEX = Regex("""(?:^|[^a-z0-9])(240p)(?:$|[^a-z0-9])""")
        private val RES_HD_TOKEN_REGEX = Regex("""(?:^|[^a-z0-9])(hd|hd_src|high)(?:$|[^a-z0-9])""")
        private val RES_SD_TOKEN_REGEX = Regex("""(?:^|[^a-z0-9])(sd|sd_src|low)(?:$|[^a-z0-9])""")

        private val QUALITY_KEY_NAME_REGEX = Regex(
            """^(4320p?|2160p?|1440p?|1080p?|720p?|540p?|480p?|360p?|240p?|4k|2k|8k|uhd|qhd|fhd|hd|sd|high|medium|low|video|mp4|stream)$""",
            RegexOption.IGNORE_CASE
        )

        private val SOURCE_TAG_REGEX = Regex("""<source\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val VIDEO_TAG_REGEX = Regex("""<video\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val ANCHOR_MEDIA_REGEX = Regex(
            """<a\b([^>]*href=["'][^"']*\.(?:mp4|webm|mkv|mov|m3u8|mpd|mp3|m4a)(?:[?#][^"']*)?["'][^>]*)>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val SCRIPT_BLOCK_REGEX = Regex(
            """<script\b[^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val HTML_ATTR_REGEX = Regex(
            """([a-zA-Z0-9_:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')"""
        )
        private val MANIFEST_URL_REGEX = Regex(
            """https?://[^\s"'<>\\]+\.(?:m3u8|mpd)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
        private val META_VIDEO_REGEXES = listOf(
            Regex("""<meta[^>]+property=["']og:video:secure_url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:secure_url["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+property=["']og:video:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:url["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+property=["']og:video["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+name=["']twitter:player:stream["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        )
        private val JSON_ASSIGNMENT_REGEX = Regex(
            """"?(sources|files|qualities|formats|streams|variants|adaptiveFormats|video_versions|medias)"?\s*[:=]\s*(\[[\s\S]*?\]|\{[\s\S]*?\})"""
        )
        private val QUALITY_KEY_URL_REGEX = Regex(
            """"(4320p|2160p|4k|uhd|1440p|2k|qhd|1080p|fhd|720p|hd_src|hd|480p|sd_src|sd|360p|audio_url|audioUrl|audioSrc)"\s*:\s*"((?:https?:|/)[^"]+)"""",
            RegexOption.IGNORE_CASE
        )

        private val OG_TITLE_REGEX_1 = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val OG_TITLE_REGEX_2 = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:title["']""", RegexOption.IGNORE_CASE)
        private val HTML_TITLE_REGEX = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
        private val JSON_TITLE_REGEX = Regex(""""title"\s*:\s*"([^"]+)"""")
        private val OG_IMAGE_REGEX_1 = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val OG_IMAGE_REGEX_2 = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image["']""", RegexOption.IGNORE_CASE)
    }
}
