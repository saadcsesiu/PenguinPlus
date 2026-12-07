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
    // INSTAGRAM PHOTO DOWNLOADER SECTION ONLY
    // =========================================================================

    @Test
    fun `public instagram photo extracts escaped display_url when canonical redirects to login and rejects reels`() = runBlocking {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(640)

        val client = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("/p/PubPhoto1/embed/") -> {
                    val contextJson = """{"gql_data":{"shortcode_media":{"__typename":"GraphImage","is_video":false,"owner":{"username":"spacehub"},"display_url":"https://scontent.cdninstagram.com/v/hd_photo.jpg?k=2&tag=hd"}}}"""
                    val ssrHtml = """
                        <html><head><meta property="og:image" content="https://scontent.cdninstagram.com/cover.jpg"/></head>
                        <script>window.__data={"contextJSON":${org.json.JSONObject.quote(contextJson)}};</script>
                        </html>
                    """.trimIndent()
                    textResponse(req, 200, "text/html", ssrHtml)
                }
                url == "https://www.instagram.com/p/PubPhoto1/" ->
                    textResponse(req, 200, "text/html", "<html><body>Login wall</body></html>", finalUrl = "https://www.instagram.com/accounts/login/")
                url == "https://scontent.cdninstagram.com/v/hd_photo.jpg?k=2&tag=hd" ->
                    binaryResponse(req, 200, "image/jpeg", fakeJpeg)
                else -> textResponse(req, 404, "text/html", "not found")
            }
        }

        val provider = InstagramDownloaderProvider(YtDlpEngine(context, object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = throw IllegalStateException("unused")
            override fun executeDownload(url: String, processId: String, options: List<Pair<String, String?>>, onProgress: (Float, Long, String) -> Unit) = 1
            override fun destroyProcess(processId: String) = true
        }), HttpMediaHelper(client))

        // Reels must be rejected cleanly
        val reelMeta = provider.fetchMetadata("https://www.instagram.com/reel/PubReel1/", "Instagram Photo Downloader")
        assertTrue(reelMeta.isFailure)

        val meta = provider.fetchMetadata("https://www.instagram.com/p/PubPhoto1/", "Instagram Photo Downloader").getOrThrow()
        assertEquals("image/jpeg", meta.mimeType)
        assertEquals("https://scontent.cdninstagram.com/v/hd_photo.jpg?k=2&tag=hd", meta.directStreamUrl)

        val workDir = File(context.cacheDir, "test_ig_photo_escaped_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val dl = provider.download(
                taskId = "ig-pub-photo",
                url = "https://www.instagram.com/p/PubPhoto1/",
                subCategory = "Instagram Photo Downloader",
                resolution = VideoResolution.RES_1080P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(1, dl.artifacts.size)
            assertEquals("jpg", dl.artifacts[0].ext)
            assertTrue(dl.artifacts[0].stagedFile.readBytes().contentEquals(fakeJpeg))
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `public instagram photo uses media size l fallback and distinguishes extraction failure from login gate`() = runBlocking {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(700)
        val unusedYtdlp = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                throw IllegalStateException("unused")
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ) = throw IllegalStateException("unused")
            override fun destroyProcess(processId: String) = true
        }

        // Subcase 1: Embed lacks image while /p/{code}/media/?size=l redirects to public photo CDN
        val mediaEndpointClient = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("/embed") -> textResponse(
                    req,
                    200,
                    "text/html",
                    "<html><body><div class=\"Caption\">Public caption</div></body></html>"
                )
                url.contains("/p/MediaPhoto2/media/") -> textResponse(
                    req,
                    200,
                    "image/jpeg",
                    "",
                    finalUrl = "https://scontent.cdninstagram.com/v/fallback_photo.jpg"
                )
                url == "https://scontent.cdninstagram.com/v/fallback_photo.jpg" ->
                    binaryResponse(req, 200, "image/jpeg", fakeJpeg)
                else -> textResponse(req, 200, "text/html", "<html></html>", finalUrl = "https://www.instagram.com/accounts/login/")
            }
        }
        val mediaProvider = InstagramDownloaderProvider(YtDlpEngine(context, unusedYtdlp), HttpMediaHelper(mediaEndpointClient))
        val workDir = File(context.cacheDir, "test_ig_media_fb_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = mediaProvider.download(
                taskId = "ig-media-fb",
                url = "https://www.instagram.com/p/MediaPhoto2/",
                subCategory = "Instagram Photo Downloader",
                resolution = VideoResolution.RES_1080P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals("jpg", res.artifacts.single().ext)
            assertTrue(res.artifacts.single().stagedFile.readBytes().contentEquals(fakeJpeg))
        } finally {
            workDir.deleteRecursively()
        }

        // Subcase 2: Public embed served 200 HTML without login wall and no photo URL ->
        // Must report EXTRACTION_FAILURE (NOT false "Instagram returned a login gate")
        val noPhotoPublicClient = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("/embed") -> textResponse(
                    req,
                    200,
                    "text/html",
                    "<html><body><div class=\"Caption\">Public caption text</div></body></html>"
                )
                url == "https://www.instagram.com/p/NoPhoto3/" ->
                    textResponse(req, 200, "text/html", "<html></html>", finalUrl = "https://www.instagram.com/accounts/login/")
                else -> textResponse(req, 404, "text/html", "not found")
            }
        }
        val noPhotoProvider = InstagramDownloaderProvider(YtDlpEngine(context, unusedYtdlp), HttpMediaHelper(noPhotoPublicClient))
        val failMeta = noPhotoProvider.fetchMetadata("https://www.instagram.com/p/NoPhoto3/", "Instagram Photo Downloader")
        assertTrue(failMeta.isFailure)
        val ex = failMeta.exceptionOrNull() as? MediaDownloadException
        assertNotNull(ex)
        assertEquals(DownloadFailureReason.EXTRACTION_FAILURE, ex?.reason)
        assertFalse("Must not blame login gate when public embed page loaded", ex?.message.orEmpty().contains("login gate", ignoreCase = true))

        // Subcase 3: Genuine private post / all-endpoint login wall still reports PRIVATE_OR_RESTRICTED
        val loginWallClient = buildClient { req ->
            textResponse(req, 200, "text/html", "<html><body><div id=\"splash-screen\"></div></body></html>", finalUrl = "https://www.instagram.com/accounts/login/")
        }
        val wallProvider = InstagramDownloaderProvider(YtDlpEngine(context, unusedYtdlp), HttpMediaHelper(loginWallClient))
        val wallMeta = wallProvider.fetchMetadata("https://www.instagram.com/p/WallPhoto4/", "Instagram Photo Downloader")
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
