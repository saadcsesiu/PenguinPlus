package com.example.downloader.youtube.longvideo

import com.example.model.VideoResolution

internal enum class StreamTransportProtocol(val rank: Int) {
    HLS_M3U8(0),
    DASH_SEGMENTS(1),
    HTTP_GENERIC(2),
    HTTPS_DIRECT(3);

    val isHls: Boolean get() = this == HLS_M3U8

    companion object {
        fun classify(protocol: String?, url: String?, manifestUrl: String?, ext: String?): StreamTransportProtocol {
            val p = protocol?.lowercase()?.trim().orEmpty()
            val u = url?.lowercase().orEmpty()
            val m = manifestUrl?.lowercase().orEmpty()
            val e = ext?.lowercase()?.trim().orEmpty()
            return when {
                p == "m3u8" || p == "m3u8_native" || e == "m3u8" ||
                    u.contains(".m3u8") || u.contains("hls_playlist") || m.contains(".m3u8") -> HLS_M3U8
                p == "http_dash_segments" || p.contains("dash") || e == "mpd" ||
                    u.contains(".mpd") || u.contains("/dash/") -> DASH_SEGMENTS
                p == "https" || u.startsWith("https://") -> HTTPS_DIRECT
                else -> HTTP_GENERIC
            }
        }
    }
}

internal data class YouTubeLongVideoFormat(
    val formatId: String,
    val ext: String,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long,
    val tbr: Int,
    val vcodec: String?,
    val acodec: String?,
    val streamUrl: String?,
    val manifestUrl: String? = null,
    val protocol: StreamTransportProtocol = StreamTransportProtocol.HTTPS_DIRECT,
    val rawProtocolLabel: String? = null,
    val httpHeaders: Map<String, String> = emptyMap()
) {
    val hasVideo: Boolean
        get() {
            val vc = vcodec?.lowercase().orEmpty()
            return vc != "none" && (width > 0 || height > 0)
        }

    val hasAudio: Boolean
        get() {
            val ac = acodec?.lowercase().orEmpty()
            return ac.isNotBlank() && ac != "none"
        }

    val isAudioOnly: Boolean
        get() {
            val vc = vcodec?.lowercase().orEmpty()
            return (vc.isBlank() || vc == "none") && hasAudio
        }

    val effectiveShortSide: Int
        get() = when {
            width > 0 && height > 0 -> minOf(width, height)
            height > 0 -> height
            width > 0 -> width
            else -> 0
        }
}

internal data class YouTubeLongVideoSnapshot(
    val videoId: String,
    val canonicalUrl: String,
    val title: String,
    val durationSeconds: Int,
    val uploader: String?,
    val thumbnailUrl: String?,
    val defaultExt: String,
    val clientProfile: String?,
    val formats: List<YouTubeLongVideoFormat>,
    val extractedAtMillis: Long
)

internal data class YouTubeLongVideoStreamPlan(
    val videoFormat: YouTubeLongVideoFormat,
    val audioFormat: YouTubeLongVideoFormat?,
    val requiresMux: Boolean,
    val targetResolution: VideoResolution,
    val maxSourceShortSide: Int
)

internal class StreamExpiredOrForbiddenException(
    val httpCode: Int,
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
