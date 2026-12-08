package com.example.converter

import com.example.model.ConversionStrategy
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Detailed stream/container probe model and conversion strategy planner for Video-to-MP4.
 */
object VideoConversionPlanner {

    data class FfprobeDetailedMetadata(
        val containerFormatName: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val rotationDegrees: Int = 0,
        val durationMs: Long = 0L,
        val bitrateBps: Long = 0L,
        val videoCodec: String = "unknown",
        val videoProfile: String = "",
        val pixelFormat: String = "",
        val colorTransfer: String = "",
        val colorPrimaries: String = "",
        val colorSpace: String = "",
        val isHdr: Boolean = false,
        val rFrameRate: Double = 0.0,
        val avgFrameRate: Double = 0.0,
        val effectiveFps: Double = 0.0,
        val isVariableFrameRate: Boolean = false,
        val audioCodec: String = "none",
        val audioSampleRate: Int = 0,
        val audioChannels: Int = 0,
        val videoDurationMs: Long = 0L,
        val audioDurationMs: Long = 0L,
        val videoStartMs: Long = 0L,
        val audioStartMs: Long = 0L,
        val avStartOffsetMs: Long = 0L,
        val subtitleCodecs: List<String> = emptyList(),
        val hasTimestampAnomalies: Boolean = false,
        val isSeekableLikely: Boolean = true
    )

    data class ConversionAssessment(
        val strategy: ConversionStrategy,
        val canDirectRemux: Boolean,
        val strategyLabel: String,
        val strategyExplanation: String,
        val needsScaleTo1080p: Boolean,
        val needsHdrToneMap: Boolean,
        val needsVideoTranscode: Boolean,
        val needsAudioTranscode: Boolean,
        val targetWidth: Int,
        val targetHeight: Int,
        val targetFps: Double,
        val droppedTrackNotes: List<String> = emptyList()
    )

    private val H264_CODECS = setOf("h264", "avc", "avc1", "video/avc")
    private val AAC_CODECS = setOf("aac", "mp4a", "audio/mp4a-latm", "none", "")
    private val UNINDEXED_OR_LEGACY_CONTAINERS = setOf(
        "avi", "flv", "wmv", "asf", "webm", "mpg", "mpeg", "mpegts", "ts", "m2ts", "mts", "vob", "rm", "rmvb", "3gp"
    )
    private val CLEAN_MP4_CONTAINERS = setOf("mp4", "m4v", "mov")

    fun computeTargetDimensions1080p(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        val isPortrait = height > width
        val maxW = if (isPortrait) 1080 else 1920
        val maxH = if (isPortrait) 1920 else 1080

        if (width <= maxW && height <= maxH) {
            return makeEven(width) to makeEven(height)
        }

        val scaleRatio = minOf(maxW.toDouble() / width.toDouble(), maxH.toDouble() / height.toDouble())
        val scaledW = makeEven((width * scaleRatio).roundToInt()).coerceIn(2, maxW)
        val scaledH = makeEven((height * scaleRatio).roundToInt()).coerceIn(2, maxH)
        return scaledW to scaledH
    }

    private fun makeEven(value: Int): Int {
        if (value <= 2) return 2
        return (value / 2) * 2
    }

