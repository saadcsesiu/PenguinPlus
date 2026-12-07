package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import java.io.File
import java.net.URI

/**
 * Direct media & HTML OpenGraph downloader for direct .mp4/.jpg/.mp3 links,
 * Site A, and Site B URLs.
 */
class DirectMediaDownloaderProvider(
    private val httpHelper: HttpMediaHelper,
    override val platform: PlatformType = PlatformType.SITE_A
) : MediaProvider {

    override fun canHandle(url: String, platformHint: PlatformType?): Boolean {
        if (platformHint == PlatformType.SITE_A || platformHint == PlatformType.SITE_B) return true
        val lower = url.lowercase().substringBefore("?")
        return lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mov") ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
            lower.endsWith(".webp") || lower.endsWith(".mp3") || lower.endsWith(".m4a")
    }

    override fun validateUrl(url: String, subCategory: String): UrlValidationResult {
        val normalized = normalizeHttpUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return UrlValidationResult(false, normalized, "Please enter a valid media URL.")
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
        val preferImage = subCategory.contains("Photo", ignoreCase = true) ||
            subCategory.contains("Profile", ignoreCase = true)
        return runCatching {
            val publicMeta = httpHelper.inspectPublicPage(validation.normalizedUrl, preferImage = preferImage)
            val candidate = publicMeta.mediaCandidates.firstOrNull()
                ?: throw IllegalStateException("No direct video, audio, or image stream found at this link.")
            ResolvedMediaMetadata(
                title = publicMeta.title ?: "Direct Media",
                platform = platform,
                subCategory = subCategory,
                originalUrl = validation.normalizedUrl,
                thumbnailUrl = publicMeta.thumbnailUrl,
                directStreamUrl = candidate.url,
                mimeType = candidate.mimeType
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
            throw IllegalArgumentException(validation.errorMessage ?: "Invalid URL.")
        }
        val preferImage = subCategory.contains("Photo", ignoreCase = true) ||
            subCategory.contains("Profile", ignoreCase = true)

        val pageMeta = httpHelper.inspectPublicPage(validation.normalizedUrl, preferImage = preferImage)
        val candidate = pageMeta.mediaCandidates.firstOrNull()
            ?: throw IllegalStateException("No direct media stream found on this link.")

        val ext = httpHelper.extensionForMime(candidate.mimeType)
        val destFile = File(workDir, "direct_media.$ext")
        val artifact = httpHelper.downloadToFile(
            mediaUrl = candidate.url,
            destFile = destFile,
            expectedTitle = titleHint ?: pageMeta.title,
            fallbackMime = candidate.mimeType,
            onProgress = onProgress,
            isPaused = isPaused
        )
        return MediaDownloadResult(artifacts = listOf(artifact))
    }

    override suspend fun cancel(taskId: String) {
        // Coroutine cancellation stops OkHttp stream read loop cleanly.
    }
}

internal fun normalizeHttpUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return ""
    val embeddedUrl = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
        .find(trimmed)
        ?.value
        ?.trimEnd('.', ',', ';', ')', ']')
    if (!embeddedUrl.isNullOrBlank()) {
        return embeddedUrl
    }
    return if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        trimmed
    } else {
        "https://$trimmed"
    }
}

internal fun extractHost(url: String): String {
    val normalized = normalizeHttpUrl(url)
    return runCatching { URI(normalized).host?.lowercase().orEmpty() }.getOrDefault("")
}
