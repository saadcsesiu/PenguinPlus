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
import com.example.downloader.YtDlpEngine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.util.MediaStoreSaver
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
    fun `downloader logger emits structured stage telemetry while redacting cookies tokens and signed params`() {
        val captured = CopyOnWriteArrayList<String>()
        DownloaderLogger.logListener = { level, msg -> captured.add("$level:$msg") }

        val signedUrl = "https://cdn.example.com/photo?img_index=2&itag=137&sig=SECRET_SIG_999&lsig=SECRET_LSIG&n=NSIG_VAL&oe=66ABCDEF&oh=00SECRET"
        DownloaderLogger.warn(
            stage = "ig_photo_embed",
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
        assertTrue(line.contains("stage=ig_photo_embed"))
        assertTrue(line.contains("platform=INSTAGRAM"))
        assertTrue(line.contains("img_index=2"))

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

        val videoUrl = "https://www.facebook.com/watch/?v=987654321"
        val firstMeta = repo.fetchMetadata(PlatformType.FACEBOOK, videoUrl, "Watch Videos")
        assertTrue(firstMeta.isSuccess)
        val callsAfterInspect = infoCalls.get()
        assertTrue(callsAfterInspect >= 1)

        // Second inspect hits cache without invoking getInfo again
        val secondMeta = repo.fetchMetadata(PlatformType.FACEBOOK, videoUrl, "Watch Videos")
        assertTrue(secondMeta.isSuccess)
        assertEquals(callsAfterInspect, infoCalls.get())

        // Download reuses cached format snapshot with ZERO additional getInfo calls
        val started = repo.startDownload(
            platform = PlatformType.FACEBOOK,
            url = videoUrl,
            subCategory = "Watch Videos",
            resolution = VideoResolution.RES_1080P,
            title = "Cached 4K Sample"
        )
        assertTrue(started)
        waitUntil { repo.completedDownloads.value.size == 1 }
        assertEquals("Download must reuse cached metadata without re-extracting", callsAfterInspect, infoCalls.get())

        // Simulate TTL expiry (> 120s) -> forces fresh extraction
        nowMillis.addAndGet(MediaMetadataCache.DEFAULT_TTL_MILLIS + 10_000L)
        val afterExpiry = repo.fetchMetadata(PlatformType.FACEBOOK, videoUrl, "Watch Videos")
        assertTrue(afterExpiry.isSuccess)
        assertTrue("Expired cache entry must trigger fresh extraction", infoCalls.get() > callsAfterInspect)

        // Clean up saved test entry
        repo.completedDownloads.value.firstOrNull()?.let { repo.deleteCompleted(it.id) }
        Unit
    }

    @Test
    fun `instagram photo fast path downloads carousel photos unwraps share links and classifies 429 and private errors`() = runBlocking {
        val capturedLogs = CopyOnWriteArrayList<String>()
        DownloaderLogger.logListener = { _, msg -> capturedLogs.add(msg) }

        val jpeg1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(512) { 0x11 }
        val jpeg2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(512) { 0x22 }
        val ytdlpCalls = AtomicInteger(0)
        var serverMode = "PUBLIC_PHOTO_CAROUSEL"

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            when {
                url.contains("cdn.instagram.test/photo1.jpg") ->
                    buildResponse(req, 200, "image/jpeg", jpeg1)
                url.contains("cdn.instagram.test/photo2.jpg") ->
                    buildResponse(req, 200, "image/jpeg", jpeg2)
                url.contains("/share/p/") -> {
                    Response.Builder()
                        .request(
                            req.newBuilder()
                                .url("https://www.instagram.com/accounts/login/?next=%2Fp%2FPubPhoto123%2F")
                                .build()
                        )
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("<html>Login</html>".toResponseBody("text/html".toMediaType()))
                        .build()
                }
                url.contains("/embed/") -> {
                    when (serverMode) {
                        "RATE_LIMIT" -> buildResponse(req, 429, "text/plain", "Too many requests".toByteArray())
                        "PRIVATE_ACCOUNT" -> buildResponse(req, 200, "text/html", "<html><body>This account is private</body></html>".toByteArray())
                        else -> {
                            val carouselJson = """
                                {
                                  "gql_data": {
                                    "shortcode_media": {
                                      "__typename": "GraphSidecar",
                                      "owner": {"username": "nature_photos"},
                                      "edge_sidecar_to_children": {
                                        "edges": [
                                          {"node": {"is_video": false, "display_url": "https://cdn.instagram.test/photo1.jpg?oh=IG_OH_SECRET&oe=IG_OE_SECRET"}},
                                          {"node": {"is_video": false, "display_url": "https://cdn.instagram.test/photo2.jpg"}}
                                        ]
                                      }
                                    }
                                  }
                                }
                            """.trimIndent()
                            buildResponse(
                                req,
                                200,
                                "text/html",
                                "<html>{\"contextJSON\":${JSONObject.quote(carouselJson)}}</html>".toByteArray()
                            )
                        }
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
                throw IOException("Should not invoke yt-dlp on photo download")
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

        // 1. /share/p/... -> /accounts/login/?next=%2Fp%2FPubPhoto123%2F unwraps to /p/PubPhoto123/
        val unwrapped = provider.resolveCanonicalMediaUrl("https://www.instagram.com/share/p/ShareToken123/")
        assertEquals("https://www.instagram.com/p/PubPhoto123/", unwrapped)

        // 2. Carousel photo download works without calling yt-dlp and redacts secrets in logs
        val workDir = File(context.cacheDir, "ig_photo_fast_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = provider.download(
                taskId = "ig_photo_1",
                url = "https://www.instagram.com/p/PubPhoto123/?igsh=noise",
                subCategory = "Instagram Photo Downloader",
                resolution = VideoResolution.RES_1080P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(0, ytdlpCalls.get())
            assertEquals(2, result.artifacts.size)
            assertEquals("jpg", result.artifacts[0].ext)
            assertEquals(jpeg1.size.toLong(), result.artifacts[0].fileSizeBytes)
            assertEquals(jpeg2.size.toLong(), result.artifacts[1].fileSizeBytes)

            val mergedLogs = capturedLogs.joinToString("\n")
            assertFalse("Logs must never expose CDN oh param", mergedLogs.contains("IG_OH_SECRET"))
        } finally {
            workDir.deleteRecursively()
        }

        // 3. Error classification: HTTP 429 vs private account
        serverMode = "RATE_LIMIT"
        val rateErr = provider.fetchMetadata("https://www.instagram.com/p/Rate429/", "Instagram Photo Downloader").exceptionOrNull()
        assertEquals(DownloadFailureReason.RATE_LIMITED, (rateErr as? MediaDownloadException)?.reason)

        serverMode = "PRIVATE_ACCOUNT"
        val privErr = provider.fetchMetadata("https://www.instagram.com/p/PrivAcc99/", "Instagram Photo Downloader").exceptionOrNull()
        assertEquals(DownloadFailureReason.PRIVATE_OR_RESTRICTED, (privErr as? MediaDownloadException)?.reason)
    }

    @Test
    fun `main viewmodel updates url input on supported link and resets cleanly on clear`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val sampleUrl = "https://www.instagram.com/p/CacheVmTest1/"
        vm.onUrlChanged(sampleUrl)
        assertEquals(sampleUrl, vm.urlInput.value)
        assertEquals(PlatformType.INSTAGRAM, vm.selectedPlatform.value)
        vm.clearUrl()
        assertEquals("", vm.urlInput.value)
        assertFalse(vm.isParsingUrl.value)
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
