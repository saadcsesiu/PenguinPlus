package com.example.model

enum class VideoConversionStatus {
    IDLE,
    INSPECTING,
    READY,
    CONVERTING,
    COMPLETED,
    FAILED,
    CANCELLED
}

enum class ConversionStrategy {
    DIRECT_REMUX,
    AUDIO_ONLY_TRANSCODE,
    FULL_TRANSCODE
}

data class VideoConversionValidation(
    val isValid: Boolean,
    val containerFormat: String = "mp4",
    val videoCodec: String = "unknown",
    val audioCodec: String = "none",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0,
    val durationMs: Long = 0L,
    val avSyncDeltaMs: Long? = null,
    val isHdr: Boolean = false,
    val hasFaststartMoov: Boolean = false,
    val summaryLine: String = "",
    val failureReason: String? = null
)

data class VideoSourceInfo(
    val uriString: String,
    val displayName: String,
    val fileSizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val originalFormat: String,
    val videoCodec: String,
    val audioCodec: String,
    val bitrateBps: Long,
    val canDirectRemux: Boolean,
    val strategyLabel: String,
    val strategyExplanation: String,
    val actualContainer: String = originalFormat,
    val fps: Double = 0.0,
    val isVariableFrameRate: Boolean = false,
    val isHdr: Boolean = false,
    val colorTransfer: String = "",
    val colorPrimaries: String = "",
    val colorSpace: String = "",
    val pixelFormat: String = "",
    val isSeekable: Boolean = true,
    val hasTimestampAnomalies: Boolean = false,
    val avStartOffsetMs: Long = 0L,
    val audioSampleRate: Int = 0,
    val audioChannels: Int = 0,
    val droppedTrackNotes: List<String> = emptyList(),
    val conversionPlan: ConversionStrategy = if (canDirectRemux) ConversionStrategy.DIRECT_REMUX else ConversionStrategy.FULL_TRANSCODE
) {
    val resolutionLabel: String
        get() = if (width > 0 && height > 0) "${width} × ${height}" else "Unknown"

    val shortSide: Int
        get() = when {
            width > 0 && height > 0 -> minOf(width, height)
            width > 0 -> width
            height > 0 -> height
            else -> 0
        }

    val longSide: Int
        get() = maxOf(width, height)

    val isOver1080p: Boolean
        get() = shortSide > 1080 || longSide > 1920

    val dynamicRangeLabel: String
        get() {
            if (!isHdr) return "SDR"
            val trc = colorTransfer.lowercase()
            return when {
                trc.contains("2084") || trc.contains("pq") -> "HDR10 (PQ)"
                trc.contains("std-b67") || trc.contains("hlg") -> "HDR (HLG)"
                else -> "HDR"
            }
        }

    val frameRateLabel: String
        get() {
            if (fps <= 0.0) return "Auto"
            val rounded = if (kotlin.math.abs(fps - kotlin.math.round(fps)) < 0.05) {
                "${kotlin.math.round(fps).toInt()} fps"
            } else {
                String.format(java.util.Locale.US, "%.2f fps", fps)
            }
            return if (isVariableFrameRate) "$rounded (VFR→CFR)" else rounded
        }

    val durationFormatted: String
        get() {
            if (durationMs <= 0L) return "Unknown"
            val totalSeconds = (durationMs / 1000L).toInt()
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return if (hours > 0) {
                String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
            }
        }

    val fileSizeFormatted: String
        get() {
            if (fileSizeBytes <= 0L) return "Unknown"
            val mb = fileSizeBytes / (1024.0 * 1024.0)
            return if (mb >= 1.0) String.format(java.util.Locale.US, "%.2f MB", mb)
            else String.format(java.util.Locale.US, "%.0f KB", fileSizeBytes / 1024.0)
        }
}

data class VideoConversionState(
    val sourceInfo: VideoSourceInfo? = null,
    val status: VideoConversionStatus = VideoConversionStatus.IDLE,
    val progress: Float = 0f,
    val statusMessage: String = "Select a local video file to inspect and convert to MP4.",
    val outputFileName: String? = null,
    val outputUriString: String? = null,
    val outputSizeBytes: Long = 0L,
    val usedRemux: Boolean = false,
    val isSavedToGallery: Boolean = false,
    val errorMessage: String? = null,
    val validation: VideoConversionValidation? = null,
    val compatibilityNote: String? = null
) {
    val outputSizeFormatted: String
        get() {
            if (outputSizeBytes <= 0L) return ""
            val mb = outputSizeBytes / (1024.0 * 1024.0)
            return if (mb >= 1.0) String.format(java.util.Locale.US, "%.2f MB", mb)
            else String.format(java.util.Locale.US, "%.0f KB", outputSizeBytes / 1024.0)
        }
}
