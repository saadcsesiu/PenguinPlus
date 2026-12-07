package com.example.downloader

import android.os.StatFs
import java.io.File
import java.io.FileInputStream
import java.io.IOException

enum class DownloadFailureReason {
    INVALID_URL,
    UNSUPPORTED_URL,
    MEDIA_UNAVAILABLE,
    PRIVATE_OR_RESTRICTED,
    PROVIDER_UNAVAILABLE,
    API_AUTH_OR_CREDENTIAL_REQUIRED,
    RATE_LIMITED,
    NETWORK_FAILURE,
    EXTRACTION_FAILURE,
    UNSUPPORTED_FORMAT,
    STORAGE_PERMISSION_FAILURE,
    INSUFFICIENT_STORAGE,
    DOWNLOAD_INTERRUPTED,
    CORRUPTED_OR_INCOMPLETE
}

class MediaDownloadException(
    val reason: DownloadFailureReason,
    override val message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

object StoragePreflight {
    const val DEFAULT_MIN_FREE_BYTES: Long = 16L * 1024L * 1024L // 16 MB safety margin

    fun ensureSufficientStorage(
        directory: File,
        expectedBytes: Long = 0L,
        statProvider: (File) -> Long = ::queryAvailableBytes
    ) {
        val target = if (directory.exists()) directory else (directory.parentFile ?: directory)
        val required = maxOf(DEFAULT_MIN_FREE_BYTES, (expectedBytes * 1.2).toLong())
        val available = runCatching { statProvider(target) }.getOrDefault(Long.MAX_VALUE)
        if (available in 0L until required) {
            val needMb = (required / (1024L * 1024L)).coerceAtLeast(1L)
            val availMb = (available / (1024L * 1024L)).coerceAtLeast(0L)
            throw MediaDownloadException(
                DownloadFailureReason.INSUFFICIENT_STORAGE,
                "Insufficient device storage (${availMb} MB free, need at least ${needMb} MB)."
            )
        }
    }

    fun queryAvailableBytes(directory: File): Long {
        if (!directory.exists()) directory.mkdirs()
        val statAvail = runCatching { StatFs(directory.absolutePath).availableBytes }.getOrDefault(0L)
        if (statAvail > 0L) return statAvail
        return runCatching { directory.usableSpace }.getOrDefault(Long.MAX_VALUE)
    }
}

object MediaIntegrityValidator {
    fun validateStagedMedia(file: File, expectedMime: String, expectAudioOnly: Boolean = false) {
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "Downloaded file failed integrity check (empty or missing file)."
            )
        }

        val header = ByteArray(256)
        val read = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(-1)

        if (read <= 0) {
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "Downloaded file could not be read for integrity verification."
            )
        }

        val normalizedMime = expectedMime.lowercase()
        val isPlainTextDoc = normalizedMime == "text/plain" || normalizedMime == "text/csv"
        val textPrefix = String(header, 0, read, Charsets.UTF_8).trimStart().lowercase()
        if (!isPlainTextDoc && (
                textPrefix.startsWith("<!doctype html") ||
                    textPrefix.startsWith("<html") ||
                    textPrefix.startsWith("<head") ||
                    textPrefix.startsWith("<?xml") ||
                    textPrefix.startsWith("{\"error") ||
                    textPrefix.startsWith("{\"status\":\"error\"")
                )
        ) {
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "Server returned a web page or error response instead of a valid media stream."
            )
        }

        if (normalizedMime == "application/pdf" || file.extension.equals("pdf", ignoreCase = true)) {
            if (!textPrefix.startsWith("%pdf-")) {
                throw MediaDownloadException(
                    DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                    "Downloaded PDF failed integrity check (invalid PDF signature)."
                )
            }
        }

        if (expectAudioOnly) {
            val ext = file.extension.lowercase()
            val isAllowedAudioExt = ext in setOf("mp3", "m4a", "aac", "opus", "ogg", "wav", "flac") ||
                (ext == "webm" && normalizedMime.startsWith("audio/webm"))
            if (!isAllowedAudioExt) {
                throw MediaDownloadException(
                    DownloadFailureReason.UNSUPPORTED_FORMAT,
                    "Audio extraction did not produce a valid audio file (.$ext)."
                )
            }
            // Reject raw video WebM/Matroska EBML headers if saved with an audio extension
            val isEbml = read >= 4 &&
                header[0] == 0x1A.toByte() &&
                header[1] == 0x45.toByte() &&
                header[2] == 0xDF.toByte() &&
                header[3] == 0xA3.toByte()
            if (ext == "mp3" && (isEbml || containsAscii(header, read, "ftyp"))) {
                throw MediaDownloadException(
                    DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                    "Audio extraction output was a video/container stream instead of a valid MP3 file."
                )
            }
        }
    }

    private fun containsAscii(bytes: ByteArray, length: Int, token: String): Boolean {
        val target = token.toByteArray(Charsets.US_ASCII)
        if (length < target.size) return false
        outer@ for (i in 0..(length - target.size)) {
            for (j in target.indices) {
                if (bytes[i + j] != target[j]) continue@outer
            }
            return true
        }
        return false
    }
}

