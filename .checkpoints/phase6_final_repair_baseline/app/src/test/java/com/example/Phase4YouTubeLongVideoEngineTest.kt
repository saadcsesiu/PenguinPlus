package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.converter.VideoConversionPlanner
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
import com.example.downloader.youtube.SealYouTubeVideoDownloader
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase4YouTubeLongVideoEngineTest {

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
    fun `seal fast 1-shot extraction stops after first usable probe and skips slow format checking`() = runBlocking {
        val getInfoCount = AtomicInteger(0)
        val seenOptions = CopyOnWriteArrayList<List<Pair<String, String?>>>()

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                getInfoCount.incrementAndGet()
                seenOptions.add(options)
                return VideoInfoSnapshot(
                    id = "oneshot720",
                    title = "Fast One Shot Video",
                    durationSeconds = 240,
                    uploader = "Studio",
                    thumbnail = "https://img.example.com/thumb.jpg",
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        VideoFormatSnapshot("18", "mp4", 360, 640, 5_000_000L, "avc1", "mp4a", "https://cdn.test/360.mp4"),
                        VideoFormatSnapshot("136", "mp4", 720, 1280, 20_000_000L, "avc1.4d401f", "none", "https://cdn.test/720.mp4"),
                        VideoFormatSnapshot("140", "m4a", 0, 0, 4_000_000L, "none", "mp4a.40.2", "https://cdn.test/a.m4a")
                    )
                )
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ) = 0

            override fun destroyProcess(processId: String) = true
        }

        val provider = YouTubeDownloaderProvider(YtDlpEngine(context, gateway), MediaMetadataCache())
        val meta = provider.fetchMetadata("https://www.youtube.com/watch?v=oneshot720&feature=share", "All Videos").getOrThrow()

        assertEquals(1, getInfoCount.get())
        assertEquals("Fast One Shot Video", meta.title)
        assertNull(meta.directStreamUrl)
        assertTrue(seenOptions.single().any { it.first == "--no-check-formats" })
        assertTrue(meta.availableFormats.any { it.resolution == VideoResolution.RES_720P && it.formatId == "136" })
    }

    @Test
    fun `seal session cache eliminates duplicate extraction across inspect download and subcategories and obeys ttl`() = runBlocking {
        val nowMillis = AtomicLong(5_000_000L)
        val cache = MediaMetadataCache(ttlMillis = 60_000L, maxEntries = 16, clock = { nowMillis.get() })
        val getInfoCalls = AtomicInteger(0)
        val executeOptions = CopyOnWriteArrayList<List<Pair<String, String?>>>()
        val mp4Bytes = validMp4StubBytes(4096)

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                getInfoCalls.incrementAndGet()
                Thread.sleep(50L)
                return VideoInfoSnapshot(
                    id = "cacheVid1",
                    title = "Cached Session Video",
                    durationSeconds = 90,
                    uploader = "Creator",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = "https://rr1.googlevideo.com/secret_direct?sig=LEAK_GUARD",
                    formats = listOf(
                        VideoFormatSnapshot("136", "mp4", 720, 1280, mp4Bytes.size.toLong(), "avc1", "none", "https://rr1.googlevideo.com/v720.mp4?sig=SIG1", protocol = "https"),
                        VideoFormatSnapshot("140", "m4a", 0, 0, 1024L, "none", "mp4a", "https://rr1.googlevideo.com/a140.m4a?sig=SIG2", protocol = "https")
                    )
                )
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                executeOptions.add(options)
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "cached_session.mp4").writeBytes(mp4Bytes)
                onProgress(100f, 0L, "[download] 100.0% of 4.00KiB at 2.00MiB/s ETA 00:00")
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val repo = DownloadRepository(
            context = context,
            scope = TestScope(UnconfinedTestDispatcher()),
            extractorGateway = gateway,
            mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 90_000L, 0L) },
            metadataCache = cache
        )

        // 1. Concurrent metadata fetches across "All" vs "All Videos" share 1 extraction call
        val f1 = async { repo.fetchMetadata(PlatformType.YOUTUBE, "https://youtu.be/cacheVid1", "All") }
        val f2 = async { repo.fetchMetadata(PlatformType.YOUTUBE, "https://www.youtube.com/watch?v=cacheVid1&si=abc", "All Videos") }
        assertTrue(f1.await().isSuccess)
        assertTrue(f2.await().isSuccess)
        assertEquals(1, getInfoCalls.get())

        val storedSnapshots = cache.getSnapshotsForUrl("https://www.youtube.com/watch?v=cacheVid1", "All Videos")
        assertTrue(storedSnapshots.isNotEmpty())
        assertTrue(storedSnapshots.all { s -> s.snapshot.directUrl == null && s.snapshot.formats.all { it.url == null } })

        // 2. Download immediately reuses cached metadata with ZERO extra getInfo calls & uses Seal contiguous options
        val started = repo.startDownload(
            platform = PlatformType.YOUTUBE,
            url = "https://www.youtube.com/watch?v=cacheVid1",
            subCategory = "All Videos",
            resolution = VideoResolution.RES_720P,
            title = "Cached Session Video"
        )
        assertTrue(started)
        waitUntil { repo.completedDownloads.value.size == 1 }
        assertEquals("Download must reuse cached metadata with 0 extra getInfo calls", 1, getInfoCalls.get())
        val dlOpts = executeOptions.single()
        assertFalse(dlOpts.any { it.first == "--http-chunk-size" })
        assertTrue(dlOpts.any { it.first == "--concurrent-fragments" && it.second == "4" })
        assertTrue(dlOpts.any { it.first == "-S" })

        // 3. TTL expiry forces fresh extraction
        nowMillis.addAndGet(65_000L)
        val refreshed = repo.fetchMetadata(PlatformType.YOUTUBE, "https://www.youtube.com/watch?v=cacheVid1", "All Videos")
        assertTrue(refreshed.isSuccess)
        assertEquals(2, getInfoCalls.get())

        repo.completedDownloads.value.firstOrNull()?.let { repo.deleteCompleted(it.id) }
        Unit
    }

    @Test
    fun `seal format selector prioritizes direct https over hls dash enforces free 720p cap pro 4k and pairs m4a without upscaling`() {
        val downloader = SealYouTubeVideoDownloader(YtDlpEngine(context), MediaMetadataCache())
        val formats = listOf(
            VideoFormatSnapshot("95", "mp4", 720, 1280, 95_000_000L, "avc1", "mp4a", null, protocol = "m3u8_native", tbr = 3500),
            VideoFormatSnapshot("302", "mp4", 720, 1280, 88_000_000L, "vp9", "none", null, protocol = "http_dash_segments", tbr = 3000),
            VideoFormatSnapshot("136", "mp4", 720, 1280, 60_000_000L, "avc1.4d401f", "none", null, protocol = "https", tbr = 2200),
            VideoFormatSnapshot("137", "mp4", 1080, 1920, 120_000_000L, "avc1.640028", "none", null, protocol = "https", tbr = 4400),
            VideoFormatSnapshot("313", "webm", 2160, 3840, 340_000_000L, "vp9", "none", null, protocol = "https", tbr = 16000),
            VideoFormatSnapshot("251", "webm", 0, 0, 7_000_000L, "none", "opus", null, protocol = "https", tbr = 160),
            VideoFormatSnapshot("140", "m4a", 0, 0, 8_000_000L, "none", "mp4a.40.2", null, protocol = "https", tbr = 128)
        )

        val (freeVid, freeAud) = downloader.selectFormatPair(formats, VideoResolution.RES_720P)
        assertEquals("136", freeVid?.formatId)
        assertEquals("140", freeAud?.formatId)

        val (pro1080Vid, _) = downloader.selectFormatPair(formats, VideoResolution.RES_1080P)
        assertEquals("137", pro1080Vid?.formatId)

        val (pro4kVid, pro4kAud) = downloader.selectFormatPair(formats, VideoResolution.RES_4K)
        assertEquals("313", pro4kVid?.formatId)
        assertEquals("140", pro4kAud?.formatId)

        val only480 = formats.filter { it.height <= 480 || it.height == 0 } +
            listOf(VideoFormatSnapshot("135", "mp4", 480, 854, 30_000_000L, "avc1", "none", null, protocol = "https"))
        val (noUpscaleVid, _) = downloader.selectFormatPair(only480, VideoResolution.RES_4K)
        assertEquals("135", noUpscaleVid?.formatId)

        // Explicit pinned selector omits bare /best downgrade tail
        val pinned720 = downloader.buildFormatSelector(VideoResolution.RES_720P, "136", "140")
        assertTrue(pinned720.startsWith("136+140/"))
        assertFalse(pinned720.endsWith("/best"))
    }

    @Test
    fun `seal mkv fallback remuxes with real ffmpeg ffprobe sync check and emits honest 1440p note for pro 4k`() = runBlocking {
        assumeTrue("Host /usr/bin/ffmpeg and /usr/bin/ffprobe required", hostFfmpegAvailable())

        val workDir = File(context.cacheDir, "p4_mux_work_${System.currentTimeMillis()}").apply { mkdirs() }
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "mux1440",
                title = "QHD Adaptive Merge",
                durationSeconds = 1,
                uploader = "4KStudio",
                thumbnail = null,
                ext = "mkv",
                directUrl = null,
                formats = listOf(
                    VideoFormatSnapshot("18", "mp4", 360, 640, 50_000L, "avc1", "mp4a", null, protocol = "https"),
                    VideoFormatSnapshot("271", "webm", 1440, 2560, 12_000_000L, "vp9", "none", null, protocol = "https"),
                    VideoFormatSnapshot("140", "m4a", 0, 0, 200_000L, "none", "mp4a.40.2", null, protocol = "https")
                )
            )

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                onProgress(-1f, -1L, "[download] Destination: v1440.f271.webm")
                onProgress(50f, 1L, "[download]  50.0% of 10.00MiB at 5.00MiB/s ETA 00:01")
                Thread.sleep(210)
                onProgress(100f, 0L, "[download] 100.0% of 10.00MiB at 6.00MiB/s ETA 00:00")
                Thread.sleep(210)
                onProgress(-1f, -1L, "[download] Destination: a140.f140.m4a")
                onProgress(50f, 1L, "[download]  50.0% of 1.00MiB at 2.00MiB/s ETA 00:01")
                Thread.sleep(210)
                onProgress(100f, 0L, "[download] 100.0% of 1.00MiB at 2.00MiB/s ETA 00:00")
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                generateSampleMuxedMkv(File(dir, "qhd_1440p.mkv"), 2560, 1440, durationSec = 1)
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        try {
            val ytEngine = YtDlpEngine(
                context = context,
                gateway = gateway,
                mediaProbe = ::probeWithHostFfprobe,
                customFfmpegBinaryResolver = { File("/usr/bin/ffmpeg") to "" }
            )
            val provider = YouTubeDownloaderProvider(ytEngine, MediaMetadataCache())
            val updates = CopyOnWriteArrayList<DownloadProgressUpdate>()

            val result = provider.download(
                taskId = "p4_mux_1",
                url = "https://www.youtube.com/watch?v=mux1440",
                subCategory = "All Videos",
                resolution = VideoResolution.RES_4K,
                titleHint = "QHD Adaptive Merge",
                workDir = workDir,
                onProgress = { updates.add(it) },
                isPaused = { false }
            )

            val art = result.artifacts.single()
            assertEquals("mp4", art.ext)
            assertEquals("video/mp4", art.mimeType)
            assertEquals(2560, art.actualWidth)
            assertEquals(1440, art.actualHeight)
            assertEquals(true, art.hasAudioTrack)
            assertTrue(art.resolutionNote.orEmpty().contains("1440p"))

            val probed = probeWithHostFfprobe(art.stagedFile)
            assertTrue(probed.hasVideo && probed.hasAudio == true)
            assertTrue("Tight A/V sync expected, was ${probed.avSyncDeltaMs}ms", (probed.avSyncDeltaMs ?: 0L) <= 250L)

            val phases = updates.map { it.phase }
            assertEquals(DownloadPhase.PREPARING, phases.first())
            val firstDownloadIdx = phases.indexOfFirst { it == DownloadPhase.DOWNLOADING_VIDEO }
            assertTrue(firstDownloadIdx >= 0)
            assertFalse("Must never bounce back to PREPARING after download started", phases.drop(firstDownloadIdx).any { it == DownloadPhase.PREPARING })
            assertTrue(phases.contains(DownloadPhase.DOWNLOADING_AUDIO))
            assertTrue(phases.contains(DownloadPhase.MERGING))

            var prevProgress = 0f
            updates.forEach { u ->
                assertTrue("Progress regressed: ${u.progress} < $prevProgress", u.progress >= prevProgress)
                prevProgress = u.progress
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `seal client profile switches cleanly on initial error and preserves monotonic progress`() = runBlocking {
        val okPayload = validMp4StubBytes(6144)
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second.orEmpty()
                return if (client.contains("android_vr")) {
                    VideoInfoSnapshot(
                        id = "switch1",
                        title = "Switch Client Video",
                        durationSeconds = 60,
                        uploader = "Ch",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(VideoFormatSnapshot("vr_720", "mp4", 720, 1280, 6144L, "avc1", "mp4a", null, protocol = "https"))
                    )
                } else {
                    VideoInfoSnapshot(
                        id = "switch1",
                        title = "Switch Client Video",
                        durationSeconds = 60,
                        uploader = "Ch",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(VideoFormatSnapshot("tv_720", "mp4", 720, 1280, okPayload.size.toLong(), "avc1", "mp4a", null, protocol = "https"))
                    )
                }
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second.orEmpty()
                if (client.contains("android_vr")) {
                    throw IOException("Connection reset before first byte")
                }
                val fArg = options.firstOrNull { it.first == "-f" }?.second.orEmpty()
                assertTrue("Fallback client must use its own format ID tv_720, got $fArg", fArg.startsWith("tv_720"))
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "alt720.mp4").writeBytes(okPayload)
                onProgress(100f, 0L, "[download] 100.0% of 6.00KiB at 3.00MiB/s ETA 00:00")
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val provider = YouTubeDownloaderProvider(
            YtDlpEngine(context, gateway, mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 60_000L, 0L) }),
            MediaMetadataCache()
        )
        val updates = CopyOnWriteArrayList<DownloadProgressUpdate>()
        val workDir = File(context.cacheDir, "p4_switch_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = provider.download(
                taskId = "p4_switch",
                url = "https://www.youtube.com/watch?v=switch1",
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = workDir,
                onProgress = { updates.add(it) },
                isPaused = { false }
            )
            assertEquals(okPayload.size.toLong(), res.artifacts.single().fileSizeBytes)
            assertTrue(updates.any { it.phase == DownloadPhase.RETRYING })
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `seal cancel destroys ytdlp process immediately and cleans partial files`() = runBlocking {
        val streamStarted = CompletableDeferred<Unit>()
        val cancelGate = CompletableDeferred<Unit>()
        val destroyed = AtomicBoolean(false)

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "cancelVid1",
                title = "Cancellable",
                durationSeconds = 300,
                uploader = "Ch",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(VideoFormatSnapshot("22", "mp4", 720, 1280, 10_000_000L, "avc1", "mp4a", null, protocol = "https"))
            )

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "cancelling.mp4.part").writeBytes(ByteArray(512) { 0x22 })
                streamStarted.complete(Unit)
                runBlocking { cancelGate.await() }
                throw CancellationException("Destroyed by cancel")
            }

            override fun destroyProcess(processId: String): Boolean {
                destroyed.set(true)
                cancelGate.complete(Unit)
                return true
            }
        }

        val provider = YouTubeDownloaderProvider(YtDlpEngine(context, gateway), MediaMetadataCache())
        val workDir = File(context.cacheDir, "p4_cancel_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val job = async(Dispatchers.IO) {
                provider.download(
                    taskId = "p4_cancel_task",
                    url = "https://www.youtube.com/watch?v=cancelVid1",
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = null,
                    workDir = workDir,
                    onProgress = {},
                    isPaused = { false }
                )
            }
            streamStarted.await()
            provider.cancel("p4_cancel_task")
            job.cancel()
            val err = runCatching { job.await() }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $err", err is CancellationException)
            assertTrue(destroyed.get())
            assertFalse("All .part artifacts must be deleted on cancel", workDir.walkTopDown().any { it.name.endsWith(".part") })
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `seal mid-stream truncation preserves part file for continue resume`() = runBlocking {
        val fullPayload = validMp4StubBytes(4096)
        val partPreserved = AtomicBoolean(false)
        val attempts = AtomicInteger(0)

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "resumeVid1",
                title = "Resumable Video",
                durationSeconds = 90,
                uploader = "Ch",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(VideoFormatSnapshot("22", "mp4", 720, 1280, fullPayload.size.toLong(), "avc1", "mp4a", null, protocol = "https"))
            )

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                assertTrue(options.any { it.first == "--continue" })
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                val partFile = File(dir, "resume_vid.mp4.part")
                if (attempts.incrementAndGet() == 1) {
                    onProgress(40f, 3L, "[download]  40.0% of 4.00KiB at 1.00MiB/s ETA 00:03")
                    partFile.writeBytes(ByteArray(1024) { 0x77 })
                    throw IOException("Connection reset mid-transfer")
                }
                partPreserved.set(partFile.exists() && partFile.length() == 1024L)
                partFile.delete()
                File(dir, "resume_vid.mp4").writeBytes(fullPayload)
                onProgress(100f, 0L, "[download] 100.0% of 4.00KiB at 2.00MiB/s ETA 00:00")
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val updates = CopyOnWriteArrayList<DownloadProgressUpdate>()
        val provider = YouTubeDownloaderProvider(
            YtDlpEngine(context, gateway, mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 90_000L, 0L) }),
            MediaMetadataCache()
        )
        val workDir = File(context.cacheDir, "p4_resume_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = provider.download(
                taskId = "p4_resume",
                url = "https://www.youtube.com/watch?v=resumeVid1",
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = workDir,
                onProgress = { updates.add(it) },
                isPaused = { false }
            )
            assertTrue("Expected .part preserved for --continue", partPreserved.get())
            assertEquals(fullPayload.size.toLong(), res.artifacts.single().fileSizeBytes)
            assertTrue(updates.any { it.phase == DownloadPhase.RETRYING && it.statusLine.contains("Resuming", ignoreCase = true) })
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `http 403 expired stream invalidates cache refreshes client and succeeds without 360p downgrade`() = runBlocking {
        val getInfoCalls = AtomicInteger(0)
        val okPayload = validMp4StubBytes(8192)
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                getInfoCalls.incrementAndGet()
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second.orEmpty()
                return if (client.contains("android_vr")) {
                    VideoInfoSnapshot(
                        id = "refresh403",
                        title = "Refresh 403 Video",
                        durationSeconds = 120,
                        uploader = "Ch",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(VideoFormatSnapshot("vr_22", "mp4", 720, 1280, okPayload.size.toLong(), "avc1", "mp4a", null, protocol = "https"))
                    )
                } else {
                    VideoInfoSnapshot(
                        id = "refresh403",
                        title = "Refresh 403 Video",
                        durationSeconds = 120,
                        uploader = "Ch",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(VideoFormatSnapshot("tv_22", "mp4", 720, 1280, okPayload.size.toLong(), "avc1", "mp4a", null, protocol = "https"))
                    )
                }
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second.orEmpty()
                if (client.contains("android_vr")) {
                    throw IllegalStateException("HTTP Error 403: Forbidden")
                }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "fresh_720p.mp4").writeBytes(okPayload)
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val cache = MediaMetadataCache()
        val provider = YouTubeDownloaderProvider(
            YtDlpEngine(context, gateway, mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 120_000L, 0L) }),
            cache
        )
        assertTrue(provider.fetchMetadata("https://www.youtube.com/watch?v=refresh403", "All Videos").isSuccess)
        assertEquals(1, getInfoCalls.get())

        val workDir = File(context.cacheDir, "p4_403_refresh_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = provider.download(
                taskId = "p4_403_ref",
                url = "https://www.youtube.com/watch?v=refresh403",
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(2, getInfoCalls.get())
            assertEquals(okPayload.size.toLong(), res.artifacts.single().fileSizeBytes)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `html error body and corrupt ffprobe zero-duration output fail integrity validation cleanly`() = runBlocking {
        val htmlGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "htmlBad",
                title = "HTML Bad",
                durationSeconds = 60,
                uploader = null,
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(VideoFormatSnapshot("22", "mp4", 720, 1280, 100L, "avc1", "mp4a", null, protocol = "https"))
            )

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val dir = File(options.first { it.first == "-o" }.second!!).parentFile!!.apply { mkdirs() }
                File(dir, "bad.mp4").writeText("<!DOCTYPE html><html><body>Access denied</body></html>")
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val workDir = File(context.cacheDir, "p4_corrupt_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val htmlErr = runCatching {
                YouTubeDownloaderProvider(YtDlpEngine(context, htmlGateway), MediaMetadataCache()).download(
                    taskId = "p4_html",
                    url = "https://www.youtube.com/watch?v=htmlBad",
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = null,
                    workDir = workDir,
                    onProgress = {},
                    isPaused = { false }
                )
            }.exceptionOrNull()
            assertTrue(htmlErr is MediaDownloadException && htmlErr.reason == DownloadFailureReason.CORRUPTED_OR_INCOMPLETE)

            val fakeBinDir = File(context.cacheDir, "p4_fake_bin_${System.currentTimeMillis()}").apply { mkdirs() }
            val fakeFfmpeg = File(fakeBinDir, "libffmpeg.so").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
            File(fakeBinDir, "ffprobe").apply {
                writeText(
                    """
                    #!/bin/sh
                    cat << 'EOF'
                    {"streams":[{"codec_type":"video","codec_name":"h264","width":1280,"height":720}],"format":{"duration":"0.0"}}
                    EOF
                    """.trimIndent()
                )
                setExecutable(true)
            }
            val zeroDurGateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                    id = "zeroDur",
                    title = "Zero Dur",
                    durationSeconds = 60,
                    uploader = null,
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(VideoFormatSnapshot("22", "mp4", 720, 1280, 2048L, "avc1", "mp4a", null, protocol = "https"))
                )

                override fun executeDownload(
                    url: String,
                    processId: String,
                    options: List<Pair<String, String?>>,
                    onProgress: (Float, Long, String) -> Unit
                ): Int {
                    val dir = File(options.first { it.first == "-o" }.second!!).parentFile!!.apply { mkdirs() }
                    File(dir, "zero.mp4").writeBytes(validMp4StubBytes(2048))
                    return 0
                }

                override fun destroyProcess(processId: String) = true
            }
            val zeroErr = try {
                runCatching {
                    YouTubeDownloaderProvider(
                        YtDlpEngine(context, zeroDurGateway, customFfmpegBinaryResolver = { fakeFfmpeg to "" }),
                        MediaMetadataCache()
                    ).download(
                        taskId = "p4_zerodur",
                        url = "https://www.youtube.com/watch?v=zeroDur",
                        subCategory = "All Videos",
                        resolution = VideoResolution.RES_720P,
                        titleHint = null,
                        workDir = workDir,
                        onProgress = {},
                        isPaused = { false }
                    )
                }.exceptionOrNull()
            } finally {
                fakeBinDir.deleteRecursively()
            }
            assertTrue("Expected CORRUPTED_OR_INCOMPLETE, got $zeroErr", zeroErr is MediaDownloadException && zeroErr.reason == DownloadFailureReason.CORRUPTED_OR_INCOMPLETE)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `permanent failure removed video and 404 fail immediately with zero retries`() = runBlocking {
        val getInfoAttempts = AtomicInteger(0)
        val removedGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                getInfoAttempts.incrementAndGet()
                throw IllegalStateException("ERROR: [youtube] gone1: This video is no longer available")
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ) = 0

            override fun destroyProcess(processId: String) = true
        }
        val metaRes = YouTubeDownloaderProvider(YtDlpEngine(context, removedGateway), MediaMetadataCache())
            .fetchMetadata("https://www.youtube.com/watch?v=gone1", "All Videos")
        assertTrue(metaRes.isFailure)
        assertEquals(DownloadFailureReason.MEDIA_UNAVAILABLE, (metaRes.exceptionOrNull() as? MediaDownloadException)?.reason)
        assertEquals(1, getInfoAttempts.get())

        val executeAttempts = AtomicInteger(0)
        val goneDownloadGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "gone404",
                title = "Gone 404",
                durationSeconds = 30,
                uploader = null,
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(VideoFormatSnapshot("22", "mp4", 720, 1280, 1000L, "avc1", "mp4a", null, protocol = "https"))
            )

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                executeAttempts.incrementAndGet()
                throw IllegalStateException("HTTP Error 404: Not Found")
            }

            override fun destroyProcess(processId: String) = true
        }
        val workDir = File(context.cacheDir, "p4_404_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val err = runCatching {
                YouTubeDownloaderProvider(YtDlpEngine(context, goneDownloadGateway), MediaMetadataCache()).download(
                    taskId = "p4_404",
                    url = "https://www.youtube.com/watch?v=gone404",
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = null,
                    workDir = workDir,
                    onProgress = {},
                    isPaused = { false }
                )
            }.exceptionOrNull()
            assertTrue(err is MediaDownloadException && err.reason == DownloadFailureReason.MEDIA_UNAVAILABLE)
            assertEquals(1, executeAttempts.get())
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun hostFfmpegAvailable(): Boolean =
        File("/usr/bin/ffmpeg").canExecute() && File("/usr/bin/ffprobe").canExecute()

    private fun generateSampleMuxedMkv(file: File, width: Int, height: Int, durationSec: Int): File {
        val pb = ProcessBuilder(
            "/usr/bin/ffmpeg", "-y",
            "-f", "lavfi", "-i", "testsrc=size=${width}x${height}:rate=30:duration=$durationSec",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=$durationSec",
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "128k",
            file.absolutePath
        ).redirectErrorStream(true)
        val p = pb.start()
        val log = p.inputStream.bufferedReader().readText()
        assertTrue("ffmpeg mkv gen failed: $log", p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0)
        return file
    }

    private fun probeWithHostFfprobe(file: File): ProbedVideoMetrics {
        if (!file.exists() || !File("/usr/bin/ffprobe").canExecute()) return ProbedVideoMetrics()
        val p = ProcessBuilder(
            "/usr/bin/ffprobe", "-v", "quiet", "-print_format", "json", "-show_format", "-show_streams", file.absolutePath
        ).start()
        val json = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(20, TimeUnit.SECONDS) || p.exitValue() != 0) return ProbedVideoMetrics()
        val parsed = VideoConversionPlanner.parseFfprobeJson(json) ?: return ProbedVideoMetrics()
        val delta = if (parsed.videoDurationMs > 0L && parsed.audioDurationMs > 0L) abs(parsed.videoDurationMs - parsed.audioDurationMs) else null
        return ProbedVideoMetrics(
            width = parsed.width,
            height = parsed.height,
            hasVideo = parsed.width > 0 && parsed.height > 0,
            hasAudio = parsed.audioCodec.isNotBlank() && parsed.audioCodec != "none",
            videoCodec = parsed.videoCodec.takeUnless { it == "unknown" },
            audioCodec = parsed.audioCodec.takeUnless { it == "none" },
            durationMs = parsed.durationMs,
            avSyncDeltaMs = delta
        )
    }

    private fun waitUntil(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    private fun validMp4StubBytes(size: Int = 2048): ByteArray = ByteArray(size).also {
        it[3] = 24
        it[4] = 'f'.code.toByte()
        it[5] = 't'.code.toByte()
        it[6] = 'y'.code.toByte()
        it[7] = 'p'.code.toByte()
    }
}
