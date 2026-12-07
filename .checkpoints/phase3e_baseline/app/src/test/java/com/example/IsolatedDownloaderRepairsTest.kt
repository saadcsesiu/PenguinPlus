package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.converter.VideoConversionPlanner
import com.example.converter.VideoToMp4Engine
import com.example.downloader.DownloadFailureReason
import com.example.downloader.ExtractorGateway
import com.example.downloader.HttpMediaHelper
import com.example.downloader.InstagramDownloaderProvider
import com.example.downloader.InstagramPublicParser
import com.example.downloader.MediaDownloadException
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YouTubeDownloaderProvider
import com.example.downloader.YtDlpEngine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IsolatedDownloaderRepairsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun hostFfmpegAvailable(): Boolean {
        val ffmpeg = File("/usr/bin/ffmpeg")
        val ffprobe = File("/usr/bin/ffprobe")
        return ffmpeg.exists() && ffmpeg.canExecute() && ffprobe.exists() && ffprobe.canExecute()
    }

    private fun hostFfmpegResolver(): () -> Pair<File, String>? = {
        File("/usr/bin/ffmpeg") to ""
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

    private fun generateSampleVideo(
        file: File,
        width: Int,
        height: Int,
        includeAudio: Boolean = true,
        videoCodec: String = "libx264",
        durationSec: Int = 1
    ): File {
        file.parentFile?.mkdirs()
        val args = mutableListOf(
            "/usr/bin/ffmpeg", "-y",
            "-f", "lavfi", "-i", "testsrc=size=${width}x${height}:rate=30:duration=$durationSec"
        )
        if (includeAudio) {
            args += listOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=$durationSec")
        }
        args += listOf("-c:v", videoCodec)
        if (videoCodec == "libx264") {
            args += listOf("-preset", "ultrafast", "-pix_fmt", "yuv420p")
        }
        if (includeAudio) {
            args += listOf("-c:a", "aac", "-b:a", "128k", "-shortest")
        } else {
            args += listOf("-an")
        }
        if (file.extension.equals("mp4", ignoreCase = true)) {
            args += listOf("-movflags", "+faststart")
        }
        args += file.absolutePath
        val proc = ProcessBuilder(args).redirectErrorStream(true).start()
        val log = proc.inputStream.bufferedReader().readText()
        assertTrue("Host ffmpeg timed out: $log", proc.waitFor(60, TimeUnit.SECONDS))
        assertEquals("Host ffmpeg failed for ${file.name}: $log", 0, proc.exitValue())
        return file
    }

    private fun buildClient(handler: (Request) -> Response): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
    }

    private fun textResponse(request: Request, code: Int, mime: String, body: String, finalUrl: String? = null): Response {
        val builder = Response.Builder()
            .request(if (finalUrl != null) request.newBuilder().url(finalUrl).build() else request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .header("Content-Type", mime)
            .body(body.toResponseBody(mime.toMediaType()))
        return builder.build()
    }

    private fun binaryResponse(request: Request, code: Int, mime: String, bytes: ByteArray): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .header("Content-Type", mime)
            .header("Content-Length", bytes.size.toString())
            .header("Accept-Ranges", "bytes")
            .body(bytes.toResponseBody(mime.toMediaType()))
            .build()
    }

    private fun validMp4StubBytes(size: Int = 512): ByteArray {
        return ByteArray(size).also {
            it[3] = 24
            it[4] = 'f'.code.toByte()
            it[5] = 't'.code.toByte()
            it[6] = 'y'.code.toByte()
            it[7] = 'p'.code.toByte()
        }
    }

    private fun extractOptionValue(options: List<Pair<String, String?>>, key: String): String? {
        return options.firstOrNull { it.first == key }?.second
    }

    // =========================================================================
    // ISSUE 1 — YOUTUBE LONG VIDEOS (NON-SHORTS) QUALITY & MERGE
    // =========================================================================

    @Test
    fun `youtube long video non-Pro enforces 720p max and upgrades past 360p fallback client`() = runBlocking {
        val videoFormats = listOf(
            VideoFormatSnapshot("18", "mp4", 360, 640, 4_000_000L, "avc1", "mp4a", null),
            VideoFormatSnapshot("136", "mp4", 720, 1280, 14_000_000L, "avc1", "none", null),
            VideoFormatSnapshot("248", "webm", 1080, 1920, 32_000_000L, "vp9", "none", null),
            VideoFormatSnapshot("313", "webm", 2160, 3840, 95_000_000L, "vp9", "none", null),
            VideoFormatSnapshot("140", "m4a", 0, 0, 2_500_000L, "none", "mp4a", null)
        )
        val seenFormatArgs = mutableListOf<String>()
        val probeMap = mutableMapOf<String, ProbedVideoMetrics>()

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}

            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                val client = extractOptionValue(options, "--extractor-args").orEmpty()
                return if (client.contains("android,web")) {
                    // Simulate PO-tokenless android,web exposing only 360p itag 18
                    VideoInfoSnapshot("vidLong1", "Long Tutorial", 600, "TechCh", null, "mp4", null, listOf(videoFormats[0]))
                } else {
                    VideoInfoSnapshot("vidLong1", "Long Tutorial", 600, "TechCh", null, "mp4", null, videoFormats)
                }
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val fArg = extractOptionValue(options, "-f").orEmpty()
                seenFormatArgs.add(fArg)
                val outTemplate = extractOptionValue(options, "-o")!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                val outFile = File(dir, "long_video.mp4").apply { writeBytes(validMp4StubBytes()) }
                val dims = when {
                    fArg.startsWith("136+") -> 1280 to 720
                    fArg.startsWith("248+") -> 1920 to 1080
                    fArg.startsWith("313+") -> 3840 to 2160
                    else -> 640 to 360
                }
                probeMap[outFile.absolutePath] = ProbedVideoMetrics(
                    width = dims.first,
                    height = dims.second,
                    hasVideo = true,
                    hasAudio = true,
                    videoCodec = "h264",
                    audioCodec = "aac",
                    durationMs = 600_000L,
                    avSyncDeltaMs = 0L
                )
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(context, gateway, mediaProbe = { file -> probeMap[file.absolutePath] ?: ProbedVideoMetrics() })
        val provider = YouTubeDownloaderProvider(engine)
        val workDir = File(context.cacheDir, "test_yt_long_nonpro_${System.currentTimeMillis()}").apply { mkdirs() }

        try {
            val result = provider.download(
                taskId = "yt-long-nonpro",
                url = "https://www.youtube.com/watch?v=LongVid1234",
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P, // Non-Pro ceiling
                titleHint = "Long Tutorial",
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )

            assertEquals(1, result.artifacts.size)
            val artifact = result.artifacts.first()
            assertEquals(1280, artifact.actualWidth)
            assertEquals(720, artifact.actualHeight)
            assertEquals(true, artifact.hasAudioTrack)
            assertTrue("Expected 720p format 136+140, got $seenFormatArgs", seenFormatArgs.any { it.startsWith("136+140") })
            assertFalse("Non-Pro must NOT pick 1080p/4K streams", seenFormatArgs.any { it.startsWith("248+") || it.startsWith("313+") })
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `youtube long video Pro selects 1080p 1440p 4K and merges VP9 MKV into synced MP4 via real FFmpeg`() = runBlocking {
        assumeTrue("Host /usr/bin/ffmpeg and /usr/bin/ffprobe required", hostFfmpegAvailable())

        val sourceFormats = listOf(
            VideoFormatSnapshot("18", "mp4", 360, 640, 4_000_000L, "avc1", "mp4a", null),
            VideoFormatSnapshot("137", "mp4", 1080, 1920, 22_000_000L, "avc1", "none", null),
            VideoFormatSnapshot("271", "webm", 1440, 2560, 55_000_000L, "vp9", "none", null),
            VideoFormatSnapshot("313", "webm", 2160, 3840, 110_000_000L, "vp9", "none", null),
            VideoFormatSnapshot("402", "mp4", 4320, 7680, 240_000_000L, "av01", "none", null),
            VideoFormatSnapshot("251", "webm", 0, 0, 3_000_000L, "none", "opus", null),
            VideoFormatSnapshot("140", "m4a", 0, 0, 3_200_000L, "none", "mp4a", null)
        )

        val engine = YtDlpEngine(
            context = context,
            gateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                    val client = extractOptionValue(options, "--extractor-args").orEmpty()
                    // Verify metadata probing escapes 360p android,web trap
                    val fmts = if (client.contains("android,web")) listOf(sourceFormats[0]) else sourceFormats
                    return VideoInfoSnapshot("vidPro", "Pro Master Video", 120, "4KStudio", null, "mp4", null, fmts)
                }

                override fun executeDownload(
                    url: String,
                    processId: String,
                    options: List<Pair<String, String?>>,
                    onProgress: (Float, Long, String) -> Unit
                ): Int {
                    val fArg = extractOptionValue(options, "-f").orEmpty()
                    val outTemplate = extractOptionValue(options, "-o")!!
                    val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                    if (fArg.startsWith("271+")) {
                        // Simulate yt-dlp merging VP9 1440p + audio into MKV before YtDlpEngine remuxes to MP4
                        generateSampleVideo(File(dir, "long_1440p.mkv"), 2560, 1440, includeAudio = true, durationSec = 1)
                    } else {
                        val (w, h) = when {
                            fArg.startsWith("402+") -> 7680 to 4320
                            fArg.startsWith("313+") -> 3840 to 2160
                            fArg.startsWith("137+") -> 1920 to 1080
                            else -> 640 to 360
                        }
                        generateSampleVideo(File(dir, "long_pro.mp4"), w, h, includeAudio = true, durationSec = 1)
                    }
                    return 0
                }

                override fun destroyProcess(processId: String) = true
            },
            mediaProbe = ::probeWithHostFfprobe,
            customFfmpegBinaryResolver = hostFfmpegResolver()
        )
        val provider = YouTubeDownloaderProvider(engine)

        // 1. Verify format selector & pair selection across 1080p, 1440p (capped to <=1440), 4K, >4K (8K)
        val meta = provider.fetchMetadata("https://www.youtube.com/watch?v=Pro4K8KVid", "All Videos").getOrThrow()
        assertTrue(meta.availableFormats.any { it.resolution == VideoResolution.RES_4K })

        val pro1080Pair = provider.selectLongVideoFormatPair(sourceFormats, VideoResolution.RES_1080P)
        assertEquals("137", pro1080Pair.first?.formatId)
        assertEquals("140", pro1080Pair.second?.formatId)

        val no8kFormats = sourceFormats.filter { it.height <= 2160 }
        val pro4kPair = provider.selectLongVideoFormatPair(no8kFormats, VideoResolution.RES_4K)
        assertEquals("313", pro4kPair.first?.formatId) // Picks 4K VP9 over 1080p MP4!
        assertEquals("140", pro4kPair.second?.formatId)

        val pro1440Only = sourceFormats.filter { it.height <= 1440 }
        val qhdPair = provider.selectLongVideoFormatPair(pro1440Only, VideoResolution.RES_4K)
        assertEquals("271", qhdPair.first?.formatId)

        // Pro selects >4K when exposed (8K 4320p)
        val pro8kPair = provider.selectLongVideoFormatPair(sourceFormats, VideoResolution.RES_4K)
        assertEquals("402", pro8kPair.first?.formatId)

        // Verify selector does NOT block VP9/AV1 with [ext=mp4] or cap RES_4K at height<=2160
        val selector4k = engine.formatSelectorForYouTubeLongVideo(VideoResolution.RES_4K)
        assertFalse(selector4k.contains("[height<=2160]"))
        assertTrue(selector4k.startsWith("bestvideo+bestaudio"))

        // 2. Real FFmpeg MKV -> synced MP4 check on 1440p download
        val workDir = File(context.cacheDir, "test_yt_long_pro_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val engineWithOnly1440 = YouTubeDownloaderProvider(
                YtDlpEngine(
                    context = context,
                    gateway = object : ExtractorGateway {
                        override fun ensureInitialized(context: Context) {}
                        override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                            VideoInfoSnapshot("vidQhd", "1440p Video", 60, "Ch", null, "webm", null, pro1440Only)
                        override fun executeDownload(
                            url: String,
                            processId: String,
                            options: List<Pair<String, String?>>,
                            onProgress: (Float, Long, String) -> Unit
                        ): Int {
                            val dir = File(extractOptionValue(options, "-o")!!).parentFile!!.apply { mkdirs() }
                            generateSampleVideo(File(dir, "qhd_output.mkv"), 2560, 1440, includeAudio = true, durationSec = 1)
                            return 0
                        }
                        override fun destroyProcess(processId: String) = true
                    },
                    mediaProbe = ::probeWithHostFfprobe,
                    customFfmpegBinaryResolver = hostFfmpegResolver()
                )
            )
            val qhdRes = engineWithOnly1440.download(
                taskId = "yt-pro-1440",
                url = "https://www.youtube.com/watch?v=QhdOnly1440",
                subCategory = "All Videos",
                resolution = VideoResolution.RES_4K,
                titleHint = "1440p Master",
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            val artifact = qhdRes.artifacts.single()
            assertEquals("mp4", artifact.ext)
            assertEquals(2560, artifact.actualWidth)
            assertEquals(1440, artifact.actualHeight)
            assertEquals(true, artifact.hasAudioTrack)
            assertTrue("Expected honest 1440p QHD note, got ${artifact.resolutionNote}", artifact.resolutionNote.orEmpty().contains("1440p"))

            val verified = probeWithHostFfprobe(artifact.stagedFile)
            assertTrue(verified.hasVideo && verified.hasAudio == true)
            assertTrue("Expected tight A/V sync, got ${verified.avSyncDeltaMs}ms", (verified.avSyncDeltaMs ?: 0L) <= 250L)
        } finally {
            workDir.deleteRecursively()
        }
    }

    // =========================================================================
    // ISSUE 2 — YOUTUBE SHORTS PUBLIC EXTRACTION & ERROR CLASSIFICATION
    // =========================================================================

    @Test
    fun `public youtube short retries past bot check webpage and client errors and downloads 1080p`() = runBlocking {
        val clientsTried = mutableListOf<String>()
        val probeMap = mutableMapOf<String, ProbedVideoMetrics>()

        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                VideoInfoSnapshot("short1", "Public Short", 25, "Creator", null, "mp4", null, emptyList())

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val client = extractOptionValue(options, "--extractor-args") ?: "default"
                clientsTried.add(client)
                when {
                    client.contains("android_vr,android_sdkless") ->
                        throw IllegalStateException("The following content is not available on this app. Watch on YouTube.")
                    client.contains("tv,android_sdkless") ->
                        throw IllegalStateException("ERROR: [youtube] short1: Sign in to confirm you're not a bot. Use --cookies-from-browser or --cookies for the authentication.")
                    client.contains("tv,mweb") ->
                        throw IllegalStateException("ERROR: [youtube] short1: Unable to download webpage: HTTP Error 403: Forbidden")
                    else -> {
                        val dir = File(extractOptionValue(options, "-o")!!).parentFile!!.apply { mkdirs() }
                        val outFile = File(dir, "public_short.mp4").apply { writeBytes(validMp4StubBytes()) }
                        probeMap[outFile.absolutePath] = ProbedVideoMetrics(
                            width = 1080,
                            height = 1920,
                            hasVideo = true,
                            hasAudio = true,
                            durationMs = 25_000L
                        )
                        return 0
                    }
                }
            }

            override fun destroyProcess(processId: String) = true
        }

        val provider = YouTubeDownloaderProvider(YtDlpEngine(context, gateway, mediaProbe = { probeMap[it.absolutePath] ?: ProbedVideoMetrics() }))
        val workDir = File(context.cacheDir, "test_short_retry_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = provider.downloadShort(
                taskId = "short-pub-1",
                url = "https://www.youtube.com/shorts/PubShort999",
                resolution = VideoResolution.RES_1080P,
                titleHint = "Public Short",
                preferredFormatId = null,
                preferredAudioId = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(1, result.artifacts.size)
            assertEquals(1080, result.artifacts[0].actualWidth)
            assertEquals(1920, result.artifacts[0].actualHeight)
            assertTrue("Expected retry past android_vr, tv_android_sdkless, and tv,mweb onto fallback, saw $clientsTried", clientsTried.size >= 4)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `youtube short classifies all-client bot block as EXTRACTION_FAILURE and genuine private video as PRIVATE_OR_RESTRICTED`() = runBlocking {
        // Case A: All clients fail on bot/PO-token check -> MUST NOT falsely report PRIVATE_OR_RESTRICTED
        val botGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                throw IllegalStateException("ERROR: [youtube] bot1: Sign in to confirm you're not a bot. Use --cookies-from-browser.")
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                throw IllegalStateException("ERROR: [youtube] bot1: Sign in to confirm you're not a bot. Use --cookies-from-browser.")
            }
            override fun destroyProcess(processId: String) = true
        }
        val botProvider = YouTubeDownloaderProvider(YtDlpEngine(context, botGateway))
        val metaRes = botProvider.fetchMetadata("https://www.youtube.com/shorts/BotShort001", "Shorts")
        assertTrue(metaRes.isFailure)
        val botEx = metaRes.exceptionOrNull() as? MediaDownloadException
        assertNotNull(botEx)
        assertEquals(DownloadFailureReason.EXTRACTION_FAILURE, botEx?.reason)
        assertFalse("Anti-bot message must not claim video is private", botEx?.message.orEmpty().contains("requires sign-in or this content is private", ignoreCase = true))

        // Case B: Genuine private Short -> stops immediately on 1st attempt & reports PRIVATE_OR_RESTRICTED
        var privateAttempts = 0
        val privateGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                VideoInfoSnapshot("priv1", "Private", 10, null, null, "mp4", null, emptyList())
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                privateAttempts++
                throw IllegalStateException("ERROR: [youtube] priv1: Private video. Sign in if you've been granted access to this video.")
            }
            override fun destroyProcess(processId: String) = true
        }
        val privProvider = YouTubeDownloaderProvider(YtDlpEngine(context, privateGateway))
        val privWorkDir = File(context.cacheDir, "test_short_priv_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            var caught: MediaDownloadException? = null
            try {
                privProvider.downloadShort(
                    taskId = "short-priv",
                    url = "https://www.youtube.com/shorts/PrivShort01",
                    resolution = VideoResolution.RES_1080P,
                    titleHint = null,
                    preferredFormatId = null,
                    preferredAudioId = null,
                    workDir = privWorkDir,
                    onProgress = {},
                    isPaused = { false }
                )
            } catch (e: MediaDownloadException) {
                caught = e
            }
            assertNotNull(caught)
            assertEquals(DownloadFailureReason.PRIVATE_OR_RESTRICTED, caught?.reason)
            assertEquals("Genuine private Short should not waste retries", 1, privateAttempts)
        } finally {
            privWorkDir.deleteRecursively()
        }
    }

    // =========================================================================
    // ISSUE 3 — INSTAGRAM VIDEO / REELS SECTION ONLY
    // =========================================================================

    @Test
    fun `public instagram reel extracts escaped video_versions even when yt-dlp wants cookies and canonical redirects to login`() = runBlocking {
        val fakeMp4 = validMp4StubBytes(640)
        val noCookiesYtdlpGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                throw IllegalStateException("ERROR: [Instagram] PubReel1: Instagram sent an empty media response. Use --cookies-from-browser to login.")
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                throw IllegalStateException("ERROR: [Instagram] PubReel1: Login required; pass --cookies-from-browser.")
            }
            override fun destroyProcess(processId: String) = true
        }

        val client = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("/reel/PubReel1/embed/") -> {
                    val ssrHtml = """
                        <html><head><meta property="og:image" content="https://scontent.cdninstagram.com/cover.jpg"/></head>
                        <script>window.__data={"xdt_shortcode_media":{"__typename":"XDTMediaDict","is_video":true,"owner":{"username":"spacehub"},"video_versions":[{"width":720,"height":1280,"url":"https:\/\/scontent.cdninstagram.com\/v\/sd_reel.mp4?k=1"},{"width":1080,"height":1920,"url":"https:\/\/scontent.cdninstagram.com\/v\/hd_reel.mp4?k=2\u0026tag=hd"}]}};</script>
                        </html>
                    """.trimIndent()
                    textResponse(req, 200, "text/html", ssrHtml)
                }
                url == "https://www.instagram.com/reel/PubReel1/" ->
                    textResponse(req, 200, "text/html", "<html><body>Login wall</body></html>", finalUrl = "https://www.instagram.com/accounts/login/")
                url == "https://scontent.cdninstagram.com/v/hd_reel.mp4?k=2&tag=hd" ->
                    binaryResponse(req, 200, "video/mp4", fakeMp4)
                else -> textResponse(req, 404, "text/html", "not found")
            }
        }

        val provider = InstagramDownloaderProvider(YtDlpEngine(context, noCookiesYtdlpGateway), HttpMediaHelper(client))
        val meta = provider.fetchMetadata("https://www.instagram.com/reel/PubReel1/", "Reels").getOrThrow()
        assertEquals("video/mp4", meta.mimeType)
        assertEquals("https://scontent.cdninstagram.com/v/hd_reel.mp4?k=2&tag=hd", meta.directStreamUrl)

        val workDir = File(context.cacheDir, "test_ig_reel_escaped_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val dl = provider.download(
                taskId = "ig-pub-reel",
                url = "https://www.instagram.com/reel/PubReel1/",
                subCategory = "Reels",
                resolution = VideoResolution.RES_1080P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(1, dl.artifacts.size)
            assertEquals("mp4", dl.artifacts[0].ext)
            assertTrue(dl.artifacts[0].stagedFile.readBytes().contentEquals(fakeMp4))
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `public instagram reel uses public graphql fallback instead of thumbnail and avoids false login gate error`() = runBlocking {
        val fakeMp4 = validMp4StubBytes(700)
        val noCookiesYtdlp = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                throw IllegalStateException("Use --cookies to login")
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ) = throw IllegalStateException("Use --cookies to login")
            override fun destroyProcess(processId: String) = true
        }

        // Subcase 1: Embed has only cover thumbnail image while GraphQL returns public HD video_versions
        val gqlClient = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("/embed") -> textResponse(
                    req,
                    200,
                    "text/html",
                    "<html><head><meta property=\"og:image\" content=\"https://scontent.cdninstagram.com/cover.jpg\"/></head><body><div class=\"Caption\">Public caption</div></body></html>"
                )
                url.contains("/graphql/query/") -> textResponse(
                    req,
                    200,
                    "application/json",
                    """{"data":{"xdt_api__v1__media__shortcode__web_info":{"items":[{"user":{"username":"creator"},"caption":{"text":"Cool Reel"},"video_versions":[{"width":1080,"height":1920,"url":"https://scontent.cdninstagram.com/v/gql_reel.mp4"}]}]}},"status":"ok"}"""
                )
                url == "https://scontent.cdninstagram.com/v/gql_reel.mp4" ->
                    binaryResponse(req, 200, "video/mp4", fakeMp4)
                else -> textResponse(req, 200, "text/html", "<html></html>", finalUrl = "https://www.instagram.com/accounts/login/")
            }
        }
        val gqlProvider = InstagramDownloaderProvider(YtDlpEngine(context, noCookiesYtdlp), HttpMediaHelper(gqlClient))
        val workDir = File(context.cacheDir, "test_ig_gql_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = gqlProvider.download(
                taskId = "ig-gql",
                url = "https://www.instagram.com/reel/GqlReel2/",
                subCategory = "Reels",
                resolution = VideoResolution.RES_1080P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals("mp4", res.artifacts.single().ext)
            assertTrue(res.artifacts.single().stagedFile.readBytes().contentEquals(fakeMp4))
        } finally {
            workDir.deleteRecursively()
        }

        // Subcase 2: Public embed served 200 HTML without login wall and GraphQL also lacked stream URL ->
        // Must report EXTRACTION_FAILURE (NOT false "Instagram returned a login gate")
        val noStreamPublicClient = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("/embed") -> textResponse(
                    req,
                    200,
                    "text/html",
                    "<html><body><div class=\"Caption\">Public caption text</div><img class=\"EmbeddedMediaImage\" src=\"https://scontent.cdninstagram.com/thumb.jpg\"/></body></html>"
                )
                url == "https://www.instagram.com/reel/NoStream3/" ->
                    textResponse(req, 200, "text/html", "<html></html>", finalUrl = "https://www.instagram.com/accounts/login/")
                else -> textResponse(req, 404, "application/json", "{}")
            }
        }
        val noStreamProvider = InstagramDownloaderProvider(YtDlpEngine(context, noCookiesYtdlp), HttpMediaHelper(noStreamPublicClient))
        val failMeta = noStreamProvider.fetchMetadata("https://www.instagram.com/reel/NoStream3/", "Reels")
        assertTrue(failMeta.isFailure)
        val ex = failMeta.exceptionOrNull() as? MediaDownloadException
        assertNotNull(ex)
        assertEquals(DownloadFailureReason.EXTRACTION_FAILURE, ex?.reason)
        assertFalse("Must not blame login gate when public embed page loaded", ex?.message.orEmpty().contains("login gate", ignoreCase = true))

        // Subcase 3: Genuine private post / all-endpoint login wall still reports PRIVATE_OR_RESTRICTED
        val loginWallClient = buildClient { req ->
            textResponse(req, 200, "text/html", "<html><body><div id=\"splash-screen\"></div></body></html>", finalUrl = "https://www.instagram.com/accounts/login/")
        }
        val wallProvider = InstagramDownloaderProvider(YtDlpEngine(context, noCookiesYtdlp), HttpMediaHelper(loginWallClient))
        val wallMeta = wallProvider.fetchMetadata("https://www.instagram.com/reel/WallReel4/", "Reels")
        assertTrue(wallMeta.isFailure)
        assertEquals(DownloadFailureReason.PRIVATE_OR_RESTRICTED, (wallMeta.exceptionOrNull() as? MediaDownloadException)?.reason)
    }

    @Test
    fun `instagram photos mode regression stays intact`() {
        val photoHtml = """
            <html>
              <img class="EmbeddedMediaImage" src="https://scontent.cdninstagram.com/v/photo_full.jpg" />
            </html>
        """.trimIndent()
        val parsed = InstagramPublicParser.parseEmbedPostHtml(photoHtml, preferImage = true)
        assertEquals(InstagramPublicParser.PageStatus.AVAILABLE, parsed.pageStatus)
        assertEquals(1, parsed.items.size)
        assertEquals("image/jpeg", parsed.items[0].mimeType)
        assertEquals("https://scontent.cdninstagram.com/v/photo_full.jpg", parsed.items[0].url)
    }
}
