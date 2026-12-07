package com.example.downloader

import com.example.model.PlatformType

/**
 * Thread-safe, bounded short-TTL in-memory metadata & format snapshot cache.
 *
 * Eliminates duplicate yt-dlp / HTTP extraction calls between URL paste/inspection
 * and download start, while never persisting signed stream URLs to disk and
 * immediately invalidating entries on expiration or HTTP 403/410 failures.
 */
class MediaMetadataCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis
) {
    data class ResolvedMetadataEntry(
        val key: String,
        val canonicalUrl: String,
        val metadata: ResolvedMediaMetadata,
        val cachedAtMillis: Long
    )

    data class ExtractorSnapshotEntry(
        val key: String,
        val canonicalUrl: String,
        val clientProfile: String?,
        val snapshot: VideoInfoSnapshot,
        val metadata: ResolvedMediaMetadata,
        val cachedAtMillis: Long
    )

    private val lock = Any()
    private val resolvedCache = LinkedHashMap<String, ResolvedMetadataEntry>(maxEntries, 0.75f, true)
    private val snapshotCache = LinkedHashMap<String, ExtractorSnapshotEntry>(maxEntries, 0.75f, true)

    fun putResolvedMetadata(
        platform: PlatformType,
        subCategory: String,
        canonicalUrl: String,
        metadata: ResolvedMediaMetadata
    ) = synchronized(lock) {
        val normUrl = canonicalUrlKey(canonicalUrl)
        val key = resolvedKey(platform, subCategory, normUrl)
        resolvedCache[key] = ResolvedMetadataEntry(
            key = key,
            canonicalUrl = normUrl,
            metadata = metadata,
            cachedAtMillis = clock()
        )
        trimToMax(resolvedCache)
    }

    fun getResolvedMetadata(
        platform: PlatformType,
        subCategory: String,
        canonicalUrl: String
    ): ResolvedMediaMetadata? = synchronized(lock) {
        val normUrl = canonicalUrlKey(canonicalUrl)
        val key = resolvedKey(platform, subCategory, normUrl)
        val entry = resolvedCache[key] ?: return null
        if (isExpired(entry.cachedAtMillis)) {
            resolvedCache.remove(key)
            return null
        }
        return entry.metadata
    }

    fun putSnapshot(
        canonicalUrl: String,
        subCategory: String,
        clientProfile: String?,
        snapshot: VideoInfoSnapshot,
        metadata: ResolvedMediaMetadata
    ) = synchronized(lock) {
        val normUrl = canonicalUrlKey(canonicalUrl)
        val key = snapshotKey(normUrl, subCategory, clientProfile)
        snapshotCache[key] = ExtractorSnapshotEntry(
            key = key,
            canonicalUrl = normUrl,
            clientProfile = clientProfile,
            snapshot = snapshot,
            metadata = metadata,
            cachedAtMillis = clock()
        )
        trimToMax(snapshotCache)
    }

    fun getSnapshot(
        canonicalUrl: String,
        subCategory: String,
        clientProfile: String?
    ): ExtractorSnapshotEntry? = synchronized(lock) {
        val normUrl = canonicalUrlKey(canonicalUrl)
        val key = snapshotKey(normUrl, subCategory, clientProfile)
        val entry = snapshotCache[key] ?: return null
        if (isExpired(entry.cachedAtMillis)) {
            snapshotCache.remove(key)
            return null
        }
        return entry
    }

    /**
     * Returns all non-expired snapshots cached for [canonicalUrl] across client profiles,
     * newest/most recently used last -> returned newest-first.
     */
    fun getSnapshotsForUrl(
        canonicalUrl: String,
        subCategory: String
    ): List<ExtractorSnapshotEntry> = synchronized(lock) {
        val normUrl = canonicalUrlKey(canonicalUrl)
        val expiredKeys = mutableListOf<String>()
        val valid = mutableListOf<ExtractorSnapshotEntry>()
        val targetSub = subCategory.trim().lowercase()
        snapshotCache.entries.forEach { (k, entry) ->
            if (isExpired(entry.cachedAtMillis)) {
                expiredKeys.add(k)
            } else if (entry.canonicalUrl == normUrl && k.substringBefore("::") == targetSub) {
                valid.add(entry)
            }
        }
        expiredKeys.forEach { snapshotCache.remove(it) }
        return valid.reversed()
    }

    fun invalidateUrl(url: String) = synchronized(lock) {
        val normUrl = canonicalUrlKey(url)
        resolvedCache.entries.removeAll { it.value.canonicalUrl == normUrl }
        snapshotCache.entries.removeAll { it.value.canonicalUrl == normUrl }
    }

    fun clear() = synchronized(lock) {
        resolvedCache.clear()
        snapshotCache.clear()
    }

    private fun isExpired(cachedAtMillis: Long): Boolean =
        (clock() - cachedAtMillis) > ttlMillis

    private fun <T> trimToMax(map: LinkedHashMap<String, T>) {
        while (map.size > maxEntries) {
            val eldestKey = map.entries.firstOrNull()?.key ?: break
            map.remove(eldestKey)
        }
    }

    private fun resolvedKey(platform: PlatformType, subCategory: String, normUrl: String): String =
        "${platform.name}::${subCategory.trim().lowercase()}::$normUrl"

    private fun snapshotKey(normUrl: String, subCategory: String, clientProfile: String?): String =
        "${subCategory.trim().lowercase()}::${clientProfile ?: "default"}::$normUrl"

    private fun canonicalUrlKey(url: String): String =
        url.trim().trimEnd('/')

    companion object {
        const val DEFAULT_TTL_MILLIS = 120_000L
        const val DEFAULT_MAX_ENTRIES = 24
    }
}