internal fun classifyNetworkOrServerException(platformName: String, error: Throwable): MediaDownloadException {
    if (error is MediaDownloadException) return error
    val msg = error.message.orEmpty()
    val lower = msg.lowercase()
    val reason = when {
        lower.contains("insufficient") || lower.contains("enospc") || lower.contains("no space left") ->
            DownloadFailureReason.INSUFFICIENT_STORAGE
        lower.contains("mediastore") || lower.contains("permission denied") || lower.contains("eacces") ->
            DownloadFailureReason.STORAGE_PERMISSION_FAILURE
        lower.contains("api key") || lower.contains("bearer") || lower.contains("credential") ->
            DownloadFailureReason.API_AUTH_OR_CREDENTIAL_REQUIRED
        lower.contains("429") || lower.contains("rate limit") || lower.contains("rate-limit") || lower.contains("too many requests") ->
            DownloadFailureReason.RATE_LIMITED
        lower.contains("404") || lower.contains("not found") || lower.contains("unavailable") ||
            lower.contains("removed") || lower.contains("deleted") ->
            DownloadFailureReason.MEDIA_UNAVAILABLE
        lower.contains("401") || lower.contains("403") || lower.contains("private") ||
            lower.contains("login") || lower.contains("sign in") || lower.contains("cookies") ||
            lower.contains("protected") || lower.contains("checkpoint") ||
            AGE_RESTRICTION_REGEX.containsMatchIn(lower) ->
            DownloadFailureReason.PRIVATE_OR_RESTRICTED
        lower.contains("http 5") || lower.contains("http error 5") || lower.contains("temporarily unavailable") ->
            DownloadFailureReason.PROVIDER_UNAVAILABLE
        lower.contains("requested format is not available") || lower.contains("no video formats") ||
            lower.contains("audio extraction") || lower.contains("unsupported format") ->
            DownloadFailureReason.UNSUPPORTED_FORMAT
        lower.contains("web page") || lower.contains("integrity check") || lower.contains("empty") ||
            lower.contains("truncated") ->
            DownloadFailureReason.CORRUPTED_OR_INCOMPLETE
        error is IOException || lower.contains("timed out") || lower.contains("timeout") ||
            lower.contains("unable to resolve host") || lower.contains("connection reset") ->
            DownloadFailureReason.NETWORK_FAILURE
        else -> DownloadFailureReason.EXTRACTION_FAILURE
    }
    val cleanMsg = msg.takeIf { it.isNotBlank() } ?: "Unable to download from $platformName."
    return MediaDownloadException(reason, cleanMsg, error)
}

private val AGE_RESTRICTION_REGEX = Regex(
    """\b(?:age[- ]?restricted|confirm your age|age[- ]?gate|inappropriate for some users)\b""",
    RegexOption.IGNORE_CASE
)
