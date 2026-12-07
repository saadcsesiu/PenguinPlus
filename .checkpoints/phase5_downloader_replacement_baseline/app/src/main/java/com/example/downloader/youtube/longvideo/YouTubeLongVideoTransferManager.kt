package com.example.downloader.youtube.longvideo

import com.example.downloader.DownloadFailureReason
import com.example.downloader.DownloadPhase
import com.example.downloader.DownloadProgressUpdate
import com.example.downloader.DownloaderLogger
import com.example.downloader.ExtractorGateway
import com.example.downloader.MediaDownloadException
import com.example.downloader.StoragePreflight
import com.example.downloader.YtDlpAndroidGateway
import com.example.downloader.YtDlpEngine
import com.example.downloader.classifyNetworkOrServerException
import com.example.model.PlatformType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

internal data class LongVideoDownloadedTracks(
    val videoFile: File,
    val audioFile: File?,
    val requiresMux: Boolean,
    val wasGatewayCombined: Boolean = false
)

internal class YouTubeLongVideoTransferManager(
    private val ytDlpEngine: YtDlpEngine,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    private val activeHttpCalls = ConcurrentHashMap<String, Call>()
    private val activeHlsProcesses = ConcurrentHashMap<String, Process>()

    suspend fun downloadTracks(
        taskId: String,
        canonicalUrl: String,
        snapshot: YouTubeLongVideoSnapshot,
        plan: YouTubeLongVideoStreamPlan,
        titleHint: String?,
        workDir: File,
        initialProgress: Float,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): LongVideoDownloadedTracks = withContext(Dispatchers.IO) {
        workDir.mkdirs()
        StoragePreflight.ensureSufficientStorage(workDir)

        val videoUrl = plan.videoFormat.streamUrl?.takeIf { it.isNotBlank() }
        val audioUrl = plan.audioFormat?.streamUrl?.takeIf { it.isNotBlank() }

        // Path 1: Direct HTTP/HTTPS OkHttp resumable transfer (fastest & eliminates Python HttpFD stalls)
        if (videoUrl != null && !plan.videoFormat.protocol.isHls && (plan.audioFormat == null || audioUrl != null)) {
            val expectedVideoBytes = plan.videoFormat.fileSizeBytes.coerceAtLeast(0L)
            val expectedAudioBytes = plan.audioFormat?.fileSizeBytes?.coerceAtLeast(0L) ?: 0L
            val knownAggregateTotal = if (expectedVideoBytes > 0L) expectedVideoBytes + expectedAudioBytes else 0L

            DownloaderLogger.info(
                stage = "yt_long_v4_http_transfer_start",
                platform = PlatformType.YOUTUBE,
                url = canonicalUrl,
                details = mapOf(
                    "taskId" to taskId.take(8),
                    "client" to (snapshot.clientProfile ?: "default"),
                    "videoId" to plan.videoFormat.formatId,
                    "audioId" to plan.audioFormat?.formatId,
                    "vProto" to plan.videoFormat.protocol.name,
                    "expectedBytes" to knownAggregateTotal
                )
            )

            val videoStartProgress = maxOf(initialProgress, 0.01f)
            val videoEndProgress = if (audioUrl != null) 0.80f else 0.94f
            val videoTargetFile = File(workDir, "video_track.${plan.videoFormat.ext.ifBlank { "mp4" }}")

            val actualVideoBytes = downloadDirectHttpStream(
                taskId = taskId,
                trackLabel = "video",
                streamUrl = videoUrl,
                headers = plan.videoFormat.httpHeaders,
                destFile = videoTargetFile,
                expectedSizeBytes = expectedVideoBytes,
                aggregateKnownTotal = knownAggregateTotal,
                completedBytesOffset = 0L,
                progressStart = videoStartProgress,
                progressEnd = videoEndProgress,
                activePhase = DownloadPhase.DOWNLOADING_VIDEO,
                onProgress = onProgress,
                isPaused = isPaused
            )

            val audioTrackFormat = plan.audioFormat
            if (audioUrl != null && audioTrackFormat != null) {
                val audioTargetFile = File(workDir, "audio_track.${audioTrackFormat.ext.ifBlank { "m4a" }}")
                val updatedAggregateTotal = actualVideoBytes + expectedAudioBytes
                downloadDirectHttpStream(
                    taskId = taskId,
                    trackLabel = "audio",
                    streamUrl = audioUrl,
                    headers = audioTrackFormat.httpHeaders,
                    destFile = audioTargetFile,
                    expectedSizeBytes = expectedAudioBytes,
                    aggregateKnownTotal = updatedAggregateTotal,
                    completedBytesOffset = actualVideoBytes,
                    progressStart = maxOf(videoEndProgress, initialProgress),
                    progressEnd = 0.93f,
                    activePhase = DownloadPhase.DOWNLOADING_AUDIO,
                    onProgress = onProgress,
                    isPaused = isPaused
                )
                return@withContext LongVideoDownloadedTracks(
                    videoFile = videoTargetFile,
                    audioFile = audioTargetFile,
                    requiresMux = true
                )
            }

            return@withContext LongVideoDownloadedTracks(
                videoFile = videoTargetFile,
                audioFile = null,
                requiresMux = false
            )
        }

        // Path 2: HLS manifest transfer via bundled FFmpeg if only .m3u8 was exposed
        val hlsSourceUrl = (videoUrl ?: plan.videoFormat.manifestUrl)?.takeIf { it.isNotBlank() }
        if (plan.videoFormat.protocol.isHls && hlsSourceUrl != null) {
            val hlsOutput = downloadHlsViaFfmpeg(
                taskId = taskId,
                canonicalUrl = canonicalUrl,
                hlsUrl = hlsSourceUrl,
                durationSeconds = snapshot.durationSeconds,
                headers = plan.videoFormat.httpHeaders,
                destFile = File(workDir, "hls_combined.mp4"),
                initialProgress = initialProgress,
                onProgress = onProgress
            )
            return@withContext LongVideoDownloadedTracks(
                videoFile = hlsOutput,
                audioFile = null,
                requiresMux = false
            )
        }

        // Path 3: Gateway fallback (when snapshot had no direct stream URLs, e.g. stripped snapshots or mock test gateways)
        val combinedFile = downloadViaBoundedGatewayFallback(
            taskId = taskId,
            canonicalUrl = canonicalUrl,
            snapshot = snapshot,
            plan = plan,
            titleHint = titleHint,
            workDir = workDir,
            initialProgress = initialProgress,
            onProgress = onProgress
        )
        return@withContext LongVideoDownloadedTracks(
            videoFile = combinedFile,
            audioFile = null,
            requiresMux = false,
            wasGatewayCombined = true
        )
    }

    fun cancel(taskId: String) {
        activeHttpCalls.remove(taskId)?.cancel()
        activeHlsProcesses.remove(taskId)?.destroyForcibly()
        ytDlpEngine.internalGetGateway().destroyProcess(taskId)
    }

    private suspend fun downloadDirectHttpStream(
        taskId: String,
        trackLabel: String,
        streamUrl: String,
        headers: Map<String, String>,
        destFile: File,
        expectedSizeBytes: Long,
        aggregateKnownTotal: Long,
        completedBytesOffset: Long,
        progressStart: Float,
        progressEnd: Float,
        activePhase: DownloadPhase,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): Long {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        var attempt = 0
        val maxAttempts = 2

        while (true) {
            attempt++
            var transferredThisAttempt = false
            var activeCall: Call? = null
            try {
                if (!coroutineContext.isActive) throw CancellationException("Cancelled")
                val existingBytes = if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L
                val request = buildStreamRequest(streamUrl, headers, resumeFrom = existingBytes)
                val call = httpClient.newCall(request)
                activeCall = call
                activeHttpCalls[taskId] = call

                try {
                    call.execute().use { response ->
                        if (response.code == 416 && existingBytes > 0L) {
                            runCatching { partFile.delete() }
                            throw RangeMismatchException("HTTP 416 range out of sync on $trackLabel")
                        }
                        if (response.code == 403 || response.code == 410) {
                            runCatching { partFile.delete() }
                            throw StreamExpiredOrForbiddenException(
                                response.code,
                                "YouTube stream returned HTTP ${response.code} for $trackLabel."
                            )
                        }
                        if (response.code == 404) {
                            runCatching { partFile.delete() }
                            throw MediaDownloadException(
                                DownloadFailureReason.MEDIA_UNAVAILABLE,
                                "YouTube video stream is unavailable (HTTP 404)."
                            )
                        }
                        if (response.code == 429) {
                            throw MediaDownloadException(
                                DownloadFailureReason.RATE_LIMITED,
                                "YouTube temporarily rate-limited stream requests (HTTP 429)."
                            )
                        }
                        if (!response.isSuccessful) {
                            throw IOException("Unexpected HTTP ${response.code} downloading $trackLabel stream.")
                        }

                        val contentType = response.header("Content-Type")?.lowercase().orEmpty()
                        if (contentType.contains("text/html") || contentType.contains("application/json")) {
                            runCatching { partFile.delete() }
                            throw MediaDownloadException(
                                DownloadFailureReason.UNSUPPORTED_FORMAT,
                                "YouTube returned non-media response ($contentType) instead of $trackLabel stream."
                            )
                        }

                        val body = response.body ?: throw IOException("Empty HTTP body for $trackLabel stream.")
                        val isResuming = response.code == 206 && existingBytes > 0L
                        if (!isResuming && partFile.exists()) {
                            partFile.delete()
                        }

                        val resumeOffset = if (isResuming) existingBytes else 0L
                        val remainingBytes = body.contentLength().coerceAtLeast(0L)
                        val trackTotalBytes = when {
                            remainingBytes > 0L -> resumeOffset + remainingBytes
                            expectedSizeBytes > 0L -> expectedSizeBytes
                            else -> 0L
                        }

                        if (remainingBytes > 0L) {
                            StoragePreflight.ensureSufficientStorage(destFile.parentFile ?: destFile, remainingBytes)
                        }

                        val buffer = ByteArray(32 * 1024)
                        var trackDownloaded = resumeOffset
                        var lastEmitMs = 0L
                        var bytesSinceEmit = 0L

                        // Emit immediate initial progress upon receiving stream headers so UI never lingers in Preparing
                        val initFraction = if (trackTotalBytes > 0L) {
                            (trackDownloaded.toFloat() / trackTotalBytes.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        val initMapped = (progressStart + (progressEnd - progressStart) * initFraction).coerceIn(progressStart, progressEnd)
                        val initialDisplayTotal = maxOf(aggregateKnownTotal, completedBytesOffset + trackTotalBytes, completedBytesOffset + trackDownloaded)
                        onProgress(
                            DownloadProgressUpdate(
                                progress = initMapped,
                                downloadedBytes = completedBytesOffset + trackDownloaded,
                                totalBytes = initialDisplayTotal,
                                speedKbps = 0L,
                                etaSeconds = 0,
                                statusLine = if (trackLabel == "audio") "Downloading audio..." else "Downloading video...",
                                phase = activePhase
                            )
                        )
                        lastEmitMs = System.currentTimeMillis()

                        body.byteStream().use { input ->
                            FileOutputStream(partFile, isResuming).use { output ->
                                while (coroutineContext.isActive) {
                                    if (isPaused()) {
                                        output.flush()
                                        while (isPaused() && coroutineContext.isActive) {
                                            delay(250L)
                                        }
                                        lastEmitMs = System.currentTimeMillis()
                                        bytesSinceEmit = 0L
                                    }
                                    if (!coroutineContext.isActive) throw CancellationException("Cancelled")

                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    trackDownloaded += read
                                    bytesSinceEmit += read
                                    transferredThisAttempt = true

                                    val now = System.currentTimeMillis()
                                    if (now - lastEmitMs >= 200L) {
                                        val elapsedSec = (now - lastEmitMs).coerceAtLeast(1L) / 1000.0
                                        val speedBps = (bytesSinceEmit / elapsedSec).toLong()
                                        val speedKbps = (speedBps / 1024L).coerceAtLeast(0L)
                                        val fraction = if (trackTotalBytes > 0L) {
                                            (trackDownloaded.toFloat() / trackTotalBytes.toFloat()).coerceIn(0f, 1f)
                                        } else {
                                            0.5f
                                        }
                                        val mapped = (progressStart + (progressEnd - progressStart) * fraction)
                                            .coerceIn(progressStart, progressEnd)
                                        val totalToDisplay = maxOf(
                                            aggregateKnownTotal,
                                            completedBytesOffset + trackTotalBytes,
                                            completedBytesOffset + trackDownloaded
                                        )
                                        val remainingAll = (totalToDisplay - (completedBytesOffset + trackDownloaded)).coerceAtLeast(0L)
                                        val etaSec = if (remainingAll > 0L && speedBps > 0L) {
                                            (remainingAll / speedBps).toInt().coerceAtLeast(1)
                                        } else {
                                            0
                                        }

                                        onProgress(
                                            DownloadProgressUpdate(
                                                progress = mapped,
                                                downloadedBytes = completedBytesOffset + trackDownloaded,
                                                totalBytes = totalToDisplay,
                                                speedKbps = speedKbps,
                                                etaSeconds = etaSec,
                                                statusLine = if (trackLabel == "audio") "Downloading audio..." else "Downloading video...",
                                                phase = activePhase
                                            )
                                        )
                                        lastEmitMs = now
                                        bytesSinceEmit = 0L
                                    }
                                }
                                output.flush()
                            }
                        }

                        if (!coroutineContext.isActive) throw CancellationException("Cancelled")
                        if (trackTotalBytes > 0L && partFile.length() < trackTotalBytes) {
                            throw IOException("Truncated $trackLabel stream (${partFile.length()} of $trackTotalBytes bytes).")
                        }
                        if (partFile.length() <= 0L) {
                            throw IOException("Downloaded $trackLabel stream was empty.")
                        }

                        if (destFile.exists()) destFile.delete()
                        if (!partFile.renameTo(destFile)) {
                            partFile.copyTo(destFile, overwrite = true)
                            partFile.delete()
                        }

                        val finalTotal = maxOf(aggregateKnownTotal, completedBytesOffset + destFile.length())
                        onProgress(
                            DownloadProgressUpdate(
                                progress = progressEnd,
                                downloadedBytes = completedBytesOffset + destFile.length(),
                                totalBytes = finalTotal,
                                speedKbps = 0L,
                                etaSeconds = 0,
                                statusLine = if (trackLabel == "audio") "Audio downloaded" else "Video downloaded",
                                phase = activePhase
                            )
                        )
                        return destFile.length()
                    }
                } finally {
                    activeHttpCalls.remove(taskId, call)
                }
            } catch (e: CancellationException) {
                runCatching { partFile.delete() }
                runCatching { destFile.delete() }
                throw e
            } catch (e: StreamExpiredOrForbiddenException) {
                throw e
            } catch (e: MediaDownloadException) {
                runCatching { partFile.delete() }
                throw e
            } catch (e: RangeMismatchException) {
                if (attempt < maxAttempts) {
                    onProgress(
                        DownloadProgressUpdate(
                            progress = progressStart,
                            downloadedBytes = completedBytesOffset,
                            totalBytes = aggregateKnownTotal,
                            speedKbps = 0L,
                            etaSeconds = 0,
                            statusLine = "Restarting $trackLabel stream...",
                            phase = DownloadPhase.RETRYING
                        )
                    )
                    delay(400L)
                    continue
                }
                throw classifyNetworkOrServerException("YouTube", e)
            } catch (e: IOException) {
                if (!coroutineContext.isActive || activeCall?.isCanceled() == true || e.message.equals("Canceled", ignoreCase = true)) {
                    runCatching { partFile.delete() }
                    runCatching { destFile.delete() }
                    throw CancellationException("Download cancelled", e)
                }
                // Only auto-retry on the same URL if transfer had started (so Range resume finishes quickly);
                // zero-byte initial timeouts fail fast so coordinator can switch or fail cleanly.
                if (transferredThisAttempt && attempt < maxAttempts) {
                    onProgress(
                        DownloadProgressUpdate(
                            progress = progressStart,
                            downloadedBytes = completedBytesOffset + partFile.length(),
                            totalBytes = maxOf(aggregateKnownTotal, completedBytesOffset + partFile.length()),
                            speedKbps = 0L,
                            etaSeconds = 0,
                            statusLine = "Resuming $trackLabel stream...",
                            phase = DownloadPhase.RETRYING
                        )
                    )
                    delay(500L)
                    continue
                }
                if (!transferredThisAttempt) {
                    runCatching { partFile.delete() }
                }
                throw classifyNetworkOrServerException("YouTube", e)
            }
        }
    }

    private suspend fun downloadHlsViaFfmpeg(
        taskId: String,
        canonicalUrl: String,
        hlsUrl: String,
        durationSeconds: Int,
        headers: Map<String, String>,
        destFile: File,
        initialProgress: Float,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): File {
        val (ffmpegBin, ldPath) = ytDlpEngine.internalResolveFfmpegPaths()
            ?: throw MediaDownloadException(
                DownloadFailureReason.UNSUPPORTED_FORMAT,
                "FFmpeg native binary is unavailable to download HLS stream."
            )

        runCatching { if (destFile.exists()) destFile.delete() }
        val headerBlock = buildString {
            val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: DEFAULT_YT_UA
            append("User-Agent: ").append(ua).append("\r\n")
            headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", true)) {
                    append(k).append(": ").append(v).append("\r\n")
                }
            }
        }

        val cmd = listOf(
            ffmpegBin.absolutePath,
            "-y",
            "-headers", headerBlock,
            "-i", hlsUrl,
            "-c", "copy",
            "-bsf:a", "aac_adtstoasc",
            "-movflags", "+faststart",
            destFile.absolutePath
        )
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        if (ldPath.isNotBlank()) {
            val prev = pb.environment()["LD_LIBRARY_PATH"].orEmpty()
            pb.environment()["LD_LIBRARY_PATH"] = if (prev.isNotBlank()) "$ldPath:$prev" else ldPath
        }

        onProgress(
            DownloadProgressUpdate(
                progress = maxOf(initialProgress, 0.02f),
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedKbps = 0L,
                etaSeconds = durationSeconds.coerceAtLeast(0),
                statusLine = "Downloading video...",
                phase = DownloadPhase.DOWNLOADING_VIDEO
            )
        )

        val process = pb.start()
        activeHlsProcesses[taskId] = process
        val tailLog = ArrayDeque<String>()
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (!coroutineContext.isActive) {
                        process.destroyForcibly()
                        throw CancellationException("Cancelled")
                    }
                    if (tailLog.size >= 10) tailLog.removeFirst()
                    tailLog.addLast(DownloaderLogger.redactText(line))
                    val sec = parseFfmpegTimeSeconds(line)
                    if (sec != null && durationSeconds > 0) {
                        val frac = (sec / durationSeconds.toDouble()).toFloat().coerceIn(0f, 0.94f)
                        kotlinx.coroutines.runBlocking {
                            onProgress(
                                DownloadProgressUpdate(
                                    progress = maxOf(initialProgress, frac),
                                    downloadedBytes = destFile.length().coerceAtLeast(0L),
                                    totalBytes = 0L,
                                    speedKbps = 0L,
                                    etaSeconds = (durationSeconds - sec.toInt()).coerceAtLeast(0),
                                    statusLine = "Downloading video...",
                                    phase = DownloadPhase.DOWNLOADING_VIDEO
                                )
                            )
                        }
                    }
                }
            }
            val code = process.waitFor()
            if (code != 0 || !destFile.isFile || destFile.length() <= 0L) {
                val msg = tailLog.joinToString(" | ")
                if (msg.contains("403") || msg.contains("410")) {
                    throw StreamExpiredOrForbiddenException(403, "HLS stream denied/expired ($msg)")
                }
                throw IOException("HLS transfer exited with code $code ($msg)")
            }
            return destFile
        } finally {
            activeHlsProcesses.remove(taskId, process)
        }
    }

    private suspend fun downloadViaBoundedGatewayFallback(
        taskId: String,
        canonicalUrl: String,
        snapshot: YouTubeLongVideoSnapshot,
        plan: YouTubeLongVideoStreamPlan,
        titleHint: String?,
        workDir: File,
        initialProgress: Float,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): File {
        val gateway: ExtractorGateway = ytDlpEngine.internalGetGateway()
        gateway.ensureInitialized(ytDlpEngine.internalGetContext())
        val cacheDir = ytDlpEngine.internalEnsurePersistentCacheReady()

        val selector = buildString {
            append(plan.videoFormat.formatId)
            if (plan.audioFormat != null) {
                append("+").append(plan.audioFormat.formatId)
            }
            append("/bestvideo+bestaudio/best")
        }
        val safeTitle = (titleHint ?: snapshot.title).replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "youtube_video" }
        val outTemplate = File(workDir, "${safeTitle}_%(id)s.%(ext)s").absolutePath

        val rawOpts = buildList<Pair<String, String?>> {
            add("--no-playlist" to null)
            add("--no-mtime" to null)
            add("--continue" to null)
            add("--newline" to null)
            add("--restrict-filenames" to null)
            add("--retries" to "2")
            add("--fragment-retries" to "2")
            add("--socket-timeout" to "15")
            add("-o" to outTemplate)
            add("-f" to selector)
            add("--merge-output-format" to "mp4")
            if (!snapshot.clientProfile.isNullOrBlank()) {
                add("--extractor-args" to "youtube:player_client=${snapshot.clientProfile}")
            }
        }
        val effectiveOpts = YtDlpAndroidGateway.appendPersistentCacheDirIfMissing(rawOpts, cacheDir)

        var highestProgress = initialProgress
        val dualStream = plan.audioFormat != null
        var trackIndex = 0
        var lastRawPct = -1f
        var lastEmitMs = 0L

        val exitCode = try {
            gateway.executeDownload(canonicalUrl, taskId, effectiveOpts) { pct, eta, line ->
                val lower = line.lowercase()
                if (lower.contains("[merger]") || lower.contains("merging formats")) {
                    val mergeP = maxOf(highestProgress, 0.94f)
                    highestProgress = mergeP
                    kotlinx.coroutines.runBlocking {
                        onProgress(
                            DownloadProgressUpdate(
                                progress = mergeP,
                                downloadedBytes = 0L,
                                totalBytes = 0L,
                                speedKbps = 0L,
                                etaSeconds = 0,
                                statusLine = "Merging video & audio...",
                                phase = DownloadPhase.MERGING
                            )
                        )
                    }
                    return@executeDownload
                }

                var effectivePct = pct
                if (effectivePct < 0f) {
                    effectivePct = FALLBACK_PCT_REGEX.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: -1f
                }
                if (effectivePct >= 0f) {
                    if (trackIndex == 0) {
                        trackIndex = 1
                    } else if (lastRawPct >= 80f && effectivePct <= 15f) {
                        trackIndex++
                    }
                    lastRawPct = effectivePct
                    val mapped = when {
                        dualStream && trackIndex <= 1 -> (effectivePct / 100f) * 0.80f
                        dualStream -> 0.80f + (effectivePct / 100f) * 0.13f
                        else -> (effectivePct / 100f) * 0.94f
                    }
                    val mono = maxOf(highestProgress, mapped).coerceIn(0f, 0.99f)
                    highestProgress = mono
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 200L || effectivePct >= 99f) {
                        lastEmitMs = now
                        val phase = if (dualStream && trackIndex >= 2) {
                            DownloadPhase.DOWNLOADING_AUDIO
                        } else {
                            DownloadPhase.DOWNLOADING_VIDEO
                        }
                        kotlinx.coroutines.runBlocking {
                            onProgress(
                                DownloadProgressUpdate(
                                    progress = mono,
                                    downloadedBytes = 0L,
                                    totalBytes = 0L,
                                    speedKbps = 0L,
                                    etaSeconds = eta.coerceAtLeast(0L).toInt(),
                                    statusLine = if (phase == DownloadPhase.DOWNLOADING_AUDIO) "Downloading audio..." else "Downloading video...",
                                    phase = phase
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            gateway.destroyProcess(taskId)
            throw e
        } catch (e: Exception) {
            val msg = e.message?.lowercase().orEmpty()
            if (msg.contains("403") || msg.contains("410") || msg.contains("forbidden")) {
                throw StreamExpiredOrForbiddenException(403, e.message ?: "HTTP 403", e)
            }
            throw ytDlpEngine.internalClassifyFailure(PlatformType.YOUTUBE, e)
        }

        if (exitCode != 0) {
            throw MediaDownloadException(
                DownloadFailureReason.EXTRACTION_FAILURE,
                "YouTube stream download failed with exit code $exitCode."
            )
        }

        val produced = workDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 0L &&
                    !file.name.endsWith(".part", ignoreCase = true) &&
                    !file.name.endsWith(".ytdl", ignoreCase = true) &&
                    !file.name.endsWith(".temp", ignoreCase = true)
            }
            ?.maxByOrNull { it.length() }
            ?: throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "YouTube download finished without producing a valid media file."
            )
        return produced
    }

    private fun buildStreamRequest(
        url: String,
        headers: Map<String, String>,
        resumeFrom: Long
    ): Request {
        val builder = Request.Builder().url(url)
        val hasUa = headers.keys.any { it.equals("User-Agent", ignoreCase = true) }
        if (!hasUa) {
            builder.header("User-Agent", DEFAULT_YT_UA)
        }
        headers.forEach { (k, v) ->
            if (v.isNotBlank() && !k.equals("Range", ignoreCase = true)) {
                builder.header(k, v)
            }
        }
        if (resumeFrom > 0L) {
            builder.header("Range", "bytes=$resumeFrom-")
        }
        return builder.build()
    }

    private fun parseFfmpegTimeSeconds(line: String): Double? {
        val m = FFMPEG_TIME_REGEX.find(line) ?: return null
        val h = m.groupValues[1].toDoubleOrNull() ?: return null
        val min = m.groupValues[2].toDoubleOrNull() ?: return null
        val sec = m.groupValues[3].toDoubleOrNull() ?: return null
        return h * 3600.0 + min * 60.0 + sec
    }

    private class RangeMismatchException(message: String) : IOException(message)

    companion object {
        private const val DEFAULT_YT_UA =
            "com.google.android.apps.youtube.vr.classic/1.60.19 (Linux; U; Android 12L; Quest 3 Build/SQ3A.220605.009.A1)"
        private val FALLBACK_PCT_REGEX = Regex("""\[download\]\s+(\d+(?:\.\d+)?)%""", RegexOption.IGNORE_CASE)
        private val FFMPEG_TIME_REGEX = Regex("""time=(\d+):(\d+):(\d+(?:\.\d+)?)""")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}
