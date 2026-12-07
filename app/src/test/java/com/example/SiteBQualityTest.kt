package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.converter.VideoConversionPlanner
import com.example.converter.VideoToMp4Engine
import com.example.data.BackendService
import com.example.data.DownloadPersistenceStore
import com.example.data.DownloadRepository
import com.example.data.UserPreferences
import com.example.downloader.ExtractorGateway
import com.example.downloader.HttpMediaHelper
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.SiteBDownloaderProvider
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YtDlpEngine
import com.example.model.DownloadHistoryItem
import com.example.model.PlatformType
import com.example.model.SubscriptionPlan
import com.example.model.VideoResolution
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SiteBQualityTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("penguin_plus_downloads_store", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("penguin_plus_preferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun hostFfmpegPair(): Pair<File, File>? {
        val ffmpeg = File("/usr/bin/ffmpeg")
        val ffprobe = File("/usr/bin/ffprobe")
        return if (ffmpeg.exists() && ffmpeg.canExecute() && ffprobe.exists() && ffprobe.canExecute()) {
            ffmpeg to ffprobe
        } else {
            null
        }
    }

    private fun hostResolver(): () -> VideoToMp4Engine.FfmpegPaths? {
        val (ffmpeg, ffprobe) = hostFfmpegPair()!!
        return {
            VideoToMp4Engine.FfmpegPaths(
                ffmpegBin = ffmpeg,
                ffprobeBin = ffprobe,
                ldLibraryPath = "",
                allowHardwareCodec = false,
                useModernFpsModeFlag = false
            )
        }
    }

    private fun generateSampleVideo(
        file: File,
        width: Int,
        height: Int,
        includeAudio: Boolean = true,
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
        args += listOf("-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p")
        if (includeAudio) {
            args += listOf("-c:a", "aac", "-b:a", "128k", "-shortest")
        } else {
            args += listOf("-an")
        }
        args += listOf("-movflags", "+faststart", file.absolutePath)
        val proc = ProcessBuilder(args).redirectErrorStream(true).start()
        val log = proc.inputStream.bufferedReader().readText()
        assertTrue("Host ffmpeg timed out: $log", proc.waitFor(60, TimeUnit.SECONDS))
        assertEquals("Failed generating ${width}x${height} sample: $log", 0, proc.exitValue())
        return file
    }

    private fun generateSampleAudio(file: File, durationSec: Int = 1): File {
        file.parentFile?.mkdirs()
        val proc = ProcessBuilder(
            "/usr/bin/ffmpeg", "-y",
            "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=44100:duration=$durationSec",
            "-c:a", "aac", "-b:a", "128k",
            file.absolutePath
        ).redirectErrorStream(true).start()
        val log = proc.inputStream.bufferedReader().readText()
        assertTrue("Host ffmpeg audio timed out: $log", proc.waitFor(60, TimeUnit.SECONDS))
        assertEquals("Failed generating sample audio: $log", 0, proc.exitValue())
        return file
    }

    private fun ffprobeFile(file: File): ProbedVideoMetrics {
        val proc = ProcessBuilder(
            "/usr/bin/ffprobe",
            "-v", "quiet",
            "-print_format", "json",
            "-show_format",
            "-show_streams",
            file.absolutePath
        ).start()
        val json = proc.inputStream.bufferedReader().readText()
        assertTrue(proc.waitFor(20, TimeUnit.SECONDS))
        assertEquals(0, proc.exitValue())
        val parsed = VideoConversionPlanner.parseFfprobeJson(json)
        assertNotNull("ffprobe returned null for ${file.name}", parsed)
        val syncDelta = if (parsed!!.videoDurationMs > 0L && parsed.audioDurationMs > 0L) {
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

    private fun mockHttpHelper(handler: (url: String, method: String) -> Pair<String, ByteArray>): HttpMediaHelper {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val (contentType, bodyBytes) = handler(url, req.method)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", contentType)
                    .header("Content-Length", bodyBytes.size.toString())
                    .body(
                        if (req.method.equals("HEAD", ignoreCase = true)) {
                            ByteArray(0).toResponseBody(contentType.toMediaType())
                        } else {
                            bodyBytes.toResponseBody(contentType.toMediaType())
                        }
                    )
                    .build()
            })
            .build()
        return HttpMediaHelper(client)
    }

    private fun waitUntil(timeoutMs: Long = 5000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Condition timed out after ${timeoutMs}ms")
            }
            Thread.sleep(25)
        }
    }

    private fun failingExtractorGateway(): ExtractorGateway = object : ExtractorGateway {
        override fun ensureInitialized(context: Context) {}
        override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
            throw IllegalStateException("Unsupported direct Site B webpage")
        }
        override fun executeDownload(
            url: String,
            processId: String,
            options: List<Pair<String, String?>>,
            onProgress: (Float, Long, String) -> Unit
        ): Int = 1
        override fun destroyProcess(processId: String): Boolean = true
    }

    // -----------------------------------------------------------------------
    // 1. NON-PRO USER TEST MATRIX (Max 720p)
    // -----------------------------------------------------------------------

    @Test
    fun `nonPro user downloads 720p when source offers 480p 720p and 1080p`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_nonpro_1_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val mp4480 = generateSampleVideo(File(tmpRoot, "v480.mp4"), 854, 480, includeAudio = true)
            val mp4720VideoOnly = generateSampleVideo(File(tmpRoot, "v720.mp4"), 1280, 720, includeAudio = false)
            val mp41080VideoOnly = generateSampleVideo(File(tmpRoot, "v1080.mp4"), 1920, 1080, includeAudio = false)
            val m4aAudio = generateSampleAudio(File(tmpRoot, "aud.m4a"))

            // Source has og:video pointing to 480p (classic bug trap!) + <source> 720p video-only & 1080p + audio_url
            val pageHtml = """
                <html>
                  <head>
                    <title>Multi Quality Test Video</title>
                    <meta property="og:video" content="https://site-b.example.com/media/480p_combined.mp4" />
                  </head>
                  <body>
                    <script>
                      window.__STREAM__ = {
                        "audio_url": "https://site-b.example.com/media/audio.m4a",
                        "formats": [
                          {"url": "https://site-b.example.com/media/480p_combined.mp4", "width": 854, "height": 480, "hasAudio": true},
                          {"url": "https://site-b.example.com/media/720p_video.mp4", "width": 1280, "height": 720, "hasAudio": false},
                          {"url": "https://site-b.example.com/media/1080p_video.mp4", "width": 1920, "height": 1080, "hasAudio": false}
                        ]
                      };
                    </script>
                  </body>
                </html>
            """.trimIndent()

            val httpHelper = mockHttpHelper { url, _ ->
                when {
                    url.endsWith("480p_combined.mp4") -> "video/mp4" to mp4480.readBytes()
                    url.endsWith("720p_video.mp4") -> "video/mp4" to mp4720VideoOnly.readBytes()
                    url.endsWith("1080p_video.mp4") -> "video/mp4" to mp41080VideoOnly.readBytes()
                    url.endsWith("audio.m4a") -> "audio/mp4" to m4aAudio.readBytes()
                    else -> "text/html" to pageHtml.toByteArray()
                }
            }

            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, failingExtractorGateway(), ::ffprobeFile),
                extractorGateway = failingExtractorGateway(),
                httpHelper = httpHelper,
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )

            val workDir = File(tmpRoot, "work").apply { mkdirs() }
            val result = provider.download(
                taskId = "nonpro_1",
                url = "https://site-b.example.com/watch/101",
                subCategory = "Direct Stream",
                resolution = VideoResolution.RES_720P, // Non-Pro top ceiling
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )

            val art = result.artifacts.single()
            assertEquals(1280, art.actualWidth)
            assertEquals(720, art.actualHeight)
            assertEquals(true, art.hasAudioTrack)
            val probed = ffprobeFile(art.stagedFile)
            assertEquals(1280, probed.width)
            assertEquals(720, probed.height)
            assertEquals(true, probed.hasAudio)
            assertTrue("Expected tight A/V sync, got ${probed.avSyncDeltaMs}ms", (probed.avSyncDeltaMs ?: 0L) <= 250L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `nonPro user downloads 480p honestly when source only offers 480p`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_nonpro_2_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val mp4480 = generateSampleVideo(File(tmpRoot, "v480.mp4"), 854, 480, includeAudio = true)
            val pageHtml = """
                <html>
                  <head><title>480p Only Clip</title></head>
                  <body>
                    <video><source src="https://site-b.example.com/media/only_480.mp4" res="480" /></video>
                  </body>
                </html>
            """.trimIndent()

            val httpHelper = mockHttpHelper { url, _ ->
                if (url.endsWith("only_480.mp4")) "video/mp4" to mp4480.readBytes()
                else "text/html" to pageHtml.toByteArray()
            }

            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, failingExtractorGateway(), ::ffprobeFile),
                extractorGateway = failingExtractorGateway(),
                httpHelper = httpHelper,
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )

            val result = provider.download(
                taskId = "nonpro_2",
                url = "https://site-b.example.com/watch/102",
                subCategory = "Direct Stream",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = File(tmpRoot, "work").apply { mkdirs() },
                onProgress = {},
                isPaused = { false }
            )

            val art = result.artifacts.single()
            assertEquals(854, art.actualWidth)
            assertEquals(480, art.actualHeight)
            assertNotNull(art.resolutionNote)
            assertTrue(art.resolutionNote!!.contains("480p"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `nonPro user gets 720p cap when source only offers 1080p and 4K`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_nonpro_3_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val mp41080 = generateSampleVideo(File(tmpRoot, "v1080.mp4"), 1920, 1080, includeAudio = true)
            val mp44k = generateSampleVideo(File(tmpRoot, "v4k.mp4"), 3840, 2160, includeAudio = true)

            val pageHtml = """
                <html>
                  <head><title>High Res Only Video</title></head>
                  <body>
                    <video>
                      <source src="/streams/uhd_2160p.mp4" data-quality="4K" height="2160" />
                      <source src="/streams/fhd_1080p.mp4" data-quality="1080p" height="1080" />
                    </video>
                  </body>
                </html>
            """.trimIndent()

            val httpHelper = mockHttpHelper { url, _ ->
                when {
                    url.endsWith("2160p.mp4") -> "video/mp4" to mp44k.readBytes()
                    url.endsWith("1080p.mp4") -> "video/mp4" to mp41080.readBytes()
                    else -> "text/html" to pageHtml.toByteArray()
                }
            }

            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, failingExtractorGateway(), ::ffprobeFile),
                extractorGateway = failingExtractorGateway(),
                httpHelper = httpHelper,
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )

            val result = provider.download(
                taskId = "nonpro_3",
                url = "https://site-b.example.com/watch/103",
                subCategory = "Direct Stream",
                resolution = VideoResolution.RES_720P, // Non-Pro cap
                titleHint = null,
                workDir = File(tmpRoot, "work").apply { mkdirs() },
                onProgress = {},
                isPaused = { false }
            )

            val art = result.artifacts.single()
            assertEquals(1280, art.actualWidth)
            assertEquals(720, art.actualHeight)
            assertEquals(true, art.hasAudioTrack)
            val probed = ffprobeFile(art.stagedFile)
            assertEquals(1280, probed.width)
            assertEquals(720, probed.height)
            assertTrue((probed.avSyncDeltaMs ?: 0L) <= 250L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -----------------------------------------------------------------------
    // 2. PRO USER TEST MATRIX (Highest genuinely available, up to 4K+)
    // -----------------------------------------------------------------------

    @Test
    fun `pro user downloads 1080p when source offers 480p 720p and 1080p`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_pro_1_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val mp4480 = generateSampleVideo(File(tmpRoot, "v480.mp4"), 854, 480, includeAudio = true)
            val mp4720 = generateSampleVideo(File(tmpRoot, "v720.mp4"), 1280, 720, includeAudio = true)
            val mp41080VideoOnly = generateSampleVideo(File(tmpRoot, "v1080.mp4"), 1920, 1080, includeAudio = false)
            val m4aAudio = generateSampleAudio(File(tmpRoot, "aud.m4a"))

            val jsonBody = """
                {
                  "title": "Pro 1080p API Stream",
                  "qualities": {
                    "480p": "https://site-b.example.com/cdn/480.mp4",
                    "720p": "https://site-b.example.com/cdn/720.mp4"
                  },
                  "adaptiveFormats": [
                    {"url": "https://site-b.example.com/cdn/1080_v.mp4", "width": 1920, "height": 1080, "isVideoOnly": true}
                  ],
                  "audio_url": "https://site-b.example.com/cdn/aud.m4a"
                }
            """.trimIndent()

            val httpHelper = mockHttpHelper { url, _ ->
                when {
                    url.endsWith("480.mp4") -> "video/mp4" to mp4480.readBytes()
                    url.endsWith("720.mp4") -> "video/mp4" to mp4720.readBytes()
                    url.endsWith("1080_v.mp4") -> "video/mp4" to mp41080VideoOnly.readBytes()
                    url.endsWith("aud.m4a") -> "audio/mp4" to m4aAudio.readBytes()
                    else -> "application/json" to jsonBody.toByteArray()
                }
            }

            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, failingExtractorGateway(), ::ffprobeFile),
                extractorGateway = failingExtractorGateway(),
                httpHelper = httpHelper,
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )

            val result = provider.download(
                taskId = "pro_1",
                url = "https://site-b.example.com/api/video/201",
                subCategory = "Direct Stream",
                resolution = VideoResolution.RES_4K, // Pro Quick Download picks max available
                titleHint = null,
                workDir = File(tmpRoot, "work").apply { mkdirs() },
                onProgress = {},
                isPaused = { false }
            )

            val art = result.artifacts.single()
            assertEquals(1920, art.actualWidth)
            assertEquals(1080, art.actualHeight)
            assertEquals(true, art.hasAudioTrack)
            val probed = ffprobeFile(art.stagedFile)
            assertEquals(1920, probed.width)
            assertEquals(1080, probed.height)
            assertTrue((probed.avSyncDeltaMs ?: 0L) <= 250L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `pro user downloads 4K when source offers 4K adaptive stream`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_pro_2_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val mp4480 = generateSampleVideo(File(tmpRoot, "v480.mp4"), 854, 480, includeAudio = true)
            val mp41440 = generateSampleVideo(File(tmpRoot, "v1440.mp4"), 2560, 1440, includeAudio = false)
            val mp44k = generateSampleVideo(File(tmpRoot, "v4k.mp4"), 3840, 2160, includeAudio = false)
            val m4aAudio = generateSampleAudio(File(tmpRoot, "aud.m4a"))

            val fakeGateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                    id = "siteb_4k",
                    title = "Master 4K Cinema",
                    durationSeconds = 1,
                    uploader = "Studio",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        VideoFormatSnapshot("18", "mp4", 480, 854, 2_000_000L, "avc1", "mp4a", null),
                        VideoFormatSnapshot("271", "mp4", 1440, 2560, 18_000_000L, "vp9", "none", null),
                        VideoFormatSnapshot("313", "mp4", 2160, 3840, 40_000_000L, "avc1", "none", null),
                        VideoFormatSnapshot("140", "m4a", 0, 0, 500_000L, "none", "mp4a", null)
                    )
                )

                override fun executeDownload(
                    url: String,
                    processId: String,
                    options: List<Pair<String, String?>>,
                    onProgress: (Float, Long, String) -> Unit
                ): Int {
                    val fmtSelector = options.first { it.first == "-f" }.second!!
                    // Must select 313+140 (4K + audio), NEVER 480p format 18!
                    assertTrue("Expected 4K format 313+140 selector, got: $fmtSelector", fmtSelector.startsWith("313+140"))
                    assertFalse("Must NOT pass legacy --http-chunk-size 10M throttle", options.any { it.first == "--http-chunk-size" })
                    assertTrue("Site B should enable --concurrent-fragments 4", options.any { it.first == "--concurrent-fragments" && it.second == "4" })

                    val outTpl = options.first { it.first == "-o" }.second!!
                    val outFile = File(File(outTpl).parentFile!!, "Master_4K_Cinema_siteb_4k.mp4")
                    val proc = ProcessBuilder(
                        "/usr/bin/ffmpeg", "-y",
                        "-i", mp44k.absolutePath,
                        "-i", m4aAudio.absolutePath,
                        "-map", "0:v:0", "-map", "1:a:0",
                        "-c:v", "copy", "-c:a", "aac", "-shortest",
                        outFile.absolutePath
                    ).redirectErrorStream(true).start()
                    assertEquals(0, proc.waitFor())
                    onProgress(100f, 0L, "[download] 100.0% of 40.00MiB")
                    return 0
                }

                override fun destroyProcess(processId: String) = true
            }

            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, fakeGateway, ::ffprobeFile),
                extractorGateway = fakeGateway,
                httpHelper = mockHttpHelper { _, _ -> "video/mp4" to mp4480.readBytes() },
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )

            val result = provider.download(
                taskId = "pro_2",
                url = "https://site-b.example.com/watch/202",
                subCategory = "Direct Stream",
                resolution = VideoResolution.RES_4K,
                titleHint = null,
                workDir = File(tmpRoot, "work").apply { mkdirs() },
                onProgress = {},
                isPaused = { false }
            )

            val art = result.artifacts.single()
            assertEquals(3840, art.actualWidth)
            assertEquals(2160, art.actualHeight)
            assertEquals(true, art.hasAudioTrack)
            val probed = ffprobeFile(art.stagedFile)
            assertEquals(3840, probed.width)
            assertEquals(2160, probed.height)
            assertFalse(mp41440.length() == 0L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `pro user downloads 480p honestly without fake 4K label when source only offers 480p`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_pro_3_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val mp4480 = generateSampleVideo(File(tmpRoot, "v480.mp4"), 854, 480, includeAudio = true)

            val fakeGateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                    id = "siteb_480",
                    title = "Legacy SD Video",
                    durationSeconds = 1,
                    uploader = "Archive",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        VideoFormatSnapshot("18", "mp4", 480, 854, 2_000_000L, "avc1", "mp4a", null)
                    )
                )

                override fun executeDownload(
                    url: String,
                    processId: String,
                    options: List<Pair<String, String?>>,
                    onProgress: (Float, Long, String) -> Unit
                ): Int {
                    val outTpl = options.first { it.first == "-o" }.second!!
                    val outFile = File(File(outTpl).parentFile!!, "Legacy_SD_Video_siteb_480.mp4")
                    mp4480.copyTo(outFile, overwrite = true)
                    return 0
                }

                override fun destroyProcess(processId: String) = true
            }

            val repo = DownloadRepository(
                context = context,
                scope = TestScope(UnconfinedTestDispatcher()),
                persistenceStore = DownloadPersistenceStore(context),
                extractorGateway = fakeGateway,
                httpHelper = mockHttpHelper { _, _ -> "text/plain" to ByteArray(0) },
                mediaProbe = ::ffprobeFile
            )

            assertTrue(
                repo.startDownload(
                    platform = PlatformType.SITE_B,
                    url = "https://site-b.example.com/watch/203",
                    subCategory = "Direct Stream",
                    resolution = VideoResolution.RES_4K,
                    title = "Legacy SD Video"
                )
            )

            waitUntil {
                repo.completedDownloads.value.isNotEmpty() ||
                    repo.downloadHistory.value.any { !it.isSuccess }
            }

            val saved = repo.completedDownloads.value.firstOrNull()
            assertNotNull("Expected completed download, history error=${repo.downloadHistory.value.firstOrNull()?.errorMessage}", saved)
            assertEquals(VideoResolution.RES_480P, saved!!.resolution)
            assertEquals(854, saved.actualWidth)
            assertEquals(480, saved.actualHeight)
            assertNotNull(saved.resolutionNote)
            assertTrue(saved.resolutionNote!!.contains("480p"))
            val hist = repo.downloadHistory.value.first()
            assertEquals(VideoResolution.RES_480P, hist.resolution)
            assertEquals(854, hist.actualWidth)
            assertEquals(480, hist.actualHeight)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -----------------------------------------------------------------------
    // 3. EXTRA EDGE CASES: 1440p, Portrait, Multi-Thread, Audio Extractor, ViewModel Pro Gating
    // -----------------------------------------------------------------------

    @Test
    fun `pro user selects 1440p QHD and portrait 1080p accurately and Multi-Thread sets concurrent fragments`() = runBlocking {
        val fakeGateway = object : ExtractorGateway {
            var lastOptions: List<Pair<String, String?>> = emptyList()
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "qhd1",
                title = "1440p Clip",
                durationSeconds = 5,
                uploader = null,
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(
                    VideoFormatSnapshot("sd", "mp4", 480, 854, 3_000_000L, "avc1", "mp4a", null),
                    VideoFormatSnapshot("hd", "mp4", 720, 1280, 6_000_000L, "avc1", "none", null),
                    VideoFormatSnapshot("qhd", "mp4", 1440, 2560, 18_000_000L, "vp9", "none", null),
                    VideoFormatSnapshot("aud", "m4a", 0, 0, 600_000L, "none", "mp4a", null)
                )
            )

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                lastOptions = options
                val outTpl = options.first { it.first == "-o" }.second!!
                val outFile = File(File(outTpl).parentFile!!, "1440p_Clip_qhd1.mp4")
                outFile.writeBytes(byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) + ByteArray(256))
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val probe1440: (File) -> ProbedVideoMetrics = {
            ProbedVideoMetrics(width = 2560, height = 1440, hasVideo = true, hasAudio = true, durationMs = 5000L)
        }

        val provider = SiteBDownloaderProvider(
            context = context,
            ytDlpEngine = YtDlpEngine(context, fakeGateway, probe1440),
            extractorGateway = fakeGateway,
            httpHelper = HttpMediaHelper(),
            mediaProbe = probe1440
        )

        val workDir = File(context.cacheDir, "site_b_qhd_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = provider.download(
                taskId = "qhd_task",
                url = "https://site-b.example.com/watch/1440",
                subCategory = "Multi-Thread",
                resolution = VideoResolution.RES_4K,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )

            val selector = fakeGateway.lastOptions.first { it.first == "-f" }.second!!
            assertTrue("Expected qhd+aud selector, got: $selector", selector.startsWith("qhd+aud"))
            assertTrue("Expected --concurrent-fragments on Multi-Thread", fakeGateway.lastOptions.any { it.first == "--concurrent-fragments" && it.second == "4" })
            val art = result.artifacts.single()
            assertEquals(2560, art.actualWidth)
            assertEquals(1440, art.actualHeight)
            assertTrue(art.resolutionNote!!.contains("1440p"))
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `mainViewModel and repository enforce 720p max for free users and max 4K for Pro on Site B`() = runBlocking {
        // 1. Verify MainViewModel UI Pro-gate for Site B
        val vm = MainViewModel(context as Application)
        vm.userPreferences.resetToFree()
        vm.selectPlatform(PlatformType.SITE_B)
        vm.onUrlChanged("https://site-b.example.com/watch/vm1")

        assertFalse(vm.subscriptionState.value.isPro)
        vm.onResolutionSelected(VideoResolution.RES_1080P)
        assertTrue(vm.showSubscriptionModal.value)
        vm.closeSubscriptionModal()

        vm.onResolutionSelected(VideoResolution.RES_4K)
        assertTrue(vm.showSubscriptionModal.value)
        vm.closeSubscriptionModal()

        // 2. Verify redownloadHistoryItem clamps Pro resolutions to 720p when free, and passes 4K when Pro
        val requestedSelectors = mutableListOf<String>()
        val fakeGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "vm1",
                title = "Site B VM Video",
                durationSeconds = 10,
                uploader = null,
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(
                    VideoFormatSnapshot("480", "mp4", 480, 854, 2_000_000L, "avc1", "mp4a", null),
                    VideoFormatSnapshot("720", "mp4", 720, 1280, 5_000_000L, "avc1", "mp4a", null),
                    VideoFormatSnapshot("1080", "mp4", 1080, 1920, 10_000_000L, "avc1", "mp4a", null),
                    VideoFormatSnapshot("2160", "mp4", 2160, 3840, 25_000_000L, "avc1", "mp4a", null)
                )
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                requestedSelectors.add(options.first { it.first == "-f" }.second!!)
                val outTpl = options.first { it.first == "-o" }.second!!
                File(File(outTpl).parentFile!!, "out.mp4").writeBytes(
                    byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) + ByteArray(256)
                )
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val repo = DownloadRepository(
            context = context,
            scope = TestScope(UnconfinedTestDispatcher()),
            persistenceStore = DownloadPersistenceStore(context),
            extractorGateway = fakeGateway,
            httpHelper = HttpMediaHelper(),
            mediaProbe = { ProbedVideoMetrics(1280, 720, hasVideo = true, hasAudio = true, durationMs = 10_000L) }
        )

        val historyEntry = DownloadHistoryItem(
            id = "h1",
            title = "Site B VM Video",
            platform = PlatformType.SITE_B,
            subCategory = "Direct Stream",
            originalUrl = "https://site-b.example.com/watch/vm1",
            resolution = VideoResolution.RES_4K,
            isSuccess = true,
            fileSizeBytes = 25_000_000L
        )

        // Free user redownloading a 4K Site B history item must be clamped to 720p
        repo.redownloadHistoryItem(historyEntry)
        waitUntil { requestedSelectors.size >= 1 && repo.activeDownloads.value.isEmpty() }
        assertTrue("Expected 720p selector for free user, got ${requestedSelectors.last()}", requestedSelectors.last().startsWith("720/"))

        // Pro user redownloading the same item gets genuine 4K (2160)
        vm.userPreferences.activateMonthlyPro("pro@example.com", "TRX123456")
        assertTrue(vm.subscriptionState.value.isPro)
        repo.redownloadHistoryItem(historyEntry)
        waitUntil { requestedSelectors.size >= 2 && repo.activeDownloads.value.isEmpty() }
        assertTrue("Expected 2160 selector for Pro user, got ${requestedSelectors.last()}", requestedSelectors.last().startsWith("2160/"))
    }

    @Test
    fun `hls master playlist on Site B picks 1080p variant over 480p and muxes audio`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_hls_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val mp4480 = generateSampleVideo(File(tmpRoot, "v480.mp4"), 854, 480, includeAudio = true)
            val mp41080 = generateSampleVideo(File(tmpRoot, "v1080.mp4"), 1920, 1080, includeAudio = true)

            val masterM3u8 = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=854x480
                https://site-b.example.com/hls/480p/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
                https://site-b.example.com/hls/1080p/index.m3u8
            """.trimIndent()

            val httpHelper = mockHttpHelper { url, _ ->
                if (url.endsWith("master.m3u8")) "application/vnd.apple.mpegurl" to masterM3u8.toByteArray()
                else "text/plain" to ByteArray(0)
            }

            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, failingExtractorGateway(), ::ffprobeFile),
                extractorGateway = failingExtractorGateway(),
                httpHelper = httpHelper,
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )

            val inspection = provider.inspectHttpSources("https://site-b.example.com/hls/master.m3u8")
            val proSelection = provider.selectBestCandidateForResolution(inspection.candidates, VideoResolution.RES_4K)
            assertNotNull(proSelection)
            assertEquals(1920, proSelection!!.selectedVideo.width)
            assertEquals(1080, proSelection.selectedVideo.height)
            assertTrue(proSelection.selectedVideo.url.contains("/1080p/"))

            val nonProSelection = provider.selectBestCandidateForResolution(inspection.candidates, VideoResolution.RES_720P)
            assertNotNull(nonProSelection)
            // Only 480p and 1080p exist -> Non-Pro picks 480p (highest <= 720p) without exceeding 720p
            assertEquals(480, nonProSelection!!.selectedVideo.height)
            assertFalse(mp4480.length() == 0L || mp41080.length() == 0L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `audio extractor subcategory on Site B extracts valid audio file`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_audio_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val mp4720 = generateSampleVideo(File(tmpRoot, "v720.mp4"), 1280, 720, includeAudio = true)
            val m4a = generateSampleAudio(File(tmpRoot, "aud.m4a"))
            val html = """
                <html><head><title>Music Session</title></head><body>
                <video><source src="https://site-b.example.com/v/720p.mp4" height="720" data-audio-src="https://site-b.example.com/a/track.m4a"/></video>
                <script>var s = {"audio_url": "https://site-b.example.com/a/track.m4a"};</script>
                </body></html>
            """.trimIndent()
            val httpHelper = mockHttpHelper { url, _ ->
                when {
                    url.endsWith("track.m4a") -> "audio/mp4" to m4a.readBytes()
                    url.endsWith("720p.mp4") -> "video/mp4" to mp4720.readBytes()
                    else -> "text/html" to html.toByteArray()
                }
            }
            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, failingExtractorGateway(), ::ffprobeFile),
                extractorGateway = failingExtractorGateway(),
                httpHelper = httpHelper,
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )
            val res = provider.download(
                taskId = "audio_1",
                url = "https://site-b.example.com/watch/music",
                subCategory = "Audio Extractor",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = File(tmpRoot, "work").apply { mkdirs() },
                onProgress = {},
                isPaused = { false }
            )
            val art = res.artifacts.single()
            assertTrue(art.mimeType.startsWith("audio/"))
            assertTrue(art.stagedFile.length() > 0L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `site b reuses extracted snapshot across fetch and download and transfers direct assets via 4 parallel range slices`() = runBlocking {
        val payload = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) +
            ByteArray(3 * 1024 * 1024) { (it % 127).toByte() }
        val rangeHeadersSeen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/direct_fast.mp4") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                    ex.responseHeaders.add("Content-Length", payload.size.toLong().toString())
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                    return@createContext
                }
                val range = ex.requestHeaders.getFirst("Range")
                if (range != null && range.startsWith("bytes=")) {
                    rangeHeadersSeen.add(range)
                    val parts = range.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = parts[1].toInt()
                    val slice = payload.copyOfRange(start, end + 1)
                    ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                    ex.responseBody.use { it.write(slice) }
                } else {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
            }
            server.start()
            val directUrl = "http://127.0.0.1:${server.address.port}/direct_fast.mp4"

            var getInfoCount = 0
            val gateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                    getInfoCount++
                    assertTrue(options.any { it.first == "--no-check-formats" })
                    return VideoInfoSnapshot(
                        id = "sb_cache",
                        title = "Cached SiteB",
                        durationSeconds = 30,
                        uploader = null,
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(VideoFormatSnapshot("720", "mp4", 720, 1280, 1024L, "avc1", "mp4a", null))
                    )
                }

                override fun executeDownload(
                    url: String,
                    processId: String,
                    options: List<Pair<String, String?>>,
                    onProgress: (Float, Long, String) -> Unit
                ): Int {
                    val outTpl = options.first { it.first == "-o" }.second!!
                    val outFile = File(File(outTpl).parentFile!!, "Cached_SiteB_sb_cache.mp4")
                    outFile.writeBytes(byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) + ByteArray(256))
                    return 0
                }

                override fun destroyProcess(processId: String) = true
            }

            val probeOk: (File) -> ProbedVideoMetrics = {
                ProbedVideoMetrics(1280, 720, hasVideo = true, hasAudio = true, durationMs = 30_000L)
            }
            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, gateway, probeOk),
                extractorGateway = gateway,
                httpHelper = HttpMediaHelper(),
                mediaProbe = probeOk
            )

            // 1. Direct media fast path uses 4 segmented Range workers and 0 yt-dlp calls
            val directWork = File(context.cacheDir, "sb_range_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val res = provider.download(
                    taskId = "sb_range_1",
                    url = directUrl,
                    subCategory = "Direct Stream",
                    resolution = VideoResolution.RES_720P,
                    titleHint = null,
                    workDir = directWork,
                    onProgress = {},
                    isPaused = { false }
                )
                assertEquals(4, rangeHeadersSeen.size)
                assertEquals(0, getInfoCount)
                assertTrue(payload.contentEquals(res.artifacts.single().stagedFile.readBytes()))
            } finally {
                directWork.deleteRecursively()
            }

            // 2. HTML/page URL reuses cached snapshot between fetchMetadata and download (getInfoCount == 1)
            val pageWork = File(context.cacheDir, "sb_cache_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                assertTrue(provider.fetchMetadata("https://site-b.example.com/watch/cache1", "Direct Stream").isSuccess)
                provider.download(
                    taskId = "sb_cache_dl",
                    url = "https://site-b.example.com/watch/cache1",
                    subCategory = "Direct Stream",
                    resolution = VideoResolution.RES_720P,
                    titleHint = null,
                    workDir = pageWork,
                    onProgress = {},
                    isPaused = { false }
                )
                assertEquals(1, getInfoCount)
            } finally {
                pageWork.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `site b forwards format httpHeaders, does not fail on silent single stream, and retries empty HTML inspections`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_headers_retry_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val silentMp4 = generateSampleVideo(File(tmpRoot, "silent.mp4"), 1280, 720, includeAudio = false)
            var capturedOptions: List<Pair<String, String?>> = emptyList()

            val headerGateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                    id = "sb_hdr",
                    title = "Silent Single Track",
                    durationSeconds = 1,
                    uploader = null,
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        VideoFormatSnapshot(
                            formatId = "hls-720",
                            ext = "mp4",
                            height = 720,
                            width = 1280,
                            fileSize = silentMp4.length(),
                            vcodec = "avc1",
                            acodec = null,
                            url = "https://cdn.site-b.example.com/720.mp4",
                            protocol = "m3u8_native",
                            httpHeaders = mapOf(
                                "Referer" to "https://site-b.example.com/player",
                                "User-Agent" to "SiteBAgent/2.0"
                            )
                        )
                    )
                )

                override fun executeDownload(
                    url: String,
                    processId: String,
                    options: List<Pair<String, String?>>,
                    onProgress: (Float, Long, String) -> Unit
                ): Int {
                    capturedOptions = options
                    val outTpl = options.first { it.first == "-o" }.second!!
                    silentMp4.copyTo(File(File(outTpl).parentFile!!, "Silent_Single_Track_sb_hdr.mp4"), overwrite = true)
                    return 0
                }

                override fun destroyProcess(processId: String) = true
            }

            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, headerGateway, ::ffprobeFile),
                extractorGateway = headerGateway,
                httpHelper = mockHttpHelper { _, _ -> "text/html" to "<html></html>".toByteArray() },
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )

            val res = provider.download(
                taskId = "sb_hdr_task",
                url = "https://site-b.example.com/watch/hdr",
                subCategory = "Direct Stream",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = File(tmpRoot, "work1").apply { mkdirs() },
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(1280, res.artifacts.single().actualWidth)
            assertEquals(720, res.artifacts.single().actualHeight)
            assertTrue(capturedOptions.any { it.first == "--user-agent" && it.second == "SiteBAgent/2.0" })
            assertTrue(capturedOptions.any { it.first == "--add-header" && it.second == "Referer:https://site-b.example.com/player" })

            // Verify empty HTTP inspection is not cached for 60s across retries
            var pageHits = 0
            val mp4WithAudio = generateSampleVideo(File(tmpRoot, "with_audio.mp4"), 1280, 720, includeAudio = true)
            val retryingHttpHelper = mockHttpHelper { url, method ->
                if (url.endsWith("video.mp4")) {
                    "video/mp4" to mp4WithAudio.readBytes()
                } else if (method.equals("HEAD", ignoreCase = true)) {
                    "text/html" to ByteArray(0)
                } else {
                    pageHits++
                    if (pageHits == 1) {
                        "text/html" to "<html><body>Loading...</body></html>".toByteArray()
                    } else {
                        "text/html" to """<html><body><video><source src="https://site-b.example.com/media/video.mp4" height="720"/></video></body></html>""".toByteArray()
                    }
                }
            }
            val retryProvider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, failingExtractorGateway(), ::ffprobeFile),
                extractorGateway = failingExtractorGateway(),
                httpHelper = retryingHttpHelper,
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )
            assertTrue(retryProvider.fetchMetadata("https://site-b.example.com/watch/retry1", "Direct Stream").isFailure)
            val secondRes = retryProvider.download(
                taskId = "sb_retry_task",
                url = "https://site-b.example.com/watch/retry1",
                subCategory = "Direct Stream",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = File(tmpRoot, "work2").apply { mkdirs() },
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(1280, secondRes.artifacts.single().actualWidth)
            assertEquals(2, pageHits)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `audio extractor on Site B extracts audio directly from HLS m3u8 playlist`() = runBlocking {
        assumeTrue("Host ffmpeg/ffprobe required", hostFfmpegPair() != null)
        val tmpRoot = File(context.cacheDir, "site_b_hls_audio_${System.currentTimeMillis()}").apply { mkdirs() }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val sampleVid = generateSampleVideo(File(tmpRoot, "seg_src.mp4"), 640, 360, includeAudio = true, durationSec = 1)
            val tsFile = File(tmpRoot, "seg0.ts")
            val tsProc = ProcessBuilder(
                "/usr/bin/ffmpeg", "-y", "-i", sampleVid.absolutePath, "-c", "copy", "-f", "mpegts", tsFile.absolutePath
            ).redirectErrorStream(true).start()
            assertEquals(0, tsProc.waitFor())
            val tsBytes = tsFile.readBytes()

            server.createContext("/hls/audio_only.m3u8") { ex ->
                val port = server.address.port
                val mediaPlaylist = """
                    #EXTM3U
                    #EXT-X-VERSION:3
                    #EXT-X-TARGETDURATION:2
                    #EXTINF:1.0,
                    http://127.0.0.1:$port/hls/seg0.ts
                    #EXT-X-ENDLIST
                """.trimIndent().toByteArray()
                ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                ex.sendResponseHeaders(200, mediaPlaylist.size.toLong())
                ex.responseBody.use { it.write(mediaPlaylist) }
            }
            server.createContext("/hls/seg0.ts") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp2t")
                ex.sendResponseHeaders(200, tsBytes.size.toLong())
                ex.responseBody.use { it.write(tsBytes) }
            }
            server.start()

            val hlsUrl = "http://127.0.0.1:${server.address.port}/hls/audio_only.m3u8"
            val provider = SiteBDownloaderProvider(
                context = context,
                ytDlpEngine = YtDlpEngine(context, failingExtractorGateway(), ::ffprobeFile),
                extractorGateway = failingExtractorGateway(),
                httpHelper = HttpMediaHelper(),
                mediaProbe = ::ffprobeFile,
                customFfmpegResolver = hostResolver()
            )
            val res = provider.download(
                taskId = "sb_hls_audio_1",
                url = hlsUrl,
                subCategory = "Audio Extractor",
                resolution = VideoResolution.RES_720P,
                titleHint = "HLS Track",
                workDir = File(tmpRoot, "work").apply { mkdirs() },
                onProgress = {},
                isPaused = { false }
            )
            val art = res.artifacts.single()
            assertTrue(art.mimeType.startsWith("audio/"))
            assertTrue(art.stagedFile.length() > 0L)
        } finally {
            server.stop(0)
            tmpRoot.deleteRecursively()
        }
    }
}
