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
import com.example.downloader.youtube.longvideo.YouTubeLongVideoEngine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.sun.net.httpserver.HttpServer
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
import java.io.IOException
import java.net.InetSocketAddress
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
    fun `fast 1-shot extraction stops after first usable probe and skips slow format checking`() = runBlocking {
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
            override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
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
    fun `session cache eliminates duplicate extraction across inspect download and subcategories and obeys ttl`() = runBlocking {
        val nowMillis = AtomicLong(5_000_000L)
        val cache = MediaMetadataCache(ttlMillis = 60_000L, maxEntries = 16, clock = { nowMillis.get() })
        val getInfoCalls = AtomicInteger(0)

        val mp4Bytes = validMp4StubBytes(4096)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v720.mp4") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, mp4Bytes.size.toLong())
                ex.responseBody.use { it.write(mp4Bytes) }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

            val gateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                    getInfoCalls.incrementAndGet()
                    Thread.sleep(60L)
                    return VideoInfoSnapshot(
                        id = "cacheVid1",
                        title = "Cached Session Video",
                        durationSeconds = 90,
                        uploader = "Creator",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = "$base/secret_direct?sig=LEAK_GUARD",
                        formats = listOf(
                            VideoFormatSnapshot("22", "mp4", 720, 1280, mp4Bytes.size.toLong(), "avc1", "mp4a", "$base/v720.mp4?sig=LIVE_ONLY_IN_RAM", protocol = "https")
                        )
                    )
                }
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) =
                    throw AssertionError("Live OkHttp stream transfer must not invoke yt-dlp executeDownload")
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

            // Verify MediaMetadataCache stripped signed URLs while session RAM cache retained live URL
            val storedSnapshots = cache.getSnapshotsForUrl("https://www.youtube.com/watch?v=cacheVid1", "All Videos")
            assertTrue(storedSnapshots.isNotEmpty())
            assertTrue(storedSnapshots.all { s -> s.snapshot.directUrl == null && s.snapshot.formats.all { it.url == null } })

            // 2. Download immediately reuses session RAM URL with ZERO extra getInfo calls
            val started = repo.startDownload(
                platform = PlatformType.YOUTUBE,
                url = "https://www.youtube.com/watch?v=cacheVid1",
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                title = "Cached Session Video"
            )
            assertTrue(started)
            waitUntil { repo.completedDownloads.value.size == 1 }
            assertEquals("Download must reuse session URL with 0 extra getInfo calls", 1, getInfoCalls.get())

            // 3. TTL expiry forces fresh extraction
            nowMillis.addAndGet(65_000L)
            val refreshed = repo.fetchMetadata(PlatformType.YOUTUBE, "https://www.youtube.com/watch?v=cacheVid1", "All Videos")
            assertTrue(refreshed.isSuccess)
            assertEquals(2, getInfoCalls.get())

            repo.completedDownloads.value.firstOrNull()?.let { repo.deleteCompleted(it.id) }
            Unit
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `format selector prioritizes direct https over hls dash enforces free 720p cap pro 4k and pairs m4a without upscaling`() {
        val engine = YouTubeLongVideoEngine(YtDlpEngine(context), MediaMetadataCache())
        val formats = listOf(
            VideoFormatSnapshot("95", "mp4", 720, 1280, 95_000_000L, "avc1", "mp4a", null, protocol = "m3u8_native", tbr = 3500),
            VideoFormatSnapshot("302", "mp4", 720, 1280, 88_000_000L, "vp9", "none", null, protocol = "http_dash_segments", tbr = 3000),
            VideoFormatSnapshot("136", "mp4", 720, 1280, 60_000_000L, "avc1.4d401f", "none", null, protocol = "https", tbr = 2200),
            VideoFormatSnapshot("137", "mp4", 1080, 1920, 120_000_000L, "avc1.640028", "none", null, protocol = "https", tbr = 4400),
            VideoFormatSnapshot("313", "webm", 2160, 3840, 340_000_000L, "vp9", "none", null, protocol = "https", tbr = 16000),
            VideoFormatSnapshot("251", "webm", 0, 0, 7_000_000L, "none", "opus", null, protocol = "https", tbr = 160),
            VideoFormatSnapshot("140", "m4a", 0, 0, 8_000_000L, "none", "mp4a.40.2", null, protocol = "https", tbr = 128)
        )

        val (freeVid, freeAud) = engine.selectFormatPair(formats, VideoResolution.RES_720P)
        assertEquals("136", freeVid?.formatId)
        assertEquals("140", freeAud?.formatId)

        val (pro1080Vid, _) = engine.selectFormatPair(formats, VideoResolution.RES_1080P)
        assertEquals("137", pro1080Vid?.formatId)

        val (pro4kVid, pro4kAud) = engine.selectFormatPair(formats, VideoResolution.RES_4K)
        assertEquals("313", pro4kVid?.formatId)
        assertEquals("140", pro4kAud?.formatId)

        val only480 = formats.filter { it.height <= 480 || it.height == 0 } +
            listOf(VideoFormatSnapshot("135", "mp4", 480, 854, 30_000_000L, "avc1", "none", null, protocol = "https"))
        val (noUpscaleVid, _) = engine.selectFormatPair(only480, VideoResolution.RES_4K)
        assertEquals("135", noUpscaleVid?.formatId)
    }

    @Test
    fun `loopback adaptive video and audio download merges with real ffmpeg and emits honest 1440p note for pro 4k`() = runBlocking {
        assumeTrue("Host /usr/bin/ffmpeg and /usr/bin/ffprobe required", hostFfmpegAvailable())

        val assetDir = File(context.cacheDir, "p4_media_src_${System.currentTimeMillis()}").apply { mkdirs() }
        val workDir = File(context.cacheDir, "p4_mux_work_${System.currentTimeMillis()}").apply { mkdirs() }
        val videoOnlyFile = generateSampleVideoOnly(File(assetDir, "v1440.mp4"), 2560, 1440, durationSec = 1)
        val audioOnlyFile = generateSampleAudioOnly(File(assetDir, "a140.m4a"), durationSec = 1)
        val videoBytes = videoOnlyFile.readBytes()
        val audioBytes = audioOnlyFile.readBytes()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/video1440.mp4") { ex ->
                assertEquals("CustomAgent/1.0", ex.requestHeaders.getFirst("User-Agent"))
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, videoBytes.size.toLong())
                ex.responseBody.use { it.write(videoBytes) }
            }
            server.createContext("/audio140.m4a") { ex ->
                ex.responseHeaders.add("Content-Type", "audio/mp4")
                ex.sendResponseHeaders(200, audioBytes.size.toLong())
                ex.responseBody.use { it.write(audioBytes) }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

            val gateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                    id = "mux1440",
                    title = "QHD Adaptive Merge",
                    durationSeconds = 1,
                    uploader = "4KStudio",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        VideoFormatSnapshot("18", "mp4", 360, 640, 50_000L, "avc1", "mp4a", "$base/unused360.mp4", protocol = "https"),
                        VideoFormatSnapshot(
                            formatId = "271",
                            ext = "mp4",
                            height = 1440,
                            width = 2560,
                            fileSize = videoBytes.size.toLong(),
                            vcodec = "avc1.640032",
                            acodec = "none",
                            url = "$base/video1440.mp4",
                            protocol = "https",
                            httpHeaders = mapOf("User-Agent" to "CustomAgent/1.0")
                        ),
                        VideoFormatSnapshot(
                            formatId = "140",
                            ext = "m4a",
                            height = 0,
                            width = 0,
                            fileSize = audioBytes.size.toLong(),
                            vcodec = "none",
                            acodec = "mp4a.40.2",
                            url = "$base/audio140.m4a",
                            protocol = "https",
                            httpHeaders = mapOf("User-Agent" to "CustomAgent/1.0")
                        )
                    )
                )
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) =
                    throw AssertionError("Direct HTTP + FFmpeg path must not run yt-dlp download")
                override fun destroyProcess(processId: String) = true
            }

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

            // Check monotonic phases: PREPARING -> DOWNLOADING_VIDEO -> DOWNLOADING_AUDIO -> MERGING with zero PREPARING bounce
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
            server.stop(0)
            assetDir.deleteRecursively()
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `initial failure switches alternate client profile cleanly and preserves monotonic progress`() = runBlocking {
        val okPayload = validMp4StubBytes(6144)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/alt720.mp4") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, okPayload.size.toLong())
                ex.responseBody.use { it.write(okPayload) }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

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
                            formats = listOf(
                                // Unreachable loopback closed port triggers immediate IOException / NETWORK_FAILURE
                                VideoFormatSnapshot("22", "mp4", 720, 1280, 6144L, "avc1", "mp4a", "http://127.0.0.1:1/closed.mp4", protocol = "https")
                            )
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
                            formats = listOf(
                                VideoFormatSnapshot("22", "mp4", 720, 1280, okPayload.size.toLong(), "avc1", "mp4a", "$base/alt720.mp4", protocol = "https")
                            )
                        )
                    }
                }
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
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
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `cancel aborts active okhttp download immediately and cleans up partial files`() = runBlocking {
        val streamStarted = CompletableDeferred<Unit>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val header = validMp4StubBytes(4096)
        try {
            server.createContext("/slow_stream.mp4") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, 10_000_000L)
                runCatching {
                    ex.responseBody.use { out ->
                        out.write(header)
                        out.flush()
                        streamStarted.complete(Unit)
                        repeat(100) {
                            Thread.sleep(100L)
                            out.write(header)
                            out.flush()
                        }
                    }
                }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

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
                    formats = listOf(
                        VideoFormatSnapshot("22", "mp4", 720, 1280, 10_000_000L, "avc1", "mp4a", "$base/slow_stream.mp4", protocol = "https")
                    )
                )
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
                override fun destroyProcess(processId: String) = true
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
                assertFalse("All .part artifacts must be deleted on cancel", workDir.walkTopDown().any { it.name.endsWith(".part") })
            } finally {
                workDir.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `resumable okhttp transfer uses range header 206 after mid-stream truncation`() = runBlocking {
        val fullPayload = validMp4StubBytes(65536)
        val rangeSeen = AtomicBoolean(false)
        val requests = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/resume.mp4") { ex ->
                val count = requests.incrementAndGet()
                val range = ex.requestHeaders.getFirst("Range")
                if (count == 1) {
                    ex.responseHeaders.add("Content-Type", "video/mp4")
                    ex.responseHeaders.add("Connection", "close")
                    ex.sendResponseHeaders(200, fullPayload.size.toLong())
                    runCatching {
                        ex.responseBody.use { out ->
                            out.write(fullPayload, 0, 20_000)
                            out.flush()
                        }
                    }
                    ex.close()
                } else if (range == "bytes=20000-") {
                    rangeSeen.set(true)
                    val rest = fullPayload.copyOfRange(20_000, fullPayload.size)
                    ex.responseHeaders.add("Content-Type", "video/mp4")
                    ex.responseHeaders.add("Content-Range", "bytes 20000-${fullPayload.size - 1}/${fullPayload.size}")
                    ex.sendResponseHeaders(206, rest.size.toLong())
                    ex.responseBody.use { it.write(rest) }
                } else {
                    ex.sendResponseHeaders(416, -1)
                    ex.close()
                }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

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
                    formats = listOf(
                        VideoFormatSnapshot("22", "mp4", 720, 1280, fullPayload.size.toLong(), "avc1", "mp4a", "$base/resume.mp4", protocol = "https")
                    )
                )
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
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
                assertTrue("Expected Range: bytes=20000- resume request", rangeSeen.get())
                assertEquals(fullPayload.size.toLong(), res.artifacts.single().fileSizeBytes)
                assertTrue(fullPayload.contentEquals(res.artifacts.single().stagedFile.readBytes()))
                assertTrue(updates.any { it.phase == DownloadPhase.RETRYING && it.statusLine.contains("Resuming", ignoreCase = true) })
            } finally {
                workDir.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `http 403 expired signed stream invalidates cache refreshes url once and succeeds`() = runBlocking {
        val getInfoCalls = AtomicInteger(0)
        val okPayload = validMp4StubBytes(8192)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/expired.mp4") { ex ->
                ex.sendResponseHeaders(403, -1)
                ex.close()
            }
            server.createContext("/fresh.mp4") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, okPayload.size.toLong())
                ex.responseBody.use { it.write(okPayload) }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

            val gateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                    val call = getInfoCalls.incrementAndGet()
                    val streamUrl = if (call == 1) "$base/expired.mp4?sig=OLD" else "$base/fresh.mp4?sig=NEW"
                    return VideoInfoSnapshot(
                        id = "refresh403",
                        title = "Refresh 403 Video",
                        durationSeconds = 120,
                        uploader = "Ch",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(
                            VideoFormatSnapshot("22", "mp4", 720, 1280, okPayload.size.toLong(), "avc1", "mp4a", streamUrl, protocol = "https")
                        )
                    )
                }
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
                override fun destroyProcess(processId: String) = true
            }

            val cache = MediaMetadataCache()
            val provider = YouTubeDownloaderProvider(
                YtDlpEngine(context, gateway, mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 120_000L, 0L) }),
                cache
            )
            // Pre-populate stale URL via metadata inspection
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
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `html error body and corrupt ffprobe zero-duration output fail integrity validation cleanly`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/html_disguise.mp4") { ex ->
                val html = "<!DOCTYPE html><html><body>Access denied</body></html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/octet-stream")
                ex.sendResponseHeaders(200, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
            server.createContext("/zero_dur.mp4") { ex ->
                val stub = validMp4StubBytes(2048)
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, stub.size.toLong())
                ex.responseBody.use { it.write(stub) }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

            // Subcase A: HTML disguised as octet-stream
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
                    formats = listOf(VideoFormatSnapshot("22", "mp4", 720, 1280, 100L, "avc1", "mp4a", "$base/html_disguise.mp4", protocol = "https"))
                )
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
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

                // Subcase B: ffprobe reports 0 duration -> rejected
                val fakeBinDir = File(workDir, "fake_bin").apply { mkdirs() }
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
                        formats = listOf(VideoFormatSnapshot("22", "mp4", 720, 1280, 2048L, "avc1", "mp4a", "$base/zero_dur.mp4", protocol = "https"))
                    )
                    override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
                    override fun destroyProcess(processId: String) = true
                }
                val zeroErr = runCatching {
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
                assertTrue("Expected CORRUPTED_OR_INCOMPLETE, got $zeroErr", zeroErr is MediaDownloadException && zeroErr.reason == DownloadFailureReason.CORRUPTED_OR_INCOMPLETE)
            } finally {
                workDir.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `permanent failure 404 and removed video fail immediately with zero retries`() = runBlocking {
        val getInfoAttempts = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val httpHits = AtomicInteger(0)
        try {
            server.createContext("/gone.mp4") { ex ->
                httpHits.incrementAndGet()
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

            // Case 1: Fatal unavailable during extraction stops on 1st profile (does not cycle all profiles)
            val removedGateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                    getInfoAttempts.incrementAndGet()
                    throw IllegalStateException("ERROR: [youtube] gone1: This video is no longer available")
                }
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
                override fun destroyProcess(processId: String) = true
            }
            val metaRes = YouTubeDownloaderProvider(YtDlpEngine(context, removedGateway), MediaMetadataCache())
                .fetchMetadata("https://www.youtube.com/watch?v=gone1", "All Videos")
            assertTrue(metaRes.isFailure)
            assertEquals(DownloadFailureReason.MEDIA_UNAVAILABLE, (metaRes.exceptionOrNull() as? MediaDownloadException)?.reason)
            assertEquals(1, getInfoAttempts.get())

            // Case 2: HTTP 404 during stream download fails immediately with 1 HTTP hit (zero retries/cycles)
            val goneStreamGateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                    id = "gone404",
                    title = "Gone 404",
                    durationSeconds = 30,
                    uploader = null,
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(VideoFormatSnapshot("22", "mp4", 720, 1280, 1000L, "avc1", "mp4a", "$base/gone.mp4", protocol = "https"))
                )
                override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 0
                override fun destroyProcess(processId: String) = true
            }
            val workDir = File(context.cacheDir, "p4_404_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val err = runCatching {
                    YouTubeDownloaderProvider(YtDlpEngine(context, goneStreamGateway), MediaMetadataCache()).download(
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
                assertEquals(1, httpHits.get())
            } finally {
                workDir.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }
    }

    private fun hostFfmpegAvailable(): Boolean =
        File("/usr/bin/ffmpeg").canExecute() && File("/usr/bin/ffprobe").canExecute()

    private fun generateSampleVideoOnly(file: File, width: Int, height: Int, durationSec: Int): File {
        val pb = ProcessBuilder(
            "/usr/bin/ffmpeg", "-y",
            "-f", "lavfi", "-i", "testsrc=size=${width}x${height}:rate=30:duration=$durationSec",
            "-an", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
            file.absolutePath
        ).redirectErrorStream(true)
        val p = pb.start()
        val log = p.inputStream.bufferedReader().readText()
        assertTrue("ffmpeg video gen failed: $log", p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0)
        return file
    }

    private fun generateSampleAudioOnly(file: File, durationSec: Int): File {
        val pb = ProcessBuilder(
            "/usr/bin/ffmpeg", "-y",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=$durationSec",
            "-vn", "-c:a", "aac", "-b:a", "128k",
            file.absolutePath
        ).redirectErrorStream(true)
        val p = pb.start()
        val log = p.inputStream.bufferedReader().readText()
        assertTrue("ffmpeg audio gen failed: $log", p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0)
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
