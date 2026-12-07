package com.example.downloader.youtube.longvideo

import com.example.converter.VideoConversionPlanner
import com.example.downloader.DownloadFailureReason
import com.example.downloader.DownloadPhase
import com.example.downloader.DownloadProgressUpdate
import com.example.downloader.DownloadedFileArtifact
import com.example.downloader.DownloaderLogger
import com.example.downloader.MediaDimensionProbe
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaDownloadResult
import com.example.downloader.MediaIntegrityValidator
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.YtDlpEngine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal class YouTubeLongVideoMuxerAndValidator(
    private val ytDlpEngine: YtDlpEngine
) {
    private val activeMuxProcesses = ConcurrentHashMap<String, Process>()

    suspend fun muxAndValidate(
        taskId: String,
        canonicalUrl: String,
        tracks: LongVideoDownloadedTracks,
        plan: YouTubeLongVideoStreamPlan,
        title: String,
        workDir: File,
        currentProgress: Float,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): MediaDownloadResult = withContext(Dispatchers.IO) {
        val muxStartMs = System.currentTimeMillis()
        var finalFile = tracks.videoFile

        if (tracks.requiresMux && tracks.audioFile != null) {
            val mergeProgress = maxOf(currentProgress, 0.94f)
            onProgress(
                DownloadProgressUpdate(
                    progress = mergeProgress,
                    downloadedBytes = tracks.videoFile.length() + tracks.audioFile.length(),
                    totalBytes = tracks.videoFile.length() + tracks.audioFile.length(),
                    speedKbps = 0L,
                    etaSeconds = 0,
                    statusLine = "Merging video & audio...",
                    phase = DownloadPhase.MERGING
                )
            )
            finalFile = mergeVideoAndAudioTracks(
                taskId = taskId,
                videoFile = tracks.videoFile,
                audioFile = tracks.audioFile,
                audioExt = plan.audioFormat?.ext ?: tracks.audioFile.extension,
                outputBaseName = sanitizeFilename(title),
                workDir = workDir
            )
            runCatching { tracks.videoFile.delete() }
            runCatching { tracks.audioFile.delete() }
        } else if (finalFile.extension.lowercase() in setOf("mkv", "webm")) {
            val remuxed = remuxContainerToMp4IfPossible(taskId, finalFile, workDir)
            if (remuxed != null) {
                runCatching { finalFile.delete() }
                finalFile = remuxed
            }
        }

        val ext = finalFile.extension.lowercase().ifBlank { "mp4" }
        val mime = when (ext) {
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> "video/mp4"
        }

        MediaIntegrityValidator.validateStagedMedia(
            file = finalFile,
            expectedMime = mime,
            expectAudioOnly = false
        )

        val ffprobeMetrics = probeWithFfprobeIfAvailable(finalFile)
        val probe = ffprobeMetrics ?: ytDlpEngine.internalGetMediaProbe()(finalFile)

        if (ffprobeMetrics != null && (!ffprobeMetrics.hasVideo || ffprobeMetrics.width <= 0 || ffprobeMetrics.height <= 0 || ffprobeMetrics.durationMs <= 0L)) {
            runCatching { finalFile.delete() }
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "Downloaded video failed stream verification (video=${ffprobeMetrics.hasVideo}, dims=${ffprobeMetrics.width}x${ffprobeMetrics.height}, durationMs=${ffprobeMetrics.durationMs})."
            )
        }

        val expectsAudio = tracks.audioFile != null || plan.videoFormat.hasAudio || plan.audioFormat != null
        if (expectsAudio && probe.hasVideo && probe.hasAudio == false) {
            runCatching { finalFile.delete() }
            throw MediaDownloadException(
                DownloadFailureReason.CORRUPTED_OR_INCOMPLETE,
                "Video/audio merge produced a silent video without an audio track."
            )
        }

        val actualShortSide = MediaDimensionProbe.effectiveShortSide(probe.width, probe.height)
        val desiredTarget = YouTubeLongVideoFormatSelector.desiredTargetShortSideFor(plan.targetResolution)
        val wasSilentLowResDowngrade = actualShortSide in 1..479 &&
            plan.maxSourceShortSide >= 680 &&
            desiredTarget >= 720
        if (wasSilentLowResDowngrade) {
            runCatching { finalFile.delete() }
            throw MediaDownloadException(
                DownloadFailureReason.EXTRACTION_FAILURE,
                "YouTube exposed ${plan.maxSourceShortSide}p+, so silent ${actualShortSide}p downgrade was blocked."
            )
        }

        val minExpected = YouTubeLongVideoFormatSelector.minExpectedShortSideFor(plan.targetResolution)
        val resolutionNote = buildResolutionNote(probe.width, probe.height, plan.targetResolution, minExpected)

        DownloaderLogger.info(
            stage = "yt_long_v4_finalized",
            platform = PlatformType.YOUTUBE,
            url = canonicalUrl,
            details = mapOf(
                "taskId" to taskId.take(8),
                "ext" to ext,
                "sizeBytes" to finalFile.length(),
                "width" to probe.width,
                "height" to probe.height,
                "hasAudio" to probe.hasAudio,
                "durationSec" to (probe.durationMs / 1000L),
                "muxElapsedMs" to (System.currentTimeMillis() - muxStartMs)
            )
        )

        val artifact = DownloadedFileArtifact(
            stagedFile = finalFile,
            title = title,
            mimeType = mime,
            ext = ext,
            fileSizeBytes = finalFile.length(),
            durationSeconds = (probe.durationMs / 1000L).toInt().coerceAtLeast(0),
            actualWidth = probe.width,
            actualHeight = probe.height,
            hasAudioTrack = probe.hasAudio,
            resolutionNote = resolutionNote
        )
        return@withContext MediaDownloadResult(artifacts = listOf(artifact))
    }

    fun cancel(taskId: String) {
        activeMuxProcesses.remove(taskId)?.destroyForcibly()
    }

    private fun mergeVideoAndAudioTracks(
        taskId: String,
        videoFile: File,
        audioFile: File,
        audioExt: String,
        outputBaseName: String,
        workDir: File
    ): File {
        val (ffmpegBin, ldPath) = ytDlpEngine.internalResolveFfmpegPaths()
            ?: throw MediaDownloadException(
                DownloadFailureReason.UNSUPPORTED_FORMAT,
                "FFmpeg native binary is unavailable to merge YouTube video & audio streams."
            )

        val outMp4 = File(workDir, "${outputBaseName}_merged.mp4")
        val audioIsMp4Compatible = audioExt.equals("m4a", true) || audioExt.equals("aac", true)

        // Attempt 1: Fast lossless MP4 copy when video/audio codecs fit MP4 cleanly
        val copyArgs = buildList {
            add(ffmpegBin.absolutePath)
            add("-y")
            add("-i"); add(videoFile.absolutePath)
            add("-i"); add(audioFile.absolutePath)
            add("-map"); add("0:v:0")
            add("-map"); add("1:a:0")
            add("-c:v"); add("copy")
            if (audioIsMp4Compatible) {
                add("-c:a"); add("copy")
            } else {
                add("-c:a"); add("aac")
                add("-b:a"); add("192k")
            }
            add("-movflags"); add("+faststart")
            add(outMp4.absolutePath)
        }

        val (mp4Code, mp4Log) = runFfmpegCommand(taskId, copyArgs, ldPath, outMp4)
        if (mp4Code == 0 && outMp4.isFile && outMp4.length() > 0L) {
            return outMp4
        }

        // Attempt 2: MKV container copy fallback (for VP9/AV1 + Opus combinations unsupported in some MP4 muxers)
        runCatching { if (outMp4.exists()) outMp4.delete() }
        val outMkv = File(workDir, "${outputBaseName}_merged.mkv")
        val mkvArgs = listOf(
            ffmpegBin.absolutePath,
            "-y",
            "-i", videoFile.absolutePath,
            "-i", audioFile.absolutePath,
            "-map", "0:v:0",
            "-map", "1:a:0",
            "-c", "copy",
            outMkv.absolutePath
        )
        val (mkvCode, mkvLog) = runFfmpegCommand(taskId, mkvArgs, ldPath, outMkv)
        if (mkvCode == 0 && outMkv.isFile && outMkv.length() > 0L) {
            return outMkv
        }

        runCatching { outMkv.delete() }
        throw MediaDownloadException(
            DownloadFailureReason.UNSUPPORTED_FORMAT,
            "FFmpeg failed to merge video & audio tracks (mp4=$mp4Log | mkv=$mkvLog)."
        )
    }

    private fun remuxContainerToMp4IfPossible(
        taskId: String,
        sourceFile: File,
        workDir: File
    ): File? {
        val (ffmpegBin, ldPath) = ytDlpEngine.internalResolveFfmpegPaths() ?: return null
        val outMp4 = File(workDir, "${sourceFile.nameWithoutExtension}_mp4.mp4")
        val args = listOf(
            ffmpegBin.absolutePath,
            "-y",
            "-fflags", "+genpts",
            "-avoid_negative_ts", "make_zero",
            "-i", sourceFile.absolutePath,
            "-map", "0:v:0",
            "-map", "0:a?",
            "-c:v", "copy",
            "-c:a", "aac",
            "-b:a", "192k",
            "-af", "aresample=async=1",
            "-movflags", "+faststart",
            outMp4.absolutePath
        )
        val (code, _) = runFfmpegCommand(taskId, args, ldPath, outMp4)
        if (code == 0 && outMp4.isFile && outMp4.length() > 0L) {
            return outMp4
        }
        runCatching { outMp4.delete() }
        return null
    }

    private fun runFfmpegCommand(
        taskId: String,
        args: List<String>,
        ldPath: String,
        targetFile: File
    ): Pair<Int, String> {
        runCatching { if (targetFile.exists()) targetFile.delete() }
        val pb = ProcessBuilder(args).redirectErrorStream(true)
        if (ldPath.isNotBlank()) {
            val prev = pb.environment()["LD_LIBRARY_PATH"].orEmpty()
            pb.environment()["LD_LIBRARY_PATH"] = if (prev.isNotBlank()) "$ldPath:$prev" else ldPath
        }
        val process = pb.start()
        activeMuxProcesses[taskId] = process
        return try {
            val tail = process.inputStream.bufferedReader().readLines().takeLast(6).joinToString(" | ")
            val code = process.waitFor()
            code to DownloaderLogger.redactText(tail)
        } catch (ie: InterruptedException) {
            process.destroyForcibly()
            throw CancellationException("Mux cancelled")
        } finally {
            activeMuxProcesses.remove(taskId, process)
        }
    }

    private fun probeWithFfprobeIfAvailable(file: File): ProbedVideoMetrics? {
        if (!file.isFile || file.length() <= 0L) return null
        val (ffmpegBin, ldPath) = ytDlpEngine.internalResolveFfmpegPaths() ?: return null
        val ffprobeBin = listOf(
            File(ffmpegBin.parentFile, "ffprobe"),
            File(ffmpegBin.parentFile, "libffprobe.so")
        ).firstOrNull { it.exists() && it.isFile } ?: return null

        return runCatching {
            val pb = ProcessBuilder(
                ffprobeBin.absolutePath,
                "-v", "quiet",
                "-print_format", "json",
                "-show_format",
                "-show_streams",
                file.absolutePath
            ).redirectErrorStream(true)
            if (ldPath.isNotBlank()) {
                val prevLd = pb.environment()["LD_LIBRARY_PATH"].orEmpty()
                pb.environment()["LD_LIBRARY_PATH"] = if (prevLd.isNotBlank()) "$ldPath:$prevLd" else ldPath
            }
            val proc = pb.start()
            val stdout = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            if (code != 0 || stdout.isBlank()) return@runCatching null
            val parsed = VideoConversionPlanner.parseFfprobeJson(stdout) ?: return@runCatching null
            val syncDelta = if (parsed.videoDurationMs > 0L && parsed.audioDurationMs > 0L) {
                kotlin.math.abs(parsed.videoDurationMs - parsed.audioDurationMs)
            } else {
                null
            }
            ProbedVideoMetrics(
                width = parsed.width,
                height = parsed.height,
                hasVideo = parsed.videoCodec != "unknown" && (parsed.width > 0 || parsed.height > 0),
                hasAudio = parsed.audioCodec != "none" && parsed.audioCodec.isNotBlank(),
                videoCodec = parsed.videoCodec.takeUnless { it == "unknown" },
                audioCodec = parsed.audioCodec.takeUnless { it == "none" },
                durationMs = parsed.durationMs,
                avSyncDeltaMs = syncDelta
            )
        }.getOrNull()
    }

    private fun buildResolutionNote(
        width: Int,
        height: Int,
        requestedResolution: VideoResolution,
        minExpectedShortSide: Int
    ): String? {
        if (width <= 0 || height <= 0) return null
        val shortSide = MediaDimensionProbe.effectiveShortSide(width, height)
        val dimLabel = MediaDimensionProbe.formatDimensionLabel(width, height)
        return when {
            shortSide >= 4000 -> "Saved master ${shortSide}p Ultra HD ($dimLabel)."
            shortSide in 1360..1999 && requestedResolution == VideoResolution.RES_4K ->
                "4K Ultra HD was not available from YouTube; saved highest available 1440p QHD ($dimLabel)."
            shortSide < minExpectedShortSide -> {
                val actualRes = MediaDimensionProbe.classifyResolution(width, height)
                "${requestedResolution.label} was not exposed by YouTube for this video; saved highest available ${actualRes?.label ?: dimLabel} ($dimLabel)."
            }
            else -> null
        }
    }

    private fun sanitizeFilename(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .trim()
            .take(40)
            .ifBlank { "youtube_video" }
    }
}
