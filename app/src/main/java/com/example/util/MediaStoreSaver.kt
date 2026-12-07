package com.example.util

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream

data class PendingMediaTarget(
    val uri: Uri,
    val outputStream: OutputStream,
    val mimeType: String,
    val displayName: String,
    val legacyFile: File? = null
)

data class SavedMediaResult(
    val uri: Uri,
    val displayName: String,
    val fileSizeBytes: Long,
    val mimeType: String
)

object MediaStoreSaver {

    private const val ALBUM_FOLDER = "Penguin Plus"

    fun openPendingMedia(
        context: Context,
        displayName: String,
        mimeType: String,
        routeOtherToDownloads: Boolean = false
    ): PendingMediaTarget? {
        val normalizedMime = mimeType.lowercase()
        val isImage = normalizedMime.startsWith("image/")
        val isVideo = normalizedMime.startsWith("video/")
        val isAudio = !routeOtherToDownloads && normalizedMime.startsWith("audio/")
        val isDocument = !isImage && !isVideo && (routeOtherToDownloads || !isAudio)
        val safeName = sanitizeFileName(displayName, normalizedMime)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = when {
                isImage -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                isAudio -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                isDocument -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }

            val relativeDir = when {
                isImage -> "${Environment.DIRECTORY_PICTURES}/$ALBUM_FOLDER"
                isAudio -> "${Environment.DIRECTORY_MUSIC}/$ALBUM_FOLDER"
                isDocument -> "${Environment.DIRECTORY_DOWNLOADS}/$ALBUM_FOLDER"
                else -> "${Environment.DIRECTORY_MOVIES}/$ALBUM_FOLDER"
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, normalizedMime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val itemUri = resolver.insert(collection, values) ?: return null
            val stream = resolver.openOutputStream(itemUri)
            if (stream == null) {
                runCatching { resolver.delete(itemUri, null, null) }
                return null
            }
            PendingMediaTarget(
                uri = itemUri,
                outputStream = stream,
                mimeType = normalizedMime,
                displayName = safeName
            )
        } else {
            val baseDir = context.getExternalFilesDir(
                when {
                    isImage -> Environment.DIRECTORY_PICTURES
                    isAudio -> Environment.DIRECTORY_MUSIC
                    isDocument -> Environment.DIRECTORY_DOWNLOADS
                    else -> Environment.DIRECTORY_MOVIES
                }
            ) ?: context.filesDir
            val albumDir = File(baseDir, ALBUM_FOLDER).apply { mkdirs() }
            val targetFile = resolveUniqueFile(albumDir, safeName)
            val stream = FileOutputStream(targetFile)
            PendingMediaTarget(
                uri = Uri.fromFile(targetFile),
                outputStream = stream,
                mimeType = normalizedMime,
                displayName = targetFile.name,
                legacyFile = targetFile
            )
        }
    }

