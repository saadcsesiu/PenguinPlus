package com.example.downloader

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.example.model.VideoResolution
import java.io.File
import kotlin.math.abs

data class ProbedVideoMetrics(
    val width: Int = 0,
    val height: Int = 0,
    val hasVideo: Boolean = false,
    val hasAudio: Boolean? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val durationMs: Long = 0L,
    val avSyncDeltaMs: Long? = null
) {
    val shortSide: Int
        get() = when {
            width > 0 && height > 0 -> minOf(width, height)
            width > 0 -> width
            height > 0 -> height
            else -> 0
        }

    val isPlayableAudioVideo: Boolean
        get() = width > 0 && height > 0 && (hasAudio != false)
}

/**
 * Inspects staged video outputs after download/merge using Android MediaMetadataRetriever
 * and MediaExtractor so the app verifies real output dimensions and audio track presence
 * rather than trusting requested or advertised resolutions.
 */
object MediaDimensionProbe {

    fun probeFile(file: File): ProbedVideoMetrics {
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            return ProbedVideoMetrics()
        }

        var width = 0
        var height = 0
        var durationMs = 0L
        var hasVideo = false
        var hasAudio: Boolean? = null
        var videoCodec: String? = null
        var audioCodec: String? = null
        var videoDurationMs = 0L
        var audioDurationMs = 0L

        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rotation == 90 || rotation == 270) {
                    width = rawH
                    height = rawW
                } else {
                    width = rawW
                    height = rawH
                }
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val hasVidMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                val hasAudMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                if (hasVidMeta != null) hasVideo = hasVidMeta.equals("yes", ignoreCase = true)
                if (hasAudMeta != null) hasAudio = hasAudMeta.equals("yes", ignoreCase = true)
            } finally {
                runCatching { retriever.release() }
            }
        }

        runCatching {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                var foundVideoTrack = false
                var foundAudioTrack = false
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase().orEmpty()
                    if (mime.startsWith("video/") && !foundVideoTrack) {
                        foundVideoTrack = true
                        hasVideo = true
                        videoCodec = mime.substringAfter("video/")
                        if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                            width = format.getInteger(MediaFormat.KEY_WIDTH)
                        }
                        if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                            height = format.getInteger(MediaFormat.KEY_HEIGHT)
                        }
                        if (format.containsKey(MediaFormat.KEY_DURATION)) {
                            videoDurationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                            if (durationMs <= 0L) durationMs = videoDurationMs
                        }
                    } else if (mime.startsWith("audio/") && !foundAudioTrack) {
                        foundAudioTrack = true
                        hasAudio = true
                        audioCodec = mime.substringAfter("audio/")
                        if (format.containsKey(MediaFormat.KEY_DURATION)) {
                            audioDurationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                        }
                    }
                }
                if (foundVideoTrack && !foundAudioTrack && hasAudio == null) {
                    hasAudio = false
                }
            } finally {
                runCatching { extractor.release() }
            }
        }

        val syncDelta = if (videoDurationMs > 0L && audioDurationMs > 0L) {
            abs(videoDurationMs - audioDurationMs)
        } else {
            null
        }

        return ProbedVideoMetrics(
            width = width.coerceAtLeast(0),
            height = height.coerceAtLeast(0),
            hasVideo = hasVideo || (width > 0 && height > 0),
            hasAudio = hasAudio,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            durationMs = durationMs.coerceAtLeast(0L),
            avSyncDeltaMs = syncDelta
        )
    }

    fun effectiveShortSide(width: Int, height: Int): Int {
        return when {
            width > 0 && height > 0 -> minOf(width, height)
            width > 0 -> width
            height > 0 -> height
            else -> 0
        }
    }

    fun classifyResolution(width: Int, height: Int): VideoResolution? {
        val shortSide = effectiveShortSide(width, height)
        if (shortSide <= 0) return null
        return when {
            shortSide >= 2000 -> VideoResolution.RES_4K
            shortSide >= 1000 -> VideoResolution.RES_1080P
            shortSide >= 680 -> VideoResolution.RES_720P
            shortSide >= 440 -> VideoResolution.RES_480P
            else -> VideoResolution.RES_360P
        }
    }

    fun minExpectedShortSide(resolution: VideoResolution): Int {
        return when (resolution) {
            VideoResolution.RES_360P -> 320
            VideoResolution.RES_480P -> 440
            VideoResolution.RES_720P -> 680
            VideoResolution.RES_1080P -> 1000
            VideoResolution.RES_4K -> 1400
        }
    }

    fun formatDimensionLabel(width: Int, height: Int): String {
        return if (width > 0 && height > 0) "${width}×${height}" else ""
    }
}