    fun assessConversionStrategy(
        videoCodec: String,
        audioCodec: String,
        containerFormat: String,
        width: Int = 0,
        height: Int = 0,
        fps: Double = 0.0,
        isVariableFrameRate: Boolean = false,
        isHdr: Boolean = false,
        pixelFormat: String = "",
        durationMs: Long = 0L,
        avStartOffsetMs: Long = 0L,
        audioChannels: Int = 0,
        hasTimestampAnomalies: Boolean = false,
        isSeekable: Boolean = true,
        subtitleCodecs: List<String> = emptyList()
    ): ConversionAssessment {
        val v = videoCodec.lowercase().trim()
        val a = audioCodec.lowercase().trim()
        val c = normalizeContainerName(containerFormat)
        val pix = pixelFormat.lowercase().trim()

        val isH264 = v in H264_CODECS
        val is8Bit420 = pix.isBlank() || (!pix.contains("10") && !pix.contains("12") && !pix.contains("16") && !pix.contains("p010"))
        val (targetW, targetH) = computeTargetDimensions1080p(width, height)
        val needsScale = width > 0 && height > 0 && (minOf(width, height) > 1080 || maxOf(width, height) > 1920)
        val oddDimensions = width > 0 && height > 0 && (width % 2 != 0 || height % 2 != 0)
        val isAacOrNone = a in AAC_CODECS && audioChannels <= 2

        val containerCleanForCopy = c in CLEAN_MP4_CONTAINERS ||
            (c == "mkv" && isSeekable && !hasTimestampAnomalies && !isVariableFrameRate && durationMs > 0L && avStartOffsetMs <= 100L)

        val videoNeedsTranscode = !isH264 ||
            isHdr ||
            !is8Bit420 ||
            needsScale ||
            oddDimensions ||
            isVariableFrameRate ||
            hasTimestampAnomalies ||
            !isSeekable ||
            durationMs <= 0L ||
            avStartOffsetMs > 100L ||
            !containerCleanForCopy

        val audioNeedsTranscode = a !in setOf("none", "") && !isAacOrNone
        val cleanTargetFps = resolveSafeTargetFps(fps)

        val notes = mutableListOf<String>()
        if (subtitleCodecs.isNotEmpty()) {
            notes += "Subtitle tracks (${subtitleCodecs.distinct().joinToString(", ")}) are excluded for universal MP4 compatibility."
        }
        if (isHdr) {
            notes += "HDR video will be tone-mapped to BT.709 SDR for accurate colors on all devices."
        }
        if (needsScale) {
            notes += "Resolution ${width}×${height} will be downscaled to ${targetW}×${targetH} (1080p compatibility cap)."
        }
        if (!isSeekable || durationMs <= 0L || hasTimestampAnomalies) {
            notes += "Timestamps and seek index (moov +faststart) will be rebuilt for instant seeking."
        } else if (isVariableFrameRate || avStartOffsetMs > 100L) {
            notes += "Frame pacing and audio sync will be normalized to constant frame rate."
        }

        return when {
            !videoNeedsTranscode && !audioNeedsTranscode -> ConversionAssessment(
                strategy = ConversionStrategy.DIRECT_REMUX,
                canDirectRemux = true,
                strategyLabel = "Fast Lossless Remux",
                strategyExplanation = "H.264 / AAC SDR streams (<=1080p) with healthy timestamps; repackaging to faststart MP4 without re-encoding.",
                needsScaleTo1080p = false,
                needsHdrToneMap = false,
                needsVideoTranscode = false,
                needsAudioTranscode = false,
                targetWidth = targetW,
                targetHeight = targetH,
                targetFps = cleanTargetFps,
                droppedTrackNotes = notes
            )
            !videoNeedsTranscode && audioNeedsTranscode -> ConversionAssessment(
                strategy = ConversionStrategy.AUDIO_ONLY_TRANSCODE,
                canDirectRemux = false,
                strategyLabel = "Smart Audio + Remux",
                strategyExplanation = "Video ($videoCodec SDR <=1080p) can be copied losslessly while audio ($audioCodec) is encoded to synced AAC.",
                needsScaleTo1080p = false,
                needsHdrToneMap = false,
                needsVideoTranscode = false,
                needsAudioTranscode = true,
                targetWidth = targetW,
                targetHeight = targetH,
                targetFps = cleanTargetFps,
                droppedTrackNotes = notes
            )
            else -> {
                val reasons = buildList {
                    if (!isH264) add("codec $videoCodec→H.264")
                    if (needsScale) add("${width}×${height}→1080p")
                    if (isHdr) add("HDR→SDR")
                    if (isVariableFrameRate) add("VFR→CFR")
                    if (!isSeekable || durationMs <= 0L || hasTimestampAnomalies || avStartOffsetMs > 100L) add("timestamp/seek repair")
                    if (audioNeedsTranscode) add("audio→AAC")
                }.ifEmpty { listOf("universal H.264/AAC MP4 profile") }

                ConversionAssessment(
                    strategy = ConversionStrategy.FULL_TRANSCODE,
                    canDirectRemux = false,
                    strategyLabel = "Smart MP4 Transcode",
                    strategyExplanation = "Re-encoding to universal H.264/AAC SDR MP4 (${reasons.joinToString(", ")}).",
                    needsScaleTo1080p = needsScale,
                    needsHdrToneMap = isHdr,
                    needsVideoTranscode = true,
                    needsAudioTranscode = a !in setOf("none", ""),
                    targetWidth = targetW,
                    targetHeight = targetH,
                    targetFps = cleanTargetFps,
                    droppedTrackNotes = notes
                )
            }
        }
    }

