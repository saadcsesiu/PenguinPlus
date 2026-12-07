package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.downloader.ExtractorGateway
import com.example.downloader.HttpMediaHelper
import com.example.downloader.SiteADetectedMedia
import com.example.downloader.SiteADownloaderProvider
import com.example.downloader.SiteAMediaInspector
import com.example.downloader.SiteAMediaKind
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YtDlpEngine
import com.example.model.VideoResolution
import com.example.ui.components.SiteABrowserDetectionHelper
import com.example.ui.components.SiteABrowserPanel
import com.example.ui.theme.MyApplicationTheme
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SiteAVideoDetectionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun noOpGateway(): ExtractorGateway = object : ExtractorGateway {
        override fun ensureInitialized(context: Context) {}
        override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
            throw IllegalStateException("yt-dlp unavailable in test")
        }
        override fun executeDownload(
            url: String,
            processId: String,
            options: List<Pair<String, String?>>,
            onProgress: (Float, Long, String) -> Unit
        ): Int = 1
        override fun destroyProcess(processId: String) = true
    }

    private fun buildClient(handler: (Request) -> Response): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
    }

    private fun textResponse(request: Request, code: Int, mime: String, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .header("Content-Type", mime)
            .body(body.toResponseBody(mime.toMediaType()))
            .build()
    }

    private fun bytesResponse(
        request: Request,
        code: Int,
        mime: String,
        bytes: ByteArray,
        acceptRanges: Boolean = false
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .header("Content-Type", mime)
            .header("Content-Length", bytes.size.toString())
        if (acceptRanges) {
            builder.header("Accept-Ranges", "bytes")
        }
        return builder.body(bytes.toResponseBody(mime.toMediaType())).build()
    }

    // 1. Direct MP4 video
    @Test
    fun `scenario 1 - direct MP4 URL is detected with metadata and downloads cleanly`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mp4Bytes = ByteArray(128).also {
            it[4] = 'f'.code.toByte(); it[5] = 't'.code.toByte(); it[6] = 'y'.code.toByte(); it[7] = 'p'.code.toByte()
        }
        val client = buildClient { req ->
            if (req.method == "HEAD") {
                bytesResponse(req, 200, "video/mp4", ByteArray(0), acceptRanges = true)
                    .newBuilder().header("Content-Length", mp4Bytes.size.toString()).build()
            } else {
                bytesResponse(req, 200, "video/mp4", mp4Bytes, acceptRanges = true)
            }
        }
        val httpHelper = HttpMediaHelper(client)
        val inspector = SiteAMediaInspector(httpHelper)
        val outcome = inspector.inspectUrlDetailed("https://cdn.example.org/videos/sample_1080p.mp4")

        assertEquals(1, outcome.items.size)
        val detected = outcome.items[0]
        assertEquals(SiteAMediaKind.VIDEO, detected.kind)
        assertEquals("video/mp4", detected.mimeType)
        assertEquals("1080p", detected.resolutionLabel)
        assertEquals(mp4Bytes.size.toLong(), detected.fileSizeBytes)
        assertTrue(detected.supportsRangeResume)
        assertNull(outcome.diagnosticNotice)

        val provider = SiteADownloaderProvider(YtDlpEngine(context, noOpGateway()), httpHelper)
        val workDir = File(context.cacheDir, "sitea_mp4_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = provider.downloadDetectedMedia(
                taskId = "t-mp4",
                media = detected,
                resolution = VideoResolution.RES_1080P,
                titleHint = "sample_mp4",
                convertToMp4 = false,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals("mp4", res.artifacts[0].ext)
            assertEquals("video/mp4", res.artifacts[0].mimeType)
            assertTrue(res.artifacts[0].stagedFile.readBytes().contentEquals(mp4Bytes))
        } finally {
            workDir.deleteRecursively()
        }
    }

    // 2. Direct WEBM video
    @Test
    fun `scenario 2 - direct WEBM URL is detected as video_webm and downloads cleanly`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webmBytes = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x42, 0x86.toByte(), 0x81.toByte())
        val client = buildClient { req ->
            if (req.method == "HEAD") {
                bytesResponse(req, 200, "video/webm", ByteArray(0), acceptRanges = true)
                    .newBuilder().header("Content-Length", webmBytes.size.toString()).build()
            } else {
                bytesResponse(req, 200, "video/webm", webmBytes, acceptRanges = true)
            }
        }
        val httpHelper = HttpMediaHelper(client)
        val inspector = SiteAMediaInspector(httpHelper)
        val detected = inspector.inspectUrl("https://cdn.example.org/clips/trailer_720p.webm")

        assertEquals(1, detected.size)
        assertEquals(SiteAMediaKind.VIDEO, detected[0].kind)
        assertEquals("video/webm", detected[0].mimeType)
        assertEquals("720p", detected[0].resolutionLabel)

        val provider = SiteADownloaderProvider(YtDlpEngine(context, noOpGateway()), httpHelper)
        val workDir = File(context.cacheDir, "sitea_webm_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = provider.downloadDetectedMedia(
                taskId = "t-webm",
                media = detected[0],
                resolution = VideoResolution.RES_720P,
                titleHint = "trailer",
                convertToMp4 = false,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals("webm", res.artifacts[0].ext)
            assertEquals("video/webm", res.artifacts[0].mimeType)
            assertTrue(res.artifacts[0].stagedFile.readBytes().contentEquals(webmBytes))
        } finally {
            workDir.deleteRecursively()
        }
    }

    // 3. Webpage containing <video> & <source> elements (including extensionless URLs & false-positive rejection)
    @Test
    fun `scenario 3 - webpage with video and extensionless source elements detects verified videos and rejects html false positives`() = runBlocking {
        val html = """
            <html>
              <head><title>Video Showcase</title></head>
              <body>
                <video width="1920" height="1080" controls>
                  <source src="/stream/play?id=42" type="video/mp4">
                  <source src="/stream/alt?id=42" type="video/webm">
                </video>
                <video data-src="/broken-endpoint"></video>
              </body>
            </html>
        """.trimIndent()
        val fakeMp4 = ByteArray(64).also {
            it[4] = 'f'.code.toByte(); it[5] = 't'.code.toByte(); it[6] = 'y'.code.toByte(); it[7] = 'p'.code.toByte()
        }
        val client = buildClient { req ->
            when (req.url.toString()) {
                "https://media.example.org/watch" -> textResponse(req, 200, "text/html", html)
                "https://media.example.org/stream/play?id=42" ->
                    bytesResponse(req, 200, "video/mp4", fakeMp4, acceptRanges = true)
                "https://media.example.org/stream/alt?id=42" ->
                    bytesResponse(req, 200, "video/webm", fakeMp4, acceptRanges = false)
                "https://media.example.org/broken-endpoint" ->
                    textResponse(req, 200, "text/html", "<html>not a video</html>")
                else -> textResponse(req, 404, "text/html", "not found")
            }
        }

        val inspector = SiteAMediaInspector(HttpMediaHelper(client))
        val outcome = inspector.inspectUrlDetailed("https://media.example.org/watch")

        assertTrue(outcome.items.any { it.url == "https://media.example.org/stream/play?id=42" && it.kind == SiteAMediaKind.VIDEO && it.mimeType == "video/mp4" })
        assertTrue(outcome.items.any { it.url == "https://media.example.org/stream/alt?id=42" && it.kind == SiteAMediaKind.VIDEO && it.mimeType == "video/webm" })
        assertTrue(outcome.items.all { it.resolutionLabel == "1080p (1920x1080)" })
        assertFalse(
            "Endpoint returning text/html must not appear as downloadable video",
            outcome.items.any { it.url.contains("broken-endpoint") }
        )
    }

    // 4. Webpage containing images and videos together (fixes image-only symptom + deduplication)
    @Test
    fun `scenario 4 - webpage with two images and extensionless video detects both images and video without duplicates`() = runBlocking {
        val html = """
            <html>
              <head><title>Gallery + Video Post</title></head>
              <body>
                <img src="/assets/photo1.jpg" />
                <img src="/assets/photo2.png" />
                <video controls poster="/assets/photo1.jpg">
                  <source src="/cdn/get-video?token=xyz999" type="video/mp4" />
                </video>
              </body>
            </html>
        """.trimIndent()
        val videoBytes = ByteArray(256).also {
            it[4] = 'f'.code.toByte(); it[5] = 't'.code.toByte(); it[6] = 'y'.code.toByte(); it[7] = 'p'.code.toByte()
        }
        val client = buildClient { req ->
            when (req.url.toString()) {
                "https://blog.example.org/post/1" -> textResponse(req, 200, "text/html", html)
                "https://blog.example.org/cdn/get-video?token=xyz999" ->
                    bytesResponse(req, 200, "video/mp4", videoBytes, acceptRanges = true)
                else -> bytesResponse(req, 200, "image/jpeg", byteArrayOf(1, 2, 3, 4))
            }
        }

        val inspector = SiteAMediaInspector(HttpMediaHelper(client))
        val staticItems = inspector.inspectUrl("https://blog.example.org/post/1")

        // Also simulate browser DOM monitor discovering the same video + images with live dimensions
        val browserPayload = """
            {
              "media": [
                {"url": "https://blog.example.org/assets/photo1.jpg", "kind": "image", "mime": "", "width": 800, "height": 600, "title": "Photo 1", "source": "img"},
                {"url": "https://blog.example.org/assets/photo2.png", "kind": "image", "mime": "", "width": 800, "height": 600, "title": "Photo 2", "source": "img"},
                {"url": "https://blog.example.org/cdn/get-video?token=xyz999", "kind": "video", "mime": "video/mp4", "width": 1280, "height": 720, "title": "Post Video", "source": "source_element"}
              ],
              "hasBlobVideo": false,
              "hasIframePlayer": false
            }
        """.trimIndent()
        val domResult = SiteABrowserDetectionHelper.parseDomMonitorPayload(browserPayload, "https://blog.example.org/post/1")
        val merged = SiteABrowserDetectionHelper.mergeAndPrioritizeDetectedMedia(
            incoming = domResult.items,
            existing = staticItems
        )

        val videos = merged.filter { it.kind == SiteAMediaKind.VIDEO }
        val images = merged.filter { it.kind == SiteAMediaKind.IMAGE }
        assertEquals("Video must be detected alongside images without duplication", 1, videos.size)
        assertEquals(2, images.size)
        assertEquals(SiteAMediaKind.VIDEO, merged.first().kind)
        assertEquals("720p (1280x720)", merged.first().resolutionLabel)
        assertEquals(videoBytes.size.toLong(), merged.first().fileSizeBytes)
        assertTrue(merged.first().supportsRangeResume)
    }

    // 5. Dynamically loaded media + request interception + blob MSE diagnostic explanation
    @Test
    fun `scenario 5 - dynamic JS fetch and network interception detect extensionless video while blob MSE reports honest explanation`() {
        // A. Dynamic fetch / XHR + DOM mutation payload
        val dynamicJson = """
            {
              "media": [
                {"url": "https://stream.example.org/api/media?id=77&mime=video/mp4", "kind": "", "mime": "video/mp4", "width": 1920, "height": 1080, "title": "Dynamic Lecture", "source": "fetch"},
                {"url": "https://stream.example.org/hls/index.m3u8", "kind": "", "mime": "application/vnd.apple.mpegurl", "width": 0, "height": 0, "title": "Dynamic HLS", "source": "xhr"}
              ],
              "hasBlobVideo": false,
              "hasIframePlayer": false
            }
        """.trimIndent()
        val dynamicResult = SiteABrowserDetectionHelper.parseDomMonitorPayload(dynamicJson, "https://stream.example.org/player")
        assertEquals(2, dynamicResult.items.size)
        assertEquals(SiteAMediaKind.HLS_STREAM, dynamicResult.items[0].kind)
        assertEquals(SiteAMediaKind.VIDEO, dynamicResult.items[1].kind)
        assertEquals("1080p (1920x1080)", dynamicResult.items[1].resolutionLabel)
        assertNull(dynamicResult.diagnosticNotice)

        // B. Network request classifier: handles query hints & Range/Accept while ignoring .ts/.m4s segments
        val queryVideo = SiteABrowserDetectionHelper.classifyInterceptedRequest("https://cdn.example.org/play?token=1&mime=video%2Fwebm")
        assertNotNull(queryVideo)
        assertEquals(SiteAMediaKind.VIDEO, queryVideo?.kind)
        assertEquals("video/webm", queryVideo?.mimeType)

        val acceptVideo = SiteABrowserDetectionHelper.classifyInterceptedRequest(
            url = "https://cdn.example.org/media/stream_99",
            requestHeaders = mapOf("Accept" to "video/mp4,*/*")
        )
        assertNotNull(acceptVideo)
        assertEquals(SiteAMediaKind.VIDEO, acceptVideo?.kind)

        val segmentIgnored = SiteABrowserDetectionHelper.classifyInterceptedRequest("https://cdn.example.org/hls/seg-004.ts")
        assertNull("Individual HLS .ts chunks must not clutter Detected Media", segmentIgnored)
        val m4sIgnored = SiteABrowserDetectionHelper.classifyInterceptedRequest("https://cdn.example.org/dash/chunk-12.m4s")
        assertNull("Individual DASH .m4s chunks must not clutter Detected Media", m4sIgnored)

        // C. Blob MSE stream without exposed manifest/MP4 must NOT create a fake downloadable item and MUST emit diagnostic notice
        val blobOnlyJson = """
            {
              "media": [
                {"url": "blob:https://player.example.org/a1b2c3d4", "kind": "video", "mime": "", "width": 1280, "height": 720, "title": "Blob Player", "source": "video_element"},
                {"url": "https://player.example.org/poster.jpg", "kind": "image", "mime": "", "width": 640, "height": 360, "title": "Poster", "source": "img"}
              ],
              "hasBlobVideo": true,
              "hasIframePlayer": false
            }
        """.trimIndent()
        val blobParsed = SiteABrowserDetectionHelper.parseDomMonitorPayload(blobOnlyJson, "https://player.example.org/watch")
        assertTrue(blobParsed.items.none { it.url.startsWith("blob:") })
        assertEquals(1, blobParsed.items.size)
        assertEquals(SiteAMediaKind.IMAGE, blobParsed.items[0].kind)
        assertNotNull(blobParsed.diagnosticNotice)
        assertTrue(blobParsed.diagnosticNotice!!.contains("blob:", ignoreCase = true))

        // Verify diagnostic notice renders visibly in SiteABrowserPanel UI
        composeTestRule.setContent {
            MyApplicationTheme {
                SiteABrowserPanel(
                    urlInput = "https://player.example.org/watch",
                    isInspecting = false,
                    detectedMedia = blobParsed.items,
                    onUrlChanged = {},
                    onInspectUrl = {},
                    onBrowserMediaSniffed = {},
                    onDownloadMedia = { _, _ -> },
                    detectionNotice = blobParsed.diagnosticNotice
                )
            }
        }
        composeTestRule.onNodeWithTag("site_a_detected_list").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_detection_notice").assertIsDisplayed()
        composeTestRule.onNodeWithText("Detected Media (1)").assertIsDisplayed()
    }

    // 6. Adaptive streams (HLS .m3u8 with variants + separate audio, MPEG-DASH .mpd with separate audio+video, DRM block)
    @Test
    fun `scenario 6 - adaptive HLS and DASH streams detect variants, separate audio tracks, and DRM restrictions`() = runBlocking {
        val masterHls = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="English",LANGUAGE="en",URI="audio/en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,AUDIO="aac"
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4200000,RESOLUTION=1920x1080,AUDIO="aac"
            1080p/index.m3u8
        """.trimIndent()
        val dashMpd = """
            <MPD>
              <Period>
                <AdaptationSet mimeType="video/mp4" contentType="video">
                  <Representation id="v1080" width="1920" height="1080" bandwidth="3800000">
                    <BaseURL>v1080.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/mp4" contentType="audio">
                  <Representation id="a128" bandwidth="128000">
                    <BaseURL>a128.m4a</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val drmMpd = """
            <MPD><Period><AdaptationSet mimeType="video/mp4">
              <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
              <Representation id="1" bandwidth="1000000"/>
            </AdaptationSet></Period></MPD>
        """.trimIndent()

        val client = buildClient { req ->
            when (req.url.toString()) {
                "https://adaptive.example.org/hls/master.m3u8" ->
                    textResponse(req, 200, "application/vnd.apple.mpegurl", masterHls)
                "https://adaptive.example.org/dash/manifest.mpd" ->
                    textResponse(req, 200, "application/dash+xml", dashMpd)
                "https://adaptive.example.org/drm/manifest.mpd" ->
                    textResponse(req, 200, "application/dash+xml", drmMpd)
                else -> textResponse(req, 404, "text/plain", "not found")
            }
        }

        val inspector = SiteAMediaInspector(HttpMediaHelper(client))

        // Browser-sniffed HLS URL expanded to variants + separate audio metadata
        val sniffedHls = SiteADetectedMedia(
            id = "https://adaptive.example.org/hls/master.m3u8",
            url = "https://adaptive.example.org/hls/master.m3u8",
            title = "master.m3u8",
            kind = SiteAMediaKind.HLS_STREAM,
            mimeType = "application/vnd.apple.mpegurl"
        )
        val expandedHls = inspector.expandAdaptiveManifest(sniffedHls)
        assertTrue(expandedHls.size >= 3)
        assertEquals("1080p", expandedHls[0].resolutionLabel)
        assertTrue(expandedHls[0].hasSeparateAudioTrack)
        assertTrue(expandedHls[0].sourceDetail.orEmpty().contains("Separate Audio+Video"))

        // Browser-sniffed DASH URL expanded with separate Video + Audio auto-mux indicator
        val dashOutcome = inspector.inspectUrlDetailed("https://adaptive.example.org/dash/manifest.mpd")
        assertEquals(1, dashOutcome.items.size)
        val dashItem = dashOutcome.items[0]
        assertEquals(SiteAMediaKind.DASH_STREAM, dashItem.kind)
        assertEquals("1080p (1920x1080)", dashItem.resolutionLabel)
        assertTrue(dashItem.hasSeparateAudioTrack)
        assertTrue(dashItem.sourceDetail.orEmpty().contains("Separate Video + Audio"))
        assertFalse(dashItem.isDrmProtected)

        // DRM DASH stream is clearly flagged and never marked downloadable
        val drmOutcome = inspector.inspectUrlDetailed("https://adaptive.example.org/drm/manifest.mpd")
        assertEquals(1, drmOutcome.items.size)
        assertTrue(drmOutcome.items[0].isDrmProtected)
        assertNotNull(drmOutcome.diagnosticNotice)
        assertTrue(drmOutcome.diagnosticNotice!!.contains("Widevine", ignoreCase = true))
    }

    // 7. JS-rendered video page with only poster image falls back to yt-dlp instead of downloading poster JPG
    @Test
    fun `scenario 7 - site A falls back to ytDlpEngine when HTML only contains poster image`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val htmlWithPosterOnly = """
            <html>
              <head><title>Dynamic JS Video</title></head>
              <body>
                <img src="https://video.example.org/poster.jpg" />
                <div id="player"></div>
              </body>
            </html>
        """.trimIndent()
        val fakeMp4 = ByteArray(128).also {
            it[4] = 'f'.code.toByte(); it[5] = 't'.code.toByte(); it[6] = 'y'.code.toByte(); it[7] = 'p'.code.toByte()
        }
        val client = buildClient { req ->
            when (req.url.toString()) {
                "https://video.example.org/watch/99" -> textResponse(req, 200, "text/html", htmlWithPosterOnly)
                else -> bytesResponse(req, 200, "image/jpeg", byteArrayOf(1, 2, 3, 4))
            }
        }

        var ytGetInfoCalls = 0
        var ytExecuteCalls = 0
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                ytGetInfoCalls++
                return VideoInfoSnapshot(
                    id = "js99",
                    title = "Extracted JS Video",
                    durationSeconds = 12,
                    uploader = "Creator",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        com.example.downloader.VideoFormatSnapshot("720p", "mp4", 720, 1280, 1024L, "avc1", "mp4a", null)
                    )
                )
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                ytExecuteCalls++
                val outTpl = options.first { it.first == "-o" }.second!!
                File(File(outTpl).parentFile!!, "Extracted_JS_Video_js99.mp4").writeBytes(fakeMp4)
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val probeOk: (File) -> com.example.downloader.ProbedVideoMetrics = {
            com.example.downloader.ProbedVideoMetrics(1280, 720, hasVideo = true, hasAudio = true, durationMs = 12_000L)
        }
        val provider = SiteADownloaderProvider(
            YtDlpEngine(context, gateway, probeOk),
            HttpMediaHelper(client)
        )

        val meta = provider.fetchMetadata("https://video.example.org/watch/99", "Auto Detect").getOrThrow()
        assertEquals("Extracted JS Video", meta.title)
        assertEquals("video/mp4", meta.mimeType)
        assertEquals(1, ytGetInfoCalls)

        val workDir = File(context.cacheDir, "sitea_js_fallback_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = provider.download(
                taskId = "t-js-fallback",
                url = "https://video.example.org/watch/99",
                subCategory = "Auto Detect",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(1, ytExecuteCalls)
            assertEquals("mp4", res.artifacts.single().ext)
            assertEquals("video/mp4", res.artifacts.single().mimeType)
        } finally {
            workDir.deleteRecursively()
        }
    }

    // 8. Adaptive HLS download omits --http-chunk-size 10M and preserves custom headers
    @Test
    fun `scenario 8 - site A adaptive HLS disables chunked transfer and forwards custom headers`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manifest = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            720p/index.m3u8
        """.trimIndent()
        val fakeMp4 = ByteArray(128).also {
            it[4] = 'f'.code.toByte(); it[5] = 't'.code.toByte(); it[6] = 'y'.code.toByte(); it[7] = 'p'.code.toByte()
        }
        val client = buildClient { req ->
            textResponse(req, 200, "application/vnd.apple.mpegurl", manifest)
        }

        var capturedOptions: List<Pair<String, String?>> = emptyList()
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = noOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                capturedOptions = options
                val outTpl = options.first { it.first == "-o" }.second!!
                File(File(outTpl).parentFile!!, "stream_hls.mp4").writeBytes(fakeMp4)
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val probeOk: (File) -> com.example.downloader.ProbedVideoMetrics = {
            com.example.downloader.ProbedVideoMetrics(1280, 720, hasVideo = true, hasAudio = true, durationMs = 5_000L)
        }
        val provider = SiteADownloaderProvider(
            YtDlpEngine(context, gateway, probeOk),
            HttpMediaHelper(client)
        )
        val detected = SiteADetectedMedia(
            id = "https://cdn.example.org/live/master.m3u8",
            url = "https://cdn.example.org/live/master.m3u8",
            title = "Live Stream",
            kind = SiteAMediaKind.HLS_STREAM,
            mimeType = "application/vnd.apple.mpegurl",
            headers = mapOf(
                "Referer" to "https://player.example.org/",
                "User-Agent" to "CustomBrowserUA/1.0"
            )
        )

        val workDir = File(context.cacheDir, "sitea_hls_hdr_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = provider.downloadDetectedMedia(
                taskId = "t-hls-hdr",
                media = detected,
                resolution = VideoResolution.RES_720P,
                titleHint = "Live Stream",
                convertToMp4 = false,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals("mp4", res.artifacts.single().ext)
            assertFalse("Adaptive HLS must not pass --http-chunk-size", capturedOptions.any { it.first == "--http-chunk-size" })
            assertTrue(capturedOptions.any { it.first == "--concurrent-fragments" && it.second == "4" })
            assertTrue(capturedOptions.any { it.first == "--user-agent" && it.second == "CustomBrowserUA/1.0" })
            assertTrue(capturedOptions.any { it.first == "--add-header" && it.second == "Referer:https://player.example.org/" })
        } finally {
            workDir.deleteRecursively()
        }
    }
}
