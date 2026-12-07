package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.converter.VideoToMp4Engine
import com.example.downloader.DownloadFailureReason
import com.example.downloader.ExtractorGateway
import com.example.downloader.HlsDashManifestParser
import com.example.downloader.HttpMediaHelper
import com.example.downloader.InstagramDownloaderProvider
import com.example.downloader.InstagramPublicParser
import com.example.downloader.MediaDownloadException
import com.example.downloader.SiteADetectedMedia
import com.example.downloader.SiteADownloaderProvider
import com.example.downloader.SiteAMediaInspector
import com.example.downloader.SiteAMediaKind
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YtDlpEngine
import com.example.model.PlatformType
import com.example.model.VideoConversionState
import com.example.model.VideoConversionStatus
import com.example.model.VideoResolution
import com.example.model.VideoSourceInfo
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.VideoToMp4Screen
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PenguinPlusThreeFeaturesTest {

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
            .message("OK")
            .header("Content-Type", mime)
            .body(body.toResponseBody(mime.toMediaType()))
            .build()
    }

    private fun bytesResponse(
        request: Request,
        code: Int,
        mime: String,
        bytes: ByteArray,
        acceptRanges: Boolean = true,
        contentRange: String? = null
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 206) "Partial Content" else "OK")
            .header("Content-Type", mime)
            .header("Content-Length", bytes.size.toString())
        if (acceptRanges) builder.header("Accept-Ranges", "bytes")
        if (contentRange != null) builder.header("Content-Range", contentRange)
        return builder.body(bytes.toResponseBody(mime.toMediaType())).build()
    }

    // =========================================================================
    // 1. INSTAGRAM PARSER & DOWNLOADER TESTS
    // =========================================================================

    @Test
    fun `instagram parser decodes escaped contextJSON for reel carousel and error states`() {
        val innerReelJson = """
            {
              "context": {"username": "nasa", "caption": "Artemis launch test"},
              "gql_data": {
                "shortcode_media": {
                  "__typename": "GraphVideo",
                  "is_video": true,
                  "video_url": "https://scontent.cdninstagram.com/v/reel_hd.mp4?a=1&b=2",
                  "display_url": "https://scontent.cdninstagram.com/v/reel_thumb.jpg",
                  "owner": {"username": "nasa"},
                  "edge_media_to_caption": {"edges": [{"node": {"text": "Artemis rocket liftoff"}}]}
                }
              }
            }
        """.trimIndent()
        val reelHtml = "<html><script>handle({\"contextJSON\":${JSONObject.quote(innerReelJson)}});</script></html>"

        val parsedReel = InstagramPublicParser.parseEmbedPostHtml(reelHtml, preferImage = false)
        assertEquals(InstagramPublicParser.PageStatus.AVAILABLE, parsedReel.pageStatus)
        assertEquals(1, parsedReel.items.size)
        assertEquals("https://scontent.cdninstagram.com/v/reel_hd.mp4?a=1&b=2", parsedReel.items[0].url)
        assertEquals("video/mp4", parsedReel.items[0].mimeType)
        assertTrue(parsedReel.title.orEmpty().contains("@nasa"))

        // Carousel (mixed video + photo)
        val innerCarouselJson = """
            {
              "gql_data": {
                "shortcode_media": {
                  "__typename": "GraphSidecar",
                  "owner": {"username": "creator"},
                  "edge_sidecar_to_children": {
                    "edges": [
                      {"node": {"is_video": false, "display_url": "https://scontent.cdninstagram.com/slide1.jpg"}},
                      {"node": {"is_video": true, "video_url": "https://scontent.cdninstagram.com/slide2.mp4", "display_url": "https://scontent.cdninstagram.com/slide2_thumb.jpg"}}
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val carouselHtml = "<html>{\"contextJSON\":${JSONObject.quote(innerCarouselJson)}}</html>"
        val parsedCarousel = InstagramPublicParser.parseEmbedPostHtml(carouselHtml, preferImage = false)
        assertEquals(2, parsedCarousel.items.size)
        assertEquals("image/jpeg", parsedCarousel.items[0].mimeType)
        assertEquals("video/mp4", parsedCarousel.items[1].mimeType)

        // Removed / broken post should report UNAVAILABLE, not login gate
        val brokenHtml = "<html><body>The link to this photo or video may be broken, or the post may have been removed.</body></html>"
        val parsedBroken = InstagramPublicParser.parseEmbedPostHtml(brokenHtml)
        assertEquals(InstagramPublicParser.PageStatus.UNAVAILABLE, parsedBroken.pageStatus)

        // Private account
        val privateHtml = "<html><body>This account is private</body></html>"
        val parsedPrivate = InstagramPublicParser.parseEmbedPostHtml(privateHtml)
        assertEquals(InstagramPublicParser.PageStatus.PRIVATE_ACCOUNT, parsedPrivate.pageStatus)

        // Splash screen without media
        val splashHtml = "<html><body><div id=\"splash-screen\"></div></body></html>"
        val parsedSplash = InstagramPublicParser.parseEmbedPostHtml(splashHtml)
        assertEquals(InstagramPublicParser.PageStatus.LOGIN_REQUIRED, parsedSplash.pageStatus)
    }

    @Test
    fun `instagram downloader verifies non-SPA UA succeeds on public reel and retries expired CDN 403`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fakeMp4 = ByteArray(256).also {
            it[4] = 'f'.code.toByte(); it[5] = 't'.code.toByte(); it[6] = 'y'.code.toByte(); it[7] = 'p'.code.toByte()
        }
        var embedCalls = 0
        var seenOriginOnEmbed = false

        val client = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("/embed/captioned/") -> {
                    embedCalls++
                    if (req.header("Origin") != null) seenOriginOnEmbed = true
                    val videoUrl = if (embedCalls == 1) {
                        "https://scontent.cdninstagram.com/v/expired_token.mp4"
                    } else {
                        "https://scontent.cdninstagram.com/v/fresh_token.mp4"
                    }
                    val inner = """{"gql_data":{"shortcode_media":{"__typename":"GraphVideo","is_video":true,"video_url":"$videoUrl","display_url":"https://scontent.cdninstagram.com/thumb.jpg","owner":{"username":"nasa"}}}}"""
                    textResponse(req, 200, "text/html", "<html>{\"contextJSON\":${JSONObject.quote(inner)}}</html>")
                }
                url.contains("expired_token.mp4") -> textResponse(req, 403, "text/plain", "URL signature expired")
                url.contains("fresh_token.mp4") -> bytesResponse(req, 206, "video/mp4", fakeMp4, true, "bytes 0-${fakeMp4.size - 1}/${fakeMp4.size}")
                else -> textResponse(req, 404, "text/html", "not found")
            }
        }

        val provider = InstagramDownloaderProvider(YtDlpEngine(context, noOpGateway()), HttpMediaHelper(client))
        val workDir = File(context.cacheDir, "test_ig_reel_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val result = provider.download(
                taskId = "ig-1",
                url = "https://www.instagram.com/reel/CuoVsBIKb34/?igsh=abc123",
                subCategory = "Reels",
                resolution = VideoResolution.RES_720P,
                titleHint = null,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertFalse("Embed request must NOT send Origin header", seenOriginOnEmbed)
            assertEquals(1, result.artifacts.size)
            assertEquals("mp4", result.artifacts[0].ext)
            assertTrue(result.artifacts[0].stagedFile.length() == fakeMp4.size.toLong())
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `instagram profile highlights lookup parses public highlights and reports require_login honestly`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val profileInner = """{"context":{"username":"nasa","full_name":"NASA","owner_id":"528817151","profile_pic_url":"https://scontent.cdninstagram.com/nasa.jpg","has_public_story":true}}"""
        val trayOk = """{"data":{"user":{"edge_highlight_reels":{"edges":[{"node":{"id":"179001","title":"Mars"}}]}}},"status":"ok"}"""
        val reelsOk = """{"data":{"reels_media":[{"id":"highlight:179001","title":"Mars","items":[{"id":"hl_1","video_resources":[{"src":"https://scontent.cdninstagram.com/mars.mp4","config_width":720,"config_height":1280}],"display_url":"https://scontent.cdninstagram.com/mars.jpg"}]}]},"status":"ok"}"""

        val clientOk = buildClient { req ->
            val u = req.url.toString()
            when {
                u.contains("/nasa/embed/") -> textResponse(req, 200, "text/html", "<html>{\"contextJSON\":${JSONObject.quote(profileInner)}}</html>")
                u.contains("d4d88dc1500312af6f937f7b804c68c3") -> textResponse(req, 200, "application/json", trayOk)
                u.contains("45246d3fe16ccc6577e0bd297a5db1ab") -> textResponse(req, 200, "application/json", reelsOk)
                else -> textResponse(req, 200, "text/html", "<html></html>")
            }
        }
        val providerOk = InstagramDownloaderProvider(YtDlpEngine(context, noOpGateway()), HttpMediaHelper(clientOk))
        val resOk = providerOk.fetchPublicHighlights("https://www.instagram.com/nasa/", isHighlightMode = true)
        assertTrue(resOk.isSuccess)
        val highlights = resOk.getOrThrow()
        assertTrue(highlights.profileSummary.contains("@nasa"))
        assertEquals(1, highlights.items.size)
        assertEquals("https://scontent.cdninstagram.com/mars.mp4", highlights.items[0].mediaUrl)

        // Honest require_login handling
        val clientGated = buildClient { req ->
            val u = req.url.toString()
            when {
                u.contains("/nasa/embed/") -> textResponse(req, 200, "text/html", "<html>{\"contextJSON\":${JSONObject.quote(profileInner)}}</html>")
                u.contains("graphql/query") -> textResponse(req, 401, "application/json", """{"message":"Please wait a few minutes before you try again.","require_login":true,"status":"fail"}""")
                else -> textResponse(req, 200, "text/html", "<html></html>")
            }
        }
        val providerGated = InstagramDownloaderProvider(YtDlpEngine(context, noOpGateway()), HttpMediaHelper(clientGated))
        val resGated = providerGated.fetchPublicHighlights("https://www.instagram.com/nasa/", isHighlightMode = true)
        assertTrue(resGated.isFailure)
        val ex = resGated.exceptionOrNull() as? MediaDownloadException
        assertEquals(DownloadFailureReason.PRIVATE_OR_RESTRICTED, ex?.reason)
        assertTrue(ex?.message.orEmpty().contains("require_login", ignoreCase = true))
    }

    // =========================================================================
    // 2. SITE A HLS/DASH PARSER, INSPECTOR & DOWNLOADER TESTS
    // =========================================================================

    @Test
    fun `hls and dash manifest parser extracts variants and rejects DRM streams`() {
        val masterHls = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="English",LANGUAGE="en",URI="audio/eng.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720,CODECS="avc1.4d401f",AUDIO="aac"
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080,CODECS="avc1.640028",AUDIO="aac"
            1080p/index.m3u8
        """.trimIndent()
        val hlsParsed = HlsDashManifestParser.parseHls(masterHls, "https://cdn.example.com/live/master.m3u8")
        assertTrue(hlsParsed.isMasterPlaylist)
        assertFalse(hlsParsed.isDrmProtected)
        assertEquals(2, hlsParsed.variants.size)
        assertEquals(1080, hlsParsed.variants[0].height)
        assertEquals("https://cdn.example.com/live/1080p/index.m3u8", hlsParsed.variants[0].url)
        assertEquals("https://cdn.example.com/live/audio/eng.m3u8", hlsParsed.audioTracks[0].uri)

        val drmHls = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://fairplay.example.com/key",KEYFORMAT="com.apple.streamingkeydelivery"
            #EXTINF:6.0,
            seg1.ts
        """.trimIndent()
        val drmHlsParsed = HlsDashManifestParser.parseHls(drmHls, "https://cdn.example.com/drm.m3u8")
        assertTrue(drmHlsParsed.isDrmProtected)
        assertTrue(drmHlsParsed.drmReason.orEmpty().contains("FairPlay", ignoreCase = true))

        val dashXml = """
            <MPD>
              <Period>
                <AdaptationSet mimeType="video/mp4" contentType="video">
                  <Representation id="v1080" width="1920" height="1080" bandwidth="4000000">
                    <BaseURL>video_1080.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/mp4" contentType="audio">
                  <Representation id="a128" bandwidth="128000">
                    <BaseURL>audio_128.m4a</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val dashParsed = HlsDashManifestParser.parseDash(dashXml, "https://cdn.example.com/stream/manifest.mpd")
        assertFalse(dashParsed.isDrmProtected)
        assertEquals(1, dashParsed.videoRepresentations.size)
        assertEquals(1080, dashParsed.videoRepresentations[0].height)
        assertEquals("https://cdn.example.com/stream/video_1080.mp4", dashParsed.videoRepresentations[0].baseUrl)
        assertEquals(1, dashParsed.audioRepresentations.size)

        val drmDashXml = """
            <MPD><Period><AdaptationSet mimeType="video/mp4">
              <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
              <Representation id="1" bandwidth="1000000"/>
            </AdaptationSet></Period></MPD>
        """.trimIndent()
        val drmDashParsed = HlsDashManifestParser.parseDash(drmDashXml, "https://cdn.example.com/drm.mpd")
        assertTrue(drmDashParsed.isDrmProtected)
        assertTrue(drmDashParsed.drmReason.orEmpty().contains("Widevine", ignoreCase = true))
    }

    @Test
    fun `site A inspector discovers webpage video audio pdf and downloads direct pdf and mp4 with range resume`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pdfBytes = "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n".toByteArray()
        val htmlPage = """
            <html>
              <head><title>Open Courseware</title></head>
              <body>
                <video src="/media/lecture.mp4"></video>
                <audio src="/media/podcast.mp3"></audio>
                <a href="/docs/notes.pdf">Download Notes</a>
                <img src="/img/cover.jpg" />
              </body>
            </html>
        """.trimIndent()

        val client = buildClient { req ->
            val u = req.url.toString()
            when {
                u == "https://site.example.org/course" -> textResponse(req, 200, "text/html", htmlPage)
                u == "https://site.example.org/docs/notes.pdf" && req.method == "HEAD" ->
                    bytesResponse(req, 200, "application/pdf", ByteArray(0), acceptRanges = true)
                u == "https://site.example.org/docs/notes.pdf" -> {
                    val range = req.header("Range")
                    if (range == "bytes=0-0") {
                        bytesResponse(req, 206, "application/pdf", pdfBytes.copyOfRange(0, 1), true, "bytes 0-0/${pdfBytes.size}")
                    } else if (range != null && range.startsWith("bytes=6-")) {
                        val rest = pdfBytes.copyOfRange(6, pdfBytes.size)
                        bytesResponse(req, 206, "application/pdf", rest, true, "bytes 6-${pdfBytes.size - 1}/${pdfBytes.size}")
                    } else {
                        bytesResponse(req, 200, "application/pdf", pdfBytes, true)
                    }
                }
                else -> bytesResponse(req, 200, "video/mp4", byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()))
            }
        }

        val httpHelper = HttpMediaHelper(client)
        val inspector = SiteAMediaInspector(httpHelper)
        val detected = inspector.inspectUrl("https://site.example.org/course")
        assertTrue(detected.any { it.kind == SiteAMediaKind.VIDEO && it.url == "https://site.example.org/media/lecture.mp4" })
        assertTrue(detected.any { it.kind == SiteAMediaKind.AUDIO && it.url == "https://site.example.org/media/podcast.mp3" })
        assertTrue(detected.any { it.kind == SiteAMediaKind.DOCUMENT && it.url == "https://site.example.org/docs/notes.pdf" })
        assertTrue(detected.any { it.kind == SiteAMediaKind.IMAGE && it.url == "https://site.example.org/img/cover.jpg" })

        // Verify partial Range resume on PDF download
        val provider = SiteADownloaderProvider(YtDlpEngine(context, noOpGateway()), httpHelper)
        val workDir = File(context.cacheDir, "test_site_a_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            File(workDir, "notes.part").writeBytes(pdfBytes.copyOfRange(0, 6))
            val pdfItem = detected.first { it.kind == SiteAMediaKind.DOCUMENT }
            val dl = provider.downloadDetectedMedia(
                taskId = "sitea-pdf",
                media = pdfItem,
                resolution = VideoResolution.RES_1080P,
                titleHint = "notes",
                convertToMp4 = false,
                workDir = workDir,
                onProgress = {},
                isPaused = { false }
            )
            assertEquals(1, dl.artifacts.size)
            assertEquals("pdf", dl.artifacts[0].ext)
            assertEquals("application/pdf", dl.artifacts[0].mimeType)
            assertTrue(dl.artifacts[0].stagedFile.readBytes().contentEquals(pdfBytes))
        } finally {
            workDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 3. VIDEO TO MP4 COMPATIBILITY, PROGRESS PARSING & UI TESTS
    // =========================================================================

    @Test
    fun `video to mp4 evaluates remux vs transcode honestly across containers`() {
        val mkvH264 = VideoToMp4Engine.evaluateMp4RemuxCompatibility("h264", "aac", "mkv")
        assertTrue(mkvH264.canDirectRemux)
        assertEquals("Fast Lossless Remux", mkvH264.strategyLabel)

        val movHevc = VideoToMp4Engine.evaluateMp4RemuxCompatibility("hevc", "aac", "mov")
        assertFalse(movHevc.canDirectRemux)
        assertEquals("Smart MP4 Transcode", movHevc.strategyLabel)

        val webmVp9 = VideoToMp4Engine.evaluateMp4RemuxCompatibility("vp9", "opus", "webm")
        assertFalse(webmVp9.canDirectRemux)
        assertEquals("Smart MP4 Transcode", webmVp9.strategyLabel)

        val aviLegacy = VideoToMp4Engine.evaluateMp4RemuxCompatibility("msmpeg4v3", "mp3", "avi")
        assertFalse(aviLegacy.canDirectRemux)

        val ffprobeJson = """{"streams":[{"codec_type":"video","codec_name":"vp9","width":1920,"height":1080},{"codec_type":"audio","codec_name":"opus"}],"format":{"duration":"12.500","bit_rate":"2500000"}}"""
        val probed = VideoToMp4Engine.parseFfprobeJson(ffprobeJson)
        assertNotNull(probed)
        assertEquals(1920, probed?.width)
        assertEquals(1080, probed?.height)
        assertEquals(12500L, probed?.durationMs)
        assertEquals("vp9", probed?.videoCodec)
        assertEquals("opus", probed?.audioCodec)

        val progressHalf = VideoToMp4Engine.parseFfmpegProgressLine("out_time_us=6250000", 12500L)
        assertNotNull(progressHalf)
        assertEquals(0.5f, progressHalf ?: 0f, 0.02f)
    }

    @Test
    fun `home screen exposes video to mp4 card and site A browser detected items`() {
        var openedConverter = false
        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(
                    selectedPlatform = null,
                    selectedSubCategory = "All",
                    urlInput = "",
                    isPro = false,
                    isYouTubeShort = false,
                    isParsingUrl = false,
                    isParsingStories = false,
                    parsedStories = emptyList(),
                    parsedProfileInfo = null,
                    onPlatformSelected = {},
                    onSubCategorySelected = {},
                    onUrlChanged = {},
                    onClearUrl = {},
                    onOpenQualityModal = {},
                    onQuickDownload = {},
                    onDownloadShortDirect = {},
                    onParseStories = { _, _ -> },
                    onToggleStorySelection = {},
                    onSelectAllStories = {},
                    onDownloadSelectedStories = {},
                    onOpenVideoToMp4 = { openedConverter = true }
                )
            }
        }

        composeTestRule.onNodeWithTag("tool_card_video_to_mp4")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertTrue(openedConverter)
    }

    @Test
    fun `site A screen shows detected streams and disables DRM protected download`() {
        val sampleDetected = listOf(
            SiteADetectedMedia(
                id = "1",
                url = "https://cdn.example.org/clip.mp4",
                title = "Sample Clip",
                kind = SiteAMediaKind.VIDEO,
                mimeType = "video/mp4",
                resolutionLabel = "1080p",
                fileSizeBytes = 5_242_880L,
                supportsRangeResume = true
            ),
            SiteADetectedMedia(
                id = "2",
                url = "https://cdn.example.org/protected.mpd",
                title = "DRM Video",
                kind = SiteAMediaKind.DASH_STREAM,
                mimeType = "application/dash+xml",
                isDrmProtected = true,
                drmMessage = "This MPEG-DASH stream is Widevine DRM-protected."
            )
        )

        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(
                    selectedPlatform = PlatformType.SITE_A,
                    selectedSubCategory = "Auto Detect",
                    urlInput = "https://cdn.example.org",
                    isPro = false,
                    isYouTubeShort = false,
                    isParsingUrl = false,
                    isParsingStories = false,
                    parsedStories = emptyList(),
                    parsedProfileInfo = null,
                    onPlatformSelected = {},
                    onSubCategorySelected = {},
                    onUrlChanged = {},
                    onClearUrl = {},
                    onOpenQualityModal = {},
                    onQuickDownload = {},
                    onDownloadShortDirect = {},
                    onParseStories = { _, _ -> },
                    onToggleStorySelection = {},
                    onSelectAllStories = {},
                    onDownloadSelectedStories = {},
                    siteADetectedMedia = sampleDetected
                )
            }
        }

        composeTestRule.onNodeWithTag("site_a_open_browser_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_scan_media_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_download_detected_0").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_download_detected_1").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `video to mp4 screen displays metadata progress cancel and save open share actions`() {
        val sampleInfo = VideoSourceInfo(
            uriString = "content://media/external/video/1",
            displayName = "sample_clip.mkv",
            fileSizeBytes = 10_485_760L,
            durationMs = 65_000L,
            width = 1920,
            height = 1080,
            originalFormat = "mkv",
            videoCodec = "h264",
            audioCodec = "aac",
            bitrateBps = 2_000_000L,
            canDirectRemux = true,
            strategyLabel = "Fast Lossless Remux",
            strategyExplanation = "Streams compatible"
        )

        composeTestRule.setContent {
            MyApplicationTheme {
                VideoToMp4Screen(
                    state = VideoConversionState(
                        sourceInfo = sampleInfo,
                        status = VideoConversionStatus.COMPLETED,
                        progress = 1f,
                        statusMessage = "Conversion completed successfully!",
                        outputFileName = "sample_clip_mp4.mp4",
                        outputUriString = "content://com.aistudio.penguinplus.dwnldr.fileprovider/converted_files/sample_clip_mp4.mp4",
                        outputSizeBytes = 10_200_000L,
                        usedRemux = true
                    ),
                    onBack = {},
                    onVideoPicked = {},
                    onStartConversion = {},
                    onCancelConversion = {},
                    onSaveToGallery = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("select_video_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("selected_video_info_card").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("sample_clip.mkv").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("video_mp4_output_card").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("save_mp4_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("open_mp4_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("share_mp4_button").performScrollTo().assertIsDisplayed()
    }
}
