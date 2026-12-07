package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.model.DownloadHistoryItem
import com.example.model.DownloadItem
import com.example.model.DownloadStatus
import com.example.model.PlatformType
import com.example.model.VideoResolution
import org.json.JSONArray
import org.json.JSONObject

/**
 * Durable local JSON persistence for downloaded Offline Files metadata and
 * Download History entries across app restarts.
 */
class DownloadPersistenceStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyPrototypeStoreIfNeeded()
    }

    @Suppress("DEPRECATION")
    private fun migrateLegacyPrototypeStoreIfNeeded() {
        val version = prefs.getInt(KEY_STORE_SCHEMA_VERSION, 0)
        if (version < LEGACY_UNVERSIONED_THRESHOLD) {
            prefs.edit()
                .remove(KEY_COMPLETED_DOWNLOADS)
                .remove(KEY_DOWNLOAD_HISTORY)
                .putInt(KEY_STORE_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
                .commit()
            return
        }

        // Safe targeted cleanup for v2+ upgrades: only purge confirmed prototype/demo records,
        // never wiping genuine user downloads or history.
        val cleanedCompleted = loadCompletedDownloads()
        val rawCompleted = prefs.getString(KEY_COMPLETED_DOWNLOADS, null)
        val cleanedHistory = loadDownloadHistory()
        val rawHistory = prefs.getString(KEY_DOWNLOAD_HISTORY, null)

        val editor = prefs.edit()
        var changed = false
        if (version < CURRENT_SCHEMA_VERSION) {
            editor.putInt(KEY_STORE_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
            changed = true
        }
        if (rawCompleted != null && cleanedCompleted.size != optJsonLength(rawCompleted)) {
            saveCompletedDownloads(cleanedCompleted)
        }
        if (rawHistory != null && cleanedHistory.size != optJsonLength(rawHistory)) {
            saveDownloadHistory(cleanedHistory)
        }
        if (changed) {
            editor.commit()
        }
    }

    fun getSchemaVersion(): Int = prefs.getInt(KEY_STORE_SCHEMA_VERSION, 0)

    fun loadCompletedDownloads(): List<DownloadItem> {
        val raw = prefs.getString(KEY_COMPLETED_DOWNLOADS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val platform = parseEnum<PlatformType>(obj.optString("platform")) ?: continue
                    val resolution = parseEnum<VideoResolution>(obj.optString("resolution")) ?: VideoResolution.RES_720P
                    val fileSize = obj.optLong("fileSizeBytes", 0L)
                    val localUri = obj.optString("localUri").takeIf { it.isNotBlank() } ?: continue
                    val id = obj.optString("id")
                    val title = obj.optString("title")
                    val originalUrl = obj.optString("originalUrl")
                    if (id.isBlank() || originalUrl.isBlank()) continue
                    if (isConfirmedPrototypeRecord(id, title, originalUrl, localUri)) continue
                    add(
                        DownloadItem(
                            id = id,
                            title = title,
                            platform = platform,
                            subCategory = obj.optString("subCategory", "All"),
                            originalUrl = originalUrl,
                            resolution = resolution,
                            status = DownloadStatus.COMPLETED,
                            progress = 1f,
                            downloadedBytes = fileSize,
                            totalBytes = fileSize,
                            speedKbps = 0L,
                            etaSeconds = 0,
                            localFileName = obj.optString("localFileName", "media.mp4"),
                            localUri = localUri,
                            mimeType = obj.optString("mimeType", "video/mp4"),
                            fileSizeBytes = fileSize,
                            durationSeconds = obj.optInt("durationSeconds", 0),
                            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
                            actualWidth = obj.optInt("actualWidth", 0),
                            actualHeight = obj.optInt("actualHeight", 0),
                            resolutionNote = obj.optString("resolutionNote").takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveCompletedDownloads(items: List<DownloadItem>) {
        val array = JSONArray()
        items
            .filterNot { isConfirmedPrototypeRecord(it.id, it.title, it.originalUrl, it.localUri) }
            .take(MAX_COMPLETED_ITEMS)
            .forEach { item ->
                val obj = JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("platform", item.platform.name)
                    put("subCategory", item.subCategory)
                    put("originalUrl", item.originalUrl)
                    put("resolution", item.resolution.name)
                    put("localFileName", item.localFileName)
                    put("localUri", item.localUri ?: "")
                    put("mimeType", item.mimeType)
                    put("fileSizeBytes", item.fileSizeBytes)
                    put("durationSeconds", item.durationSeconds)
                    put("createdAtMillis", item.createdAtMillis)
                    put("actualWidth", item.actualWidth)
                    put("actualHeight", item.actualHeight)
                    put("resolutionNote", item.resolutionNote ?: "")
                }
                array.put(obj)
            }
        prefs.edit().putString(KEY_COMPLETED_DOWNLOADS, array.toString()).apply()
    }

    fun loadDownloadHistory(): List<DownloadHistoryItem> {
        val raw = prefs.getString(KEY_DOWNLOAD_HISTORY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val platform = parseEnum<PlatformType>(obj.optString("platform")) ?: continue
                    val resolution = parseEnum<VideoResolution>(obj.optString("resolution")) ?: VideoResolution.RES_720P
                    val id = obj.optString("id")
                    val title = obj.optString("title")
                    val originalUrl = obj.optString("originalUrl")
                    if (id.isBlank() || originalUrl.isBlank()) continue
                    if (isConfirmedPrototypeRecord(id, title, originalUrl, null)) continue
                    add(
                        DownloadHistoryItem(
                            id = id,
                            title = title,
                            platform = platform,
                            subCategory = obj.optString("subCategory", "All"),
                            originalUrl = originalUrl,
                            resolution = resolution,
                            isSuccess = obj.optBoolean("isSuccess", false),
                            fileSizeBytes = obj.optLong("fileSizeBytes", 0L),
                            timestampMillis = obj.optLong("timestampMillis", System.currentTimeMillis()),
                            errorMessage = obj.optString("errorMessage").takeIf { it.isNotBlank() },
                            actualWidth = obj.optInt("actualWidth", 0),
                            actualHeight = obj.optInt("actualHeight", 0),
                            resolutionNote = obj.optString("resolutionNote").takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveDownloadHistory(items: List<DownloadHistoryItem>) {
        val array = JSONArray()
        items
            .filterNot { isConfirmedPrototypeRecord(it.id, it.title, it.originalUrl, null) }
            .take(MAX_HISTORY_ITEMS)
            .forEach { item ->
                val obj = JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("platform", item.platform.name)
                    put("subCategory", item.subCategory)
                    put("originalUrl", item.originalUrl)
                    put("resolution", item.resolution.name)
                    put("isSuccess", item.isSuccess)
                    put("fileSizeBytes", item.fileSizeBytes)
                    put("timestampMillis", item.timestampMillis)
                    put("errorMessage", item.errorMessage ?: "")
                    put("actualWidth", item.actualWidth)
                    put("actualHeight", item.actualHeight)
                    put("resolutionNote", item.resolutionNote ?: "")
                }
                array.put(obj)
            }
        prefs.edit().putString(KEY_DOWNLOAD_HISTORY, array.toString()).apply()
    }

    private fun optJsonLength(raw: String): Int =
        runCatching { JSONArray(raw).length() }.getOrDefault(-1)

    private inline fun <reified T : Enum<T>> parseEnum(value: String?): T? {
        if (value.isNullOrBlank()) return null
        return runCatching { enumValueOf<T>(value) }.getOrNull()
    }

    companion object {
        private const val PREFS_NAME = "penguin_plus_downloads_store"
        private const val KEY_COMPLETED_DOWNLOADS = "completed_downloads_json"
        private const val KEY_DOWNLOAD_HISTORY = "download_history_json"
        private const val KEY_STORE_SCHEMA_VERSION = "store_schema_version"
        private const val LEGACY_UNVERSIONED_THRESHOLD = 2
        private const val CURRENT_SCHEMA_VERSION = 3
        private const val MAX_COMPLETED_ITEMS = 250
        private const val MAX_HISTORY_ITEMS = 250

        internal fun isConfirmedPrototypeRecord(
            id: String?,
            title: String?,
            originalUrl: String?,
            localUri: String?
        ): Boolean {
            val lowerUrl = originalUrl.orEmpty().trim().lowercase()
            val lowerUri = localUri.orEmpty().trim().lowercase()
            val lowerId = id.orEmpty().trim().lowercase()
            val lowerTitle = title.orEmpty().trim().lowercase()

            if (lowerUrl.contains("example.com") ||
                lowerUrl.contains("example.org") ||
                lowerUrl.contains("your_script_id_here")
            ) {
                return true
            }
            if (lowerUri.startsWith("file:///fake") || lowerUri == "/fake.mp4") {
                return true
            }
            if ((lowerId.startsWith("legacy") || lowerId.startsWith("prototype_") || lowerId.startsWith("demo_seed_")) &&
                (lowerTitle == "fake sample" || lowerTitle == "fake offline" || lowerUri.contains("fake"))
            ) {
                return true
            }
            return false
        }
    }
}