    fun normalizeContainerName(raw: String): String {
        val lower = raw.lowercase().trim().removePrefix(".")
        return when {
            lower.contains("matroska") -> "mkv"
            lower.contains("webm") -> "webm"
            lower.contains("mpegts") -> "ts"
            lower == "mov,mp4,m4a,3gp,3g2,mj2" -> "mp4"
            lower.contains(",") -> lower.split(",").firstOrNull { it in UNINDEXED_OR_LEGACY_CONTAINERS || it in CLEAN_MP4_CONTAINERS } ?: lower.substringBefore(",")
            else -> lower
        }
    }

    fun resolveSafeTargetFps(fps: Double): Double {
        if (fps <= 1.0 || fps > 120.0 || fps.isNaN() || fps.isInfinite()) return 30.0
        return when {
            fps > 60.5 -> 60.0
            else -> fps
        }
    }

    fun buildFfmpegArgs(
        inputPath: String,
        outputPath: String,
        strategy: ConversionStrategy,
        assessment: ConversionAssessment,
        sourceFps: Double,
        colorTransfer: String,
        colorPrimaries: String,
        colorSpace: String,
        audioChannels: Int,
        audioSampleRate: Int,
        hasAudio: Boolean,
        useHardwareEncoder: Boolean = false,
        useModernFpsModeFlag: Boolean = true,
        useFallbackColorspaceFilter: Boolean = false,
        useMinimalSdrFilterFallback: Boolean = false
    ): List<String> {
        val args = mutableListOf<String>()
        args += "-y"

        // Resilient demuxer flags before -i for MKV/TS/unindexed/corrupt streams
        args += listOf(
            "-fflags", "+genpts+discardcorrupt",
            "-err_detect", "ignore_err",
            "-analyzeduration", "100M",
            "-probesize", "100M",
            "-ignore_unknown"
        )
        args += listOf("-i", inputPath)

        args += listOf("-map", "0:v:0")
        if (hasAudio) {
            args += listOf("-map", "0:a:0?")
        }
        // Drop incompatible subtitle/data tracks cleanly
        args += listOf("-sn", "-dn")

        val safeChannels = when {
            audioChannels <= 0 -> 2
            audioChannels > 2 -> 2
            else -> audioChannels
        }
        val safeSampleRate = if (audioSampleRate in setOf(44100, 48000)) audioSampleRate else 48000

        when (strategy) {
            ConversionStrategy.DIRECT_REMUX -> {
                args += listOf("-c", "copy")
                args += listOf("-avoid_negative_ts", "make_zero")
            }

            ConversionStrategy.AUDIO_ONLY_TRANSCODE -> {
                args += listOf("-c:v", "copy")
                if (hasAudio) {
                    args += listOf(
                        "-c:a", "aac",
                        "-b:a", "192k",
                        "-ac", safeChannels.toString(),
                        "-ar", safeSampleRate.toString(),
                        "-af", "aresample=async=1:first_pts=0"
                    )
                }
                args += listOf("-avoid_negative_ts", "make_zero")
            }

            ConversionStrategy.FULL_TRANSCODE -> {
                val filterChain = buildVideoFilterChain(
                    targetWidth = assessment.targetWidth,
                    targetHeight = assessment.targetHeight,
                    needsScaleTo1080p = assessment.needsScaleTo1080p,
                    needsHdrToneMap = assessment.needsHdrToneMap,
                    colorTransfer = colorTransfer,
                    colorPrimaries = colorPrimaries,
                    colorSpace = colorSpace,
                    useFallbackColorspaceFilter = useFallbackColorspaceFilter,
                    useMinimalSdrFilterFallback = useMinimalSdrFilterFallback
                )
                args += listOf("-vf", filterChain)

                val fpsCap = resolveSafeTargetFps(sourceFps)
                val gop = (fpsCap * 2.0).roundToInt().coerceIn(24, 120)
                if (useModernFpsModeFlag) {
                    args += listOf("-fps_mode", "cfr")
                } else {
                    args += listOf("-vsync", "1")
                }
                if (sourceFps > 1.0 && sourceFps <= 60.5) {
                    // Keep exact clean source fps when valid; otherwise clamp to safe CFR rate
                    args += listOf("-r", formatFpsArg(fpsCap))
                } else {
                    args += listOf("-r", formatFpsArg(fpsCap))
                }

                if (useHardwareEncoder) {
                    val targetBitrateKbps = if (assessment.targetWidth >= 1900 || assessment.targetHeight >= 1900) "6500k" else "3800k"
                    args += listOf(
                        "-c:v", "h264_mediacodec",
                        "-ndk_codec", "1",
                        "-b:v", targetBitrateKbps,
                        "-pix_fmt", "yuv420p",
                        "-g", gop.toString()
                    )
                } else {
                    args += listOf(
                        "-c:v", "libx264",
                        "-preset", "veryfast",
                        "-crf", "20",
                        "-profile:v", "high",
                        "-level", "4.1",
                        "-pix_fmt", "yuv420p",
                        "-g", gop.toString()
                    )
                }

                // Explicit SDR BT.709 signaling
                args += listOf(
                    "-colorspace", "bt709",
                    "-color_primaries", "bt709",
                    "-color_trc", "bt709",
                    "-color_range", "tv"
                )

                args += listOf("-avoid_negative_ts", "make_zero")

                if (hasAudio) {
                    args += listOf(
                        "-c:a", "aac",
                        "-b:a", "192k",
                        "-ac", safeChannels.toString(),
                        "-ar", safeSampleRate.toString(),
                        "-af", "aresample=async=1:first_pts=0"
                    )
                }
            }
        }

        args += listOf(
            "-f", "mp4",
            "-movflags", "+faststart",
            "-progress", "pipe:1",
            "-nostats",
            outputPath
        )
        return args
    }

