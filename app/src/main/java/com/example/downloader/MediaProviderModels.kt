package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import java.io.File

data class UrlValidationResult(
    val isValid: Boolean,
    val normalizedUrl: String,
    val errorMessage: String? = null,
    val isUnsupportedReason: Boolean = false
)

data class MediaFormatOption(
    val formatId: String,
    val label: String,
    val resolution: VideoResolution,
    val ext: String,
    val mimeType: String,
    val fileSizeBytes: Long = 0L,
    val isAudioOnly: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val vcodec: String? = null,
    val acodec: String? = null,
    val requiresMerge: Boolean = false,
    val audioFormatId: String? = null,
    val exactDimensionLabel: String = ""
)

data class ResolvedMediaItem(
    val title: String,
    val url: String,
    val mimeType: String,
    val ext: String
)

data class ResolvedMediaMetadata(
    val title: String,
    val platform: PlatformType,
    val subCategory: String,
    val originalUrl: String,
    val durationSeconds: Int = 0,
    val uploader: String? = null,
    val thumbnailUrl: String? = null,
    val availableFormats: List<MediaFormatOption> = emptyList(),
    val directStreamUrl: String? = null,
    val mimeType: String = "video/mp4",
    val mediaItems: List<ResolvedMediaItem> = emptyList()
)

enum class DownloadPhase {
    PREPARING,
    DOWNLOADING_VIDEO,
    DOWNLOADING_AUDIO,
    MERGING,
    RETRYING
}

data class DownloadProgressUpdate(
    val progress: Float,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedKbps: Long,
    val etaSeconds: Int,
    val statusLine: String = "",
    val phase: DownloadPhase = DownloadPhase.DOWNLOADING_VIDEO
)

data class DownloadedFileArtifact(
    val stagedFile: File,
    val title: String,
    val mimeType: String,
    val ext: String,
    val fileSizeBytes: Long,
    val durationSeconds: Int = 0,
    val actualWidth: Int = 0,
    val actualHeight: Int = 0,
    val hasAudioTrack: Boolean? = null,
    val resolutionNote: String? = null
)

data class MediaDownloadResult(
    val artifacts: List<DownloadedFileArtifact>,
    val warnings: List<String> = emptyList()
)

data class VideoFormatSnapshot(
    val formatId: String?,
    val ext: String?,
    val height: Int,
    val width: Int,
    val fileSize: Long,
    val vcodec: String?,
    val acodec: String?,
    val url: String?,
    val protocol: String? = null,
    val tbr: Int = 0,
    val manifestUrl: String? = null,
    val httpHeaders: Map<String, String> = emptyMap()
)

data class VideoInfoSnapshot(
    val id: String?,
    val title: String?,
    val durationSeconds: Int,
    val uploader: String?,
    val thumbnail: String?,
    val ext: String?,
    val directUrl: String?,
    val formats: List<VideoFormatSnapshot>
)
