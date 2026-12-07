package com.example.downloader.youtube.longvideo

import com.example.downloader.MediaMetadataCache
import com.example.downloader.ResolvedMediaMetadata
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.model.PlatformType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.CancellationException

/**
 * In-memory-only session cache and single-flight deduplicator for YouTube Long Videos.
 *
 * Syncs expiration and 403/manual invalidation directly with [MediaMetadataCache]
 * while keeping resolved stream URLs strictly out of disk persistence, logs, and
 * public [ResolvedMediaMetadata].
 */
internal class YouTubeLongVideoSessionCache(
    private val metadataCache: MediaMetadataCache,
    private val maxEntries: Int = 16
) {
    private data class CachedEntry(
        val cacheKey: String,
        val videoKey: String,
        val snapshot: YouTubeLongVideoSnapshot,
        val metadata: ResolvedMediaMetadata
    )

    private val lock = Any()
    private val sessionEntries = LinkedHashMap<String, CachedEntry>(maxEntries, 0.75f, true)
    private val activeFlights = HashMap<String, CompletableDeferred<Result<Any?>>>()

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> runSingleFlight(
        videoKey: String,
        block: suspend () -> Result<T>
    ): Result<T> {
        while (true) {
            currentCoroutineContext().ensureActive()
            var isLeader = false
            val deferred = synchronized(lock) {
                val existing = activeFlights[videoKey]
                if (existing != null && !existing.isCompleted) {
                    existing
                } else {
                    isLeader = true
                    CompletableDeferred<Result<Any?>>().also { activeFlights[videoKey] = it }
                }
            }

            if (!isLeader) {
                try {
                    return deferred.await() as Result<T>
                } catch (ce: CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
            } else {
                try {
                    val result = block()
                    @Suppress("UNCHECKED_CAST")
                    deferred.complete(result as Result<Any?>)
                    return result
                } catch (ce: CancellationException) {
                    deferred.cancel(ce)
                    throw ce
                } catch (t: Throwable) {
                    deferred.complete(Result.failure(t))
                    return Result.failure(t)
                } finally {
                    synchronized(lock) {
                        if (activeFlights[videoKey] === deferred) {
                            activeFlights.remove(videoKey)
                        }
                    }
                }
            }
        }
    }

    fun put(
        videoKey: String,
        canonicalUrl: String,
        subCategory: String,
        snapshot: YouTubeLongVideoSnapshot,
        rawVideoInfo: VideoInfoSnapshot,
        resolvedMetadata: ResolvedMediaMetadata
    ) {
        val cleanMetadata = resolvedMetadata.copy(directStreamUrl = null)
        val cacheUrl = normalizedCacheUrl(videoKey, canonicalUrl)
        // Store signed-URL-stripped metadata in shared MediaMetadataCache so TTL & clock contracts apply.
        metadataCache.putSnapshot(cacheUrl, subCategory, snapshot.clientProfile, rawVideoInfo, cleanMetadata)
        if (subCategory.equals("All", ignoreCase = true)) {
            metadataCache.putSnapshot(cacheUrl, "All Videos", snapshot.clientProfile, rawVideoInfo, cleanMetadata)
        }
        metadataCache.putSnapshot(cacheUrl, LONG_VIDEO_CACHE_SUBCAT, snapshot.clientProfile, rawVideoInfo, cleanMetadata)
        metadataCache.putResolvedMetadata(PlatformType.YOUTUBE, subCategory, cacheUrl, cleanMetadata)

        val key = entryKey(videoKey, snapshot.clientProfile)
        synchronized(lock) {
            sessionEntries[key] = CachedEntry(
                cacheKey = key,
                videoKey = videoKey,
                snapshot = snapshot,
                metadata = cleanMetadata
            )
            while (sessionEntries.size > maxEntries) {
                val eldest = sessionEntries.entries.firstOrNull()?.key ?: break
                sessionEntries.remove(eldest)
            }
        }
    }

    fun getValidSnapshots(
        videoKey: String,
        canonicalUrl: String,
        subCategory: String
    ): List<Pair<YouTubeLongVideoSnapshot, ResolvedMediaMetadata>> {
        val cacheUrl = normalizedCacheUrl(videoKey, canonicalUrl)
        val stillValidProfiles = metadataCache.getSnapshotsForUrl(cacheUrl, LONG_VIDEO_CACHE_SUBCAT)
            .ifEmpty { metadataCache.getSnapshotsForUrl(cacheUrl, subCategory) }

        val validProfileSet = stillValidProfiles.map { it.clientProfile }.toSet()

        synchronized(lock) {
            if (validProfileSet.isEmpty()) {
                // Evict stale session stream URLs whenever MediaMetadataCache TTL expires or URL was invalidated.
                sessionEntries.entries.removeAll { it.value.videoKey == videoKey }
                return emptyList()
            }

            val fromMemory = sessionEntries.values
                .filter { it.videoKey == videoKey && it.snapshot.clientProfile in validProfileSet }
                .map { it.snapshot to it.metadata }
                .reversed()
            if (fromMemory.isNotEmpty()) return fromMemory
        }

        // Fall back to stripped VideoInfoSnapshot from MediaMetadataCache (streamUrl will be null -> gateway fallback or refresh).
        return stillValidProfiles.map { entry ->
            snapshotFromVideoInfo(
                videoKey = videoKey,
                canonicalUrl = canonicalUrl,
                info = entry.snapshot,
                clientProfile = entry.clientProfile,
                metadata = entry.metadata,
                extractedAtMillis = entry.cachedAtMillis
            ) to entry.metadata
        }
    }

    fun invalidateVideo(videoKey: String, canonicalUrl: String) {
        val cacheUrl = normalizedCacheUrl(videoKey, canonicalUrl)
        metadataCache.invalidateUrl(cacheUrl)
        metadataCache.invalidateUrl(canonicalUrl)
        synchronized(lock) {
            sessionEntries.entries.removeAll { it.value.videoKey == videoKey }
        }
    }

    private fun normalizedCacheUrl(videoKey: String, canonicalUrl: String): String {
        return if (canonicalUrl.contains("youtu.be/", ignoreCase = true) && videoKey.isNotBlank()) {
            "https://www.youtube.com/watch?v=$videoKey"
        } else {
            canonicalUrl
        }
    }

    private fun entryKey(videoKey: String, clientProfile: String?): String =
        "$videoKey::${clientProfile ?: "default"}"

    internal fun snapshotFromVideoInfo(
        videoKey: String,
        canonicalUrl: String,
        info: VideoInfoSnapshot,
        clientProfile: String?,
        metadata: ResolvedMediaMetadata,
        extractedAtMillis: Long
    ): YouTubeLongVideoSnapshot {
        val formats = info.formats.mapIndexedNotNull { idx, fmt ->
            val fmtId = fmt.formatId?.trim()?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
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
            videoId = info.id ?: videoKey,
            canonicalUrl = canonicalUrl,
            title = metadata.title,
            durationSeconds = info.durationSeconds,
            uploader = info.uploader,
            thumbnailUrl = info.thumbnail,
            defaultExt = info.ext ?: "mp4",
            clientProfile = clientProfile,
            formats = formats,
            extractedAtMillis = extractedAtMillis
        )
    }

    companion object {
        private const val LONG_VIDEO_CACHE_SUBCAT = "__yt_long_video__"
    }
}
