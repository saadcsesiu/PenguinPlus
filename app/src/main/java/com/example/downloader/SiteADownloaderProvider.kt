package com.example.downloader

import com.example.converter.VideoToMp4Engine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Site A universal media & document downloader provider.
 * Supports direct media/documents with HTTP Range resume, webpage inspection,
 * HLS (.m3u8) & MPEG-DASH (.mpd) non-DRM manifest parsing & yt-dlp/FFmpeg muxing,
 * yt-dlp extraction fallback for JS-powered video sites, and optional
 * Video-to-MP4 post-conversion for non-MP4 direct videos.
 */
class SiteADownloaderProvider(
    private val ytDlpEngine: YtDlpEngine,
    private val httpHelper: HttpMediaHelper,
    private val videoConverter: VideoToMp4Engine? = null
) : MediaProvider {

    val inspector = SiteAMediaInspector(httpHelper)
    private val activeFfmpegProcesses = ConcurrentHashMap<String, Process>()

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
            val inspectedResult = runCatching { inspector.inspectUrl(validation.normalizedUrl) }
            val detected = inspectedResult.getOrDefault(emptyList())
            if (detected.isNotEmpty() && detected.all { it.isDrmProtected }) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    detected.first().drmMessage ?: "Detected stream is DRM-protected and cannot be downloaded."
                )
            }
            val playable = detected.filter { !it.isDrmProtected }

            if (hasPrimaryMediaForSubCategory(playable, subCategory)) {
                val primary = pickBestCandidate(playable, subCategory)
                return@runCatching metadataFromDetected(validation.normalizedUrl, subCategory, playable, primary)
            }

            // Fallback to yt-dlp extraction when static HTML had only poster images,
            // JS-rendered video, or direct HTML probing returned an error/empty result.
            val ytMeta = runCatching {
                ytDlpEngine.fetchMetadata(validation.normalizedUrl, platform, subCategory)
            }
            ytMeta.getOrNull()?.let { meta ->
                if (!meta.directStreamUrl.isNullOrBlank() || meta.availableFormats.isNotEmpty()) {
                    return@runCatching meta
                }
            }

            if (playable.isNotEmpty()) {
                val primary = pickBestCandidate(playable, subCategory)
                return@runCatching metadataFromDetected(validation.normalizedUrl, subCategory, playable, primary)
            }

            inspectedResult.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
                if (err is MediaDownloadException) throw err
            }
            ytMeta.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
            }
            throw MediaDownloadException(
                DownloadFailureReason.EXTRACTION_FAILURE,
                "No downloadable video, audio, image, manifest, or document found at this URL."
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

        val inspectedResult = runCatching { inspector.inspectUrl(validation.normalizedUrl) }
        val detected = inspectedResult.getOrDefault(emptyList())
        if (detected.isNotEmpty() && detected.all { it.isDrmProtected }) {
            throw MediaDownloadException(
                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                detected.first().drmMessage ?: "This stream is DRM-protected and cannot be downloaded."
            )
        }
        val playable = detected.filter { !it.isDrmProtected }
        val convertToMp4 = subCategory.contains("MP4", ignoreCase = true)

        if (hasPrimaryMediaForSubCategory(playable, subCategory)) {
            val target = pickBestCandidate(playable, subCategory)
            val directAttempt = runCatching {
                downloadDetectedMedia(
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
            if (directAttempt.isSuccess) {
                return directAttempt.getOrThrow()
            }
            val directErr = directAttempt.exceptionOrNull()!!
            if (directErr is CancellationException || isDrmError(directErr)) {
                throw directErr
            }
            // If static extraction hit an expired/protected tag inside an HTML page,
            // let yt-dlp extract the real stream before surfacing the failure.
            if (target.url != validation.normalizedUrl) {
                cleanWorkDir(workDir)
                val ytFallback = runCatching {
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
                if (ytFallback.isSuccess) {
                    return ytFallback.getOrThrow()
                }
            }
            throw directErr
        }

        // Static inspection found no primary video/audio/manifest (or only poster images):
        // attempt full yt-dlp extraction before falling back to images/error.
        val ytAttempt = runCatching {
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
        if (ytAttempt.isSuccess) {
            return ytAttempt.getOrThrow()
        }
        val ytErr = ytAttempt.exceptionOrNull()!!
        if (ytErr is CancellationException || isDrmError(ytErr)) {
            throw ytErr
        }

        if (playable.isNotEmpty()) {
            cleanWorkDir(workDir)
            val fallbackTarget = pickBestCandidate(playable, subCategory)
            return downloadDetectedMedia(
                taskId = taskId,
                media = fallbackTarget,
                resolution = resolution,
                titleHint = titleHint ?: fallbackTarget.title,
                convertToMp4 = convertToMp4,
                workDir = workDir,
                onProgress = onProgress,
                isPaused = isPaused
            )
        }

        inspectedResult.exceptionOrNull()?.let { err ->
            if (err is CancellationException) throw err
            if (err is MediaDownloadException) throw err
        }
        if (ytErr is MediaDownloadException) throw ytErr
        throw MediaDownloadException(
            DownloadFailureReason.EXTRACTION_FAILURE,
            ytErr.message ?: "No downloadable media, stream, or document found at this URL.",
            ytErr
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
            val checked = runCatching {
                inspector.inspectHlsManifest(media.url, media.headers, media.title)
            }
            val drm = checked.getOrNull()?.firstOrNull { it.isDrmProtected }
            if (drm != null) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    drm.drmMessage ?: "HLS stream is DRM-protected."
                )
            }
            checked.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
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
            val checked = runCatching {
                inspector.inspectDashManifest(media.url, media.headers, media.title)
            }
            val drm = checked.getOrNull()?.firstOrNull { it.isDrmProtected }
            if (drm != null) {
                throw MediaDownloadException(
                    DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                    drm.drmMessage ?: "MPEG-DASH stream is DRM-protected."
                )
            }
            checked.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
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
        val safeBase = sanitizeBaseTitle(titleHint ?: media.title)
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
        val resolvedUa = headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: HttpMediaHelper.MOBILE_USER_AGENT
        val extraOpts = buildList {
            add("--user-agent" to resolvedUa)
            headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true) && v.isNotBlank()) {
                    add("--add-header" to "$k:$v")
                }
            }
        }
        val ytResult = runCatching {
            ytDlpEngine.download(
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
        if (ytResult.isSuccess) {
            return ytResult.getOrThrow()
        }
        val ytErr = ytResult.exceptionOrNull()!!
        if (ytErr is CancellationException || isDrmError(ytErr)) {
            throw ytErr
        }

        // Direct FFmpeg adaptive fallback when yt-dlp cannot process the raw HLS/DASH stream
        cleanWorkDir(workDir)
        val ffmpegOutput = downloadAdaptiveWithFfmpegFallback(
            taskId = taskId,
            streamUrl = streamUrl,
            headers = headers,
            resolvedUserAgent = resolvedUa,
            outputFile = File(workDir, "${sanitizeBaseTitle(titleHint)}.mp4"),
            onProgress = onProgress
        )
        if (ffmpegOutput != null) {
            MediaIntegrityValidator.validateStagedMedia(ffmpegOutput, "video/mp4", expectAudioOnly = false)
            val probe = ytDlpEngine.probeMedia(ffmpegOutput)
            return MediaDownloadResult(
                artifacts = listOf(
                    DownloadedFileArtifact(
                        stagedFile = ffmpegOutput,
                        title = titleHint,
                        mimeType = "video/mp4",
                        ext = "mp4",
                        fileSizeBytes = ffmpegOutput.length(),
                        durationSeconds = (probe.durationMs / 1000L).toInt().coerceAtLeast(0),
                        actualWidth = probe.width,
                        actualHeight = probe.height,
                        hasAudioTrack = probe.hasAudio
                    )
                )
            )
        }
        throw ytErr
    }

    private suspend fun downloadAdaptiveWithFfmpegFallback(
        taskId: String,
        streamUrl: String,
        headers: Map<String, String>,
        resolvedUserAgent: String,
        outputFile: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val paths = resolveFfmpegPaths() ?: return@withContext null
        outputFile.parentFile?.mkdirs()

        onProgress(
            DownloadProgressUpdate(
                progress = 0.15f,
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedKbps = 0L,
                etaSeconds = 0,
                statusLine = "Muxing adaptive stream via FFmpeg...",
                phase = DownloadPhase.MERGING
            )
        )

        val headerLines = buildString {
            append("User-Agent: ").append(resolvedUserAgent).append("\r\n")
            headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true) && v.isNotBlank()) {
                    append(k).append(": ").append(v).append("\r\n")
                }
            }
        }

        val copyArgs = listOf(
            "-headers", headerLines,
            "-i", streamUrl,
            "-map", "0:v:0",
            "-map", "0:a?",
            "-c", "copy",
            "-bsf:a", "aac_adtstoasc",
            "-movflags", "+faststart",
            outputFile.absolutePath
        )
        var exit = runFfmpeg(taskId, paths, copyArgs)
        if (exit != 0 || !outputFile.exists() || outputFile.length() <= 0L) {
            runCatching { outputFile.delete() }
            val transcodeArgs = listOf(
                "-headers", headerLines,
                "-i", streamUrl,
                "-map", "0:v:0",
                "-map", "0:a?",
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
            exit = runFfmpeg(taskId, paths, transcodeArgs)
        }
        if (exit == 0 && outputFile.exists() && outputFile.length() > 0L) outputFile else null
    }

    private suspend fun runFfmpeg(
        taskId: String,
        paths: VideoToMp4Engine.FfmpegPaths,
        args: List<String>
    ): Int {
        val cmd = listOf(paths.ffmpegBin.absolutePath, "-y") + args
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        if (paths.ldLibraryPath.isNotBlank()) {
            val prev = pb.environment()["LD_LIBRARY_PATH"].orEmpty()
            pb.environment()["LD_LIBRARY_PATH"] = if (prev.isNotBlank()) {
                "${paths.ldLibraryPath}:$prev"
            } else {
                paths.ldLibraryPath
            }
        }
        val appContext = ytDlpEngine.appContext
        appContext.cacheDir.absolutePath.takeIf { it.isNotBlank() }?.let { pb.environment()["TMPDIR"] = it }
        appContext.filesDir.absolutePath.takeIf { it.isNotBlank() }?.let { pb.environment()["HOME"] = it }

        val process = pb.start()
        activeFfmpegProcesses[taskId] = process
        return try {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (currentCoroutineContext().isActive && reader.readLine() != null) {
                    // Drain combined stream output cleanly
                }
            }
            if (!currentCoroutineContext().isActive) {
                process.destroyForcibly()
                throw CancellationException("Download cancelled")
            }
            process.waitFor()
        } finally {
            activeFfmpegProcesses.remove(taskId)
        }
    }

    private fun resolveFfmpegPaths(): VideoToMp4Engine.FfmpegPaths? {
        return runCatching {
            val appContext = ytDlpEngine.appContext.applicationContext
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

    override suspend fun cancel(taskId: String) {
        ytDlpEngine.cancel(taskId)
        videoConverter?.cancel(taskId)
        activeFfmpegProcesses.remove(taskId)?.let { proc ->
            runCatching { proc.destroy() }
            runCatching { proc.destroyForcibly() }
        }
    }

    private fun metadataFromDetected(
        normalizedUrl: String,
        subCategory: String,
        playable: List<SiteADetectedMedia>,
        primary: SiteADetectedMedia
    ): ResolvedMediaMetadata {
        return ResolvedMediaMetadata(
            title = primary.title,
            platform = platform,
            subCategory = subCategory,
            originalUrl = normalizedUrl,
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

    private fun hasPrimaryMediaForSubCategory(
        items: List<SiteADetectedMedia>,
        subCategory: String
    ): Boolean {
        if (items.isEmpty()) return false
        if (subCategory.contains("Direct", ignoreCase = true) ||
            subCategory.contains("Doc", ignoreCase = true)
        ) {
            return true
        }
        return items.any {
            it.kind == SiteAMediaKind.VIDEO ||
                it.kind == SiteAMediaKind.HLS_STREAM ||
                it.kind == SiteAMediaKind.DASH_STREAM ||
                it.kind == SiteAMediaKind.AUDIO ||
                it.kind == SiteAMediaKind.DOCUMENT
        }
    }

    private fun isDrmError(err: Throwable): Boolean {
        if (err is MediaDownloadException && err.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED) {
            return err.message?.contains("drm", ignoreCase = true) == true
        }
        return false
    }

    private fun sanitizeBaseTitle(rawTitle: String): String {
        return rawTitle
            .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "site_a_media" }
    }

    private fun cleanWorkDir(workDir: File) {
        workDir.listFiles()?.forEach { child ->
            runCatching {
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
        }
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
