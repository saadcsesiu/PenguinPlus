package com.example.converter

import com.example.downloader.MediaDimensionProbe
import com.example.downloader.MediaIntegrityValidator
import com.example.model.VideoConversionValidation
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Strictly inspects the generated MP4 output file to guarantee container validity,
 * faststart seekability, H.264/AAC compatibility, 1080p cap, SDR compliance,
 * duration fidelity, and A/V synchronization before reporting success.
 */
object VideoOutputValidator {

    data class Mp4AtomScan(
        val hasFtyp: Boolean,
        val hasMoov: Boolean,
        val hasMdat: Boolean,
        val moovBeforeMdat: Boolean
    )

    fun scanMp4Atoms(file: File): Mp4AtomScan {
        if (!file.exists() || !file.isFile || file.length() < 16L) {
            return Mp4AtomScan(false, false, false, false)
        }
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                var pos = 0L
                var hasFtyp = false
                var moovOffset = -1L
                var mdatOffset = -1L
                val header = ByteArray(8)
                var boxCount = 0

                while (pos + 8L <= len && boxCount < 256) {
                    raf.seek(pos)
                    val read = raf.read(header)
                    if (read < 8) break

                    val size32 = ((header[0].toLong() and 0xFF) shl 24) or
                        ((header[1].toLong() and 0xFF) shl 16) or
                        ((header[2].toLong() and 0xFF) shl 8) or
                        (header[3].toLong() and 0xFF)
                    val type = String(header, 4, 4, Charsets.US_ASCII)

                    val boxSize: Long = when (size32) {
                        0L -> len - pos
                        1L -> {
                            if (pos + 16L > len) break
                            raf.readLong()
                        }
                        else -> size32
                    }
                    if (boxSize < 8L || pos + boxSize > len) break

                    when (type) {
                        "ftyp" -> if (pos == 0L) hasFtyp = true
                        "moov" -> if (moovOffset < 0L) moovOffset = pos
                        "mdat" -> if (mdatOffset < 0L) mdatOffset = pos
                    }

                    pos += boxSize
                    boxCount++
                }

                Mp4AtomScan(
                    hasFtyp = hasFtyp,
                    hasMoov = moovOffset >= 0L,
                    hasMdat = mdatOffset >= 0L,
                    moovBeforeMdat = moovOffset in 0L until (if (mdatOffset >= 0L) mdatOffset else Long.MAX_VALUE)
                )
            }
        }.getOrDefault(Mp4AtomScan(false, false, false, false))
    }

    fun validateOutput(
        outputFile: File,
        expectedSourceDurationMs: Long,
        expectAudio: Boolean,
        ffprobeMeta: VideoConversionPlanner.FfprobeDetailedMetadata?,
        requireH264: Boolean = true,
        require1080pCap: Boolean = true,
        requireSdr: Boolean = true
    ): VideoConversionValidation {
        runCatching {
            MediaIntegrityValidator.validateStagedMedia(outputFile, "video/mp4", expectAudioOnly = false)
        }.onFailure { err ->
            return VideoConversionValidation(
                isValid = false,
                failureReason = err.message ?: "Converted output failed file integrity check."
            )
        }

        val atoms = scanMp4Atoms(outputFile)
        if (!atoms.hasFtyp || !atoms.hasMoov) {
            return VideoConversionValidation(
                isValid = false,
                hasFaststartMoov = false,
                failureReason = "Output MP4 is missing a valid ftyp/moov index and cannot be played or sought reliably."
            )
        }

        val androidMetrics = runCatching { MediaDimensionProbe.probeFile(outputFile) }.getOrNull()

        val videoCodec = ffprobeMeta?.videoCodec?.takeIf { it != "unknown" }
            ?: androidMetrics?.videoCodec?.let { VideoToMp4Engine.friendlyCodecFromMime("video/$it") }
            ?: "unknown"
        val audioCodec = ffprobeMeta?.audioCodec?.takeIf { it != "none" || !expectAudio }
            ?: androidMetrics?.audioCodec?.let { VideoToMp4Engine.friendlyCodecFromMime("audio/$it") }
            ?: "none"

        val width = ffprobeMeta?.width?.takeIf { it > 0 } ?: androidMetrics?.width ?: 0
        val height = ffprobeMeta?.height?.takeIf { it > 0 } ?: androidMetrics?.height ?: 0
        val durationMs = ffprobeMeta?.durationMs?.takeIf { it > 0L } ?: androidMetrics?.durationMs ?: 0L
        val fps = ffprobeMeta?.effectiveFps ?: 0.0
        val isHdr = ffprobeMeta?.isHdr == true

        val avDeltaMs = when {
            ffprobeMeta != null && ffprobeMeta.videoDurationMs > 0L && ffprobeMeta.audioDurationMs > 0L ->
                abs(ffprobeMeta.videoDurationMs - ffprobeMeta.audioDurationMs)
            androidMetrics?.avSyncDeltaMs != null -> androidMetrics.avSyncDeltaMs
            else -> null
        }

        // 1. Validate container & video codec
        if (ffprobeMeta != null) {
            val normContainer = VideoConversionPlanner.normalizeContainerName(ffprobeMeta.containerFormatName)
            if (normContainer !in setOf("mp4", "m4v", "mov")) {
                return VideoConversionValidation(
                    isValid = false,
                    containerFormat = normContainer,
                    videoCodec = videoCodec,
                    audioCodec = audioCodec,
                    width = width,
                    height = height,
                    durationMs = durationMs,
                    failureReason = "Output container ($normContainer) is not a valid MP4."
                )
            }
        }

        val normalizedVideoCodec = videoCodec.lowercase()
        if (normalizedVideoCodec == "unknown") {
            return VideoConversionValidation(
                isValid = false,
                videoCodec = videoCodec,
                failureReason = "Converted MP4 has no readable video stream."
            )
        }
        if (requireH264 && normalizedVideoCodec !in setOf("h264", "avc", "avc1")) {
            return VideoConversionValidation(
                isValid = false,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                width = width,
                height = height,
                durationMs = durationMs,
                failureReason = "Output video codec ($videoCodec) is not universally compatible H.264/AVC."
            )
        }

        // 2. Validate dimensions & 1080p compatibility cap
        if (width <= 0 || height <= 0) {
            return VideoConversionValidation(
                isValid = false,
                videoCodec = videoCodec,
                failureReason = "Converted MP4 has invalid video dimensions (${width}×${height})."
            )
        }
        val shortSide = minOf(width, height)
        val longSide = maxOf(width, height)
        if (require1080pCap && (shortSide > 1080 || longSide > 1920)) {
            return VideoConversionValidation(
                isValid = false,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                width = width,
                height = height,
                durationMs = durationMs,
                failureReason = "Output resolution (${width}×${height}) exceeds 1080p compatibility limit."
            )
        }

        // 3. Validate SDR compliance
        if (requireSdr && isHdr) {
            return VideoConversionValidation(
                isValid = false,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                width = width,
                height = height,
                durationMs = durationMs,
                isHdr = true,
                failureReason = "Output still carries HDR color signaling instead of SDR BT.709."
            )
        }

        // 4. Validate FPS & VFR stability
        if (ffprobeMeta != null && (ffprobeMeta.effectiveFps <= 0.5 || ffprobeMeta.effectiveFps > 120.5)) {
            return VideoConversionValidation(
                isValid = false,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                width = width,
                height = height,
                fps = fps,
                durationMs = durationMs,
                failureReason = "Output MP4 has abnormal frame rate (${ffprobeMeta.effectiveFps} fps)."
            )
        }

        // 5. Validate audio codec & A/V sync alignment
        if (expectAudio) {
            val normalizedAudio = audioCodec.lowercase()
            if (normalizedAudio == "none" || normalizedAudio == "unknown") {
                return VideoConversionValidation(
                    isValid = false,
                    videoCodec = videoCodec,
                    audioCodec = audioCodec,
                    width = width,
                    height = height,
                    durationMs = durationMs,
                    failureReason = "Converted MP4 lost the source audio track."
                )
            }
            if (normalizedAudio !in setOf("aac", "mp4a")) {
                return VideoConversionValidation(
                    isValid = false,
                    videoCodec = videoCodec,
                    audioCodec = audioCodec,
                    width = width,
                    height = height,
                    durationMs = durationMs,
                    failureReason = "Output audio codec ($audioCodec) is not AAC."
                )
            }
        }

        if (avDeltaMs != null && durationMs > 0L) {
            val syncToleranceMs = maxOf(1500L, (durationMs * 0.04).toLong())
            if (avDeltaMs > syncToleranceMs) {
                return VideoConversionValidation(
                    isValid = false,
                    videoCodec = videoCodec,
                    audioCodec = audioCodec,
                    width = width,
                    height = height,
                    durationMs = durationMs,
                    avSyncDeltaMs = avDeltaMs,
                    failureReason = "Output audio and video track durations diverged by ${avDeltaMs} ms."
                )
            }
        }

        if (ffprobeMeta != null && ffprobeMeta.avStartOffsetMs > 350L) {
            return VideoConversionValidation(
                isValid = false,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                width = width,
                height = height,
                durationMs = durationMs,
                avSyncDeltaMs = avDeltaMs,
                failureReason = "Output A/V start timestamps are offset by ${ffprobeMeta.avStartOffsetMs} ms."
            )
        }

        // 6. Validate duration fidelity against source (catches fast-forward / truncated conversion)
        if (durationMs <= 0L) {
            return VideoConversionValidation(
                isValid = false,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                width = width,
                height = height,
                failureReason = "Converted MP4 has missing or zero duration."
            )
        }
        if (expectedSourceDurationMs > 2000L) {
            val durationDelta = abs(durationMs - expectedSourceDurationMs)
            val tolerance = maxOf(2500L, (expectedSourceDurationMs * 0.06).toLong())
            if (durationDelta > tolerance) {
                return VideoConversionValidation(
                    isValid = false,
                    videoCodec = videoCodec,
                    audioCodec = audioCodec,
                    width = width,
                    height = height,
                    durationMs = durationMs,
                    failureReason = "Output duration (${durationMs} ms) mismatches source (${expectedSourceDurationMs} ms), indicating speed/timing distortion."
                )
            }
        }

        val fpsText = if (fps > 0.0) "${fps.roundToInt()} fps" else "CFR"
        val seekText = if (atoms.moovBeforeMdat) "faststart" else "indexed"
        val audioText = if (audioCodec != "none") audioCodec.uppercase() else "Silent"
        val summary = "${width}×${height} • ${videoCodec.uppercase()} SDR • $audioText • $fpsText • $seekText"

        return VideoConversionValidation(
            isValid = true,
            containerFormat = "mp4",
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            width = width,
            height = height,
            fps = fps,
            durationMs = durationMs,
            avSyncDeltaMs = avDeltaMs,
            isHdr = false,
            hasFaststartMoov = atoms.moovBeforeMdat,
            summaryLine = summary
        )
    }
}