    fun buildVideoFilterChain(
        targetWidth: Int,
        targetHeight: Int,
        needsScaleTo1080p: Boolean,
        needsHdrToneMap: Boolean,
        colorTransfer: String,
        colorPrimaries: String,
        colorSpace: String,
        useFallbackColorspaceFilter: Boolean = false,
        useMinimalSdrFilterFallback: Boolean = false
    ): String {
        val filters = mutableListOf<String>()

        // Downscale cleanly to <= 1080p preserving aspect ratio, never upscaling, even dimensions
        if (needsScaleTo1080p && targetWidth > 0 && targetHeight > 0) {
            filters += "scale=${targetWidth}:${targetHeight}:flags=bilinear"
        } else {
            filters += "scale='if(gt(iw,ih),min(1920,iw),min(1080,iw))':'if(gt(iw,ih),min(1080,ih),min(1920,ih))':force_original_aspect_ratio=decrease"
        }
        filters += "scale=trunc(iw/2)*2:trunc(ih/2)*2"

        if (needsHdrToneMap && !useMinimalSdrFilterFallback) {
            if (useFallbackColorspaceFilter) {
                filters += "colorspace=all=bt709:iall=bt2020:fast=1"
            } else {
                val trc = colorTransfer.lowercase()
                val inTrc = when {
                    trc.contains("std-b67") || trc.contains("hlg") -> "arib-std-b67"
                    else -> "smpte2084"
                }
                val inPrim = if (colorPrimaries.lowercase().contains("bt2020")) "bt2020" else "bt2020"
                val inMatrix = if (colorSpace.lowercase().contains("bt2020")) "bt2020nc" else "bt2020nc"
                // Tone-map HDR PQ/HLG cleanly to BT.709 SDR
                filters += "zscale=pin=$inPrim:min=$inMatrix:tin=$inTrc:t=linear:npl=100"
                filters += "format=gbrpf32le"
                filters += "zscale=p=bt709"
                filters += "tonemap=tonemap=hable:desat=0"
                filters += "zscale=t=bt709:m=bt709:r=tv"
            }
        }

        filters += "format=yuv420p"
        return filters.joinToString(",")
    }

    private fun formatFpsArg(fps: Double): String {
        return if (abs(fps - fps.roundToInt()) < 0.01) {
            fps.roundToInt().toString()
        } else {
            String.format(java.util.Locale.US, "%.3f", fps)
        }
    }

