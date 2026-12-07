package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.DownloadRepository
import com.example.downloader.DownloadFailureReason
import com.example.downloader.DownloadPhase
import com.example.downloader.DownloadProgressUpdate
import com.example.downloader.DownloaderLogger
import com.example.downloader.ExtractorGateway
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaMetadataCache
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YouTubeDownloaderProvider
import com.example.downloader.YtDlpEngine
import com.example.model.DownloadStatus
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3CYouTubeShortsRepairTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("penguin_plus_downloads_store", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        DownloaderLogger.logListener = null
    }

    @Test
    fun `shorts single flight deduplicates concurrent inspect and download and strips signed stream urls`() = runBlocking {
        val getInfoCalls = AtomicInteger(0)
        val cache = MediaMetadataCache()
        val formats = listOf(
            VideoFormatSnapshot("18", "mp4", 360, 640, 1_500_000L, "avc1", "mp4a", "https://rr1.googlevideo.com/videoplayback?sig=EXPIRED_360"),
            VideoFormatSnapshot("136", "mp4", 720, 1280, 5_000_000L, "avc1.4d401f", "none", "https://rr1.googlevideo.com/videoplayback?sig=SECRET_720"),
            VideoFormatSnapshot("137", "mp4", 1080, 1920, 11_000_000L, "avc1.640028", "none", "https://rr1.googlevideo.com/videoplayback?sig=SECRET_1080"),
            VideoFormatSnapshot("140", "m4a", 0, 0, 450_000L, "none", "mp4a.40.2", "https://rr1.googlevideo.com/videoplayback?sig=SECRET_AUDIO")
        )

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                getInfoCalls.incrementAndGet()
                Thread.sleep(120)
                return VideoInfoSnapshot(
                    id = "sfShort1",
                    title = "Single Flight Short",
                    durationSeconds = 22,
                    uploader = "Creator",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = "https://rr1.googlevideo.com/direct?sig=TOP_SECRET",
                    formats = formats
                )
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "sf_short.mp4").writeBytes(validMp4StubBytes())
                onProgress(100f, 0L, "[download] 100.0% of 11.45MiB at 4.00MiB/s ETA 00:00")
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(
            context = context,
            gateway = gateway,
            mediaProbe = { ProbedVideoMetrics(width = 1080, height = 1920, hasVideo = true, hasAudio = true, durationMs = 22_000L) }
        )
        val provider = YouTubeDownloaderProvider(engine, cache)
        val canonicalUrl = "https://www.youtube.com/shorts/SingleShort1"
        val workDir = File(context.cacheDir, "sf_short_work_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val (metaRes, dlRes) = awaitAll(
                async { provider.fetchMetadata("https://youtube.com/shorts/SingleShort1?si=track99", "All") },
                async {
                    provider.downloadShort(
                        taskId = "sf-short-1",
                        url = canonicalUrl,
                        resolution = VideoResolution.RES_1080P,
                        titleHint = "Single Flight Short",
                        preferredFormatId = null,
                        preferredAudioId = null,
                        workDir = workDir,
                        onProgress = {},
                        isPaused = { false }
                    )
                }
            )
            val meta = (metaRes as Result<com.example.downloader.ResolvedMediaMetadata>).getOrThrow()
            val dl = dlRes as com.example.downloader.MediaDownloadResult
            assertEquals("Concurrent Shorts inspect + download must share 1 extraction", 1, getInfoCalls.get())
            assertNull(meta.directStreamUrl)
            assertEquals(1080, dl.artifacts.first().actualWidth)
            assertEquals(1920, dl.artifacts.first().actualHeight)

            val snapshots = cache.getSnapshotsForUrl(canonicalUrl, "Shorts")
            assertTrue(snapshots.isNotEmpty())
            snapshots.forEach { entry ->
                assertNull(entry.snapshot.directUrl)
                assertTrue(entry.snapshot.formats.all { it.url == null })
                assertNull(entry.metadata.directStreamUrl)
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `native 720p short caps redundant client metadata probing and does not silently save 360p`() = runBlocking {
        val getInfoCount = AtomicInteger(0)
        val cache = MediaMetadataCache()
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                getInfoCount.incrementAndGet()
                return VideoInfoSnapshot(
                    id = "short720Cap",
                    title = "Native 720p Short",
                    durationSeconds = 18,
                    uploader = "Creator",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        VideoFormatSnapshot("18", "mp4", 360, 640, 1_500_000L, "avc1", "mp4a", null),
                        VideoFormatSnapshot("136", "mp4", 720, 1280, 5_500_000L, "avc1.4d401f", "none", null),
                        VideoFormatSnapshot("140", "m4a", 0, 0, 400_000L, "none", "mp4a.40.2", null)
                    )
                )
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "silent_downgrade_360.mp4").writeBytes(validMp4StubBytes())
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val provider = YouTubeDownloaderProvider(
            YtDlpEngine(
                context = context,
                gateway = gateway,
                mediaProbe = { ProbedVideoMetrics(width = 360, height = 640, hasVideo = true, hasAudio = true, durationMs = 18_000L) }
            ),
            cache
        )

        val meta = provider.fetchMetadata("https://www.youtube.com/shorts/Short720Cap1", "Shorts").getOrThrow()
        assertTrue(meta.availableFormats.any { it.resolution == VideoResolution.RES_720P })
        assertTrue("Expected metadata probe cap <= 2 subprocesses instead of 5, got ${getInfoCount.get()}", getInfoCount.get() <= 2)

        val workDir = File(context.cacheDir, "short_block_360_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val ex = runCatching {
                provider.downloadShort(
                    taskId = "short-no-360",
                    url = "https://www.youtube.com/shorts/Short720Cap1",
                    resolution = VideoResolution.RES_720P,
                    titleHint = "Native 720p Short",
                    preferredFormatId = "136",
                    preferredAudioId = "140",
                    workDir = workDir,
                    onProgress = {},
                    isPaused = { false }
                )
            }.exceptionOrNull() as? MediaDownloadException

            assertNotNull("Silent 360p downgrade MUST be rejected when 720p is available", ex)
            assertEquals(DownloadFailureReason.EXTRACTION_FAILURE, ex?.reason)
            assertTrue(ex?.message.orEmpty().contains("downgrade was blocked", ignoreCase = true))
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `shorts client fallback isolates format ids per client and retries 403 contiguously with part cleanup`() = runBlocking {
        val seenSelectorsByClient = mutableListOf<Pair<String, String>>()
        val chunkedFlags = mutableListOf<Pair<String, Boolean>>()
        val partDeletedBeforeRetry = mutableListOf<Boolean>()
        val cache = MediaMetadataCache()

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                val client = extractOptionValue(options, "--extractor-args") ?: "default"
                return if (client.contains("android_vr")) {
                    VideoInfoSnapshot(
                        id = "isoShort",
                        title = "Isolated Short",
                        durationSeconds = 20,
                        uploader = "Creator",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(
                            VideoFormatSnapshot("999", "mp4", 1080, 1920, 12_000_000L, "avc1", "none", null),
                            VideoFormatSnapshot("888", "m4a", 0, 0, 450_000L, "none", "mp4a", null)
                        )
                    )
                } else {
                    VideoInfoSnapshot(
                        id = "isoShort",
                        title = "Isolated Short",
                        durationSeconds = 20,
                        uploader = "Creator",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(
                            VideoFormatSnapshot("299", "mp4", 1080, 1920, 11_500_000L, "avc1", "none", null),
                            VideoFormatSnapshot("251", "webm", 0, 0, 420_000L, "none", "opus", null)
                        )
                    )
                }
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val client = extractOptionValue(options, "--extractor-args") ?: "default"
                val selector = extractOptionValue(options, "-f").orEmpty()
                val hasChunked = options.any { it.first == "--http-chunk-size" }
                seenSelectorsByClient.add(client to selector)
                chunkedFlags.add(client to hasChunked)

                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                val partFile = File(dir, "stale.mp4.part")

                if (client.contains("android_vr")) {
                    if (hasChunked) {
                        partFile.writeBytes(ByteArray(256) { 0x44 })
                        throw IllegalStateException("HTTP Error 403: Forbidden")
                    } else {
                        partDeletedBeforeRetry.add(!partFile.exists())
                        throw IllegalStateException("HTTP Error 403: Forbidden")
                    }
                }

                File(dir, "recovered_short.mp4").writeBytes(validMp4StubBytes())
                onProgress(100f, 0L, "[download] 100.0% of 11.90MiB at 3.50MiB/s ETA 00:00")
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val provider = YouTubeDownloaderProvider(
            YtDlpEngine(
                context = context,
                gateway = gateway,
                mediaProbe = { ProbedVideoMetrics(width = 1080, height = 1920, hasVideo = true, hasAudio = true, durationMs = 20_000L) }
            ),
            cache
        )

        val meta = provider.fetchMetadata("https://www.youtube.com/shorts/IsoShort001", "Shorts").getOrThrow()
        val chosen = meta.availableFormats.first { it.resolution == VideoResolution.RES_1080P }
        assertEquals("999", chosen.formatId)

        val workDir = File(context.cacheDir, "short_iso_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = provider.downloadShort(
                taskId = "short-iso-1",
                url = "https://www.youtube.com/shorts/IsoShort001",
                resolution = VideoResolution.RES_1080P,
                titleHint = "Isolated Short",
                preferredFormatId = chosen.formatId,
                preferredAudioId = chosen.audioFormatId,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(1080, result.artifacts.first().actualWidth)
            assertEquals(1920, result.artifacts.first().actualHeight)
            // Verify android_vr tried chunked -> cleaned .part -> single contiguous retry -> stopped retrying 403
            assertEquals(listOf(true), partDeletedBeforeRetry)
            val vrAttempts = chunkedFlags.filter { it.first.contains("android_vr") }
            assertEquals(listOf(true, false), vrAttempts.map { it.second })
            // Verify fallback tv,android_sdkless used its OWN format ID (299+251) and NEVER leaked android_vr's 999+888
            val fallbackSelectors = seenSelectorsByClient.filter { !it.first.contains("android_vr") }
            assertTrue(fallbackSelectors.isNotEmpty())
            assertTrue(fallbackSelectors.none { it.second.contains("999") || it.second.contains("888") })
            assertTrue(fallbackSelectors.any { it.second.contains("299+251") })
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `real ffmpeg converts vp9 opus webm short to portrait h264 aac mp4 with monotonic progress stages`() = runBlocking {
        val ffmpeg = File("/usr/bin/ffmpeg")
        val ffprobe = File("/usr/bin/ffprobe")
        assumeTrue("Host ffmpeg/ffprobe required for conversion test", ffmpeg.exists() && ffprobe.exists())

        val sourceWebm = File(context.cacheDir, "short_vp9_${System.currentTimeMillis()}.webm")
        val pb = ProcessBuilder(
            ffmpeg.absolutePath,
            "-y",
            "-f", "lavfi", "-i", "color=c=blue:s=720x1280:d=1.2:r=30",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=1.2",
            "-c:v", "libvpx-vp9", "-b:v", "400k",
            "-c:a", "libopus", "-b:a", "64k",
            sourceWebm.absolutePath
        ).redirectErrorStream(true)
        val genCode = pb.start().waitFor()
        assumeTrue("Host ffmpeg could not synthesize VP9/Opus webm", genCode == 0 && sourceWebm.exists() && sourceWebm.length() > 0L)

        val progressEvents = CopyOnWriteArrayList<DownloadProgressUpdate>()
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                VideoInfoSnapshot("webmShort", "VP9 Short", 1, "Creator", null, "webm", null, emptyList())

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                sourceWebm.copyTo(File(dir, "downloaded_short.webm"), overwrite = true)
                onProgress(-1f, -1L, "[youtube] Extracting URL")
                onProgress(50f, 1L, "[download] 50.0% of 1.00MiB at 1.00MiB/s ETA 00:01")
                onProgress(100f, 0L, "[download] 100.0% of 1.00MiB at 2.00MiB/s ETA 00:00")
                onProgress(100f, 0L, "[download] Destination: audio.webm")
                onProgress(100f, 0L, "[download] 100.0% of 200.00KiB at 2.00MiB/s ETA 00:00")
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(
            context = context,
            gateway = gateway,
            customFfmpegBinaryResolver = { ffmpeg to "" }
        )
        val workDir = File(context.cacheDir, "short_ffmpeg_work_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = engine.download(
                taskId = "short-ffmpeg-1",
                url = "https://www.youtube.com/shorts/WebmShort99",
                platform = PlatformType.YOUTUBE,
                subCategory = "Shorts",
                resolution = VideoResolution.RES_720P,
                titleHint = "VP9 Short",
                workDir = workDir,
                preferredFormatId = "247",
                preferredAudioId = "251",
                onProgress = { progressEvents.add(it) }
            )
            assertEquals(1, result.artifacts.size)
            val artifact = result.artifacts.first()
            assertEquals("mp4", artifact.ext)
            assertEquals(720, artifact.actualWidth)
            assertEquals(1280, artifact.actualHeight)
            assertEquals(true, artifact.hasAudioTrack)
            assertTrue(artifact.stagedFile.exists() && artifact.stagedFile.length() > 0L)

            // Verify converted MP4 has genuine H.264 + AAC + portrait dimensions via ffprobe
            val probeProc = ProcessBuilder(
                ffprobe.absolutePath, "-v", "quiet", "-print_format", "json",
                "-show_format", "-show_streams", artifact.stagedFile.absolutePath
            ).start()
            val json = probeProc.inputStream.bufferedReader().readText()
            assertEquals(0, probeProc.waitFor())
            val parsed = com.example.converter.VideoConversionPlanner.parseFfprobeJson(json)
            assertNotNull(parsed)
            assertTrue("Expected h264 output codec, got ${parsed?.videoCodec}", parsed?.videoCodec?.contains("h264", ignoreCase = true) == true)
            assertTrue("Expected aac output codec, got ${parsed?.audioCodec}", parsed?.audioCodec?.contains("aac", ignoreCase = true) == true)
            assertEquals(720, parsed?.width)
            assertEquals(1280, parsed?.height)
            assertTrue((parsed?.durationMs ?: 0L) >= 800L)

            // Verify honest progress sequence including transcoding/conversion status
            assertTrue(progressEvents.any { it.phase == DownloadPhase.PREPARING })
            assertTrue(progressEvents.any { it.phase == DownloadPhase.DOWNLOADING_VIDEO })
            assertTrue(progressEvents.any { it.phase == DownloadPhase.MERGING && it.statusLine.contains("H.264/AAC MP4") })
            val percentages = progressEvents.map { it.progress }
            for (i in 1 until percentages.size) {
                assertTrue("Progress went backwards: ${percentages[i - 1]} -> ${percentages[i]}", percentages[i] >= percentages[i - 1])
            }
        } finally {
            sourceWebm.delete()
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `shorts failure cleans activeDownloads cleanly without stuck tasks`() = runBlocking {
        val failingGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                throw IllegalStateException("This video is private")

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                throw IllegalStateException("This video is private")
            }

            override fun destroyProcess(processId: String) = true
        }

        val repo = DownloadRepository(
            context = context,
            scope = TestScope(UnconfinedTestDispatcher()),
            extractorGateway = failingGateway
        )
        val started = repo.startYouTubeShortDownload(
            url = "https://www.youtube.com/shorts/PrivateFail1",
            resolution = VideoResolution.RES_1080P,
            title = "Private Short"
        )
        assertTrue(started)
        val deadline = System.currentTimeMillis() + 10_000L
        while (repo.activeDownloads.value.isNotEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        assertTrue("Failed Short must leave activeDownloads empty", repo.activeDownloads.value.isEmpty())
        assertTrue(repo.downloadHistory.value.isNotEmpty())
        assertFalse(repo.downloadHistory.value.first().isSuccess)
    }

    private fun extractOptionValue(options: List<Pair<String, String?>>, key: String): String? =
        options.firstOrNull { it.first == key }?.second

    private fun validMp4StubBytes(): ByteArray =
        byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte()) +
            ByteArray(2048) { 0x11 }
}