    fun saveStagedFile(
        context: Context,
        stagedFile: File,
        displayName: String,
        mimeType: String,
        routeOtherToDownloads: Boolean = false
    ): SavedMediaResult? {
        if (!stagedFile.exists() || !stagedFile.isFile || stagedFile.length() <= 0L) {
            return null
        }

        val target = openPendingMedia(context, displayName, mimeType, routeOtherToDownloads) ?: return null
        return try {
            var totalCopied = 0L
            FileInputStream(stagedFile).use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    target.outputStream.write(buffer, 0, read)
                    totalCopied += read
                }
            }
            if (totalCopied <= 0L || totalCopied != stagedFile.length()) {
                abortMedia(context, target)
                return null
            }
            finalizeMedia(context, target)
            SavedMediaResult(
                uri = target.uri,
                displayName = target.displayName,
                fileSizeBytes = totalCopied,
                mimeType = target.mimeType
            )
        } catch (_: Throwable) {
            abortMedia(context, target)
            null
        }
    }

    fun finalizeMedia(context: Context, target: PendingMediaTarget) {
        runCatching { target.outputStream.flush() }
        runCatching { target.outputStream.close() }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            runCatching { context.contentResolver.update(target.uri, values, null, null) }
        } else {
            val file = target.legacyFile
            if (file != null && file.exists()) {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    arrayOf(target.mimeType),
                    null
                )
            }
        }
    }

    fun abortMedia(context: Context, target: PendingMediaTarget?) {
        if (target == null) return
        runCatching { target.outputStream.close() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { context.contentResolver.delete(target.uri, null, null) }
        } else {
            runCatching { target.legacyFile?.delete() }
        }
    }

    fun deleteSavedMedia(context: Context, uriString: String?) {
        if (uriString.isNullOrBlank()) return
        runCatching {
            val uri = Uri.parse(uriString)
            if (uri.scheme == "content") {
                context.contentResolver.delete(uri, null, null)
            } else if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                File(uri.path!!).delete()
            }
        }
    }

    fun isUriAccessible(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        return runCatching {
            val uri = Uri.parse(uriString)
            when (uri.scheme) {
                "content" -> {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length != 0L
                    } ?: (context.contentResolver.openInputStream(uri)?.use { true } ?: false)
                }
                "file" -> {
                    val path = uri.path
                    !path.isNullOrBlank() && File(path).let { it.exists() && it.length() > 0L }
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    fun folderDisplayName(mimeType: String, routeOtherToDownloads: Boolean = false): String {
        val lower = mimeType.lowercase()
        return when {
            lower.startsWith("image/") -> "Pictures/$ALBUM_FOLDER"
            !routeOtherToDownloads && lower.startsWith("audio/") -> "Music/$ALBUM_FOLDER"
            !lower.startsWith("video/") -> "Downloads/$ALBUM_FOLDER"
            else -> "Movies/$ALBUM_FOLDER"
        }
    }

    private fun resolveUniqueFile(dir: File, name: String): File {
        val candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = candidate.nameWithoutExtension
        val ext = candidate.extension
        var counter = 1
        while (counter < 1000) {
            val next = File(dir, if (ext.isNotBlank()) "${base}_$counter.$ext" else "${base}_$counter")
            if (!next.exists()) return next
            counter++
        }
        return File(dir, "${base}_${System.currentTimeMillis()}.$ext")
    }

    private fun sanitizeFileName(rawName: String, mimeType: String): String {
        val cleaned = rawName
            .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .ifBlank { "penguin_media_${System.currentTimeMillis()}" }
        val ext = when {
            mimeType.contains("pdf") -> ".pdf"
            mimeType == "application/zip" || mimeType == "application/x-zip-compressed" -> ".zip"
            mimeType == "text/plain" -> ".txt"
            mimeType == "text/csv" -> ".csv"
            mimeType.contains("msword") -> ".doc"
            mimeType.contains("wordprocessingml") -> ".docx"
            mimeType.contains("png") -> ".png"
            mimeType.contains("webp") -> ".webp"
            mimeType.contains("gif") -> ".gif"
            mimeType.startsWith("image/") -> ".jpg"
            mimeType.contains("mpeg") -> ".mp3"
            mimeType.startsWith("audio/mp4") -> ".m4a"
            mimeType.contains("aac") -> ".aac"
            mimeType.contains("wav") -> ".wav"
            mimeType.contains("flac") -> ".flac"
            mimeType.contains("ogg") || mimeType.contains("opus") -> ".ogg"
            mimeType.startsWith("audio/") -> ".mp3"
            mimeType.contains("webm") -> ".webm"
            mimeType.contains("quicktime") -> ".mov"
            mimeType.contains("3gpp") -> ".3gp"
            else -> ".mp4"
        }
        val knownExts = listOf(
            ".mp4", ".webm", ".mkv", ".mov", ".m4v", ".3gp",
            ".jpg", ".jpeg", ".png", ".webp", ".gif",
            ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".flac",
            ".pdf", ".zip", ".doc", ".docx", ".txt", ".csv"
        )
        return if (knownExts.any { cleaned.endsWith(it, ignoreCase = true) }) {
            cleaned
        } else {
            "$cleaned$ext"
        }
    }
}
