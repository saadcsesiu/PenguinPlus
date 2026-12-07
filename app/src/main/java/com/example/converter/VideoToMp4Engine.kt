package com.example.converter

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.example.downloader.DownloadFailureReason
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaIntegrityValidator
import com.example.downloader.StoragePreflight
import com.example.model.ConversionStrategy
import com.example.model.VideoConversionValidation
import com.example.model.VideoSourceInfo
import com.example.util.MediaStoreSaver
import com.example.util.SavedMediaResult
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * On-device Video-to-MP4 metadata inspector, compatibility planner, converter, and validator.
 * Uses Android MediaExtractor/MediaMetadataRetriever + FFprobe/FFmpeg for broad format support,
 * timestamp/seekability repair, HDR-to-SDR tone mapping, 1080p compatibility capping,
 * A/V sync normalization, and strict post-conversion output validation.
 */
class VideoToMp4Engine internal constructor(
    private val context: Context,
    private val customToolResolver: (() -> FfmpegPaths?)? = null
) {
    constructor(context: Context) : this(context, null)

    data class RemuxAssessment(
        val canDirectRemux: Boolean,
        val strategyLabel: String,
        val strategyExplanation: String
    )

    data class ConversionFileResult(
        val outputFile: File,
        val outputFileName: String,
        val shareUriString: String,
        val outputSizeBytes: Long,
        val usedRemux: Boolean,
        val validation: VideoConversionValidation? = null,
        val compatibilityNote: String? = null
    )

    internal data class FfmpegPaths(
        val ffmpegBin: File,
        val ffprobeBin: File,
        val ldLibraryPath: String,
        val allowHardwareCodec: Boolean = true,
        val useModernFpsModeFlag: Boolean = true
    )

    private val activeProcesses = ConcurrentHashMap<String, Process>()

    suspend fun inspectUri(uri: Uri): Result<VideoSourceInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val (displayName, reportedSize) = queryUriNameAndSize(uri)
            val ext = displayName.substringAfterLast(".", "").lowercase().ifBlank { "video" }

            var durationMs = 0L
            var width = 0
            var height = 0
            var bitrateBps = 0L
            var videoCodec = "unknown"
            var audioCodec = "none"
            var hasAudioTrack = false
            var fps = 0.0
            var isHdr = false
            var colorTransfer = ""
            var colorPrimaries = ""
            var colorSpace = ""
            var audioSampleRate = 0
            var audioChannels = 0

            // Fast zero-copy Android inspection via ContentResolver FD
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (rot == 90 || rot == 270) {
                        width = rawH
                        height = rawW
                    } else {
                        width = rawW
                        height = rawH
                    }
                    bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
                } finally {
                    runCatching { retriever.release() }
                }
            }

            runCatching {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(context, uri, null)
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase().orEmpty()
                        if (mime.startsWith("video/") && videoCodec == "unknown") {
                            videoCodec = friendlyCodecFromMime(mime)
                            if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                                width = format.getInteger(MediaFormat.KEY_WIDTH)
                            }
                            if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                                height = format.getInteger(MediaFormat.KEY_HEIGHT)
                            }
                            if (durationMs <= 0L && format.containsKey(MediaFormat.KEY_DURATION)) {
                                durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                            }
                            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                                fps = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                                    .getOrElse { runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrDefault(0.0) }
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
                                val standard = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else 0
                                if (transfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                                    isHdr = true
                                    colorTransfer = "smpte2084"
                                } else if (transfer == MediaFormat.COLOR_TRANSFER_HLG) {
                                    isHdr = true
                                    colorTransfer = "arib-std-b67"
                                }
                                if (standard == MediaFormat.COLOR_STANDARD_BT2020) {
                                    isHdr = true
                                    colorPrimaries = "bt2020"
                                    colorSpace = "bt2020nc"
                                }
                            }
                        } else if (mime.startsWith("audio/") && !hasAudioTrack) {
                            hasAudioTrack = true
                            audioCodec = friendlyCodecFromMime(mime)
                            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                audioSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                audioChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                        }
                    }
                } finally {
                    runCatching { extractor.release() }
                }
            }

            // Deep FFprobe inspection without copying 800 MB+ files:
            // 1) Direct file path if file:// URI
            // 2) Streaming via pipe:0 (up to 48 MB header probe) for content:// URIs
            // 3) Staged fallback ONLY if both pipe:0 and Android extractors could not identify streams
            val localFile = resolveLocalFileIfDirect(uri)
            var detailedProbe: VideoConversionPlanner.FfprobeDetailedMetadata? = if (localFile != null) {
                probeFileDetailedWithFfprobe(localFile)
            } else {
                probeUriViaPipeWithFfprobe(uri)
            }

            if (detailedProbe == null && (videoCodec == "unknown" || width <= 0 || durationMs <= 0L)) {
                val probeTempDir = File(File(context.cacheDir, "video_to_mp4"), "probe_${System.currentTimeMillis()}")
                try {
                    probeTempDir.mkdirs()
                    val staged = File(probeTempDir, "probe_input.$ext")
                    copyUriToFile(uri, staged)
                    detailedProbe = probeFileDetailedWithFfprobe(staged)
                } finally {
                    runCatching { probeTempDir.deleteRecursively() }
                }
            }

            var actualContainer = ext
            var pixelFormat = ""
            var isVfr = false
            var isSeekable = true
            var hasTimestampAnomalies = false
            var avStartOffsetMs = 0L
            var subtitleCodecs = emptyList<String>()

            if (detailedProbe != null) {
                if (detailedProbe.width > 0) width = detailedProbe.width
                if (detailedProbe.height > 0) height = detailedProbe.height
                if (detailedProbe.durationMs > 0L) durationMs = detailedProbe.durationMs
                if (detailedProbe.videoCodec.isNotBlank() && detailedProbe.videoCodec != "unknown") {
                    videoCodec = detailedProbe.videoCodec
                }
                if (detailedProbe.audioCodec.isNotBlank()) {
                    audioCodec = detailedProbe.audioCodec
                }
                if (detailedProbe.bitrateBps > 0L) bitrateBps = detailedProbe.bitrateBps
                if (detailedProbe.containerFormatName.isNotBlank()) {
                    actualContainer = VideoConversionPlanner.normalizeContainerName(detailedProbe.containerFormatName)
                }
                if (detailedProbe.effectiveFps > 0.0) fps = detailedProbe.effectiveFps
                isVfr = detailedProbe.isVariableFrameRate
                if (detailedProbe.isHdr) isHdr = true
                if (detailedProbe.colorTransfer.isNotBlank()) colorTransfer = detailedProbe.colorTransfer
                if (detailedProbe.colorPrimaries.isNotBlank()) colorPrimaries = detailedProbe.colorPrimaries
                if (detailedProbe.colorSpace.isNotBlank()) colorSpace = detailedProbe.colorSpace
                pixelFormat = detailedProbe.pixelFormat
                if (detailedProbe.audioSampleRate > 0) audioSampleRate = detailedProbe.audioSampleRate
                if (detailedProbe.audioChannels > 0) audioChannels = detailedProbe.audioChannels
                isSeekable = detailedProbe.isSeekableLikely
                hasTimestampAnomalies = detailedProbe.hasTimestampAnomalies
                avStartOffsetMs = detailedProbe.avStartOffsetMs
                subtitleCodecs = detailedProbe.subtitleCodecs
            }

            if (videoCodec == "unknown" && width <= 0 && durationMs <= 0L) {
                throw MediaDownloadException(
                    DownloadFailureReason.UNSUPPORTED_FORMAT,
                    "Could not detect a readable video stream in \"$displayName\"."
                )
            }

            val assessment = VideoConversionPlanner.assessConversionStrategy(
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                containerFormat = actualContainer,
                width = width,
                height = height,
                fps = fps,
                isVariableFrameRate = isVfr,
                isHdr = isHdr,
                pixelFormat = pixelFormat,
                durationMs = durationMs,
                avStartOffsetMs = avStartOffsetMs,
                audioChannels = audioChannels,
                hasTimestampAnomalies = hasTimestampAnomalies,
                isSeekable = isSeekable,
                subtitleCodecs = subtitleCodecs
            )

            VideoSourceInfo(
                uriString = uri.toString(),
                displayName = displayName,
                fileSizeBytes = reportedSize,
                durationMs = durationMs,
                width = width,
                height = height,
                originalFormat = ext,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                bitrateBps = bitrateBps,
                canDirectRemux = assessment.canDirectRemux,
                strategyLabel = assessment.strategyLabel,
                strategyExplanation = assessment.strategyExplanation,
                actualContainer = actualContainer,
                fps = fps,
                isVariableFrameRate = isVfr,
                isHdr = isHdr,
                colorTransfer = colorTransfer,
                colorPrimaries = colorPrimaries,
                colorSpace = colorSpace,
                pixelFormat = pixelFormat,
                isSeekable = isSeekable,
                hasTimestampAnomalies = hasTimestampAnomalies,
                avStartOffsetMs = avStartOffsetMs,
                audioSampleRate = audioSampleRate,
                audioChannels = audioChannels,
                droppedTrackNotes = assessment.droppedTrackNotes,
                conversionPlan = assessment.strategy
            )
        }
    }

    suspend fun convertUriToMp4(
        taskId: String,
        sourceUri: Uri,
        sourceInfo: VideoSourceInfo,
        onProgress: suspend (Float, String) -> Unit
    ): Result<ConversionFileResult> = withContext(Dispatchers.IO) {
        val workDir = File(File(context.cacheDir, "video_to_mp4"), taskId)
        val outputDir = File(context.filesDir, "converted_mp4")
        val cleanBase = sourceInfo.displayName
            .substringBeforeLast(".")
            .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "converted_video" }
        val outputFileName = "${cleanBase}_mp4_${System.currentTimeMillis()}.mp4"
        val outputFile = File(outputDir, outputFileName)

        try {
            workDir.mkdirs()
            outputDir.mkdirs()
            cleanupStaleOutputs(outputDir)

            val directLocalFile = resolveLocalFileIfDirect(sourceUri)
            val requiredBytes = if (directLocalFile != null) {
                sourceInfo.fileSizeBytes
            } else {
                // Staging content:// input + creating output on same storage partition
                (sourceInfo.fileSizeBytes * 1.65).toLong()
            }
            StoragePreflight.ensureSufficientStorage(outputDir, expectedBytes = requiredBytes)

            val inputFile = if (directLocalFile != null) {
                onProgress(0.06f, "Reading local video directly (zero extra temp copy)...")
                directLocalFile
            } else {
                val ext = sourceInfo.actualContainer.ifBlank { sourceInfo.originalFormat }.ifBlank { "bin" }
                val stagedInput = File(workDir, "source_input.$ext")
                onProgress(0.02f, "Staging source video into workspace...")
                copyUriToFile(sourceUri, stagedInput, sourceInfo.fileSizeBytes) { frac ->
                    onProgress(0.02f + frac * 0.10f, "Staging source video into workspace...")
                }
                stagedInput
            }

            if (!coroutineContext.isActive) {
                throw CancellationException("Conversion cancelled")
            }

            convertFileToMp4Internal(
                taskId = taskId,
                sourceFile = inputFile,
                outputFile = outputFile,
                sourceHint = sourceInfo,
                baseProgress = if (directLocalFile != null) 0.08f else 0.12f,
                onProgress = onProgress
            )
        } catch (e: CancellationException) {
            runCatching { outputFile.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { outputFile.delete() }
            Result.failure(e)
        } finally {
            activeProcesses.remove(taskId)
            runCatching { workDir.deleteRecursively() }
        }
    }

    suspend fun convertFileToMp4(
        taskId: String,
        sourceFile: File,
        outputFile: File,
        onProgress: suspend (Float, String) -> Unit
    ): Result<ConversionFileResult> = withContext(Dispatchers.IO) {
        try {
            if (!sourceFile.exists() || !sourceFile.isFile || sourceFile.length() <= 0L) {
                throw MediaDownloadException(
                    DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                    "Source video file does not exist or is empty."
                )
            }
            StoragePreflight.ensureSufficientStorage(
                outputFile.parentFile ?: context.filesDir,
                expectedBytes = sourceFile.length()
            )
            convertFileToMp4Internal(
                taskId = taskId,
                sourceFile = sourceFile,
                outputFile = outputFile,
                sourceHint = null,
                baseProgress = 0.05f,
                onProgress = onProgress
            )
        } catch (e: CancellationException) {
            runCatching { outputFile.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { outputFile.delete() }
            Result.failure(e)
        } finally {
            activeProcesses.remove(taskId)
        }
    }

    private suspend fun convertFileToMp4Internal(
        taskId: String,
        sourceFile: File,
        outputFile: File,
        sourceHint: VideoSourceInfo?,
        baseProgress: Float,
        onProgress: suspend (Float, String) -> Unit
    ): Result<ConversionFileResult> {
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        val detailed = probeFileDetailedWithFfprobe(sourceFile)
        val androidFallback = if (detailed == null) probeFileMetadata(sourceFile) else null

        val ext = sourceFile.extension.lowercase().ifBlank { sourceHint?.originalFormat ?: "tmp" }
        val container = detailed?.containerFormatName?.takeIf { it.isNotBlank() }
            ?.let { VideoConversionPlanner.normalizeContainerName(it) }
            ?: sourceHint?.actualContainer?.takeIf { it.isNotBlank() }
            ?: ext
        val videoCodec = detailed?.videoCodec?.takeIf { it != "unknown" }
            ?: androidFallback?.first?.takeIf { it != "unknown" }
            ?: sourceHint?.videoCodec
            ?: "unknown"
        val audioCodec = detailed?.audioCodec
            ?: androidFallback?.second
            ?: sourceHint?.audioCodec
            ?: "none"
        val durationMs = detailed?.durationMs?.takeIf { it > 0L }
            ?: androidFallback?.third?.takeIf { it > 0L }
            ?: sourceHint?.durationMs
            ?: 0L
        val width = detailed?.width?.takeIf { it > 0 } ?: sourceHint?.width ?: 0
        val height = detailed?.height?.takeIf { it > 0 } ?: sourceHint?.height ?: 0
        val fps = detailed?.effectiveFps?.takeIf { it > 0.0 } ?: sourceHint?.fps ?: 0.0
        val isVfr = detailed?.isVariableFrameRate ?: sourceHint?.isVariableFrameRate ?: false
        val isHdr = detailed?.isHdr ?: sourceHint?.isHdr ?: false
        val colorTransfer = detailed?.colorTransfer?.ifBlank { sourceHint?.colorTransfer.orEmpty() }
            ?: sourceHint?.colorTransfer.orEmpty()
        val colorPrimaries = detailed?.colorPrimaries?.ifBlank { sourceHint?.colorPrimaries.orEmpty() }
            ?: sourceHint?.colorPrimaries.orEmpty()
        val colorSpace = detailed?.colorSpace?.ifBlank { sourceHint?.colorSpace.orEmpty() }
            ?: sourceHint?.colorSpace.orEmpty()
        val pixelFormat = detailed?.pixelFormat?.ifBlank { sourceHint?.pixelFormat.orEmpty() }
            ?: sourceHint?.pixelFormat.orEmpty()
        val avStartOffsetMs = detailed?.avStartOffsetMs ?: sourceHint?.avStartOffsetMs ?: 0L
        val audioChannels = detailed?.audioChannels?.takeIf { it > 0 } ?: sourceHint?.audioChannels ?: 0
        val audioSampleRate = detailed?.audioSampleRate?.takeIf { it > 0 } ?: sourceHint?.audioSampleRate ?: 0
        val hasTimestampAnomalies = detailed?.hasTimestampAnomalies ?: sourceHint?.hasTimestampAnomalies ?: false
        val isSeekable = detailed?.isSeekableLikely ?: sourceHint?.isSeekable ?: true
        val subtitleCodecs = detailed?.subtitleCodecs ?: emptyList()

        val assessment = VideoConversionPlanner.assessConversionStrategy(
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            containerFormat = container,
            width = width,
            height = height,
            fps = fps,
            isVariableFrameRate = isVfr,
            isHdr = isHdr,
            pixelFormat = pixelFormat,
            durationMs = durationMs,
            avStartOffsetMs = avStartOffsetMs,
            audioChannels = audioChannels,
            hasTimestampAnomalies = hasTimestampAnomalies,
            isSeekable = isSeekable,
            subtitleCodecs = subtitleCodecs
        )

        val hasAudio = audioCodec.lowercase() !in setOf("none", "")
        val compatNote = assessment.droppedTrackNotes.takeIf { it.isNotEmpty() }?.joinToString(" ")
        val ffmpegPaths = ensureFfmpegBinaryPaths()

        // 1. Try fast remux or audio-only remux ONLY when planner verified compatibility
        if (assessment.strategy == ConversionStrategy.DIRECT_REMUX ||
            assessment.strategy == ConversionStrategy.AUDIO_ONLY_TRANSCODE
        ) {
            val isDirect = assessment.strategy == ConversionStrategy.DIRECT_REMUX
            if (ffmpegPaths != null) {
                val label = if (isDirect) {
                    "Remuxing compatible H.264/AAC streams to faststart MP4..."
                } else {
                    "Copying clean H.264 video & syncing AAC audio..."
                }
                onProgress(baseProgress, label)
                val args = VideoConversionPlanner.buildFfmpegArgs(
                    inputPath = sourceFile.absolutePath,
                    outputPath = outputFile.absolutePath,
                    strategy = assessment.strategy,
                    assessment = assessment,
                    sourceFps = fps,
                    colorTransfer = colorTransfer,
                    colorPrimaries = colorPrimaries,
                    colorSpace = colorSpace,
                    audioChannels = audioChannels,
                    audioSampleRate = audioSampleRate,
                    hasAudio = hasAudio,
                    useHardwareEncoder = false,
                    useModernFpsModeFlag = ffmpegPaths.useModernFpsModeFlag
                )
                val (exit, _) = runFfmpegCommand(
                    taskId = taskId,
                    paths = ffmpegPaths,
                    args = args,
                    durationMs = durationMs,
                    onProgress = { p -> onProgress(baseProgress + p * (0.90f - baseProgress), label) }
                )
                if (exit == 0 && outputFile.exists() && outputFile.length() > 0L) {
                    onProgress(0.94f, "Verifying MP4 playback & A/V sync...")
                    val validation = validateOutputFile(outputFile, durationMs, hasAudio)
                    if (validation.isValid) {
                        onProgress(1f, "MP4 ready (${validation.summaryLine}).")
                        return Result.success(
                            ConversionFileResult(
                                outputFile = outputFile,
                                outputFileName = outputFile.name,
                                shareUriString = resolveShareUri(outputFile).toString(),
                                outputSizeBytes = outputFile.length(),
                                usedRemux = isDirect,
                                validation = validation,
                                compatibilityNote = compatNote
                            )
                        )
                    }
                }
                runCatching { outputFile.delete() }
            } else if (isDirect && container in setOf("mp4", "m4v", "mov")) {
                // Only use Android MediaMuxer when FFmpeg is absent AND source is already clean MP4/MOV
                val muxed = runCatching {
                    onProgress(baseProgress, "Repackaging MP4 tracks with Android MediaMuxer...")
                    remuxWithAndroidMediaMuxer(sourceFile, outputFile) { p ->
                        onProgress(baseProgress + p * (0.90f - baseProgress), "Repackaging MP4 tracks...")
                    }
                }.getOrDefault(false)
                if (muxed && outputFile.exists() && outputFile.length() > 0L) {
                    val validation = validateOutputFile(outputFile, durationMs, hasAudio)
                    if (validation.isValid) {
                        onProgress(1f, "MP4 ready (${validation.summaryLine}).")
                        return Result.success(
                            ConversionFileResult(
                                outputFile = outputFile,
                                outputFileName = outputFile.name,
                                shareUriString = resolveShareUri(outputFile).toString(),
                                outputSizeBytes = outputFile.length(),
                                usedRemux = true,
                                validation = validation,
                                compatibilityNote = compatNote
                            )
                        )
                    }
                }
                runCatching { outputFile.delete() }
            }
        }

        // 2. Full Transcode Path (1080p cap, HDR->SDR BT.709 tone-map, H.264/AAC, CFR + aresample sync, +faststart)
        if (ffmpegPaths == null) {
            throw MediaDownloadException(
                DownloadFailureReason.UNSUPPORTED_FORMAT,
                "FFmpeg converter binary is unavailable on this runtime to transcode $videoCodec ($container)."
            )
        }

        // Hardware acceleration attempt for large non-HDR files with clean fallback to libx264
        val shouldTryHardware = ffmpegPaths.allowHardwareCodec &&
            !assessment.needsHdrToneMap &&
            sourceFile.length() >= 40L * 1024L * 1024L

        if (shouldTryHardware) {
            onProgress(baseProgress, "Hardware-accelerated H.264/AAC MP4 encoding...")
            val hwArgs = VideoConversionPlanner.buildFfmpegArgs(
                inputPath = sourceFile.absolutePath,
                outputPath = outputFile.absolutePath,
                strategy = ConversionStrategy.FULL_TRANSCODE,
                assessment = assessment,
                sourceFps = fps,
                colorTransfer = colorTransfer,
                colorPrimaries = colorPrimaries,
                colorSpace = colorSpace,
                audioChannels = audioChannels,
                audioSampleRate = audioSampleRate,
                hasAudio = hasAudio,
                useHardwareEncoder = true,
                useModernFpsModeFlag = ffmpegPaths.useModernFpsModeFlag
            )
            val (hwExit, _) = runFfmpegCommand(
                taskId = taskId,
                paths = ffmpegPaths,
                args = hwArgs,
                durationMs = durationMs,
                onProgress = { p -> onProgress(baseProgress + p * (0.90f - baseProgress), "Converting to MP4 (hardware H.264)...") }
            )
            if (!coroutineContext.isActive) throw CancellationException("Conversion cancelled")
            if (hwExit == 0 && outputFile.exists() && outputFile.length() > 0L) {
                onProgress(0.94f, "Validating MP4 compatibility & sync...")
                val validation = validateOutputFile(outputFile, durationMs, hasAudio)
                if (validation.isValid) {
                    onProgress(1f, "MP4 conversion complete (${validation.summaryLine}).")
                    return Result.success(
                        ConversionFileResult(
                            outputFile = outputFile,
                            outputFileName = outputFile.name,
                            shareUriString = resolveShareUri(outputFile).toString(),
                            outputSizeBytes = outputFile.length(),
                            usedRemux = false,
                            validation = validation,
                            compatibilityNote = compatNote
                        )
                    )
                }
            }
            runCatching { outputFile.delete() }
        }

        // Software libx264 universal compatibility transcode
        val swStatusLabel = buildString {
            append("Encoding universal H.264/AAC MP4")
            if (assessment.needsHdrToneMap) append(" (HDR→SDR)")
            if (assessment.needsScaleTo1080p) append(" (1080p)")
            append("...")
        }
        onProgress(baseProgress, swStatusLabel)

        val swArgs = VideoConversionPlanner.buildFfmpegArgs(
            inputPath = sourceFile.absolutePath,
            outputPath = outputFile.absolutePath,
            strategy = ConversionStrategy.FULL_TRANSCODE,
            assessment = assessment,
            sourceFps = fps,
            colorTransfer = colorTransfer,
            colorPrimaries = colorPrimaries,
            colorSpace = colorSpace,
            audioChannels = audioChannels,
            audioSampleRate = audioSampleRate,
            hasAudio = hasAudio,
            useHardwareEncoder = false,
            useModernFpsModeFlag = ffmpegPaths.useModernFpsModeFlag,
            useFallbackColorspaceFilter = false
        )
        var (exit, tailLogs) = runFfmpegCommand(
            taskId = taskId,
            paths = ffmpegPaths,
            args = swArgs,
            durationMs = durationMs,
            onProgress = { p -> onProgress(baseProgress + p * (0.90f - baseProgress), swStatusLabel) }
        )

        if (!coroutineContext.isActive) throw CancellationException("Conversion cancelled")

        // Fallback HDR filter if zscale failed on missing/non-standard input colorspace metadata
        if (exit != 0 && assessment.needsHdrToneMap) {
            runCatching { outputFile.delete() }
            onProgress(baseProgress, "Retrying HDR→SDR conversion with colorspace fallback...")
            val fallbackArgs = VideoConversionPlanner.buildFfmpegArgs(
                inputPath = sourceFile.absolutePath,
                outputPath = outputFile.absolutePath,
                strategy = ConversionStrategy.FULL_TRANSCODE,
                assessment = assessment,
                sourceFps = fps,
                colorTransfer = colorTransfer,
                colorPrimaries = colorPrimaries,
                colorSpace = colorSpace,
                audioChannels = audioChannels,
                audioSampleRate = audioSampleRate,
                hasAudio = hasAudio,
                useHardwareEncoder = false,
                useModernFpsModeFlag = ffmpegPaths.useModernFpsModeFlag,
                useFallbackColorspaceFilter = true
            )
            val retryRes = runFfmpegCommand(
                taskId = taskId,
                paths = ffmpegPaths,
                args = fallbackArgs,
                durationMs = durationMs,
                onProgress = { p -> onProgress(baseProgress + p * (0.90f - baseProgress), "Converting HDR video to SDR MP4...") }
            )
            exit = retryRes.first
            tailLogs = retryRes.second
        }

        if (!coroutineContext.isActive) throw CancellationException("Conversion cancelled")

        if (exit != 0 || !outputFile.exists() || outputFile.length() <= 0L) {
            val detail = tailLogs.lastOrNull { it.contains("error", ignoreCase = true) || it.contains("invalid", ignoreCase = true) }
                ?: tailLogs.lastOrNull()
            val extra = if (!detail.isNullOrBlank()) " ($detail)" else ""
            throw MediaDownloadException(
                DownloadFailureReason.UNSUPPORTED_FORMAT,
                "Video conversion failed (exit code $exit)$extra. The source file may be corrupted or undecodable."
            )
        }

        onProgress(0.95f, "Validating output MP4 streams, seek index & A/V sync...")
        val validation = validateOutputFile(outputFile, durationMs, hasAudio)
        if (!validation.isValid) {
            runCatching { outputFile.delete() }
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                validation.failureReason ?: "Output MP4 failed playback compatibility validation."
            )
        }

        onProgress(1f, "MP4 conversion complete (${validation.summaryLine}).")
        return Result.success(
            ConversionFileResult(
                outputFile = outputFile,
                outputFileName = outputFile.name,
                shareUriString = resolveShareUri(outputFile).toString(),
                outputSizeBytes = outputFile.length(),
                usedRemux = false,
                validation = validation,
                compatibilityNote = compatNote
            )
        )
    }

    internal fun validateOutputFile(
        outputFile: File,
        expectedSourceDurationMs: Long,
        expectAudio: Boolean
    ): VideoConversionValidation {
        val probedOut = probeFileDetailedWithFfprobe(outputFile)
        return VideoOutputValidator.validateOutput(
            outputFile = outputFile,
            expectedSourceDurationMs = expectedSourceDurationMs,
            expectAudio = expectAudio,
            ffprobeMeta = probedOut,
            requireH264 = true,
            require1080pCap = true,
            requireSdr = true
        )
    }

    fun saveConvertedFileToGallery(file: File, displayName: String): SavedMediaResult? {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        val saved = MediaStoreSaver.saveStagedFile(
            context = context,
            stagedFile = file,
            displayName = displayName,
            mimeType = "video/mp4"
        ) ?: return null
        return if (MediaStoreSaver.isUriAccessible(context, saved.uri.toString())) {
            saved
        } else {
            MediaStoreSaver.deleteSavedMedia(context, saved.uri.toString())
            null
        }
    }

    fun cancel(taskId: String) {
        activeProcesses.remove(taskId)?.let { proc ->
            runCatching { proc.destroy() }
            runCatching { proc.destroyForcibly() }
        }
    }

    private fun ensureFfmpegBinaryPaths(): FfmpegPaths? {
        customToolResolver?.let { resolver ->
            return resolver()
        }
        return runCatching {
            val appContext = context.applicationContext
            val packagesRoot = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
            val pythonDir = File(packagesRoot, "python")
            val ffmpegDir = File(packagesRoot, "ffmpeg")

            // If a previous extraction was interrupted, remove the broken folder BEFORE init()
            // so YoutubeDL.init() / FFmpeg.init() extracts a fresh complete copy (including symlinks).
            if (pythonDir.exists() && !hasAllRequiredFiles(pythonDir, PYTHON_SHARED_DEP_PATHS)) {
                runCatching { pythonDir.deleteRecursively() }
            }
            if (ffmpegDir.exists() && !hasAllRequiredFiles(ffmpegDir, FFMPEG_SHARED_DEP_PATHS)) {
                runCatching { ffmpegDir.deleteRecursively() }
            }

            // libffmpeg.so / libffprobe.so transitively depend on shared libraries packaged in
            // youtubedl-android's python archive (libexpat.so.1, libc++_shared.so, libcrypto.so.3,
            // libandroid-support.so, libandroid-posix-semaphore.so). Initialize both packages.
            runCatching { YoutubeDL.getInstance().init(appContext) }
            FFmpeg.getInstance().init(appContext)

            // If YoutubeDL was already marked initialized earlier in process lifetime without
            // extracting pythonDir, initPython() can still repair it directly.
            if (!hasAllRequiredFiles(pythonDir, PYTHON_SHARED_DEP_PATHS)) {
                runCatching { pythonDir.deleteRecursively() }
                runCatching { YoutubeDL.getInstance().initPython(appContext, pythonDir) }
            }

            val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
            val ffmpegBin = File(nativeDir, "libffmpeg.so")
            val ffprobeBin = File(nativeDir, "libffprobe.so")
            val cxxRuntime = File(nativeDir, "libc++_shared.so")

            // youtubedl-android 0.18.1 ships librubberband.so inside the extracted FFmpeg
            // package, but that payload does not include its libc++_shared.so dependency.
            // Keep a matching copy beside those package libraries so the child-process linker
            // can resolve it through the FFmpeg package's usr/lib search path.
            val ffmpegPackageLibDir = File(ffmpegDir, "usr/lib")
            val packageCxxRuntime = File(ffmpegPackageLibDir, "libc++_shared.so")
            if (cxxRuntime.isFile &&
                (!packageCxxRuntime.isFile || packageCxxRuntime.length() != cxxRuntime.length())
            ) {
                ffmpegPackageLibDir.mkdirs()
                cxxRuntime.copyTo(packageCxxRuntime, overwrite = true)
            }

            // Do not launch native FFmpeg unless its executable and required C++ runtime exist.
            if (!ffmpegBin.isFile || !cxxRuntime.isFile || !packageCxxRuntime.isFile) return null

            val ldPath = buildFfmpegLdLibraryPath(appContext.noBackupFilesDir, nativeDir)
            FfmpegPaths(
                ffmpegBin = ffmpegBin,
                ffprobeBin = ffprobeBin,
                ldLibraryPath = ldPath,
                allowHardwareCodec = true,
                useModernFpsModeFlag = true
            )
        }.getOrNull()
    }

    private fun hasAllRequiredFiles(packageDir: File, requiredRelativePaths: List<String>): Boolean {
        return requiredRelativePaths.all { rel ->
            val target = File(packageDir, rel)
            target.exists() && target.length() > 0L
        }
    }

    private fun applyProcessEnvironment(env: MutableMap<String, String>, paths: FfmpegPaths) {
        if (paths.ldLibraryPath.isNotBlank()) {
            val prevLd = env["LD_LIBRARY_PATH"].orEmpty()
            env["LD_LIBRARY_PATH"] = if (prevLd.isNotBlank()) "${paths.ldLibraryPath}:$prevLd" else paths.ldLibraryPath
        }
        if (customToolResolver == null) {
            val cachePath = context.cacheDir.absolutePath
            if (cachePath.isNotBlank()) {
                env["TMPDIR"] = cachePath
            }
            val filesPath = context.filesDir.absolutePath
            if (filesPath.isNotBlank()) {
                env["HOME"] = filesPath
            }
            val nativePath = paths.ffmpegBin.parentFile?.absolutePath.orEmpty()
            if (nativePath.isNotBlank()) {
                val prevPath = env["PATH"].orEmpty()
                env["PATH"] = if (prevPath.isNotBlank()) "$prevPath:$nativePath" else nativePath
            }
        }
    }

    private suspend fun runFfmpegCommand(
        taskId: String,
        paths: FfmpegPaths,
        args: List<String>,
        durationMs: Long,
        onProgress: suspend (Float) -> Unit
    ): Pair<Int, List<String>> {
        val cmd = listOf(paths.ffmpegBin.absolutePath) + args
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        applyProcessEnvironment(pb.environment(), paths)

        val process = pb.start()
        activeProcesses[taskId] = process
        val tailLines = ArrayDeque<String>(24)
        return try {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (coroutineContext.isActive) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("frame=") && !line.startsWith("fps=") && !line.startsWith("stream_") &&
                        !line.startsWith("bitrate=") && !line.startsWith("total_size=") && !line.startsWith("out_time") &&
                        !line.startsWith("dup_frames=") && !line.startsWith("drop_frames=") && !line.startsWith("speed=") &&
                        !line.startsWith("progress=") && line.isNotBlank()
                    ) {
                        if (tailLines.size >= 20) tailLines.removeFirst()
                        tailLines.addLast(line.trim().take(200))
                    }
                    val parsedProgress = parseFfmpegProgressLine(line, durationMs)
                    if (parsedProgress != null) {
                        onProgress(parsedProgress)
                    }
                }
            }
            if (!coroutineContext.isActive) {
                process.destroyForcibly()
                throw CancellationException("Conversion cancelled")
            }
            process.waitFor() to tailLines.toList()
        } finally {
            activeProcesses.remove(taskId)
        }
    }

    private fun probeFileDetailedWithFfprobe(file: File): VideoConversionPlanner.FfprobeDetailedMetadata? {
        val paths = ensureFfmpegBinaryPaths() ?: return null
        if (!paths.ffprobeBin.exists()) return null
        return runCatching {
            val pb = ProcessBuilder(
                paths.ffprobeBin.absolutePath,
                "-v", "quiet",
                "-print_format", "json",
                "-show_format",
                "-show_streams",
                "-analyzeduration", "50M",
                "-probesize", "50M",
                file.absolutePath
            )
            applyProcessEnvironment(pb.environment(), paths)
            val proc = pb.start()
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            val finished = proc.waitFor(20, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            if (proc.exitValue() == 0 && stdout.isNotBlank()) {
                VideoConversionPlanner.parseFfprobeJson(stdout)
            } else {
                null
            }
        }.getOrNull()
    }

    private fun probeUriViaPipeWithFfprobe(uri: Uri): VideoConversionPlanner.FfprobeDetailedMetadata? {
        val paths = ensureFfmpegBinaryPaths() ?: return null
        if (!paths.ffprobeBin.exists()) return null
        return runCatching {
            val input = context.contentResolver.openInputStream(uri) ?: return null
            val pb = ProcessBuilder(
                paths.ffprobeBin.absolutePath,
                "-v", "quiet",
                "-print_format", "json",
                "-show_format",
                "-show_streams",
                "-analyzeduration", "20M",
                "-probesize", "20M",
                "-i", "pipe:0"
            )
            applyProcessEnvironment(pb.environment(), paths)
            val proc = pb.start()
            val maxHeaderProbeBytes = 48L * 1024L * 1024L
            val writerThread = Thread {
                runCatching {
                    input.use { src ->
                        proc.outputStream.use { dst ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (total < maxHeaderProbeBytes) {
                                val read = src.read(buf)
                                if (read <= 0) break
                                dst.write(buf, 0, read)
                                total += read
                            }
                            dst.flush()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            val finished = proc.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            writerThread.join(300)
            if (proc.exitValue() == 0 && stdout.isNotBlank()) {
                val parsed = VideoConversionPlanner.parseFfprobeJson(stdout)
                if (parsed != null && (parsed.width > 0 || parsed.videoCodec != "unknown")) {
                    parsed
                } else {
                    null
                }
            } else {
                null
            }
        }.getOrNull()
    }

    internal suspend fun remuxWithAndroidMediaMuxer(
        sourceFile: File,
        outputFile: File,
        onProgress: suspend (Float) -> Unit
    ): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(sourceFile.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) return false

            var maxDurationUs = 0L
            val trackIndexMap = mutableMapOf<Int, Int>()
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase().orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        maxDurationUs = maxOf(maxDurationUs, format.getLong(MediaFormat.KEY_DURATION))
                    }
                    val muxTrack = muxer.addTrack(format)
                    trackIndexMap[i] = muxTrack
                    extractor.selectTrack(i)
                }
            }

            if (trackIndexMap.isEmpty()) return false

            runCatching {
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(sourceFile.absolutePath)
                val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
                if (rot != null && (rot == 90 || rot == 180 || rot == 270)) {
                    muxer.setOrientationHint(rot)
                }
                retriever.release()
            }

            muxer.start()
            val buffer = ByteBuffer.allocate(1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var lastProgressTick = 0L

            while (coroutineContext.isActive) {
                val sampleTrack = extractor.sampleTrackIndex
                if (sampleTrack < 0) break
                val muxTrack = trackIndexMap[sampleTrack]
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                if (muxTrack != null) {
                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                    bufferInfo.flags = extractor.sampleFlags
                    muxer.writeSampleData(muxTrack, buffer, bufferInfo)

                    if (maxDurationUs > 0L) {
                        val now = System.currentTimeMillis()
                        if (now - lastProgressTick >= 200L) {
                            lastProgressTick = now
                            onProgress((bufferInfo.presentationTimeUs.toFloat() / maxDurationUs.toFloat()).coerceIn(0f, 0.99f))
                        }
                    }
                }
                extractor.advance()
            }

            if (!coroutineContext.isActive) {
                throw CancellationException("Remux cancelled")
            }

            muxer.stop()
            true
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun probeFileMetadata(file: File): Triple<String, String, Long> {
        var videoCodec = "unknown"
        var audioCodec = "none"
        var durationMs = 0L
        runCatching {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase().orEmpty()
                    if (mime.startsWith("video/") && videoCodec == "unknown") {
                        videoCodec = friendlyCodecFromMime(mime)
                        if (format.containsKey(MediaFormat.KEY_DURATION)) {
                            durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                        }
                    } else if (mime.startsWith("audio/") && audioCodec == "none") {
                        audioCodec = friendlyCodecFromMime(mime)
                    }
                }
            } finally {
                extractor.release()
            }
        }
        return Triple(videoCodec, audioCodec, durationMs)
    }

    private fun resolveLocalFileIfDirect(uri: Uri): File? {
        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            val file = File(uri.path!!)
            if (file.exists() && file.isFile && file.canRead() && file.length() > 0L) {
                return file
            }
        }
        return null
    }

    private fun queryUriNameAndSize(uri: Uri): Pair<String, Long> {
        resolveLocalFileIfDirect(uri)?.let { local ->
            return local.name to local.length()
        }
        var name: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        if (size <= 0L) {
            size = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }
        val fallbackName = uri.lastPathSegment?.substringAfterLast("/")?.takeIf { it.isNotBlank() } ?: "selected_video"
        return (name ?: fallbackName) to size.coerceAtLeast(0L)
    }

    private suspend fun copyUriToFile(
        uri: Uri,
        dest: File,
        expectedBytes: Long = 0L,
        onCopyProgress: (suspend (Float) -> Unit)? = null
    ) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw MediaDownloadException(
                DownloadFailureReason.STORAGE_PERMISSION_FAILURE,
                "Unable to open selected video file from device storage."
            )
        input.use { stream ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(128 * 1024)
                var copied = 0L
                var lastTick = 0L
                while (coroutineContext.isActive) {
                    val read = stream.read(buf)
                    if (read == -1) break
                    out.write(buf, 0, read)
                    copied += read
                    if (onCopyProgress != null && expectedBytes > 0L) {
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= 200L) {
                            lastTick = now
                            onCopyProgress((copied.toFloat() / expectedBytes.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
                out.flush()
            }
        }
        if (!coroutineContext.isActive) {
            runCatching { dest.delete() }
            throw CancellationException("Conversion cancelled")
        }
        if (!dest.exists() || dest.length() <= 0L) {
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "Selected video file appears empty or unreadable."
            )
        }
    }

    private fun resolveShareUri(file: File): Uri {
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrElse {
            Uri.fromFile(file)
        }
    }

    private fun cleanupStaleOutputs(outputDir: File, maxAgeMs: Long = 6L * 60L * 60L * 1000L) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        outputDir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }

    companion object {
        data class FfprobeMetadata(
            val width: Int,
            val height: Int,
            val durationMs: Long,
            val videoCodec: String,
            val audioCodec: String,
            val bitrateBps: Long
        )

        fun evaluateMp4RemuxCompatibility(
            videoCodec: String,
            audioCodec: String,
            containerFormat: String,
            width: Int = 0,
            height: Int = 0,
            isHdr: Boolean = false,
            isVariableFrameRate: Boolean = false,
            hasTimestampAnomalies: Boolean = false,
            durationMs: Long = 10_000L,
            avStartOffsetMs: Long = 0L,
            isSeekable: Boolean = true
        ): RemuxAssessment {
            val assessment = VideoConversionPlanner.assessConversionStrategy(
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                containerFormat = containerFormat,
                width = width,
                height = height,
                isVariableFrameRate = isVariableFrameRate,
                isHdr = isHdr,
                durationMs = durationMs,
                avStartOffsetMs = avStartOffsetMs,
                hasTimestampAnomalies = hasTimestampAnomalies,
                isSeekable = isSeekable
            )
            return RemuxAssessment(
                canDirectRemux = assessment.canDirectRemux,
                strategyLabel = assessment.strategyLabel,
                strategyExplanation = assessment.strategyExplanation
            )
        }

        internal fun friendlyCodecFromMime(mime: String): String {
            return when {
                mime.contains("avc") || mime.contains("h264") -> "h264"
                mime.contains("hevc") || mime.contains("h265") -> "hevc"
                mime.contains("vp9") -> "vp9"
                mime.contains("vp8") -> "vp8"
                mime.contains("av01") || mime.contains("av1") -> "av1"
                mime.contains("mp4v") -> "mpeg4"
                mime.contains("mp4a") || mime.contains("aac") -> "aac"
                mime.contains("mpeg") -> "mp3"
                mime.contains("opus") -> "opus"
                mime.contains("vorbis") -> "vorbis"
                mime.contains("ac3") -> "ac3"
                else -> mime.substringAfter("/", mime)
            }
        }

        internal fun parseFfprobeJson(json: String): FfprobeMetadata? {
            val detailed = VideoConversionPlanner.parseFfprobeJson(json) ?: return null
            return FfprobeMetadata(
                width = detailed.width,
                height = detailed.height,
                durationMs = detailed.durationMs,
                videoCodec = detailed.videoCodec,
                audioCodec = detailed.audioCodec,
                bitrateBps = detailed.bitrateBps
            )
        }

        internal val PYTHON_SHARED_DEP_PATHS = listOf(
            "usr/lib/libexpat.so.1",
            "usr/lib/libc++_shared.so",
            "usr/lib/libcrypto.so.3",
            "usr/lib/libandroid-support.so",
            "usr/lib/libandroid-posix-semaphore.so"
        )

        internal val FFMPEG_SHARED_DEP_PATHS = listOf(
            "usr/lib/libavcodec.so.61"
        )

        internal fun buildFfmpegLdLibraryPath(noBackupFilesDir: File, nativeLibDir: File): String {
            val candidates = listOf(
                File(noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib"),
                File(noBackupFilesDir, "youtubedl-android/packages/python/usr/lib"),
                File(noBackupFilesDir, "youtubedl-android/packages/aria2c/usr/lib"),
                nativeLibDir
            )
            return candidates
                .filter { it.exists() && it.isDirectory }
                .map { it.absolutePath }
                .distinct()
                .joinToString(File.pathSeparator)
        }

        internal fun parseFfmpegProgressLine(line: String, durationMs: Long): Float? {
            if (durationMs <= 0L) return null
            if (!line.startsWith("out_time_us=")) return null
            val us = line.substringAfter("out_time_us=").trim().toLongOrNull() ?: return null
            if (us <= 0L) return null
            return ((us / 1000.0) / durationMs.toDouble()).toFloat().coerceIn(0f, 0.99f)
        }
    }
}
