package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3EYouTubeLongVideoRepairTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        DownloaderLogger.logListener = null
    }

    @Test
    fun `long video omits http chunk size adds newline and bounded timeouts while keeping shorts untouched`() = runBlocking {
        var longOptions: List<Pair<String, String?>> = emptyList()
        var shortsOptions: List<Pair<String, String?>> = emptyList()

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "flags1",
                title = "Flags Video",
                durationSeconds = 120,
                uploader = "Channel",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = emptyList()
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                if (url.contains("/shorts/")) {
                    shortsOptions = options
                } else {
                    longOptions = options
                }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "video.mp4").writeBytes(validMp4StubBytes())
                onProgress(100f, 0L, "[download] 100.0% of 10.00MiB at 5.00MiB/s ETA 00:00")
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(
            context = context,
            gateway = gateway,
            mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 120_000L, 0L) }
        )
        val longDir = File(context.cacheDir, "p3e_flags_long_${System.currentTimeMillis()}").apply { mkdirs() }
        val shortsDir = File(context.cacheDir, "p3e_flags_shorts_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            engine.download(
                taskId = "p3e_long_flags",
                url = "https://www.youtube.com/watch?v=LongFlags1",
                platform = PlatformType.YOUTUBE,
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = "Long Video",
                workDir = longDir,
                onProgress = {}
            )
            assertFalse("Long video must NOT pass --http-chunk-size", longOptions.any { it.first == "--http-chunk-size" })
            assertTrue("Long video must pass --newline", longOptions.any { it.first == "--newline" })
            assertTrue("Long video must use 15s socket timeout", longOptions.any { it.first == "--socket-timeout" && it.second == "15" })
            assertTrue("Long video must cap retries at 2", longOptions.any { it.first == "--retries" && it.second == "2" })
            assertTrue("Long video must cap fragment retries at 2", longOptions.any { it.first == "--fragment-retries" && it.second == "2" })

            engine.download(
                taskId = "p3e_shorts_flags",
                url = "https://www.youtube.com/shorts/ShortFlags1",
                platform = PlatformType.YOUTUBE,
                subCategory = "Shorts",
                resolution = VideoResolution.RES_720P,
                titleHint = "Short Video",
                workDir = shortsDir,
                onProgress = {}
            )
            assertTrue("Shorts must preserve --http-chunk-size 10M", shortsOptions.any { it.first == "--http-chunk-size" && it.second == "10M" })
        } finally {
            longDir.deleteRecursively()
            shortsDir.deleteRecursively()
        }
    }

    @Test
    fun `fallback download line percentage escapes preparing trap when extractor emits negative one and redacts secrets in logs`() = runBlocking {
        val updates = CopyOnWriteArrayList<DownloadProgressUpdate>()
        val capturedLogs = CopyOnWriteArrayList<String>()
        DownloaderLogger.logListener = { _, msg -> capturedLogs.add(msg) }

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "etaunk",
                title = "ETA Unknown Video",
                durationSeconds = 180,
                uploader = "Channel",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = emptyList()
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                // Simulate StreamProcessExtractor failing its strict ETA MM:SS regex (emitting -1f)
                onProgress(-1f, -1L, "[youtube] etaunk: Downloading webpage https://rr1.googlevideo.com/videoplayback?sig=TOP_SECRET_SIG&token=ABC123")
                onProgress(-1f, -1L, "[download]  37.5% of ~ 50.00MiB at 2.50MiB/s ETA Unknown")
                Thread.sleep(210L)
                onProgress(-1f, -1L, "[download] 100.0% of 50.00MiB in 00:12 at 4.10MiB/s")
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "eta_unknown.mp4").writeBytes(validMp4StubBytes())
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(
            context = context,
            gateway = gateway,
            mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 180_000L, 0L) }
        )
        val workDir = File(context.cacheDir, "p3e_eta_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = engine.download(
                taskId = "p3e_eta",
                url = "https://www.youtube.com/watch?v=EtaUnknown1",
                platform = PlatformType.YOUTUBE,
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = "ETA Unknown",
                workDir = workDir,
                preferredFormatId = "136",
                preferredAudioId = "140",
                onProgress = { updates.add(it) }
            )
            assertEquals(1, result.artifacts.size)
            val downloadUpdates = updates.filter { it.phase == DownloadPhase.DOWNLOADING_VIDEO }
            assertTrue("Must transition out of PREPARING when [download] % line lacks MM:SS ETA", downloadUpdates.isNotEmpty())
            assertTrue("Fallback parsed percent must advance progress monotonically", downloadUpdates.last().progress > 0.25f)
            assertTrue("Must log first_byte_progress milestone with elapsedMs", capturedLogs.any { it.contains("stage=first_byte_progress") && it.contains("elapsedMs=") })
            assertTrue("Must log ytdlp_prepare_line", capturedLogs.any { it.contains("stage=ytdlp_prepare_line") })
            assertFalse("Signed query secrets must never leak to logs", capturedLogs.any { it.contains("TOP_SECRET_SIG") || it.contains("ABC123") })
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `permanent error fails immediately without retries and cleans temporary files`() = runBlocking {
        val downloadAttempts = AtomicInteger(0)
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                throw IllegalStateException("ERROR: [youtube] PermUnavail: This video is no longer available due to a copyright claim")
            }
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                downloadAttempts.incrementAndGet()
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "aborted.mp4.part").writeBytes(byteArrayOf(1, 2, 3))
                throw IllegalStateException("ERROR: Video unavailable. This video has been removed by the uploader")
            }
            override fun destroyProcess(processId: String) = true
        }

        val provider = YouTubeDownloaderProvider(YtDlpEngine(context, gateway), MediaMetadataCache())
        val workDir = File(context.cacheDir, "p3e_perm_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val err = runCatching {
                provider.download(
                    taskId = "p3e_perm",
                    url = "https://www.youtube.com/watch?v=Removed123",
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = "Removed Video",
                    workDir = workDir,
                    onProgress = {},
                    isPaused = { false }
                )
            }.exceptionOrNull()
            assertTrue(err is MediaDownloadException && err.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED)
            assertEquals("Permanent error during metadata extraction must not launch download attempts", 0, downloadAttempts.get())

            // Direct engine call hitting permanent error during download must execute only once with zero retries & clean .part
            val directErr = runCatching {
                YtDlpEngine(context, gateway).download(
                    taskId = "p3e_perm_direct",
                    url = "https://www.youtube.com/watch?v=RemovedDirect",
                    platform = PlatformType.YOUTUBE,
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = "Removed Direct",
                    workDir = workDir,
                    onProgress = {}
                )
            }.exceptionOrNull()
            assertTrue(directErr is MediaDownloadException && directErr.reason == DownloadFailureReason.MEDIA_UNAVAILABLE)
            assertEquals(1, downloadAttempts.get())
            assertFalse("No stale .part file may survive permanent error", workDir.walkTopDown().any { it.name.endsWith(".part") })
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `initial zero byte connection timeout fails fast and caps total client attempts while mid transfer timeout resumes cleanly`() = runBlocking {
        // Part A: Initial 0-byte timeouts cap at 2 client attempts max across provider (no 3x3 hang)
        val initialTimeoutCalls = AtomicInteger(0)
        val timeoutGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "timeout1",
                title = "Timeout Test",
                durationSeconds = 100,
                uploader = "Channel",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(
                    VideoFormatSnapshot("136", "mp4", 720, 1280, 10_000_000L, "avc1", "none", null),
                    VideoFormatSnapshot("140", "m4a", 0, 0, 2_000_000L, "none", "mp4a", null)
                )
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                initialTimeoutCalls.incrementAndGet()
                throw IOException("Read timed out waiting for initial response headers")
            }
            override fun destroyProcess(processId: String) = true
        }

        val timeoutProvider = YouTubeDownloaderProvider(YtDlpEngine(context, timeoutGateway), MediaMetadataCache())
        val timeoutDir = File(context.cacheDir, "p3e_to_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val err = runCatching {
                timeoutProvider.download(
                    taskId = "p3e_to",
                    url = "https://www.youtube.com/watch?v=TimeoutVid",
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = "Timeout",
                    workDir = timeoutDir,
                    onProgress = {},
                    isPaused = { false }
                )
            }.exceptionOrNull()
            assertTrue(err is MediaDownloadException && err.reason == DownloadFailureReason.NETWORK_FAILURE)
            assertTrue("Zero-byte initial timeouts must stay strictly bounded (<= 2 calls), got ${initialTimeoutCalls.get()}", initialTimeoutCalls.get() <= 2)
        } finally {
            timeoutDir.deleteRecursively()
        }

        // Part B: Mid-transfer interruption emits explicit RETRYING phase and preserves .part for --continue resume
        val phases = CopyOnWriteArrayList<DownloadProgressUpdate>()
        val midPartPreserved = AtomicBoolean(false)
        val resumeGateway = object : ExtractorGateway {
            var count = 0
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "mid1",
                title = "Mid Transfer Resume",
                durationSeconds = 120,
                uploader = "Channel",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = emptyList()
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                count++
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                val partFile = File(dir, "mid_stream.mp4.part")
                if (count == 1) {
                    onProgress(35f, 10L, "[download]  35.0% of 20.00MiB at 2.00MiB/s ETA 00:10")
                    partFile.writeBytes(ByteArray(1024) { 0x55 })
                    throw IOException("Connection reset mid-transfer")
                }
                midPartPreserved.set(partFile.exists() && partFile.length() == 1024L)
                partFile.delete()
                File(dir, "mid_stream.mp4").writeBytes(validMp4StubBytes())
                onProgress(100f, 0L, "[download] 100.0% of 20.00MiB at 3.00MiB/s ETA 00:00")
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val resumeEngine = YtDlpEngine(
            context = context,
            gateway = resumeGateway,
            mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 120_000L, 0L) }
        )
        val resumeDir = File(context.cacheDir, "p3e_mid_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = resumeEngine.download(
                taskId = "p3e_mid",
                url = "https://www.youtube.com/watch?v=MidResume1",
                platform = PlatformType.YOUTUBE,
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = "Mid Resume",
                workDir = resumeDir,
                onProgress = { phases.add(it) }
            )
            assertEquals(1, res.artifacts.size)
            assertTrue("Mid-transfer .part must survive for --continue resume", midPartPreserved.get())
            assertTrue(
                "Must emit explicit RETRYING phase during resume",
                phases.any { it.phase == DownloadPhase.RETRYING && it.statusLine.contains("Resuming", ignoreCase = true) }
            )
            // Monotonic progress check across retry
            var prev = 0f
            phases.forEach { update ->
                assertTrue("Progress went backwards: ${update.progress} < $prev", update.progress >= prev)
                prev = update.progress
            }
        } finally {
            resumeDir.deleteRecursively()
        }
    }

    @Test
    fun `fallback client resolves its own pinned format ids when primary metadata succeeded and never leaks client0 ids or drops to 360p`() = runBlocking {
        val getInfoClients = CopyOnWriteArrayList<String>()
        val downloadAttempts = CopyOnWriteArrayList<Pair<String, String>>()
        val updates = CopyOnWriteArrayList<DownloadProgressUpdate>()
        val cache = MediaMetadataCache()

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second ?: "default"
                getInfoClients.add(client)
                return VideoInfoSnapshot(
                    id = "iso1",
                    title = "Client Isolation Video",
                    durationSeconds = 200,
                    uploader = "Channel",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = "https://rr2.googlevideo.com/direct?sig=SIGN_LEAK_GUARD",
                    formats = if (client.contains("android_vr")) {
                        listOf(
                            VideoFormatSnapshot("vr_1080", "mp4", 1080, 1920, 40_000_000L, "avc1", "none", "https://rr.googlevideo.com/v?sig=S1", protocol = "https"),
                            VideoFormatSnapshot("vr_140", "m4a", 0, 0, 3_000_000L, "none", "mp4a", "https://rr.googlevideo.com/a?sig=S2", protocol = "https")
                        )
                    } else {
                        listOf(
                            VideoFormatSnapshot("18", "mp4", 360, 640, 5_000_000L, "avc1", "mp4a", null, protocol = "https"),
                            VideoFormatSnapshot("tv_1080", "mp4", 1080, 1920, 38_000_000L, "avc1", "none", null, protocol = "https"),
                            VideoFormatSnapshot("tv_140", "m4a", 0, 0, 3_000_000L, "none", "mp4a", null, protocol = "https")
                        )
                    }
                )
            }
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second ?: "default"
                val fArg = options.firstOrNull { it.first == "-f" }?.second.orEmpty()
                downloadAttempts.add(client to fArg)
                if (client.contains("android_vr")) {
                    throw IllegalStateException("ERROR: unable to download video data: Connection reset")
                }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "tv_1080.mp4").writeBytes(validMp4StubBytes())
                onProgress(100f, 0L, "[download] 100.0% of 41.00MiB at 6.00MiB/s ETA 00:00")
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(
            context = context,
            gateway = gateway,
            mediaProbe = { ProbedVideoMetrics(1920, 1080, true, true, "h264", "aac", 200_000L, 0L) }
        )
        val provider = YouTubeDownloaderProvider(engine, cache)
        val workDir = File(context.cacheDir, "p3e_iso_${System.currentTimeMillis()}").apply { mkdirs() }
        val url = "https://www.youtube.com/watch?v=ClientIso1"
        try {
            // 1. Inspect caches android_vr snapshot ONLY (early stops at 1080p) and strips signed URLs
            val meta = provider.fetchMetadata(url, "All Videos").getOrThrow()
            assertNull(meta.directStreamUrl)
            assertEquals(1, getInfoClients.size)

            // 2. Download reuses cached android_vr without extra getInfo, fails android_vr on non-403 error,
            //    and MUST probe tv client for tv_1080+tv_140 instead of falling back to null/unpinned or reusing vr_1080!
            val result = provider.download(
                taskId = "p3e_iso",
                url = url,
                subCategory = "All Videos",
                resolution = VideoResolution.RES_1080P,
                titleHint = "Isolation",
                workDir = workDir,
                onProgress = { updates.add(it) },
                isPaused = { false }
            )
            assertEquals(1920, result.artifacts.first().actualWidth)
            assertEquals(2, getInfoClients.size)
            assertEquals(2, downloadAttempts.size)
            assertTrue(downloadAttempts[0].second.startsWith("vr_1080+vr_140"))
            assertTrue("Fallback client tv MUST resolve & pin tv_1080+tv_140", downloadAttempts[1].second.startsWith("tv_1080+tv_140"))
            assertFalse("Fallback client MUST NEVER receive primary client's vr_1080 ID", downloadAttempts[1].second.contains("vr_1080"))
            assertTrue("Client switch must emit explicit RETRYING phase", updates.any { it.phase == DownloadPhase.RETRYING })

            // Verify cached snapshots contain zero signed URLs
            val cachedSnaps = cache.getSnapshotsForUrl(url, "All Videos")
            assertTrue(cachedSnaps.all { s -> s.snapshot.directUrl == null && s.snapshot.formats.all { it.url == null } })
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `format selection prefers direct https over m3u8 hls and dash segments while preserving free 720p cap and pro 4k without upscaling`() {
        val provider = YouTubeDownloaderProvider(YtDlpEngine(context), MediaMetadataCache())
        val mixedProtocolFormats = listOf(
            // 720p variants: HLS & DASH segments even with larger size/tbr MUST lose to direct HTTPS at 720p
            VideoFormatSnapshot("95", "mp4", 720, 1280, 90_000_000L, "avc1.64001f", "mp4a", null, protocol = "m3u8_native", tbr = 3200),
            VideoFormatSnapshot("302", "mp4", 720, 1280, 85_000_000L, "vp9", "none", null, protocol = "http_dash_segments", tbr = 2900),
            VideoFormatSnapshot("136", "mp4", 720, 1280, 60_000_000L, "avc1.4d401f", "none", null, protocol = "https", tbr = 2200),
            // 1080p direct HTTPS + HLS
            VideoFormatSnapshot("232", "mp4", 1080, 1920, 150_000_000L, "avc1", "none", null, protocol = "m3u8_native", tbr = 5000),
            VideoFormatSnapshot("137", "mp4", 1080, 1920, 110_000_000L, "avc1.640028", "none", null, protocol = "https", tbr = 4200),
            // 2160p direct HTTPS
            VideoFormatSnapshot("313", "webm", 2160, 3840, 320_000_000L, "vp9", "none", null, protocol = "https", tbr = 15000),
            // Audio streams: m4a HLS vs m4a direct HTTPS
            VideoFormatSnapshot("234", "m4a", 0, 0, 12_000_000L, "none", "mp4a.40.2", null, protocol = "m3u8_native", tbr = 256),
            VideoFormatSnapshot("140", "m4a", 0, 0, 8_000_000L, "none", "mp4a.40.2", null, protocol = "https", tbr = 128)
        )

        // Free tier cap: 720p selects direct HTTPS 136 + direct HTTPS 140 (never 95 m3u8 / 302 dash / 234 m3u8)
        val (freeVideo, freeAudio) = provider.selectLongVideoFormatPair(mixedProtocolFormats, VideoResolution.RES_720P)
        assertEquals("136", freeVideo?.formatId)
        assertEquals("140", freeAudio?.formatId)

        // Pro 1080p selects direct HTTPS 137 + 140
        val (pro1080Video, pro1080Audio) = provider.selectLongVideoFormatPair(mixedProtocolFormats, VideoResolution.RES_1080P)
        assertEquals("137", pro1080Video?.formatId)
        assertEquals("140", pro1080Audio?.formatId)

        // Pro 4K selects 2160p 313 + 140
        val (pro4kVideo, pro4kAudio) = provider.selectLongVideoFormatPair(mixedProtocolFormats, VideoResolution.RES_4K)
        assertEquals("313", pro4kVideo?.formatId)
        assertEquals("140", pro4kAudio?.formatId)

        // No upscaling: source with max 720p requested at Pro 4K still picks 720p 136 (never invents 4K)
        val max720Only = mixedProtocolFormats.filter { it.height <= 720 }
        val (noUpscaleVideo, _) = provider.selectLongVideoFormatPair(max720Only, VideoResolution.RES_4K)
        assertEquals("136", noUpscaleVideo?.formatId)
        assertEquals(720, noUpscaleVideo?.height)
    }

    @Test
    fun `cancellation destroys process and cleans partial files and corrupt ffprobe output is rejected`() = runBlocking {
        // Part A: Cancellation invokes destroyProcess and leaves zero .part artifacts
        val destroyed = AtomicBoolean(false)
        val downloadStarted = CompletableDeferred<Unit>()
        val cancelGate = CompletableDeferred<Unit>()
        val cancelGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "cancel1",
                title = "Cancel Video",
                durationSeconds = 120,
                uploader = "Channel",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = emptyList()
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "cancelling.mp4.part").writeBytes(ByteArray(256) { 0x11 })
                downloadStarted.complete(Unit)
                runBlocking { cancelGate.await() }
                throw CancellationException("Process killed")
            }
            override fun destroyProcess(processId: String): Boolean {
                destroyed.set(true)
                cancelGate.complete(Unit)
                return true
            }
        }

        val cancelDir = File(context.cacheDir, "p3e_cancel_${System.currentTimeMillis()}").apply { mkdirs() }
        val cancelEngine = YtDlpEngine(context, cancelGateway)
        try {
            val job = async(Dispatchers.IO) {
                cancelEngine.download(
                    taskId = "p3e_cancel_task",
                    url = "https://www.youtube.com/watch?v=CancelLong1",
                    platform = PlatformType.YOUTUBE,
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = "Cancel",
                    workDir = cancelDir,
                    onProgress = {}
                )
            }
            downloadStarted.await()
            cancelEngine.cancel("p3e_cancel_task")
            job.cancel()
            val err = runCatching { job.await() }.exceptionOrNull()
            assertTrue(err is CancellationException)
            assertTrue("Process destroy must be invoked", destroyed.get())
            assertFalse("Temporary .part files must be cleaned after cancel", cancelDir.walkTopDown().any { it.name.endsWith(".part") })
        } finally {
            cancelDir.deleteRecursively()
        }

        // Part B: Corrupt output rejected by ffprobe stream validation (durationMs = 0 / missing video stream)
        val fakeFfmpegDir = File(context.cacheDir, "p3e_fake_ff_${System.currentTimeMillis()}").apply { mkdirs() }
        val fakeFfmpeg = File(fakeFfmpegDir, "libffmpeg.so").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
        val fakeFfprobe = File(fakeFfmpegDir, "ffprobe").apply {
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
        assertNotNull(fakeFfprobe)

        val corruptGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "corrupt1",
                title = "Corrupt Video",
                durationSeconds = 60,
                uploader = "Channel",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = emptyList()
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "zero_duration.mp4").writeBytes(validMp4StubBytes())
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val corruptDir = File(context.cacheDir, "p3e_corrupt_${System.currentTimeMillis()}").apply { mkdirs() }
        val corruptEngine = YtDlpEngine(
            context = context,
            gateway = corruptGateway,
            mediaProbe = { ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 0L, 0L) },
            customFfmpegBinaryResolver = { fakeFfmpeg to "" }
        )
        try {
            val corruptErr = runCatching {
                corruptEngine.download(
                    taskId = "p3e_corrupt",
                    url = "https://www.youtube.com/watch?v=CorruptLong1",
                    platform = PlatformType.YOUTUBE,
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = "Corrupt",
                    workDir = corruptDir,
                    onProgress = {}
                )
            }.exceptionOrNull()
            assertTrue(
                "Corrupt ffprobe 0-duration output must be rejected, got: $corruptErr",
                corruptErr is MediaDownloadException && corruptErr.reason == DownloadFailureReason.CORRUPTED_OR_INCOMPLETE
            )
        } finally {
            corruptDir.deleteRecursively()
            fakeFfmpegDir.deleteRecursively()
        }
    }

    private fun validMp4StubBytes(): ByteArray = byteArrayOf(
        0x00, 0x00, 0x00, 0x18,
        0x66, 0x74, 0x79, 0x70, // ftyp
        0x69, 0x73, 0x6F, 0x6D, // isom
        0x00, 0x00, 0x02, 0x00,
        0x69, 0x73, 0x6F, 0x6D,
        0x6D, 0x70, 0x34, 0x31
    ) + ByteArray(2048) { 0x33 }
}