    fun parseFfprobeJson(json: String): FfprobeDetailedMetadata? {
        return runCatching {
            val root = JSONObject(json)
            val streams = root.optJSONArray("streams")
            val format = root.optJSONObject("format")

            var width = 0
            var height = 0
            var rotation = 0
            var videoCodec = "unknown"
            var videoProfile = ""
            var pixelFormat = ""
            var colorTransfer = ""
            var colorPrimaries = ""
            var colorSpace = ""
            var isHdr = false
            var rFps = 0.0
            var avgFps = 0.0
            var videoDurationMs = 0L
            var videoStartMs = 0L

            var audioCodec = "none"
            var audioSampleRate = 0
            var audioChannels = 0
            var audioDurationMs = 0L
            var audioStartMs = 0L
            var hasAudio = false

            val subtitleCodecs = mutableListOf<String>()

            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    val type = s.optString("codec_type").lowercase()
                    val disposition = s.optJSONObject("disposition")
                    val isAttachedPic = disposition?.optInt("attached_pic", 0) == 1

                    if (type == "video" && !isAttachedPic && videoCodec == "unknown") {
                        videoCodec = s.optString("codec_name").ifBlank { "unknown" }
                        videoProfile = s.optString("profile")
                        pixelFormat = s.optString("pix_fmt")
                        colorTransfer = s.optString("color_transfer")
                        colorPrimaries = s.optString("color_primaries")
                        colorSpace = s.optString("color_space")

                        val rawW = s.optInt("width", 0)
                        val rawH = s.optInt("height", 0)
                        rotation = extractStreamRotation(s)
                        if (abs(rotation) == 90 || abs(rotation) == 270) {
                            width = rawH
                            height = rawW
                        } else {
                            width = rawW
                            height = rawH
                        }

                        rFps = parseFraction(s.optString("r_frame_rate"))
                        avgFps = parseFraction(s.optString("avg_frame_rate"))
                        videoDurationMs = extractStreamDurationMs(s)
                        videoStartMs = ((s.optString("start_time").toDoubleOrNull() ?: 0.0) * 1000.0).toLong()

                        isHdr = detectHdrFromStream(
                            videoCodec = videoCodec,
                            pixelFormat = pixelFormat,
                            colorTransfer = colorTransfer,
                            colorPrimaries = colorPrimaries,
                            colorSpace = colorSpace,
                            sideDataJson = s.optJSONArray("side_data_list")?.toString().orEmpty()
                        )
                    } else if (type == "audio" && !hasAudio) {
                        hasAudio = true
                        audioCodec = s.optString("codec_name").ifBlank { "unknown" }
                        audioSampleRate = s.optString("sample_rate").toIntOrNull() ?: s.optInt("sample_rate", 0)
                        audioChannels = s.optInt("channels", 0)
                        audioDurationMs = extractStreamDurationMs(s)
                        audioStartMs = ((s.optString("start_time").toDoubleOrNull() ?: 0.0) * 1000.0).toLong()
                    } else if (type == "subtitle") {
                        val subName = s.optString("codec_name").ifBlank { "subtitle" }
                        subtitleCodecs += subName
                    }
                }
            }

            val formatName = format?.optString("format_name").orEmpty()
            val containerDurationMs = ((format?.optString("duration")?.toDoubleOrNull() ?: 0.0) * 1000.0).toLong()
            val durationMs = maxOf(containerDurationMs, videoDurationMs, audioDurationMs)
            val bitrate = format?.optString("bit_rate")?.toLongOrNull() ?: 0L

            val vfrDetected = isVfrMetrics(rFps, avgFps)
            val effectiveFps = when {
                avgFps in 1.0..120.0 -> avgFps
                rFps in 1.0..120.0 -> rFps
                else -> 0.0
            }

            val avStartOffsetMs = if (hasAudio) abs(videoStartMs - audioStartMs) else 0L
            val normContainer = normalizeContainerName(formatName)
            val unseekableContainer = normContainer in setOf("ts", "mpeg", "flv", "avi", "rm", "rmvb")
            val timestampAnomalies = vfrDetected ||
                rFps > 120.0 ||
                avStartOffsetMs > 150L ||
                videoStartMs < -50L ||
                (hasAudio && audioStartMs < -50L) ||
                durationMs <= 0L ||
                unseekableContainer

