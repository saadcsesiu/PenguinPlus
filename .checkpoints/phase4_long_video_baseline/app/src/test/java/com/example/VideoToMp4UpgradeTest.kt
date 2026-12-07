package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.converter.VideoConversionPlanner
import com.example.converter.VideoOutputValidator
import com.example.converter.VideoToMp4Engine
import com.example.model.ConversionStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoToMp4UpgradeTest {

    private fun hostFfmpegPair(): Pair<File, File>? {
        val ffmpeg = File("/usr/bin/ffmpeg")
        val ffprobe = File("/usr/bin/ffprobe")
        return if (ffmpeg.exists() && ffmpeg.canExecute() && ffprobe.exists() && ffprobe.canExecute()) {
            ffmpeg to ffprobe
        } else {
            null
        }
    }

    private fun createEngineWithHostTools(context: Context): VideoToMp4Engine {
        val (ffmpeg, ffprobe) = hostFfmpegPair()!!
        return VideoToMp4Engine(context) {
            VideoToMp4Engine.FfmpegPaths(
                ffmpegBin = ffmpeg,
                ffprobeBin = ffprobe,
                ldLibraryPath = "",
                allowHardwareCodec = false,
                useModernFpsModeFlag = false // host FFmpeg 4.4.2 uses -vsync 1
            )
        }
    }

    private fun runHostFfmpeg(vararg args: String) {
        val pb = ProcessBuilder(listOf("/usr/bin/ffmpeg", "-y") + args).redirectErrorStream(true)
        val proc = pb.start()
        val log = proc.inputStream.bufferedReader().readText()
        assertTrue("Host ffmpeg failed: $log", proc.waitFor(60, TimeUnit.SECONDS))
        assertEquals("Host ffmpeg exit code non-zero: $log", 0, proc.exitValue())
    }

    @Test
    fun `dimension cap preserves aspect ratio for landscape portrait and avoids upscaling`() {
        assertEquals(1920 to 1080, VideoConversionPlanner.computeTargetDimensions1080p(3840, 2160))
        assertEquals(1080 to 1920, VideoConversionPlanner.computeTargetDimensions1080p(2160, 3840))
        assertEquals(1920 to 1080, VideoConversionPlanner.computeTargetDimensions1080p(1920, 1080))
        assertEquals(1080 to 1920, VideoConversionPlanner.computeTargetDimensions1080p(1080, 1920))
        assertEquals(1280 to 720, VideoConversionPlanner.computeTargetDimensions1080p(1280, 720))
        assertEquals(1920 to 804, VideoConversionPlanner.computeTargetDimensions1080p(4096, 1716))
        assertEquals(1918 to 1080, VideoConversionPlanner.computeTargetDimensions1080p(1921, 1081))
    }

    @Test
    fun `planner forces transcode for HDR VFR timestamp anomalies over1080p and incompatible codecs`() {
        // Clean 1080p SDR H.264/AAC MOV -> DIRECT_REMUX
        val cleanMov = VideoConversionPlanner.assessConversionStrategy(
            videoCodec = "h264",
            audioCodec = "aac",
            containerFormat = "mov",
            width = 1920,
            height = 1080,
            fps = 30.0,
            durationMs = 120_000L
        )
        assertEquals(ConversionStrategy.DIRECT_REMUX, cleanMov.strategy)
        assertTrue(cleanMov.canDirectRemux)

        // 4K HEVC HDR MKV -> FULL_TRANSCODE with scale + tone map
        val hdr4k = VideoConversionPlanner.assessConversionStrategy(
            videoCodec = "hevc",
            audioCodec = "opus",
            containerFormat = "mkv",
            width = 3840,
            height = 2160,
            fps = 60.0,
            isHdr = true,
            pixelFormat = "yuv420p10le",
            durationMs = 120_000L
        )
        assertEquals(ConversionStrategy.FULL_TRANSCODE, hdr4k.strategy)
        assertFalse(hdr4k.canDirectRemux)
        assertTrue(hdr4k.needsScaleTo1080p)
        assertTrue(hdr4k.needsHdrToneMap)
        assertEquals(1920, hdr4k.targetWidth)
        assertEquals(1080, hdr4k.targetHeight)

        // MKV H.264 with VFR or A/V start skew -> FULL_TRANSCODE (prevents Bug A fast-forward/desync)
        val brokenMkv = VideoConversionPlanner.assessConversionStrategy(
            videoCodec = "h264",
            audioCodec = "aac",
            containerFormat = "mkv",
            width = 1920,
            height = 1080,
            fps = 30.0,
            isVariableFrameRate = true,
            avStartOffsetMs = 450L,
            hasTimestampAnomalies = true,
            durationMs = 120_000L
        )
        assertEquals(ConversionStrategy.FULL_TRANSCODE, brokenMkv.strategy)
        assertFalse(brokenMkv.canDirectRemux)

        // Clean 1080p H.264 SDR MKV with Opus audio -> AUDIO_ONLY_TRANSCODE
        val h264Opus = VideoConversionPlanner.assessConversionStrategy(
            videoCodec = "h264",
            audioCodec = "opus",
            containerFormat = "mkv",
            width = 1920,
            height = 1080,
            fps = 30.0,
            durationMs = 60_000L
        )
        assertEquals(ConversionStrategy.AUDIO_ONLY_TRANSCODE, h264Opus.strategy)
        assertFalse(h264Opus.needsVideoTranscode)
        assertTrue(h264Opus.needsAudioTranscode)
    }

    @Test
    fun `bug A regression - MKV with irregular A_V start offset converts with accurate duration and sync`() = runBlocking {
        val pair = hostFfmpegPair()
        assumeTrue("Host ffmpeg/ffprobe required for real media test", pair != null)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = createEngineWithHostTools(context)
        val tempDir = kotlin.io.path.createTempDirectory("bugA_mkv").toFile()
        try {
            val mkvFile = File(tempDir, "desync_source.mkv")
            // Generate 3s MKV where audio has an artificial +0.8s start offset (Bug A trigger)
            runHostFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30:duration=3",
                "-itsoffset", "0.8", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=3",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k",
                mkvFile.absolutePath
            )

            val inspected = engine.inspectUri(Uri.fromFile(mkvFile)).getOrThrow()
            assertEquals("mkv", inspected.actualContainer)
            assertTrue("Expected timestamp anomaly flagged for 800ms A/V skew", inspected.hasTimestampAnomalies)
            assertEquals(ConversionStrategy.FULL_TRANSCODE, inspected.conversionPlan)

            val result = engine.convertUriToMp4("task_bugA", Uri.fromFile(mkvFile), inspected) { _, _ -> }
                .getOrThrow()
            assertTrue(result.outputFile.exists())
            assertTrue(result.validation?.isValid == true)
            assertEquals("h264", result.validation?.videoCodec)
            assertEquals("aac", result.validation?.audioCodec)
            assertEquals(1280, result.validation?.width)
            assertEquals(720, result.validation?.height)
            assertTrue("Output MP4 must have faststart moov", result.validation?.hasFaststartMoov == true)
            // Duration must stay ~3.0-3.8s, never fast-forwarded
            val outDuration = result.validation?.durationMs ?: 0L
            assertTrue("Duration $outDuration ms looks fast-forwarded or truncated", outDuration in 2400L..4500L)
            assertTrue("Original MKV must remain untouched", mkvFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `bug B regression - unseekable gallery-playable TS stream with wrong mp4 extension repairs into seekable faststart MP4`() = runBlocking {
        val pair = hostFfmpegPair()
        assumeTrue("Host ffmpeg/ffprobe required for real media test", pair != null)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = createEngineWithHostTools(context)
        val tempDir = kotlin.io.path.createTempDirectory("bugB_ts").toFile()
        try {
            // MPEG-TS stream disguised with .mp4 extension (plays linearly in gallery, unseekable, no container duration)
            val disguisedTs = File(tempDir, "unseekable_gallery_clip.mp4")
            runHostFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25:duration=3",
                "-f", "lavfi", "-i", "sine=frequency=523:sample_rate=44100:duration=3",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "mp2", "-b:a", "128k",
                "-f", "mpegts",
                disguisedTs.absolutePath
            )

            val inspected = engine.inspectUri(Uri.fromFile(disguisedTs)).getOrThrow()
            // Must inspect actual container (mpegts), NOT trust .mp4 extension!
            assertEquals("ts", inspected.actualContainer)
            assertFalse("Unindexed TS should be marked unseekable", inspected.isSeekable)
            assertFalse(inspected.canDirectRemux)

            val result = engine.convertUriToMp4("task_bugB", Uri.fromFile(disguisedTs), inspected) { _, _ -> }
                .getOrThrow()
            assertTrue(result.outputFile.exists())
            assertTrue(result.validation?.isValid == true)
            assertTrue("Repaired MP4 must have faststart moov for exact seeking", result.validation?.hasFaststartMoov == true)
            assertEquals("h264", result.validation?.videoCodec)
            assertEquals("aac", result.validation?.audioCodec)
            val outDur = result.validation?.durationMs ?: 0L
            assertTrue("Repaired duration ($outDur ms) must match ~3s source", outDur in 2400L..3600L)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `4K HEVC HDR MKV converts to 1080p H264 SDR AAC faststart MP4`() = runBlocking {
        val pair = hostFfmpegPair()
        assumeTrue("Host ffmpeg/ffprobe required for real media test", pair != null)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = createEngineWithHostTools(context)
        val tempDir = kotlin.io.path.createTempDirectory("hdr_4k").toFile()
        try {
            val hdrMkv = File(tempDir, "sample_4k_hevc_hdr.mkv")
            runHostFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=3840x2160:rate=30:duration=0.4",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=0.4",
                "-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p10le",
                "-x265-params", "colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc",
                "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc",
                "-c:a", "opus", "-strict", "-2",
                hdrMkv.absolutePath
            )

            val inspected = engine.inspectUri(Uri.fromFile(hdrMkv)).getOrThrow()
            assertEquals("hevc", inspected.videoCodec)
            assertEquals(3840, inspected.width)
            assertEquals(2160, inspected.height)
            assertTrue(inspected.isHdr)
            assertTrue(inspected.isOver1080p)
            assertFalse(inspected.canDirectRemux)

            val result = engine.convertUriToMp4("task_hdr_4k", Uri.fromFile(hdrMkv), inspected) { _, _ -> }
                .getOrThrow()
            val v = result.validation
            assertNotNull(v)
            assertTrue("Validation should succeed: ${v?.failureReason}", v?.isValid == true)
            assertEquals("h264", v?.videoCodec)
            assertEquals("aac", v?.audioCodec)
            assertEquals(1920, v?.width)
            assertEquals(1080, v?.height)
            assertFalse("Output must be SDR, not HDR", v?.isHdr == true)
            assertTrue(v?.hasFaststartMoov == true)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `WEBM VP9 Opus and clean MOV H264 AAC convert properly and cancellation cleans up`() = runBlocking {
        val pair = hostFfmpegPair()
        assumeTrue("Host ffmpeg/ffprobe required for real media test", pair != null)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = createEngineWithHostTools(context)
        val tempDir = kotlin.io.path.createTempDirectory("formats_check").toFile()
        try {
            // 1. WEBM VP9 + Opus -> transcode
            val webm = File(tempDir, "clip.webm")
            runHostFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24:duration=1",
                "-f", "lavfi", "-i", "sine=frequency=330:sample_rate=48000:duration=1",
                "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
                "-c:a", "libopus",
                webm.absolutePath
            )
            val webmInfo = engine.inspectUri(Uri.fromFile(webm)).getOrThrow()
            val webmRes = engine.convertUriToMp4("task_webm", Uri.fromFile(webm), webmInfo) { _, _ -> }.getOrThrow()
            assertFalse(webmRes.usedRemux)
            assertTrue(webmRes.validation?.isValid == true)
            assertEquals("h264", webmRes.validation?.videoCodec)
            assertEquals("aac", webmRes.validation?.audioCodec)

            // 2. Clean 720p H.264/AAC MOV -> lossless remux + validated (not upscaled!)
            val mov = File(tempDir, "clean.mov")
            runHostFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30:duration=1",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k",
                mov.absolutePath
            )
            val movInfo = engine.inspectUri(Uri.fromFile(mov)).getOrThrow()
            assertTrue(movInfo.canDirectRemux)
            val movRes = engine.convertUriToMp4("task_mov", Uri.fromFile(mov), movInfo) { _, _ -> }.getOrThrow()
            assertTrue(movRes.usedRemux)
            assertTrue(movRes.validation?.isValid == true)
            assertEquals(1280, movRes.validation?.width)
            assertEquals(720, movRes.validation?.height)

            // 3. Cancellation leaves source intact and cleans temp workDir
            val job = launch {
                engine.convertUriToMp4("task_cancel", Uri.fromFile(webm), webmInfo) { _, _ -> }
            }
            job.cancel()
            job.join()
            assertTrue(webm.exists())
            assertFalse(File(File(context.cacheDir, "video_to_mp4"), "task_cancel").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `output validator rejects invalid 4K HEVC HDR or speed-distorted MP4 outputs`() {
        val pair = hostFfmpegPair()
        assumeTrue("Host ffmpeg/ffprobe required for real media test", pair != null)

        val tempDir = kotlin.io.path.createTempDirectory("validator_reject").toFile()
        try {
            val mp4 = File(tempDir, "valid_1080.mp4")
            runHostFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=30:duration=1",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-movflags", "+faststart",
                mp4.absolutePath
            )

            // Speed-distorted: source was 60s, output is 1s -> MUST reject!
            val speedDistorted = VideoOutputValidator.validateOutput(
                outputFile = mp4,
                expectedSourceDurationMs = 60_000L,
                expectAudio = true,
                ffprobeMeta = VideoConversionPlanner.FfprobeDetailedMetadata(
                    containerFormatName = "mov,mp4,m4a,3gp,3g2,mj2",
                    width = 1920,
                    height = 1080,
                    durationMs = 1_000L,
                    videoCodec = "h264",
                    audioCodec = "aac",
                    effectiveFps = 30.0,
                    videoDurationMs = 1_000L,
                    audioDurationMs = 1_000L
                )
            )
            assertFalse(speedDistorted.isValid)
            assertTrue(speedDistorted.failureReason?.contains("mismatches source") == true)

            // A/V duration drift (5s mismatch on 60s video) -> MUST reject!
            val avDrifted = VideoOutputValidator.validateOutput(
                outputFile = mp4,
                expectedSourceDurationMs = 60_000L,
                expectAudio = true,
                ffprobeMeta = VideoConversionPlanner.FfprobeDetailedMetadata(
                    containerFormatName = "mov,mp4,m4a,3gp,3g2,mj2",
                    width = 1920,
                    height = 1080,
                    durationMs = 60_000L,
                    videoCodec = "h264",
                    audioCodec = "aac",
                    effectiveFps = 30.0,
                    videoDurationMs = 60_000L,
                    audioDurationMs = 54_000L
                )
            )
            assertFalse(avDrifted.isValid)
            assertTrue(avDrifted.failureReason?.contains("diverged") == true)

            // 4K / HEVC / HDR leak -> MUST reject!
            val uncompliantHdr = VideoOutputValidator.validateOutput(
                outputFile = mp4,
                expectedSourceDurationMs = 1_000L,
                expectAudio = true,
                ffprobeMeta = VideoConversionPlanner.FfprobeDetailedMetadata(
                    containerFormatName = "mp4",
                    width = 3840,
                    height = 2160,
                    durationMs = 1_000L,
                    videoCodec = "hevc",
                    audioCodec = "aac",
                    effectiveFps = 30.0,
                    isHdr = true
                )
            )
            assertFalse(uncompliantHdr.isValid)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildFfmpegLdLibraryPath includes ffmpeg python aria2c and nativeLibDir without duplicates`() {
        val tempDir = kotlin.io.path.createTempDirectory("ld_path_test").toFile()
        try {
            val noBackupDir = File(tempDir, "no_backup")
            val ffmpegLib = File(noBackupDir, "youtubedl-android/packages/ffmpeg/usr/lib").apply { mkdirs() }
            val pythonLib = File(noBackupDir, "youtubedl-android/packages/python/usr/lib").apply { mkdirs() }
            val aria2cLib = File(noBackupDir, "youtubedl-android/packages/aria2c/usr/lib").apply { mkdirs() }
            val nativeDir = File(tempDir, "native_libs").apply { mkdirs() }

            val ldPath = VideoToMp4Engine.buildFfmpegLdLibraryPath(noBackupDir, nativeDir)
            val parts = ldPath.split(File.pathSeparator)

            assertEquals(
                listOf(
                    ffmpegLib.absolutePath,
                    pythonLib.absolutePath,
                    aria2cLib.absolutePath,
                    nativeDir.absolutePath
                ),
                parts
            )

            // When aria2c dir is absent, only existing directories are included and no duplicates appear
            aria2cLib.deleteRecursively()
            val ldPathWithoutAria = VideoToMp4Engine.buildFfmpegLdLibraryPath(noBackupDir, nativeDir)
            assertEquals(
                listOf(
                    ffmpegLib.absolutePath,
                    pythonLib.absolutePath,
                    nativeDir.absolutePath
                ),
                ldPathWithoutAria.split(File.pathSeparator)
            )
            val deduped = VideoToMp4Engine.buildFfmpegLdLibraryPath(noBackupDir, pythonLib)
            assertEquals(
                listOf(ffmpegLib.absolutePath, pythonLib.absolutePath),
                deduped.split(File.pathSeparator)
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `problem 2 regression - UHD portrait 10bit HEVC HLG HDR 60fps MP4 converts to 1080x1920 H264 SDR AAC faststart MP4`() = runBlocking {
        val pair = hostFfmpegPair()
        assumeTrue("Host ffmpeg/ffprobe required for real media test", pair != null)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = createEngineWithHostTools(context)
        val tempDir = kotlin.io.path.createTempDirectory("problem2_uhd_hlg").toFile()
        try {
            val uhdHlgMp4 = File(tempDir, "uhd_portrait_hlg_60fps.mp4")
            runHostFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=2160x3840:rate=60:duration=0.3",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=0.3",
                "-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p10le",
                "-x265-params", "colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc",
                "-color_primaries", "bt2020", "-color_trc", "arib-std-b67", "-colorspace", "bt2020nc",
                "-c:a", "aac", "-b:a", "128k",
                uhdHlgMp4.absolutePath
            )

            val inspected = engine.inspectUri(Uri.fromFile(uhdHlgMp4)).getOrThrow()
            assertEquals("hevc", inspected.videoCodec)
            assertEquals("aac", inspected.audioCodec)
            assertEquals(2160, inspected.width)
            assertEquals(3840, inspected.height)
            assertTrue("Expected HLG video to be detected as HDR", inspected.isHdr)
            assertTrue("Expected 2160x3840 to be flagged as over 1080p", inspected.isOver1080p)
            assertEquals(ConversionStrategy.FULL_TRANSCODE, inspected.conversionPlan)
            assertFalse(inspected.canDirectRemux)

            val result = engine.convertUriToMp4("task_problem2_hlg", Uri.fromFile(uhdHlgMp4), inspected) { _, _ -> }
                .getOrThrow()
            val v = result.validation
            assertNotNull(v)
            assertTrue("Validation failed: ${v?.failureReason}", v?.isValid == true)
            assertEquals("h264", v?.videoCodec)
            assertEquals("aac", v?.audioCodec)
            assertEquals(1080, v?.width)
            assertEquals(1920, v?.height)
            assertFalse("Output MP4 must be tone-mapped to SDR", v?.isHdr == true)
            assertTrue("Output MP4 must have faststart moov", v?.hasFaststartMoov == true)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
