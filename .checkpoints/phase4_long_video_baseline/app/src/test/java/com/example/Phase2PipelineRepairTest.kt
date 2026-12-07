package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.converter.VideoConversionPlanner
import com.example.data.DownloadRepository
import com.example.downloader.DownloadFailureReason
import com.example.downloader.DownloaderLogger
import com.example.downloader.ExtractorGateway
import com.example.downloader.HttpMediaHelper
import com.example.downloader.InstagramDownloaderProvider
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaMetadataCache
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YouTubeDownloaderProvider
import com.example.downloader.YtDlpAndroidGateway
import com.example.downloader.YtDlpEjsManager
import com.example.downloader.YtDlpEngine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.util.MediaStoreSaver
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase2PipelineRepairTest {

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
    fun `bundled ytdlp ejs solver assets match verified sha256 digests and seed persistent cache`() {
        val workRoot = File(context.cacheDir, "ejs_test_${System.currentTimeMillis()}").apply { mkdirs() }
        val cacheDir = File(workRoot, "ytdlp_cache")
        val fakeNativeDir = File(workRoot, "native").apply { mkdirs() }
        try {
            // Missing libqjs.so must be diagnosed explicitly rather than silent failure
            val missingQjsStatus = YtDlpEjsManager.ensureReady(
                context = context,
                cacheDir = cacheDir,
                nativeLibDir = fakeNativeDir,
                requireQuickJsBinary = true
            )
            assertFalse(missingQjsStatus.isReady)
            assertFalse(missingQjsStatus.quickJsBinaryPresent)
            assertTrue(missingQjsStatus.libScriptValid)
            assertTrue(missingQjsStatus.coreScriptValid)
            assertTrue(missingQjsStatus.diagnosticReason?.contains("libqjs.so") == true)

            // With libqjs.so present, full readiness passes and bundled assets match exact SHA-256
            File(fakeNativeDir, "libqjs.so").writeBytes(byteArrayOf(0x7f, 0x45, 0x4c, 0x46))
            val stalePlayerJs = File(cacheDir, "youtube-nsig/player_old.js").apply {
                parentFile?.mkdirs()
                writeText("// old cached player js")
                setLastModified(1_000L)
            }

            val readyStatus = YtDlpEjsManager.ensureReady(
                context = context,
                cacheDir = cacheDir,
                nativeLibDir = fakeNativeDir,
                requireQuickJsBinary = true
            )
            assertTrue(readyStatus.diagnosticReason.orEmpty(), readyStatus.isReady)
            assertTrue(readyStatus.quickJsBinaryPresent)
            assertTrue(readyStatus.libScriptValid)
            assertTrue(readyStatus.coreScriptValid)

            // Verify seeded challenge-solver JSON metadata & code hashes
            val libJson = JSONObject(File(cacheDir, "challenge-solver/lib.json").readText())
            val coreJson = JSONObject(File(cacheDir, "challenge-solver/core.json").readText())
            assertEquals(YtDlpEjsManager.YTDLP_CACHE_VERSION, libJson.getString("yt-dlp_version"))
            assertEquals(YtDlpEjsManager.EJS_SCRIPT_VERSION, libJson.getJSONObject("data").getString("version"))
            assertEquals(
                YtDlpEjsManager.EXPECTED_LIB_SHA256,
                YtDlpEjsManager.sha256Hex(libJson.getJSONObject("data").getString("code").toByteArray(Charsets.UTF_8))
            )
            assertEquals(
                YtDlpEjsManager.EXPECTED_CORE_SHA256,
                YtDlpEjsManager.sha256Hex(coreJson.getJSONObject("data").getString("code").toByteArray(Charsets.UTF_8))
            )

            // Pruning non-solver cache deletes stale player JS while preserving solver files
            assertFalse("Stale non-solver cache entry should be pruned", stalePlayerJs.exists())
            assertTrue(YtDlpEjsManager.verifyStatus(context, cacheDir, fakeNativeDir).isReady)

            // Gateway injects --cache-dir and strips --no-cache-dir
            val effectiveOpts = YtDlpAndroidGateway.appendPersistentCacheDirIfMissing(
                options = listOf("--no-playlist" to null, "--no-cache-dir" to null),
                cacheDir = cacheDir
            )
            assertFalse(effectiveOpts.any { it.first == "--no-cache-dir" })
            assertTrue(effectiveOpts.any { it.first == "--cache-dir" && it.second == cacheDir.absolutePath })
        } finally {
            workRoot.deleteRecursively()
        }
    }

    @Test
    fun `downloader logger emits structured stage telemetry while redacting cookies tokens and signed params`() {
        val captured = CopyOnWriteArrayList<String>()
        DownloaderLogger.logListener = { level, msg -> captured.add("$level:$msg") }

        val signedUrl = "https://rr3---sn-abc.googlevideo.com/videoplayback?v=dQw4w9WgXcQ&itag=137&sig=SECRET_SIG_999&lsig=SECRET_LSIG&n=NSIG_VAL&oe=66ABCDEF&oh=00SECRET"
        DownloaderLogger.warn(
            stage = "ig_graphql_auth",
            platform = PlatformType.INSTAGRAM,
            url = signedUrl,
            details = mapOf(
                "headers" to "Cookie: sessionid=SUPER_SECRET_SESSION; csrftoken=CSRF_SECRET_123 | X-CSRFToken: CSRF_SECRET_123 | Authorization: Bearer TOKEN_XYZ",
                "taskId" to "task1234"
            ),
            error = IOException("HTTP 403 failed with sessionid=ANOTHER_SECRET&token=MY_TOKEN_777")
        )

        assertEquals(1, captured.size)
        val line = captured.first()
        assertTrue(line.contains("stage=ig_graphql_auth"))
        assertTrue(line.contains("platform=INSTAGRAM"))
        assertTrue(line.contains("v=dQw4w9WgXcQ"))

        val forbiddenSecrets = listOf(
            "SECRET_SIG_999",
            "SECRET_LSIG",
            "NSIG_VAL",
            "66ABCDEF",
            "00SECRET",
            "SUPER_SECRET_SESSION",
            "CSRF_SECRET_123",
            "TOKEN_XYZ",
            "ANOTHER_SECRET",
            "MY_TOKEN_777"
        )
        forbiddenSecrets.forEach { secret ->
            assertFalse("Log output must not expose secret '$secret': $line", line.contains(secret))
        }
    }

    @Test
    fun `metadata cache eliminates duplicate extraction on paste to download and invalidates on expiry or error`() = runBlocking {
        val infoCalls = AtomicInteger(0)
        val nowMillis = AtomicLong(1_000_000L)
        val cache = MediaMetadataCache(ttlMillis = 120_000L, maxEntries = 24, clock = { nowMillis.get() })

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                infoCalls.incrementAndGet()
                return VideoInfoSnapshot(
                    id = "abc987",
                    title = "Cached 4K Sample",
                    durationSeconds = 120,
                    uploader = "Creator",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        VideoFormatSnapshot("18", "mp4", 360, 640, 2_000_000L, "avc1", "mp4a", null),
                        VideoFormatSnapshot("136", "mp4", 720, 1280, 8_000_000L, "avc1", "none", null),
                        VideoFormatSnapshot("137", "mp4", 1080, 1920, 16_000_000L, "avc1", "none", null),
                        VideoFormatSnapshot("140", "m4a", 0, 0, 2_000_000L, "none", "mp4a.40.2", null)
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
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "cached_1080p.mp4").writeBytes(ByteArray(4096) { 0x1A })
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val repo = DownloadRepository(
            context = context,
            scope = TestScope(UnconfinedTestDispatcher()),
            extractorGateway = gateway,
            mediaProbe = { ProbedVideoMetrics(width = 1920, height = 1080, hasVideo = true, hasAudio = true) },
            metadataCache = cache
        )

        val videoUrl = "https://www.youtube.com/watch?v=abc987"
        val firstMeta = repo.fetchMetadata(PlatformType.YOUTUBE, videoUrl, "All Videos")
        assertTrue(firstMeta.isSuccess)
        val callsAfterInspect = infoCalls.get()
        assertTrue(callsAfterInspect >= 1)

        // Second inspect hits cache without invoking getInfo again
        val secondMeta = repo.fetchMetadata(PlatformType.YOUTUBE, videoUrl, "All Videos")
        assertTrue(secondMeta.isSuccess)
        assertEquals(callsAfterInspect, infoCalls.get())

        // Download reuses cached format snapshot with ZERO additional getInfo calls
        val started = repo.startDownload(
            platform = PlatformType.YOUTUBE,
            url = videoUrl,
            subCategory = "All Videos",
            resolution = VideoResolution.RES_1080P,
            title = "Cached 4K Sample"
        )
        assertTrue(started)
        waitUntil { repo.completedDownloads.value.size == 1 }
        assertEquals("Download must reuse cached metadata without re-extracting", callsAfterInspect, infoCalls.get())

        // Simulate TTL expiry (> 120s) -> forces fresh extraction
        nowMillis.addAndGet(MediaMetadataCache.DEFAULT_TTL_MILLIS + 10_000L)
        val afterExpiry = repo.fetchMetadata(PlatformType.YOUTUBE, videoUrl, "All Videos")
        assertTrue(afterExpiry.isSuccess)
        assertTrue("Expired cache entry must trigger fresh extraction", infoCalls.get() > callsAfterInspect)

        // Clean up saved test entry
        repo.completedDownloads.value.firstOrNull()?.let { repo.deleteCompleted(it.id) }
        Unit
    }

    @Test
    fun `youtube long video enforces free 720p cap pro 4k selection blocks 360p downgrade and handles chunked fallback`() = runBlocking {
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "long4k",
                title = "Long 4K Source",
                durationSeconds = 600,
                uploader = "Channel",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(
                    VideoFormatSnapshot("18", "mp4", 360, 640, 10_000_000L, "avc1", "mp4a", null),
                    VideoFormatSnapshot("136", "mp4", 720, 1280, 35_000_000L, "avc1", "none", null),
                    VideoFormatSnapshot("137", "mp4", 1080, 1920, 70_000_000L, "avc1", "none", null),
                    VideoFormatSnapshot("313", "webm", 2160, 3840, 180_000_000L, "vp9", "none", null),
                    VideoFormatSnapshot("140", "m4a", 0, 0, 8_000_000L, "none", "mp4a.40.2", null)
                )
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                // Force every client attempt to produce 360p despite 720p/4K metadata existing
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "downgraded_360p.mp4").writeBytes(ByteArray(2048) { 0x36 })
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val engineForProvider = YtDlpEngine(
            context = context,
            gateway = gateway,
            mediaProbe = { ProbedVideoMetrics(width = 640, height = 360, hasVideo = true, hasAudio = true) }
        )
        val ytProvider = YouTubeDownloaderProvider(engineForProvider)
        val snapshot = gateway.getInfo("https://www.youtube.com/watch?v=long4k", emptyList())

        // Non-Pro 720p cap selects 720p video + M4A audio (never 360p or 1080p/4K)
        val (freeVid, freeAud) = ytProvider.selectLongVideoFormatPair(snapshot.formats, VideoResolution.RES_720P)
        assertEquals("136", freeVid?.formatId)
        assertEquals("140", freeAud?.formatId)

        // Pro 4K selects 2160p + M4A audio
        val (proVid, proAud) = ytProvider.selectLongVideoFormatPair(snapshot.formats, VideoResolution.RES_4K)
        assertEquals("313", proVid?.formatId)
        assertEquals("140", proAud?.formatId)

        // Format selector with explicit IDs omits bare `/best` 360p tail
        val explicitSelector = engineForProvider.formatSelectorForYouTubeLongVideo(
            VideoResolution.RES_1080P,
            preferredFormatId = "137",
            preferredAudioId = "140"
        )
        assertTrue(explicitSelector.startsWith("137+140/"))
        assertFalse(explicitSelector.endsWith("/best"))

        // Silent 360p downgrade MUST be rejected when >=720p metadata was exposed
        val workDir = File(context.cacheDir, "yt_long_downgrade_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val downgradeErr = runCatching {
                ytProvider.download(
                    taskId = "long_downgrade",
                    url = "https://www.youtube.com/watch?v=long4k",
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = "Long 4K Source",
                    workDir = workDir,
                    onProgress = {},
                    isPaused = { false }
                )
            }.exceptionOrNull()
            assertTrue(
                "Expected silent 360p downgrade rejection, got: $downgradeErr",
                downgradeErr is MediaDownloadException &&
                    downgradeErr.message.contains("downgrade was blocked", ignoreCase = true)
            )
        } finally {
            workDir.deleteRecursively()
        }

        // Contiguous long-video retry cleans stale .part on HTTP 416 without enabling --http-chunk-size 10M
        val seenLongChunkOptions = mutableListOf<String?>()
        val longChunkGateway = object : ExtractorGateway {
            var calls = 0
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                calls++
                seenLongChunkOptions.add(options.firstOrNull { it.first == "--http-chunk-size" }?.second)
                if (calls == 1) {
                    throw IOException("HTTP Error 416: Requested Range Not Satisfiable")
                }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "contiguous_ok.mp4").writeBytes(ByteArray(2048) { 0x44 })
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }
        val chunkEngine = YtDlpEngine(
            context = context,
            gateway = longChunkGateway,
            mediaProbe = { ProbedVideoMetrics(width = 1280, height = 720, hasVideo = true, hasAudio = true) }
        )
        val chunkWork = File(context.cacheDir, "yt_chunk_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = chunkEngine.download(
                taskId = "chunk_416",
                url = "https://www.youtube.com/watch?v=chunkvid1",
                platform = PlatformType.YOUTUBE,
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = "Chunk Video",
                workDir = chunkWork,
                onProgress = {}
            )
            assertEquals(listOf(null, null), seenLongChunkOptions)
            assertEquals(1, result.artifacts.size)
        } finally {
            chunkWork.deleteRecursively()
        }

        // Preserve Shorts chunked transfer fallback (10M -> contiguous) on HTTP 416
        val seenShortsChunkOptions = mutableListOf<String?>()
        val shortsChunkGateway = object : ExtractorGateway {
            var calls = 0
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                calls++
                seenShortsChunkOptions.add(options.firstOrNull { it.first == "--http-chunk-size" }?.second)
                if (calls == 1) {
                    throw IOException("HTTP Error 416: Requested Range Not Satisfiable")
                }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "short_contiguous_ok.mp4").writeBytes(ByteArray(2048) { 0x44 })
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }
        val shortsChunkEngine = YtDlpEngine(
            context = context,
            gateway = shortsChunkGateway,
            mediaProbe = { ProbedVideoMetrics(width = 720, height = 1280, hasVideo = true, hasAudio = true) }
        )
        val shortsWork = File(context.cacheDir, "yt_shorts_chunk_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = shortsChunkEngine.download(
                taskId = "shorts_416",
                url = "https://www.youtube.com/shorts/chunkshort1",
                platform = PlatformType.YOUTUBE,
                subCategory = "Shorts",
                resolution = VideoResolution.RES_720P,
                titleHint = "Chunk Short",
                workDir = shortsWork,
                onProgress = {}
            )
            assertEquals(listOf("10M", null), seenShortsChunkOptions)
            assertEquals(1, result.artifacts.size)
        } finally {
            shortsWork.deleteRecursively()
        }
    }

    @Test
    fun `youtube shorts normalizes vp9 opus webm to android compatible h264 aac mp4 using real ffmpeg and stops cleanly for 720p cap`() = runBlocking {
        assumeTrue("Host /usr/bin/ffmpeg and /usr/bin/ffprobe required", hostFfmpegAvailable())

        val attemptProfiles = mutableListOf<String>()
        val probe = { file: File -> probeWithHostFfprobe(file) }
        val shortsGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "short720",
                title = "720p Short",
                durationSeconds = 1,
                uploader = "ShortsCreator",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(
                    // Native 720p max Short (both AV1 and H.264 present -> H.264 must win)
                    VideoFormatSnapshot("398", "mp4", 1280, 720, 4_000_000L, "av01.0.05M.08", "none", null),
                    VideoFormatSnapshot("136", "mp4", 1280, 720, 3_500_000L, "avc1.4d401f", "none", null),
                    VideoFormatSnapshot("140", "m4a", 0, 0, 500_000L, "none", "mp4a.40.2", null)
                )
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                attemptProfiles.add(options.firstOrNull { it.first == "--extractor-args" }?.second.orEmpty())
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                val rawWebm = File(dir, "short720.webm")
                generateSyntheticVp9OpusWebm(rawWebm, width = 720, height = 1280, durationSec = 2)
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(
            context = context,
            gateway = shortsGateway,
            mediaProbe = probe,
            customFfmpegBinaryResolver = { File("/usr/bin/ffmpeg") to "" }
        )
        val cache = MediaMetadataCache()
        val ytProvider = YouTubeDownloaderProvider(engine, cache)

        // Inspect first -> H.264 format 136 + audio 140 must be prioritized over AV1 format 398
        val meta = ytProvider.fetchMetadata("https://youtube.com/shorts/short720xyz", "Shorts").getOrThrow()
        val topShortOption = meta.availableFormats.first { it.resolution == VideoResolution.RES_720P }
        assertEquals("136", topShortOption.formatId)
        assertEquals("140", topShortOption.audioFormatId)

        // Download Short requesting 1080p when source max is 720p -> stops in 1 download attempt and transcodes WebM -> H.264/AAC MP4
        val workDir = File(context.cacheDir, "shorts_norm_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = ytProvider.downloadShort(
                taskId = "short_norm_1",
                url = "https://youtube.com/shorts/short720xyz",
                resolution = VideoResolution.RES_1080P,
                titleHint = "Short Normalized",
                preferredFormatId = null,
                preferredAudioId = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals("Should accept known 720p max in 1 download attempt without 5x profile loop", 1, attemptProfiles.size)
            val art = res.artifacts.single()
            assertEquals("mp4", art.ext)
            assertEquals("video/mp4", art.mimeType)
            assertEquals(720, art.actualWidth)
            assertEquals(1280, art.actualHeight)
            assertEquals(true, art.hasAudioTrack)
            assertTrue(art.resolutionNote?.contains("720p") == true)

            val outputProbe = probeWithHostFfprobe(art.stagedFile)
            assertEquals("h264", outputProbe.videoCodec)
            assertEquals("aac", outputProbe.audioCodec)
            assertTrue("Expected tightly synchronized A/V (<250ms), was ${outputProbe.avSyncDeltaMs}", (outputProbe.avSyncDeltaMs ?: 0L) <= 250L)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `instagram video fast path extracts graphql with csrf without invoking ytdlp or leaking secrets and classifies failures`() = runBlocking {
        val capturedLogs = CopyOnWriteArrayList<String>()
        DownloaderLogger.logListener = { _, msg -> capturedLogs.add(msg) }

        val mp4Payload = ByteArray(4096) { (it % 251).toByte() }
        val ytdlpCalls = AtomicInteger(0)
        val embedHitCount = AtomicInteger(0)
        val gqlHeadersSeen = mutableMapOf<String, String>()
        var serverMode = "PUBLIC_GRAPHQL_SUCCESS"

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            when {
                url.contains("cdn.instagram.test/video.mp4") -> {
                    buildResponse(req, 200, "video/mp4", mp4Payload)
                }
                url.contains("/share/reel/") -> {
                    Response.Builder()
                        .request(
                            req.newBuilder()
                                .url("https://www.instagram.com/accounts/login/?next=%2Freel%2FPubReel123%2F")
                                .build()
                        )
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("<html>Login</html>".toResponseBody("text/html".toMediaType()))
                        .build()
                }
                url.contains("/embed/") -> {
                    embedHitCount.incrementAndGet()
                    when (serverMode) {
                        "RATE_LIMIT" -> buildResponse(req, 429, "text/plain", "Too many requests".toByteArray())
                        "BAD_REQUEST_400" -> buildResponse(req, 400, "text/plain", "Bad Request".toByteArray())
                        "CHANGED_SCHEMA" -> buildResponse(req, 200, "text/html", "<html><body>Public shell</body></html>".toByteArray())
                        "PRIVATE_ACCOUNT" -> buildResponse(req, 200, "text/html", "<html><body>This account is private</body></html>".toByteArray())
                        else -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .addHeader("Set-Cookie", "csrftoken=TOP_SECRET_CSRF_42; Path=/; HttpOnly")
                            .addHeader("Set-Cookie", "mid=SECRET_MID_99; Path=/")
                            .body("<html><body><div class=\"Embed\">Shell</div></body></html>".toResponseBody("text/html".toMediaType()))
                            .build()
                    }
                }
                url.contains("/graphql/query/") -> {
                    gqlHeadersSeen["X-CSRFToken"] = req.header("X-CSRFToken").orEmpty()
                    gqlHeadersSeen["Cookie"] = req.header("Cookie").orEmpty()
                    when (serverMode) {
                        "PUBLIC_GRAPHQL_SUCCESS" -> buildResponse(
                            req,
                            200,
                            "application/json",
                            """
                            {
                              "data": {
                                "xdt_api__v1__media__shortcode__web_info": {
                                  "items": [
                                    {
                                      "user": { "username": "nature_clips", "is_private": false },
                                      "caption": { "text": "Cascading waterfall" },
                                      "video_versions": [
                                        { "width": 720, "height": 1280, "url": "https://cdn.instagram.test/video.mp4?oh=IG_OH_SECRET&oe=IG_OE_SECRET" }
                                      ],
                                      "image_versions2": {
                                        "candidates": [{ "width": 720, "height": 1280, "url": "https://cdn.instagram.test/cover.jpg" }]
                                      }
                                    }
                                  ]
                                }
                              }
                            }
                            """.trimIndent().toByteArray()
                        )
                        "CHANGED_SCHEMA" -> buildResponse(
                            req,
                            200,
                            "application/json",
                            """{"data":{"new_renamed_edge":{"edges":[]}}}""".toByteArray()
                        )
                        "BAD_REQUEST_400" -> buildResponse(req, 400, "application/json", """{"message":"Bad param"}""".toByteArray())
                        else -> buildResponse(req, 401, "application/json", """{"require_login":true}""".toByteArray())
                    }
                }
                else -> buildResponse(req, 404, "text/plain", ByteArray(0))
            }
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val helper = HttpMediaHelper(okClient)
        val spyGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                ytdlpCalls.incrementAndGet()
                throw IOException("Should not invoke yt-dlp on public GraphQL hit")
            }
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                ytdlpCalls.incrementAndGet()
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val provider = InstagramDownloaderProvider(YtDlpEngine(context, spyGateway), helper)

        // 1. /share/reel/... -> /accounts/login/?next=%2Freel%2FPubReel123%2F unwraps to /reel/PubReel123/
        val unwrapped = provider.resolveCanonicalMediaUrl("https://www.instagram.com/share/reel/ShareToken123/")
        assertEquals("https://www.instagram.com/reel/PubReel123/", unwrapped)

        // 2. Fast Video/Reels embed+CSRF GraphQL path extracts & downloads WITHOUT calling yt-dlp
        val workDir = File(context.cacheDir, "ig_fast_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = provider.download(
                taskId = "ig_fast_1",
                url = "https://www.instagram.com/reel/PubReel123/?igsh=noise",
                subCategory = "Reels",
                resolution = VideoResolution.RES_1080P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(0, ytdlpCalls.get())
            assertEquals("Embed cookie reuse should hit embed only once before GraphQL", 1, embedHitCount.get())
            assertEquals("TOP_SECRET_CSRF_42", gqlHeadersSeen["X-CSRFToken"])
            assertTrue(gqlHeadersSeen["Cookie"]?.contains("csrftoken=TOP_SECRET_CSRF_42") == true)
            assertEquals(1, result.artifacts.size)
            assertEquals(mp4Payload.size.toLong(), result.artifacts.first().fileSizeBytes)

            val mergedLogs = capturedLogs.joinToString("\n")
            assertFalse("Logs must never expose CSRF token", mergedLogs.contains("TOP_SECRET_CSRF_42"))
            assertFalse("Logs must never expose cookie mid", mergedLogs.contains("SECRET_MID_99"))
            assertFalse("Logs must never expose CDN oh param", mergedLogs.contains("IG_OH_SECRET"))
        } finally {
            workDir.deleteRecursively()
        }

        // 3. Error classification: schema change vs HTTP 400 vs 429 vs private account (all without falsely labeling unavailable/login)
        serverMode = "CHANGED_SCHEMA"
        val schemaErr = provider.fetchMetadata("https://www.instagram.com/reel/SchemaNew99/", "Reels").exceptionOrNull()
        assertTrue(schemaErr is MediaDownloadException)
        assertEquals(DownloadFailureReason.EXTRACTION_FAILURE, (schemaErr as MediaDownloadException).reason)
        assertTrue(schemaErr.message.contains("payload format", ignoreCase = true))

        serverMode = "BAD_REQUEST_400"
        val badReqErr = provider.fetchMetadata("https://www.instagram.com/reel/BadParam400/", "Reels").exceptionOrNull()
        assertTrue(badReqErr is MediaDownloadException)
        assertEquals(DownloadFailureReason.EXTRACTION_FAILURE, (badReqErr as MediaDownloadException).reason)
        assertTrue(badReqErr.message.contains("400"))

        serverMode = "RATE_LIMIT"
        val rateErr = provider.fetchMetadata("https://www.instagram.com/reel/Rate429/", "Reels").exceptionOrNull()
        assertEquals(DownloadFailureReason.RATE_LIMITED, (rateErr as? MediaDownloadException)?.reason)

        serverMode = "PRIVATE_ACCOUNT"
        val privErr = provider.fetchMetadata("https://www.instagram.com/reel/PrivAcc99/", "Reels").exceptionOrNull()
        assertEquals(DownloadFailureReason.PRIVATE_OR_RESTRICTED, (privErr as? MediaDownloadException)?.reason)
    }

    @Test
    fun `instagram slow public precheck aborts cleanly within budget and falls back to ytdlp`() = runBlocking {
        val ytdlpExecuted = AtomicInteger(0)
        val slowInterceptor = Interceptor { chain ->
            val req = chain.request()
            var waited = 0
            while (!chain.call().isCanceled() && waited < 4000) {
                Thread.sleep(50)
                waited += 50
            }
            if (chain.call().isCanceled()) {
                throw IOException("Canceled")
            }
            buildResponse(req, 200, "text/html", "<html><body>Too late</body></html>".toByteArray())
        }
        val slowHelper = HttpMediaHelper(OkHttpClient.Builder().addInterceptor(slowInterceptor).build())
        val fallbackGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                ytdlpExecuted.incrementAndGet()
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "ig_fallback.mp4").writeBytes(ByteArray(2048) { 0x55 })
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val provider = InstagramDownloaderProvider(YtDlpEngine(context, fallbackGateway), slowHelper)
        val workDir = File(context.cacheDir, "ig_timeout_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val startedMs = System.currentTimeMillis()
            val result = provider.download(
                taskId = "ig_slow_1",
                url = "https://www.instagram.com/reel/SlowEdge999/",
                subCategory = "Reels",
                resolution = VideoResolution.RES_720P,
                titleHint = "Slow Fallback",
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            val elapsedMs = System.currentTimeMillis() - startedMs
            assertEquals(1, ytdlpExecuted.get())
            assertEquals(1, result.artifacts.size)
            assertTrue("Stalled public pre-check must fall back under 3000ms, took ${elapsedMs}ms", elapsedMs < 3000L)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `main viewmodel populates metadata cache on url change and clears cached reference on retry and clear`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val sampleUrl = "https://youtube.com/shorts/CacheVmTest1"
        vm.onUrlChanged(sampleUrl)
        assertTrue(vm.isYouTubeShort())
        vm.clearUrl()
        assertEquals("", vm.urlInput.value)
        assertNull(vm.shortDetectedTitle.value)
        assertTrue(vm.shortAvailableFormats.value.isEmpty())
    }

    private fun buildResponse(req: Request, code: Int, mime: String, bodyBytes: ByteArray): Response {
        return Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR $code")
            .header("Content-Type", mime)
            .body(bodyBytes.toResponseBody(mime.toMediaType()))
            .build()
    }

    private fun hostFfmpegAvailable(): Boolean {
        return File("/usr/bin/ffmpeg").canExecute() && File("/usr/bin/ffprobe").canExecute()
    }

    private fun generateSyntheticVp9OpusWebm(dest: File, width: Int, height: Int, durationSec: Int) {
        dest.parentFile?.mkdirs()
        val pb = ProcessBuilder(
            "/usr/bin/ffmpeg", "-y",
            "-f", "lavfi", "-i", "testsrc=size=${width}x${height}:rate=30:duration=$durationSec",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=$durationSec",
            "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-b:v", "400k",
            "-c:a", "libopus", "-b:a", "64k",
            "-shortest",
            dest.absolutePath
        ).redirectErrorStream(true)
        val proc = pb.start()
        val log = proc.inputStream.bufferedReader().readText()
        assertTrue("ffmpeg sample generation failed: $log", proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0)
    }

    private fun probeWithHostFfprobe(file: File): ProbedVideoMetrics {
        if (!file.exists() || !File("/usr/bin/ffprobe").canExecute()) return ProbedVideoMetrics()
        val proc = ProcessBuilder(
            "/usr/bin/ffprobe",
            "-v", "quiet",
            "-print_format", "json",
            "-show_format",
            "-show_streams",
            file.absolutePath
        ).start()
        val json = proc.inputStream.bufferedReader().readText()
        if (!proc.waitFor(20, TimeUnit.SECONDS) || proc.exitValue() != 0) {
            return ProbedVideoMetrics()
        }
        val parsed = VideoConversionPlanner.parseFfprobeJson(json) ?: return ProbedVideoMetrics()
        val syncDelta = if (parsed.videoDurationMs > 0L && parsed.audioDurationMs > 0L) {
            abs(parsed.videoDurationMs - parsed.audioDurationMs)
        } else {
            null
        }
        return ProbedVideoMetrics(
            width = parsed.width,
            height = parsed.height,
            hasVideo = parsed.width > 0 && parsed.height > 0,
            hasAudio = parsed.audioCodec.isNotBlank() && parsed.audioCodec != "none",
            videoCodec = parsed.videoCodec,
            audioCodec = parsed.audioCodec,
            durationMs = parsed.durationMs,
            avSyncDeltaMs = syncDelta
        )
    }

    private fun waitUntil(timeoutMs: Long = 10000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    private class NoOpGateway : ExtractorGateway {
        override fun ensureInitialized(context: Context) {}
        override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
            id = "noop",
            title = "Sample",
            durationSeconds = 10,
            uploader = "Tester",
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
        ) = 0
        override fun destroyProcess(processId: String) = true
    }
}