            FfprobeDetailedMetadata(
                containerFormatName = formatName,
                width = width,
                height = height,
                rotationDegrees = rotation,
                durationMs = durationMs,
                bitrateBps = bitrate,
                videoCodec = videoCodec,
                videoProfile = videoProfile,
                pixelFormat = pixelFormat,
                colorTransfer = colorTransfer,
                colorPrimaries = colorPrimaries,
                colorSpace = colorSpace,
                isHdr = isHdr,
                rFrameRate = rFps,
                avgFrameRate = avgFps,
                effectiveFps = effectiveFps,
                isVariableFrameRate = vfrDetected,
                audioCodec = audioCodec,
                audioSampleRate = audioSampleRate,
                audioChannels = audioChannels,
                videoDurationMs = videoDurationMs,
                audioDurationMs = audioDurationMs,
                videoStartMs = videoStartMs,
                audioStartMs = audioStartMs,
                avStartOffsetMs = avStartOffsetMs,
                subtitleCodecs = subtitleCodecs,
                hasTimestampAnomalies = timestampAnomalies,
                isSeekableLikely = !unseekableContainer && durationMs > 0L
            )
        }.getOrNull()
    }

    internal fun detectHdrFromStream(
        videoCodec: String,
        pixelFormat: String,
        colorTransfer: String,
        colorPrimaries: String,
        colorSpace: String,
        sideDataJson: String = ""
    ): Boolean {
        val trc = colorTransfer.lowercase()
        val prim = colorPrimaries.lowercase()
        val space = colorSpace.lowercase()
        val pix = pixelFormat.lowercase()
        val codec = videoCodec.lowercase()
        val side = sideDataJson.lowercase()

        if (trc.contains("2084") || trc.contains("arib-std-b67") || trc.contains("hlg")) return true
        if (prim.contains("bt2020") || space.contains("bt2020")) return true
        if (codec.startsWith("dvhe") || codec.startsWith("dvh1")) return true
        if (side.contains("mastering display") || side.contains("content light level") || side.contains("dovi")) return true
        val isHighBitDepth = pix.contains("10") || pix.contains("12") || pix.contains("p010")
        return isHighBitDepth && (trc.isNotBlank() && trc != "bt709" && trc != "unknown")
    }

    private fun isVfrMetrics(rFps: Double, avgFps: Double): Boolean {
        if (rFps > 120.0) return true
        if (rFps <= 0.0 || avgFps <= 0.0) return false
        val maxVal = maxOf(rFps, avgFps)
        val relDiff = abs(rFps - avgFps) / maxVal
        return relDiff > 0.06
    }

    private fun parseFraction(raw: String): Double {
        val clean = raw.trim()
        if (clean.isBlank() || clean == "0/0") return 0.0
        if ("/" in clean) {
            val parts = clean.split("/")
            val num = parts.getOrNull(0)?.toDoubleOrNull() ?: return 0.0
            val den = parts.getOrNull(1)?.toDoubleOrNull() ?: return 0.0
            if (den <= 0.0) return 0.0
            return num / den
        }
        return clean.toDoubleOrNull() ?: 0.0
    }

    private fun extractStreamRotation(stream: JSONObject): Int {
        val tagsRot = stream.optJSONObject("tags")?.optString("rotate")?.toIntOrNull()
        if (tagsRot != null) return tagsRot
        val sideData = stream.optJSONArray("side_data_list") ?: return 0
        for (i in 0 until sideData.length()) {
            val item = sideData.optJSONObject(i) ?: continue
            if (item.has("rotation")) {
                return item.optInt("rotation", 0)
            }
        }
        return 0
    }

    private fun extractStreamDurationMs(stream: JSONObject): Long {
        val sec = stream.optString("duration").toDoubleOrNull()
        if (sec != null && sec > 0.0) return (sec * 1000.0).toLong()
        val tagDur = stream.optJSONObject("tags")?.optString("DURATION").orEmpty()
        if (tagDur.isNotBlank()) {
            val parsed = parseHmsDurationMs(tagDur)
            if (parsed > 0L) return parsed
        }
        return 0L
    }

    private fun parseHmsDurationMs(hms: String): Long {
        val parts = hms.trim().split(":")
        if (parts.size != 3) return 0L
        val h = parts[0].toLongOrNull() ?: return 0L
        val m = parts[1].toLongOrNull() ?: return 0L
        val s = parts[2].toDoubleOrNull() ?: return 0L
        return ((h * 3600L + m * 60L) * 1000L) + (s * 1000.0).toLong()
    }
}
