package com.example.downloader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shared OkHttp downloader and public HTML/OpenGraph inspector used for direct
 * media URLs and legitimate public-page fallback (when no authenticated cookie or
 * private endpoint is required).
 */
class HttpMediaHelper(
    private val httpClient: OkHttpClient = defaultClient()
) {
    data class HttpStreamCandidate(
        val url: String,
        val mimeType: String,
        val title: String? = null
    )

    data class PublicPageMetadata(
        val title: String?,
        val thumbnailUrl: String?,
        val mediaCandidates: List<HttpStreamCandidate>,
        val loginWallDetected: Boolean = false,
        val finalUrl: String? = null
    )

    data class HttpTextResponse(
        val code: Int,
        val finalUrl: String,
        val contentType: String,
        val body: String,
        val setCookies: List<String> = emptyList()
    )

    data class HttpProbeResult(
        val finalUrl: String,
        val statusCode: Int,
        val contentType: String,
        val contentLength: Long,
        val acceptRanges: Boolean,
        val fileNameHint: String?
    )

    suspend fun probeRemoteResource(
        url: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpProbeResult = withContext(Dispatchers.IO) {
        val headReq = Request.Builder()
            .url(url)
            .head()
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("Accept", "*/*")
            .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
            .build()

        val headResult = runCatching {
            httpClient.newCall(headReq).execute().use { resp ->
                if (resp.code in 200..299) {
                    val ct = resp.header("Content-Type")?.substringBefore(";")?.trim()?.lowercase().orEmpty()
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val acceptRanges = resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                    val dispName = parseContentDispositionFilename(resp.header("Content-Disposition"))
                    return@runCatching HttpProbeResult(
                        finalUrl = resp.request.url.toString(),
                        statusCode = resp.code,
                        contentType = ct,
                        contentLength = len,
                        acceptRanges = acceptRanges,
                        fileNameHint = dispName
                    )
                }
                null
            }
        }.getOrNull()

        if (headResult != null) return@withContext headResult

        // Fallback to ranged GET 0-0 when servers reject HEAD (405/403/501)
        val getReq = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("Accept", "*/*")
            .header("Range", "bytes=0-0")
            .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
            .build()

        httpClient.newCall(getReq).execute().use { resp ->
            val ct = resp.header("Content-Type")?.substringBefore(";")?.trim()?.lowercase().orEmpty()
            val contentRange = resp.header("Content-Range")
            val totalFromRange = contentRange?.substringAfter("/", "")?.toLongOrNull() ?: -1L
            val len = if (totalFromRange > 0L) totalFromRange else (resp.header("Content-Length")?.toLongOrNull() ?: -1L)
            val acceptRanges = resp.code == 206 || resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
            val dispName = parseContentDispositionFilename(resp.header("Content-Disposition"))
            HttpProbeResult(
                finalUrl = resp.request.url.toString(),
                statusCode = resp.code,
                contentType = ct,
                contentLength = len,
                acceptRanges = acceptRanges,
                fileNameHint = dispName
            )
        }
    }

    suspend fun fetchTextWithHeaders(
        url: String,
        userAgent: String = MOBILE_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        maxChars: Int = MAX_HTML_READ_CHARS
    ): HttpTextResponse {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .apply {
                headers.forEach { (k, v) -> header(k, v) }
            }
            .build()

        return suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            val ct = resp.header("Content-Type")?.substringBefore(";")?.trim()?.lowercase().orEmpty()
                            val text = resp.body?.string()?.take(maxChars).orEmpty()
                            if (cont.isActive) {
                                cont.resume(
                                    HttpTextResponse(
                                        code = resp.code,
                                        finalUrl = resp.request.url.toString(),
                                        contentType = ct,
                                        body = text,
                                        setCookies = resp.headers("Set-Cookie")
                                    )
                                )
                            }
                        }
                    } catch (e: Exception) {
                        if (cont.isActive) {
                            cont.resumeWithException(e)
                        }
                    }
                }
            })
        }
    }

    private fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""filename\*?=(?:UTF-8'')?["']?([^"';]+)["']?""", RegexOption.IGNORE_CASE).find(header)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    suspend fun resolveRedirectUrl(
        url: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .apply {
                extraHeaders.forEach { (k, v) -> header(k, v) }
            }
            .build()

        return suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            val resolved = resp.request.url.toString()
                            if (cont.isActive) {
                                cont.resume(resolved)
                            }
                        }
                    } catch (e: Exception) {
                        if (cont.isActive) {
                            cont.resumeWithException(e)
                        }
                    }
                }
            })
        }
    }

    suspend fun inspectPublicPage(
        url: String,
        preferImage: Boolean,
        extraHeaders: Map<String, String> = emptyMap(),
        includeAvatarImages: Boolean = false
    ): PublicPageMetadata = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .apply {
                extraHeaders.forEach { (k, v) -> header(k, v) }
            }
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val finalUrl = resp.request.url.toString()
            val loginWall = finalUrl.contains("accounts/login", ignoreCase = true) ||
                finalUrl.contains("/login", ignoreCase = true) ||
                finalUrl.contains("/challenge/", ignoreCase = true) ||
                finalUrl.contains("/checkpoint/", ignoreCase = true) ||
                resp.code == 401 || resp.code == 403

            if (!resp.isSuccessful) {
                if (loginWall) {
                    return@withContext PublicPageMetadata(
                        title = null,
                        thumbnailUrl = null,
                        mediaCandidates = emptyList(),
                        loginWallDetected = true,
                        finalUrl = finalUrl
                    )
                }
                if (resp.code == 429) {
                    throw IOException("Rate limit reached (HTTP 429). Please wait and try again.")
                }
                if (resp.code == 404) {
                    throw IllegalStateException("Media not found or has been deleted (HTTP 404).")
                }
                throw IOException("Server returned HTTP ${resp.code}.")
            }

            val contentType = resp.header("Content-Type")
                ?.substringBefore(";")
                ?.trim()
                ?.lowercase()
                .orEmpty()

            if (isSupportedDirectMime(contentType, finalUrl)) {
                val normalizedMime = normalizeMimeType(contentType, finalUrl)
                return@withContext PublicPageMetadata(
                    title = null,
                    thumbnailUrl = if (normalizedMime.startsWith("image/")) finalUrl else null,
                    mediaCandidates = listOf(HttpStreamCandidate(finalUrl, normalizedMime)),
                    loginWallDetected = false,
                    finalUrl = finalUrl
                )
            }

            if (contentType.contains("html") || contentType.contains("text") || contentType.contains("json")) {
                val html = resp.body?.string()?.take(MAX_HTML_READ_CHARS).orEmpty()
                val title = extractMetaTag(html, "og:title") ?: extractHtmlTitle(html)
                val thumb = extractMetaTag(html, "og:image")
                val tiktokParsed = if (finalUrl.contains("tiktok.com", ignoreCase = true)) {
                    extractTikTokHydrationData(html)
                } else {
                    null
                }
                val htmlCandidates = extractMediaCandidatesFromHtml(
                    html = html,
                    preferImage = preferImage,
                    includeAvatarImages = includeAvatarImages
                )
                val combinedCandidates = (tiktokParsed?.candidates.orEmpty() + htmlCandidates)
                    .distinctBy { it.url }

                val looksLikeLogin = loginWall ||
                    tiktokParsed?.blockedByChallenge == true ||
                    (combinedCandidates.isEmpty() && (
                        html.contains("loginForm", ignoreCase = true) ||
                            html.contains("accounts/login", ignoreCase = true) ||
                            html.contains("LoginAndSignupPage", ignoreCase = true) ||
                            html.contains("captcha-disable-scroll", ignoreCase = true)
                        ))
                return@withContext PublicPageMetadata(
                    title = tiktokParsed?.title ?: title,
                    thumbnailUrl = tiktokParsed?.thumbnailUrl ?: thumb,
                    mediaCandidates = combinedCandidates,
                    loginWallDetected = looksLikeLogin,
                    finalUrl = finalUrl
                )
            }

            PublicPageMetadata(null, null, emptyList(), loginWallDetected = false, finalUrl = finalUrl)
        }
    }

    suspend fun downloadToFile(
        mediaUrl: String,
        destFile: File,
        expectedTitle: String?,
        fallbackMime: String = "video/mp4",
        extraHeaders: Map<String, String> = emptyMap(),
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean,
        enableSegmentedRange: Boolean = false
    ): DownloadedFileArtifact = withContext(Dispatchers.IO) {
        var attempt = 0
        val maxAttempts = 3
        val partFile = File(destFile.parentFile, "${destFile.nameWithoutExtension}.part")
        var activeFinalFile: File = destFile

        while (true) {
            attempt++
            try {
                destFile.parentFile?.mkdirs()
                StoragePreflight.ensureSufficientStorage(destFile.parentFile ?: destFile)

                val existingBytes = if (partFile.exists() && partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L
                if (enableSegmentedRange && attempt == 1 && existingBytes == 0L) {
                    val segmentedArtifact = tryDownloadSegmentedParallel(
                        mediaUrl = mediaUrl,
                        destFile = destFile,
                        partFile = partFile,
                        expectedTitle = expectedTitle,
                        fallbackMime = fallbackMime,
                        extraHeaders = extraHeaders,
                        onProgress = onProgress,
                        isPaused = isPaused
                    )
                    if (segmentedArtifact != null) {
                        return@withContext segmentedArtifact
                    }
                }

                val requestBuilder = Request.Builder()
                    .url(mediaUrl)
                    .header("User-Agent", MOBILE_USER_AGENT)
                    .header("Accept", "*/*")
                    .apply {
                        extraHeaders.forEach { (k, v) -> header(k, v) }
                        if (existingBytes > 0L) {
                            header("Range", "bytes=$existingBytes-")
                        }
                    }

                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code == 416 && existingBytes > 0L) {
                        // Partial buffer out of sync with server; reset and retry cleanly.
                        partFile.delete()
                        throw IOException("Range mismatch (HTTP 416); retrying from start.")
                    }
                    if (!response.isSuccessful) {
                        when (response.code) {
                            401, 403 -> throw MediaDownloadException(
                                DownloadFailureReason.PRIVATE_OR_RESTRICTED,
                                "Media link expired or access was denied (HTTP ${response.code})."
                            )
                            404, 410 -> throw MediaDownloadException(
                                DownloadFailureReason.MEDIA_UNAVAILABLE,
                                "Media stream is no longer available (HTTP ${response.code})."
                            )
                            429 -> throw MediaDownloadException(
                                DownloadFailureReason.RATE_LIMITED,
                                "Server rate-limited download request (HTTP 429)."
                            )
                            in 500..599 -> throw IOException("Provider server returned temporary HTTP ${response.code}.")
                            else -> throw IOException("Server returned HTTP ${response.code}.")
                        }
                    }

                    val body = response.body ?: throw IOException("Empty media response.")
                    val rawMime = response.header("Content-Type")
                        ?.substringBefore(";")
                        ?.trim()
                        ?.lowercase()
                        ?: fallbackMime

                    if (!isSupportedDirectMime(rawMime, mediaUrl, fallbackMime)) {
                        throw MediaDownloadException(
                            DownloadFailureReason.UNSUPPORTED_FORMAT,
                            "URL returned unsupported content ($rawMime) instead of downloadable media."
                        )
                    }

                    val finalMime = normalizeMimeType(rawMime, mediaUrl, fallbackMime)
                    val ext = extensionForMime(finalMime)
                    val finalFile = if (destFile.extension.equals(ext, ignoreCase = true)) {
                        destFile
                    } else {
                        File(destFile.parentFile, "${destFile.nameWithoutExtension}.$ext")
                    }
                    activeFinalFile = finalFile

                    val isPartialResume = response.code == 206 && existingBytes > 0L
                    if (!isPartialResume && partFile.exists()) {
                        partFile.delete()
                    }
                    val resumeOffset = if (isPartialResume) existingBytes else 0L
                    val remainingLength = body.contentLength().coerceAtLeast(0L)
                    val totalBytes = if (remainingLength > 0L) resumeOffset + remainingLength else 0L

                    if (remainingLength > 0L) {
                        StoragePreflight.ensureSufficientStorage(
                            destFile.parentFile ?: destFile,
                            expectedBytes = remainingLength
                        )
                    }

                    val buffer = ByteArray(128 * 1024)
                    var downloaded = resumeOffset
                    var lastTickMs = 0L
                    var bytesSinceLastTick = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(partFile, isPartialResume).use { output ->
                            while (coroutineContext.isActive) {
                                if (isPaused()) {
                                    output.flush()
                                    while (isPaused() && coroutineContext.isActive) {
                                        delay(250)
                                    }
                                }
                                if (!coroutineContext.isActive) {
                                    throw CancellationException("Download cancelled")
                                }

                                val read = input.read(buffer)
                                if (read == -1) break

                                output.write(buffer, 0, read)
                                downloaded += read
                                bytesSinceLastTick += read

                                val now = System.currentTimeMillis()
                                if (now - lastTickMs >= 220L) {
                                    val elapsedSec = ((now - lastTickMs).coerceAtLeast(1L)) / 1000.0
                                    val speedBps = if (lastTickMs == 0L) 0L else (bytesSinceLastTick / elapsedSec).toLong()
                                    val speedKbps = (speedBps / 1024L).coerceAtLeast(0L)
                                    val progress = if (totalBytes > 0L) {
                                        (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)
                                    } else {
                                        0.5f
                                    }
                                    val etaSec = if (totalBytes > downloaded && speedBps > 0L) {
                                        ((totalBytes - downloaded) / speedBps).toInt().coerceAtLeast(1)
                                    } else {
                                        0
                                    }

                                    onProgress(
                                        DownloadProgressUpdate(
                                            progress = progress,
                                            downloadedBytes = downloaded,
                                            totalBytes = if (totalBytes > 0L) totalBytes else downloaded,
                                            speedKbps = speedKbps,
                                            etaSeconds = etaSec
                                        )
                                    )
                                    lastTickMs = now
                                    bytesSinceLastTick = 0L
                                }
                            }
                            output.flush()
                        }
                    }

                    if (!coroutineContext.isActive) {
                        throw CancellationException("Download cancelled")
                    }
                    if (totalBytes > 0L && partFile.length() < totalBytes) {
                        throw IOException("Download truncated at ${partFile.length()} of $totalBytes bytes.")
                    }

                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }

                    MediaIntegrityValidator.validateStagedMedia(
                        file = finalFile,
                        expectedMime = finalMime,
                        expectAudioOnly = finalMime.startsWith("audio/")
                    )

                    val title = expectedTitle?.takeIf { it.isNotBlank() } ?: finalFile.nameWithoutExtension
                    return@withContext DownloadedFileArtifact(
                        stagedFile = finalFile,
                        title = title,
                        mimeType = finalMime,
                        ext = ext,
                        fileSizeBytes = finalFile.length()
                    )
                }
            } catch (e: CancellationException) {
                runCatching { partFile.delete() }
                runCatching { destFile.delete() }
                runCatching { activeFinalFile.delete() }
                throw e
            } catch (e: IOException) {
                // Keep partFile for Range resume on transient IOException unless final attempt failed
                if (attempt < maxAttempts) {
                    delay(800L * attempt)
                    continue
                }
                runCatching { partFile.delete() }
                runCatching { destFile.delete() }
                runCatching { activeFinalFile.delete() }
                throw classifyNetworkOrServerException("Media server", e)
            } catch (e: MediaDownloadException) {
                runCatching { partFile.delete() }
                runCatching { destFile.delete() }
                runCatching { activeFinalFile.delete() }
                throw e
            }
        }

        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException("Download aborted.")
    }

    private suspend fun tryDownloadSegmentedParallel(
        mediaUrl: String,
        destFile: File,
        partFile: File,
        expectedTitle: String?,
        fallbackMime: String,
        extraHeaders: Map<String, String>,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): DownloadedFileArtifact? {
        val headReq = Request.Builder()
            .url(mediaUrl)
            .head()
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("Accept", "*/*")
            .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
            .build()

        var contentLength = -1L
        var rawMime = fallbackMime
        var acceptsRanges = false
        val probeOk = runCatching {
            httpClient.newCall(headReq).execute().use { resp ->
                if (resp.code == 429) {
                    throw MediaDownloadException(
                        DownloadFailureReason.RATE_LIMITED,
                        "Server rate-limited download request (HTTP 429)."
                    )
                }
                if (resp.code !in 200..299) return@use false
                contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                rawMime = resp.header("Content-Type")
                    ?.substringBefore(";")
                    ?.trim()
                    ?.lowercase()
                    ?.takeIf { it.isNotBlank() }
                    ?: fallbackMime
                acceptsRanges = resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                true
            }
        }
        val probeErr = probeOk.exceptionOrNull()
        if (probeErr is MediaDownloadException) throw probeErr
        if (probeOk.getOrNull() != true || !acceptsRanges || contentLength < SEGMENTED_MIN_BYTES) {
            return null
        }
        if (!isSupportedDirectMime(rawMime, mediaUrl, fallbackMime)) {
            return null
        }

        val finalMime = normalizeMimeType(rawMime, mediaUrl, fallbackMime)
        val ext = extensionForMime(finalMime)
        val finalFile = if (destFile.extension.equals(ext, ignoreCase = true)) {
            destFile
        } else {
            File(destFile.parentFile, "${destFile.nameWithoutExtension}.$ext")
        }

        StoragePreflight.ensureSufficientStorage(
            destFile.parentFile ?: destFile,
            expectedBytes = contentLength
        )

        val workerCount = SEGMENTED_WORKER_COUNT
        val chunkSize = contentLength / workerCount
        if (chunkSize <= 0L) return null

        val downloadedCounter = AtomicLong(0L)
        val activeCalls = CopyOnWriteArrayList<Call>()
        val startedAtMs = System.currentTimeMillis()
        val lastProgressTickMs = AtomicLong(0L)

        runCatching {
            if (partFile.exists()) partFile.delete()
            RandomAccessFile(partFile, "rw").use { it.setLength(contentLength) }

            coroutineScope {
                val jobs = (0 until workerCount).map { idx ->
                    val start = idx * chunkSize
                    val end = if (idx == workerCount - 1) contentLength - 1L else ((idx + 1) * chunkSize) - 1L
                    async(Dispatchers.IO) {
                        val rangeReq = Request.Builder()
                            .url(mediaUrl)
                            .header("User-Agent", MOBILE_USER_AGENT)
                            .header("Accept", "*/*")
                            .header("Range", "bytes=$start-$end")
                            .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
                            .build()
                        val call = httpClient.newCall(rangeReq)
                        activeCalls.add(call)
                        try {
                            call.execute().use { resp ->
                                if (resp.code == 429) {
                                    throw MediaDownloadException(
                                        DownloadFailureReason.RATE_LIMITED,
                                        "Server rate-limited download request (HTTP 429)."
                                    )
                                }
                                if (resp.code != 206) {
                                    throw IOException("Range slice $idx rejected with HTTP ${resp.code}.")
                                }
                                val stream = resp.body?.byteStream() ?: throw IOException("Empty range body.")
                                val buf = ByteArray(128 * 1024)
                                var offset = start
                                RandomAccessFile(partFile, "rw").use { raf ->
                                    raf.seek(start)
                                    stream.use { input ->
                                        while (coroutineContext.isActive) {
                                            if (isPaused()) {
                                                while (isPaused() && coroutineContext.isActive) {
                                                    delay(250)
                                                }
                                            }
                                            if (!coroutineContext.isActive) {
                                                throw CancellationException("Download cancelled")
                                            }
                                            val maxAllowed = (end - offset + 1L).coerceAtMost(buf.size.toLong()).toInt()
                                            if (maxAllowed <= 0) break
                                            val read = input.read(buf, 0, maxAllowed)
                                            if (read == -1) break
                                            raf.write(buf, 0, read)
                                            offset += read
                                            val totalDone = downloadedCounter.addAndGet(read.toLong())
                                            val now = System.currentTimeMillis()
                                            val prevTick = lastProgressTickMs.get()
                                            if (now - prevTick >= 200L && lastProgressTickMs.compareAndSet(prevTick, now)) {
                                                val elapsedSec = ((now - startedAtMs).coerceAtLeast(1L)) / 1000.0
                                                val speedBps = (totalDone / elapsedSec).toLong()
                                                val speedKbps = (speedBps / 1024L).coerceAtLeast(0L)
                                                val etaSec = if (contentLength > totalDone && speedBps > 0L) {
                                                    ((contentLength - totalDone) / speedBps).toInt().coerceAtLeast(1)
                                                } else {
                                                    0
                                                }
                                                onProgress(
                                                    DownloadProgressUpdate(
                                                        progress = (totalDone.toFloat() / contentLength.toFloat()).coerceIn(0f, 0.99f),
                                                        downloadedBytes = totalDone,
                                                        totalBytes = contentLength,
                                                        speedKbps = speedKbps,
                                                        etaSeconds = etaSec
                                                    )
                                                )
                                            }
                                        }
                                    }
                                }
                                val expectedSlice = (end - start + 1L)
                                if (offset - start < expectedSlice) {
                                    throw IOException("Incomplete range slice $idx: ${offset - start}/$expectedSlice bytes.")
                                }
                            }
                        } finally {
                            activeCalls.remove(call)
                        }
                    }
                }
                jobs.awaitAll()
            }
        }.onFailure { err ->
            activeCalls.forEach { runCatching { it.cancel() } }
            runCatching { partFile.delete() }
            if (err is CancellationException) throw err
            if (err is MediaDownloadException && err.reason == DownloadFailureReason.RATE_LIMITED) throw err
            // Fall back seamlessly to standard single-stream GET if range slice failed
            return null
        }

        if (downloadedCounter.get() < contentLength || partFile.length() < contentLength) {
            runCatching { partFile.delete() }
            return null
        }

        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }

        MediaIntegrityValidator.validateStagedMedia(
            file = finalFile,
            expectedMime = finalMime,
            expectAudioOnly = finalMime.startsWith("audio/")
        )
        val title = expectedTitle?.takeIf { it.isNotBlank() } ?: finalFile.nameWithoutExtension
        return DownloadedFileArtifact(
            stagedFile = finalFile,
            title = title,
            mimeType = finalMime,
            ext = ext,
            fileSizeBytes = finalFile.length()
        )
    }

    internal fun extractMediaCandidatesFromHtml(
        html: String,
        preferImage: Boolean,
        includeAvatarImages: Boolean = false
    ): List<HttpStreamCandidate> {
        val candidates = mutableListOf<HttpStreamCandidate>()
        val seenUrls = mutableSetOf<String>()

        fun addCandidate(rawUrl: String?, mime: String) {
            val cleaned = cleanExtractedUrl(rawUrl)
            if ((cleaned.startsWith("https://") || cleaned.startsWith("http://")) &&
                !isJunkAssetUrl(cleaned, includeAvatarImages) &&
                seenUrls.add(cleaned)
            ) {
                candidates.add(HttpStreamCandidate(cleaned, mime))
            }
        }

        if (!preferImage) {
            VIDEO_PATTERNS.forEach { regex ->
                regex.findAll(html).forEach { match ->
                    addCandidate(match.groupValues.getOrNull(1), "video/mp4")
                }
            }
            VIDEO_VERSIONS_BLOCK_REGEX.findAll(html).forEach { blockMatch ->
                val block = blockMatch.groupValues.getOrNull(1).orEmpty()
                JSON_URL_FIELD_REGEX.findAll(block).firstOrNull()?.let { urlMatch ->
                    addCandidate(urlMatch.groupValues.getOrNull(1), "video/mp4")
                }
            }
        }

        IMAGE_PATTERNS.forEach { regex ->
            regex.findAll(html).forEach { match ->
                addCandidate(match.groupValues.getOrNull(1), "image/jpeg")
            }
        }
        IMAGE_VERSIONS_BLOCK_REGEX.findAll(html).forEach { blockMatch ->
            val block = blockMatch.groupValues.getOrNull(1).orEmpty()
            JSON_URL_FIELD_REGEX.findAll(block).firstOrNull()?.let { urlMatch ->
                addCandidate(urlMatch.groupValues.getOrNull(1), "image/jpeg")
            }
        }
        if (includeAvatarImages) {
            PROFILE_IMAGE_PATTERNS.forEach { regex ->
                regex.findAll(html).forEach { match ->
                    addCandidate(match.groupValues.getOrNull(1), "image/jpeg")
                }
            }
        }

        if (preferImage && candidates.isEmpty()) {
            VIDEO_PATTERNS.forEach { regex ->
                regex.findAll(html).forEach { match ->
                    addCandidate(match.groupValues.getOrNull(1), "video/mp4")
                }
            }
            VIDEO_VERSIONS_BLOCK_REGEX.findAll(html).forEach { blockMatch ->
                val block = blockMatch.groupValues.getOrNull(1).orEmpty()
                JSON_URL_FIELD_REGEX.findAll(block).firstOrNull()?.let { urlMatch ->
                    addCandidate(urlMatch.groupValues.getOrNull(1), "video/mp4")
                }
            }
        }

        return candidates
    }

    internal fun cleanExtractedUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return ""
        return rawUrl
            .replace("""\\/""", "/")
            .replace("""\/""", "/")
            .replace("""\\u002F""", "/", ignoreCase = true)
            .replace("""\u002F""", "/", ignoreCase = true)
            .replace("""\\u0026""", "&", ignoreCase = true)
            .replace("""\u0026""", "&", ignoreCase = true)
            .replace("""\\u003D""", "=", ignoreCase = true)
            .replace("""\u003D""", "=", ignoreCase = true)
            .replace("""\\u0025""", "%", ignoreCase = true)
            .replace("""\u0025""", "%", ignoreCase = true)
            .replace("&amp;", "&")
            .trim()
    }

    private fun isJunkAssetUrl(url: String, includeAvatarImages: Boolean): Boolean {
        val lower = url.lowercase()
        if (lower.contains("static.cdninstagram.com") ||
            lower.contains("/rsrc.php") ||
            lower.contains("/images/instagram/") ||
            lower.contains("favicon") ||
            lower.endsWith(".js") ||
            lower.endsWith(".css") ||
            lower.endsWith(".svg")
        ) {
            return true
        }
        if (!includeAvatarImages && (lower.contains("s150x150") || lower.contains("s100x100") || lower.contains("p50x50"))) {
            return true
        }
        return false
    }

    internal data class TikTokHydrationResult(
        val title: String?,
        val thumbnailUrl: String?,
        val candidates: List<HttpStreamCandidate>,
        val blockedByChallenge: Boolean = false
    )

    internal fun extractTikTokHydrationData(html: String): TikTokHydrationResult {
        val match = TIKTOK_UNIVERSAL_DATA_REGEX.find(html)
            ?: return TikTokHydrationResult(null, null, emptyList())
        val rawJson = match.groupValues.getOrNull(1)?.trim().orEmpty()
        if (rawJson.isBlank()) return TikTokHydrationResult(null, null, emptyList())

        return runCatching {
            val root = JSONObject(rawJson)
            val defaultScope = root.optJSONObject("__DEFAULT_SCOPE__") ?: return TikTokHydrationResult(null, null, emptyList())
            val videoDetail = defaultScope.optJSONObject("webapp.video-detail")
            val itemStruct = videoDetail?.optJSONObject("itemInfo")?.optJSONObject("itemStruct")
            if (itemStruct == null) {
                val statusCode = videoDetail?.optInt("statusCode", 0) ?: 0
                return TikTokHydrationResult(
                    title = null,
                    thumbnailUrl = null,
                    candidates = emptyList(),
                    blockedByChallenge = statusCode != 0
                )
            }

            val desc = itemStruct.optString("desc").trim().takeIf { it.isNotBlank() }
            val author = itemStruct.optJSONObject("author")?.optString("uniqueId")?.trim()?.takeIf { it.isNotBlank() }
            val resolvedTitle = listOfNotNull(author?.let { "@$it" }, desc).joinToString(" - ").takeIf { it.isNotBlank() }

            val candidates = mutableListOf<HttpStreamCandidate>()
            val videoObj = itemStruct.optJSONObject("video")
            val cover = videoObj?.optString("cover")?.takeIf { it.startsWith("http") }

            val downloadAddr = videoObj?.optString("downloadAddr")?.takeIf { it.startsWith("http") }
            val playAddr = videoObj?.optString("playAddr")?.takeIf { it.startsWith("http") }
            if (downloadAddr != null) candidates.add(HttpStreamCandidate(downloadAddr, "video/mp4", resolvedTitle))
            if (playAddr != null && playAddr != downloadAddr) candidates.add(HttpStreamCandidate(playAddr, "video/mp4", resolvedTitle))

            val musicUrl = itemStruct.optJSONObject("music")?.optString("playUrl")?.takeIf { it.startsWith("http") }
            if (musicUrl != null) {
                candidates.add(HttpStreamCandidate(musicUrl, "audio/mpeg", resolvedTitle))
            }

            val imagePost = itemStruct.optJSONObject("imagePost")?.optJSONArray("images")
            if (imagePost != null) {
                for (i in 0 until imagePost.length()) {
                    val urlList = imagePost.optJSONObject(i)?.optJSONObject("imageURL")?.optJSONArray("urlList")
                    val imgUrl = urlList?.optString(0)?.takeIf { it.startsWith("http") }
                    if (imgUrl != null) {
                        candidates.add(HttpStreamCandidate(imgUrl, "image/jpeg", resolvedTitle))
                    }
                }
            }

            TikTokHydrationResult(
                title = resolvedTitle,
                thumbnailUrl = cover,
                candidates = candidates
            )
        }.getOrDefault(TikTokHydrationResult(null, null, emptyList()))
    }

    private fun extractMetaTag(html: String, property: String): String? {
        val p1 = Regex("""<meta[^>]+property=["']${Regex.escape(property)}["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val p2 = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']${Regex.escape(property)}["']""", RegexOption.IGNORE_CASE)
        return (p1.find(html) ?: p2.find(html))?.groupValues?.getOrNull(1)
            ?.replace("&amp;", "&")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    private fun extractHtmlTitle(html: String): String? {
        val match = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    fun isSupportedDirectMime(mime: String, url: String, fallbackMime: String = ""): Boolean {
        val lowerMime = mime.lowercase()
        if (lowerMime.contains("html") || lowerMime.contains("json") || lowerMime.contains("xml") ||
            lowerMime == "text/javascript" || lowerMime == "application/javascript" || lowerMime == "text/css"
        ) {
            return false
        }
        if (lowerMime.startsWith("video/") || lowerMime.startsWith("image/") || lowerMime.startsWith("audio/")) return true
        if (lowerMime == "application/pdf" ||
            lowerMime == "application/zip" ||
            lowerMime == "application/x-zip-compressed" ||
            lowerMime == "application/msword" ||
            lowerMime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
            lowerMime == "text/plain" ||
            lowerMime == "text/csv"
        ) {
            return true
        }
        val lower = url.lowercase().substringBefore("?").substringBefore("#")
        if (lowerMime == "application/octet-stream" || lowerMime == "binary/octet-stream") {
            if (fallbackMime.startsWith("video/") || fallbackMime.startsWith("image/") ||
                fallbackMime.startsWith("audio/") || fallbackMime == "application/pdf"
            ) {
                return true
            }
            return DIRECT_EXTENSIONS.any { lower.endsWith(it) }
        }
        return DIRECT_EXTENSIONS.any { lower.endsWith(it) }
    }

    fun normalizeMimeType(mime: String, url: String, fallbackMime: String = "video/mp4"): String {
        val lowerMime = mime.lowercase()
        if (lowerMime.startsWith("video/") || lowerMime.startsWith("image/") || lowerMime.startsWith("audio/")) return lowerMime
        if (lowerMime == "application/pdf" || lowerMime == "application/zip" ||
            lowerMime == "text/plain" || lowerMime == "text/csv" ||
            lowerMime.contains("msword") || lowerMime.contains("wordprocessingml")
        ) {
            return lowerMime
        }
        val lower = url.lowercase().substringBefore("?").substringBefore("#")
        return when {
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".zip") -> "application/zip"
            lower.endsWith(".txt") -> "text/plain"
            lower.endsWith(".csv") -> "text/csv"
            lower.endsWith(".doc") -> "application/msword"
            lower.endsWith(".docx") -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".bmp") -> "image/bmp"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".3gp") -> "video/3gpp"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".m4a") -> "audio/mp4"
            lower.endsWith(".aac") -> "audio/aac"
            lower.endsWith(".ogg") || lower.endsWith(".opus") -> "audio/ogg"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".flac") -> "audio/flac"
            lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
            fallbackMime.startsWith("image/") || fallbackMime.startsWith("audio/") ||
                fallbackMime.startsWith("video/") || fallbackMime == "application/pdf" -> fallbackMime
            else -> "video/mp4"
        }
    }

    fun extensionForMime(mime: String): String {
        val lower = mime.lowercase()
        return when {
            lower.contains("pdf") -> "pdf"
            lower.contains("zip") -> "zip"
            lower == "text/plain" -> "txt"
            lower == "text/csv" -> "csv"
            lower.contains("wordprocessingml") -> "docx"
            lower.contains("msword") -> "doc"
            lower.contains("png") -> "png"
            lower.contains("webp") -> "webp"
            lower.contains("gif") -> "gif"
            lower.contains("bmp") -> "bmp"
            lower.contains("jpeg") || lower.contains("jpg") -> "jpg"
            lower.contains("webm") -> "webm"
            lower.contains("matroska") -> "mkv"
            lower.contains("quicktime") -> "mov"
            lower.contains("3gpp") -> "3gp"
            lower.contains("mpeg") -> "mp3"
            lower.startsWith("audio/mp4") -> "m4a"
            lower.contains("aac") -> "aac"
            lower.contains("wav") -> "wav"
            lower.contains("flac") -> "flac"
            lower.contains("ogg") || lower.contains("opus") -> "ogg"
            else -> "mp4"
        }
    }

    companion object {
        private const val MAX_HTML_READ_CHARS = 2_500_000
        internal const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        internal val DIRECT_EXTENSIONS = setOf(
            ".mp4", ".webm", ".mov", ".mkv", ".m4v", ".3gp",
            ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp",
            ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".flac",
            ".pdf", ".zip", ".doc", ".docx", ".txt", ".csv"
        )

        private val TIKTOK_UNIVERSAL_DATA_REGEX = Regex(
            """<script[^>]+id=["']__UNIVERSAL_DATA_FOR_REHYDRATION__["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )

        private val VIDEO_PATTERNS = listOf(
            Regex("""<meta[^>]+property=["']og:video:secure_url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:secure_url["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+property=["']og:video:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:url["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+property=["']og:video["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+name=["']twitter:player:stream["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<video[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<source[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex(""""(?:playable_url_quality_hd|browser_native_hd_url|video_url|playable_url|browser_native_sd_url|playAddr|downloadAddr|contentUrl)"\s*:\s*"(https?:[^"]+)"""")
        )

        private val VIDEO_VERSIONS_BLOCK_REGEX = Regex(""""video_versions"\s*:\s*\[([^\]]+)]""")
        private val IMAGE_VERSIONS_BLOCK_REGEX = Regex(""""image_versions2"\s*:\s*\{\s*"candidates"\s*:\s*\[([^\]]+)]""")
        private val JSON_URL_FIELD_REGEX = Regex(""""url"\s*:\s*"(https?:[^"]+)"""")

        private val IMAGE_PATTERNS = listOf(
            Regex("""<img[^>]+class=["'][^"']*EmbeddedMediaImage[^"']*["'][^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<img[^>]+src=["'](https?://[^"']+)["'][^>]+class=["'][^"']*EmbeddedMediaImage[^"']*["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+property=["']og:image:secure_url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image:secure_url["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image["']""", RegexOption.IGNORE_CASE),
            Regex(""""display_url"\s*:\s*"(https?:[^"]+)"""")
        )

        private val PROFILE_IMAGE_PATTERNS = listOf(
            Regex(""""profile_pic_url_hd"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""profile_pic_url"\s*:\s*"(https?:[^"]+)"""")
        )

        private const val SEGMENTED_MIN_BYTES = 2L * 1024L * 1024L
        private const val SEGMENTED_WORKER_COUNT = 4

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 32
                    maxRequestsPerHost = 8
                }
            )
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
