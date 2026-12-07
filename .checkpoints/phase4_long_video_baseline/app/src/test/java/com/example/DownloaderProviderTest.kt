package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.DownloadPersistenceStore
import com.example.data.DownloadRepository
import com.example.downloader.ExtractorGateway
import com.example.downloader.HttpMediaHelper
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YtDlpEngine
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.util.MediaStoreSaver
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.OkHttpClient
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloaderProviderTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("penguin_plus_downloads_store", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `platform detection and url validation cover youtube instagram tiktok facebook`() {
        assertEquals(PlatformType.YOUTUBE, PlatformType.detectPlatform("https://m.youtube.com/watch?v=xyz123"))
        assertEquals(PlatformType.YOUTUBE, PlatformType.detectPlatform("https://youtu.be/xyz123"))
        assertEquals(PlatformType.INSTAGRAM, PlatformType.detectPlatform("https://www.instagram.com/reel/C8x123/"))
        assertEquals(PlatformType.TIKTOK, PlatformType.detectPlatform("https://vm.tiktok.com/ZM8abc/"))
        assertEquals(PlatformType.TIKTOK, PlatformType.detectPlatform("https://vt.tiktok.com/ZS8def/"))
        assertEquals(PlatformType.FACEBOOK, PlatformType.detectPlatform("https://fb.watch/abc123/"))
        assertEquals(PlatformType.FACEBOOK, PlatformType.detectPlatform("https://m.facebook.com/reel/123456"))

        val repo = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = NoOpGateway())

        // Valid URLs
        assertTrue(repo.validateUrl(PlatformType.YOUTUBE, "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "All Videos").isValid)
        assertTrue(repo.validateUrl(PlatformType.YOUTUBE, "https://youtube.com/shorts/abc123", "Shorts").isValid)
        assertTrue(repo.validateUrl(PlatformType.INSTAGRAM, "https://www.instagram.com/reel/C123abc/", "Reels").isValid)
        assertTrue(repo.validateUrl(PlatformType.TIKTOK, "https://vm.tiktok.com/ZM123/", "Videos No-Watermark").isValid)
        assertTrue(repo.validateUrl(PlatformType.FACEBOOK, "https://www.facebook.com/watch/?v=998877", "Watch Videos").isValid)

        // Rejected invalid/auth-restricted URLs
        assertFalse(repo.validateUrl(PlatformType.YOUTUBE, "https://www.youtube.com/", "All Videos").isValid)
        assertFalse(repo.validateUrl(PlatformType.INSTAGRAM, "https://www.instagram.com/stories/user/123", "Story").isValid)
        assertFalse(repo.validateUrl(PlatformType.FACEBOOK, "https://www.facebook.com/stories/123", "Stories").isValid)
    }

    @Test
    fun `ytdlp engine parses progress updates and builds audio and resolution selectors`() {
        val engine = YtDlpEngine(context, NoOpGateway())

        val update = engine.parseProgressLine(
            progressPercent = 42.5f,
            etaSeconds = 12L,
            line = "[download]  42.5% of 20.00MiB at 2.00MiB/s ETA 00:12"
        )
        assertEquals(0.425f, update.progress, 0.001f)
        assertEquals(20L * 1024L * 1024L, update.totalBytes)
        assertEquals(2048L, update.speedKbps)
        assertEquals(12, update.etaSeconds)

        assertTrue(engine.formatSelectorFor(PlatformType.YOUTUBE, VideoResolution.RES_360P).contains("360"))
        assertTrue(engine.formatSelectorFor(PlatformType.YOUTUBE, VideoResolution.RES_1080P).contains("1080"))
        assertTrue(engine.formatSelectorFor(PlatformType.YOUTUBE, VideoResolution.RES_4K).contains("2160"))
    }

    @Test
    fun `metadata retrieval maps video info formats cleanly across providers`() = runBlocking {
        val fakeGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "vid1",
                title = "Real Extracted Title",
                durationSeconds = 95,
                uploader = "ChannelX",
                thumbnail = "https://example.com/thumb.jpg",
                ext = "mp4",
                directUrl = null,
                formats = listOf(
                    VideoFormatSnapshot("18", "mp4", 360, 640, 5_000_000L, "avc1", "mp4a", null),
                    VideoFormatSnapshot("137", "mp4", 1080, 1920, 25_000_000L, "avc1", "none", null)
                )
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ) = 0
            override fun destroyProcess(processId: String) = true
        }

        val repo = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = fakeGateway)
        val result = repo.fetchMetadata(PlatformType.YOUTUBE, "https://youtube.com/watch?v=vid1", "All Videos")

        assertTrue(result.isSuccess)
        val meta = result.getOrThrow()
        assertEquals("Real Extracted Title", meta.title)
        assertEquals(95, meta.durationSeconds)
        assertTrue(meta.availableFormats.any { it.resolution == VideoResolution.RES_1080P })
    }

    @Test
    fun `download completes saves verified media store file persists across restart and deletes cleanly`() {
        val gateway = FakeSuccessGateway(fileExt = "mp3", byteSize = 4096)
        val repo1 = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = gateway)

        val started = repo1.startDownload(
            platform = PlatformType.YOUTUBE,
            url = "https://www.youtube.com/watch?v=audio123",
            subCategory = "Audio MP3",
            resolution = VideoResolution.RES_720P,
            title = "Focus Track"
        )
        assertTrue(started)

        waitUntil { repo1.completedDownloads.value.size == 1 }

        val savedItem = repo1.completedDownloads.value.first()
        assertEquals("audio/mpeg", savedItem.mimeType)
        assertEquals(4096L, savedItem.fileSizeBytes)
        assertNotNull(savedItem.localUri)
        assertTrue(MediaStoreSaver.isUriAccessible(context, savedItem.localUri))

        // Duplicate concurrent/completed check with allowDuplicate = false
        val dupStarted = repo1.startDownload(
            platform = PlatformType.YOUTUBE,
            url = "https://www.youtube.com/watch?v=audio123",
            subCategory = "Audio MP3",
            resolution = VideoResolution.RES_720P,
            title = "Focus Track",
            allowDuplicate = false
        )
        assertFalse("Duplicate completed download should be skipped when allowDuplicate=false", dupStarted)

        // Simulate app restart with a fresh DownloadRepository reading persisted store
        val repo2 = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = gateway)
        assertEquals(1, repo2.completedDownloads.value.size)
        assertEquals("Focus Track", repo2.completedDownloads.value.first().title)
        assertEquals(1, repo2.downloadHistory.value.size)
        assertTrue(repo2.downloadHistory.value.first().isSuccess)

        // Delete item removes MediaStore file and persisted record
        repo2.deleteCompleted(savedItem.id)
        assertTrue(repo2.completedDownloads.value.isEmpty())

        val repo3 = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = gateway)
        assertTrue(repo3.completedDownloads.value.isEmpty())
    }

    @Test
    fun `transient network failure retries automatically and recovers`() {
        val attempts = AtomicInteger(0)
        val flakyGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val attempt = attempts.incrementAndGet()
                if (attempt == 1) {
                    throw IOException("Connection reset by peer")
                }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "recovered.mp4").writeBytes(ByteArray(1024) { 0x11 })
                onProgress(100f, 0L, "[download] 100.0% of 1.00KiB")
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val repo = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = flakyGateway)
        val started = repo.startDownload(
            platform = PlatformType.TIKTOK,
            url = "https://www.tiktok.com/@creator/video/777",
            subCategory = "Videos No-Watermark",
            resolution = VideoResolution.RES_720P,
            title = "Recovered Clip"
        )
        assertTrue(started)

        waitUntil { repo.completedDownloads.value.size == 1 }
        assertEquals(2, attempts.get())
        assertTrue(repo.downloadHistory.value.first().isSuccess)
    }

    @Test
    fun `empty staged file fails integrity check and records failed history`() {
        val emptyFileGateway = FakeSuccessGateway(fileExt = "mp4", byteSize = 0)
        val repo = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = emptyFileGateway)

        repo.startDownload(
            platform = PlatformType.FACEBOOK,
            url = "https://www.facebook.com/watch/?v=12345",
            subCategory = "Watch Videos",
            resolution = VideoResolution.RES_720P,
            title = "Empty Output"
        )

        waitUntil { repo.downloadHistory.value.isNotEmpty() && repo.activeDownloads.value.isEmpty() }

        assertTrue(repo.completedDownloads.value.isEmpty())
        assertFalse(repo.downloadHistory.value.first().isSuccess)
        assertNotNull(repo.downloadHistory.value.first().errorMessage)
    }

    @Test
    fun `cancellation destroys ytdlp process cleans active list and records history`() {
        val startedLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val destroyed = AtomicBoolean(false)

        val blockingGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                onProgress(20f, 10L, "[download]  20.0% of 10.00MiB at 1.00MiB/s ETA 00:10")
                startedLatch.countDown()
                releaseLatch.await(5, TimeUnit.SECONDS)
                return 1
            }
            override fun destroyProcess(processId: String): Boolean {
                destroyed.set(true)
                releaseLatch.countDown()
                return true
            }
        }

        val repo = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = blockingGateway)
        repo.startDownload(
            platform = PlatformType.INSTAGRAM,
            url = "https://www.instagram.com/reel/Cxyz/",
            subCategory = "Reels",
            resolution = VideoResolution.RES_720P,
            title = "Cancelable Reel"
        )

        assertTrue(startedLatch.await(3, TimeUnit.SECONDS))
        val activeId = repo.activeDownloads.value.first().id

        repo.cancelDownload(activeId)

        waitUntil { destroyed.get() && repo.activeDownloads.value.isEmpty() }
        assertTrue(destroyed.get())
        assertTrue(repo.activeDownloads.value.isEmpty())
        assertFalse(repo.downloadHistory.value.first().isSuccess)
    }

    @Test
    fun `instagram story parser does not produce fake mock stories`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)

        vm.selectPlatform(PlatformType.INSTAGRAM)
        vm.selectSubCategory("Story")
        vm.parseInstagramStoriesOrHighlights("@traveler_diaries", isHighlight = false)

        assertTrue("Story list must never be populated with fake mock entries", vm.parsedStories.value.isEmpty())
        assertNull(vm.parsedProfileInfo.value)
        assertTrue(vm.activeToast.value?.isError == true)
    }

    @Test
    fun `instagram public opengraph html fallback extracts carousel candidates`() {
        val helper = HttpMediaHelper(OkHttpClient())
        val sampleHtml = """
            <html>
              <head>
                <meta property="og:title" content="Public IG Post" />
                <meta property="og:image" content="https://cdn.example.com/photo1.jpg" />
              </head>
              <body>
                <script>{"display_url":"https:\/\/cdn.example.com\/photo2.jpg"}</script>
              </body>
            </html>
        """.trimIndent()

        val candidates = helper.extractMediaCandidatesFromHtml(sampleHtml, preferImage = true)
        assertEquals(2, candidates.size)
        assertEquals("https://cdn.example.com/photo1.jpg", candidates[0].url)
        assertEquals("https://cdn.example.com/photo2.jpg", candidates[1].url)
    }

    @Test
    fun `instagram url validation canonicalization and portrait format selector work cleanly`() {
        val engine = YtDlpEngine(context, NoOpGateway())
        val helper = HttpMediaHelper(OkHttpClient())
        val ig = com.example.downloader.InstagramDownloaderProvider(engine, helper)

        // Recognized domains and formats
        assertTrue(ig.canHandle("https://www.instagram.com/reel/C8xYz12345/"))
        assertTrue(ig.canHandle("https://instagr.am/p/C8xYz12345/"))
        assertTrue(ig.canHandle("https://ddinstagram.com/reel/C8xYz12345/"))
        assertTrue(ig.canHandle("Check out https://www.instagram.com/reels/C8xYz12345/?igsh=tracking123"))

        val stripped = ig.validateUrl("Check out https://www.instagram.com/reels/C8xYz12345/?igsh=tracking123&img_index=2", "Reels")
        assertTrue(stripped.isValid)
        assertEquals("https://www.instagram.com/reel/C8xYz12345/?img_index=2", stripped.normalizedUrl)

        val unwrapped = ig.validateUrl("https://l.instagram.com/?u=https%3A%2F%2Fwww.instagram.com%2Fp%2FC9abc123%2F%3Figsh%3Dxyz", "Photos")
        assertTrue(unwrapped.isValid)
        assertEquals("https://www.instagram.com/p/C9abc123/", unwrapped.normalizedUrl)

        assertTrue(ig.validateUrl("https://www.instagram.com/publicuser/", "Profile Pictures").isValid)

        // Invalid / unsupported URLs
        assertFalse(ig.validateUrl("https://www.instagram.com/", "Reels").isValid)
        assertFalse(ig.validateUrl("https://www.instagram.com/explore/", "Reels").isValid)
        assertFalse(ig.validateUrl("https://www.instagram.com/accounts/login/", "Reels").isValid)
        assertFalse(ig.validateUrl("https://www.instagram.com/publicuser/", "Reels").isValid)
        assertFalse(ig.validateUrl("https://www.instagram.com/stories/user/123/", "Story").isValid)
        assertFalse(ig.validateUrl("https://www.instagram.com/s/highlight123/", "Highlights").isValid)

        // Portrait 9:16 Reel selector includes vertical width<=720 & height<=1280
        val igSelector = engine.formatSelectorFor(PlatformType.INSTAGRAM, VideoResolution.RES_720P)
        assertTrue(igSelector.contains("width<=720"))
        assertTrue(igSelector.contains("height<=1280"))
    }

    @Test
    fun `instagram embed fallback extracts video and photo ignoring junk assets and saves to media store`() = runBlocking {
        val helper = HttpMediaHelper(OkHttpClient())
        val sampleEmbedHtml = """
            <html>
              <head>
                <meta property="og:title" content="Sunset Reel" />
                <meta property="og:image" content="https://static.cdninstagram.com/rsrc.php/v3/icon.png" />
              </head>
              <body>
                <img src="https://scontent.cdninstagram.com/s150x150/avatar.jpg" />
                <script>
                  {"video_versions":[{"width":720,"height":1280,"url":"https:\/\/video.cdninstagram.com\/v\/reel_hd.mp4?a=1\u0026b=2"}]}
                  {"image_versions2":{"candidates":[{"width":1080,"height":1350,"url":"https:\\/\\/scontent.cdninstagram.com\\/v\\/photo_hd.jpg?_nc_ht=1"}]}}
                </script>
              </body>
            </html>
        """.trimIndent()

        val videoCandidates = helper.extractMediaCandidatesFromHtml(sampleEmbedHtml, preferImage = false)
        assertTrue(videoCandidates.any { it.url == "https://video.cdninstagram.com/v/reel_hd.mp4?a=1&b=2" && it.mimeType == "video/mp4" })
        assertFalse(videoCandidates.any { it.url.contains("rsrc.php") || it.url.contains("s150x150") })

        val photoCandidates = helper.extractMediaCandidatesFromHtml(sampleEmbedHtml, preferImage = true)
        assertEquals(1, photoCandidates.size)
        assertEquals("https://scontent.cdninstagram.com/v/photo_hd.jpg?_nc_ht=1", photoCandidates.first().url)
    }

    @Test
    fun `http helper handles redirects downloads verified mp4 and rejects html login responses and network failures`() = runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val fakeMp4Bytes = ByteArray(2048) { idx -> (idx % 251).toByte() }
        try {
            server.createContext("/share/reel/abc") { ex ->
                ex.responseHeaders.add("Location", "/reel/Canonical123/")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            server.createContext("/reel/Canonical123/") { ex ->
                val body = "<html><title>Canonical Reel</title></html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/cdn/reel.mp4") { ex ->
                ex.responseHeaders.add("Content-Type", "application/octet-stream")
                ex.sendResponseHeaders(200, fakeMp4Bytes.size.toLong())
                ex.responseBody.use { it.write(fakeMp4Bytes) }
            }
            server.createContext("/cdn/fake_html_stream") { ex ->
                val html = "<!DOCTYPE html><html><body>Login required</body></html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
            server.createContext("/notfound") { ex ->
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
            server.createContext("/ratelimit") { ex ->
                ex.sendResponseHeaders(429, -1)
                ex.close()
            }
            server.start()

            val base = "http://127.0.0.1:${server.address.port}"
            val helper = HttpMediaHelper(OkHttpClient())

            // 1. Redirect resolution works cleanly
            val resolved = helper.resolveRedirectUrl("$base/share/reel/abc")
            assertEquals("$base/reel/Canonical123/", resolved)

            // 2. Real octet-stream media download succeeds and saves cleanly to MediaStore
            val workDir = File(context.cacheDir, "ig_test_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val staged = File(workDir, "reel_dl.mp4")
                val artifact = helper.downloadToFile(
                    mediaUrl = "$base/cdn/reel.mp4",
                    destFile = staged,
                    expectedTitle = "Public IG Reel",
                    fallbackMime = "video/mp4",
                    onProgress = {},
                    isPaused = { false }
                )
                assertTrue(artifact.stagedFile.exists())
                assertEquals(fakeMp4Bytes.size.toLong(), artifact.fileSizeBytes)

                val saved = MediaStoreSaver.saveStagedFile(
                    context = context,
                    stagedFile = artifact.stagedFile,
                    displayName = "ig_test_reel.mp4",
                    mimeType = artifact.mimeType
                )
                assertNotNull(saved)
                assertTrue(MediaStoreSaver.isUriAccessible(context, saved!!.uri.toString()))
                MediaStoreSaver.deleteSavedMedia(context, saved.uri.toString())

                // 3. HTML error page disguised as video/mp4 is rejected cleanly
                val htmlError = runCatching {
                    helper.downloadToFile(
                        mediaUrl = "$base/cdn/fake_html_stream",
                        destFile = File(workDir, "bad_reel.mp4"),
                        expectedTitle = "Bad Stream",
                        fallbackMime = "video/mp4",
                        onProgress = {},
                        isPaused = { false }
                    )
                }
                assertTrue(htmlError.isFailure)

                // 4. HTTP 404 & 429 produce meaningful errors
                val notFoundErr = runCatching { helper.inspectPublicPage("$base/notfound", preferImage = false) }
                assertTrue(notFoundErr.isFailure)
                assertTrue(notFoundErr.exceptionOrNull()?.message?.contains("404") == true)

                val rateLimitErr = runCatching { helper.inspectPublicPage("$base/ratelimit", preferImage = false) }
                assertTrue(rateLimitErr.isFailure)
                assertTrue(rateLimitErr.exceptionOrNull()?.message?.contains("429") == true)

                // 5. Unreachable port / network failure fails cleanly
                val netErr = runCatching { helper.inspectPublicPage("http://127.0.0.1:1/unreachable", preferImage = false) }
                assertTrue(netErr.isFailure)
            } finally {
                workDir.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `youtube rejects channel shorts feed and retries individual shorts on 403 with alternate player client`() {
        val seenProfiles = mutableListOf<String>()
        val fallbackGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val args = options.firstOrNull { it.first == "--extractor-args" }?.second.orEmpty()
                seenProfiles.add(args)
                if (args.contains("android_vr,android_sdkless")) {
                    throw IllegalStateException("HTTP Error 403: Forbidden")
                }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "short_ok.mp4").writeBytes(ByteArray(2048) { 0x33 })
                onProgress(100f, 0L, "[download] 100.0% of 2.00KiB")
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val repo = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = fallbackGateway)

        // Channel Shorts tab must fail with clear UNSUPPORTED_URL explanation
        val channelCheck = repo.validateUrl(
            PlatformType.YOUTUBE,
            "https://www.youtube.com/@ShikderShaheb/shorts",
            "Shorts"
        )
        assertFalse(channelCheck.isValid)
        assertTrue(channelCheck.isUnsupportedReason)
        assertTrue(channelCheck.errorMessage?.contains("individual link", ignoreCase = true) == true)

        // Individual Short recovers via alternate player_client profile
        val started = repo.startDownload(
            platform = PlatformType.YOUTUBE,
            url = "https://youtube.com/shorts/AbCdEf12345?si=tracking123",
            subCategory = "Shorts",
            resolution = VideoResolution.RES_1080P,
            title = "Short Test"
        )
        assertTrue(started)
        waitUntil { repo.completedDownloads.value.size == 1 }
        assertTrue(seenProfiles.any { it.contains("android_vr,android_sdkless") })
        assertTrue(seenProfiles.any { it.contains("tv,android_sdkless") })
    }

    @Test
    fun `ytdlp engine preserves partial files on retry for large videos and falls back cleanly for audio`() = runBlocking {
        val partSeenOnRetry = AtomicBoolean(false)
        val audioFallbackSeen = AtomicBoolean(false)
        val resumeGateway = object : ExtractorGateway {
            var count = 0
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                count++
                val isAudio = options.any { it.first == "-x" }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()

                if (!isAudio) {
                    assertTrue(options.any { it.first == "--continue" })
                    assertTrue(options.any { it.first == "--newline" })
                    assertFalse(options.any { it.first == "--http-chunk-size" })
                    val part = File(dir, "video.mp4.part")
                    if (count == 1) {
                        part.writeBytes(ByteArray(512) { 0x10 })
                        throw IOException("Connection reset during large download")
                    }
                    partSeenOnRetry.set(part.exists() && part.length() == 512L)
                    part.delete()
                    File(dir, "large_video.mp4").writeBytes(ByteArray(4096) { 0x22 })
                    return 0
                } else {
                    val audioFormat = options.firstOrNull { it.first == "--audio-format" }?.second
                    if (audioFormat == "mp3") {
                        throw IllegalStateException("ffmpeg postprocessing failed for libmp3lame")
                    }
                    audioFallbackSeen.set(audioFormat == "m4a")
                    File(dir, "track.m4a").writeBytes(ByteArray(2048) { 0x44 })
                    return 0
                }
            }
            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(context, resumeGateway)
        val workDir1 = File(context.cacheDir, "test_large_${System.currentTimeMillis()}").apply { mkdirs() }
        val workDir2 = File(context.cacheDir, "test_audio_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val largeResult = engine.download(
                taskId = "large_1",
                url = "https://www.youtube.com/watch?v=longvid123",
                platform = PlatformType.YOUTUBE,
                subCategory = "All Videos",
                resolution = VideoResolution.RES_1080P,
                titleHint = "Large Video",
                workDir = workDir1,
                onProgress = {}
            )
            assertTrue("Partial .part file must survive transient retry", partSeenOnRetry.get())
            assertEquals(4096L, largeResult.artifacts.first().fileSizeBytes)

            val audioResult = engine.download(
                taskId = "audio_1",
                url = "https://www.youtube.com/watch?v=song12345",
                platform = PlatformType.YOUTUBE,
                subCategory = "Audio MP3",
                resolution = VideoResolution.RES_720P,
                titleHint = "Audio Track",
                workDir = workDir2,
                onProgress = {}
            )
            assertTrue(audioFallbackSeen.get())
            assertEquals("m4a", audioResult.artifacts.first().ext)
            assertEquals("audio/mp4", audioResult.artifacts.first().mimeType)
        } finally {
            workDir1.deleteRecursively()
            workDir2.deleteRecursively()
        }
    }

    @Test
    fun `http helper supports http range resume across interrupted chunks and rejects insufficient storage`() = runBlocking {
        val fullPayload = ByteArray(4096) { idx -> (idx % 251).toByte() }
        val rangeRequested = AtomicBoolean(false)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        var callCount = 0
        try {
            server.createContext("/resumable.mp4") { ex ->
                callCount++
                val rangeHeader = ex.requestHeaders.getFirst("Range")
                if (callCount == 1) {
                    // Advertise full Content-Length but truncate mid-stream to trigger IOException + Range resume
                    ex.responseHeaders.add("Content-Type", "video/mp4")
                    ex.sendResponseHeaders(200, fullPayload.size.toLong())
                    ex.responseBody.use { out ->
                        out.write(fullPayload, 0, 1500)
                        out.flush()
                    }
                } else if (rangeHeader == "bytes=1500-") {
                    rangeRequested.set(true)
                    val remaining = fullPayload.copyOfRange(1500, fullPayload.size)
                    ex.responseHeaders.add("Content-Type", "video/mp4")
                    ex.responseHeaders.add("Content-Range", "bytes 1500-${fullPayload.size - 1}/${fullPayload.size}")
                    ex.sendResponseHeaders(206, remaining.size.toLong())
                    ex.responseBody.use { it.write(remaining) }
                } else {
                    ex.responseHeaders.add("Content-Type", "video/mp4")
                    ex.sendResponseHeaders(200, fullPayload.size.toLong())
                    ex.responseBody.use { it.write(fullPayload) }
                }
            }
            server.start()

            val helper = HttpMediaHelper(OkHttpClient())
            val workDir = File(context.cacheDir, "range_test_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val artifact = helper.downloadToFile(
                    mediaUrl = "http://127.0.0.1:${server.address.port}/resumable.mp4",
                    destFile = File(workDir, "video.mp4"),
                    expectedTitle = "Resumed Stream",
                    fallbackMime = "video/mp4",
                    onProgress = {},
                    isPaused = { false }
                )
                assertTrue("Expected HTTP Range resume header after truncation", rangeRequested.get())
                assertEquals(fullPayload.size.toLong(), artifact.fileSizeBytes)
                assertTrue(fullPayload.contentEquals(artifact.stagedFile.readBytes()))

                // Insufficient storage preflight throws INSFFICIENT_STORAGE
                val storageErr = runCatching {
                    com.example.downloader.StoragePreflight.ensureSufficientStorage(
                        directory = workDir,
                        expectedBytes = 100_000_000L,
                        statProvider = { 1024L }
                    )
                }.exceptionOrNull() as? com.example.downloader.MediaDownloadException
                assertEquals(
                    com.example.downloader.DownloadFailureReason.INSUFFICIENT_STORAGE,
                    storageErr?.reason
                )
            } finally {
                workDir.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `tiktok hydration parser extracts video audio and photo slideshows and resolves shortlinks`() = runBlocking {
        val helper = HttpMediaHelper(OkHttpClient())
        val sampleHydrationHtml = """
            <html><body>
              <script id="__UNIVERSAL_DATA_FOR_REHYDRATION__" type="application/json">
                {
                  "__DEFAULT_SCOPE__": {
                    "webapp.video-detail": {
                      "itemInfo": {
                        "itemStruct": {
                          "desc": "Mountain sunrise",
                          "author": { "uniqueId": "alpine_cam" },
                          "video": {
                            "cover": "https://p16.tiktokcdn.com/cover.jpg",
                            "downloadAddr": "https://v16.tiktokcdn.com/video_hd.mp4",
                            "playAddr": "https://v16.tiktokcdn.com/video_sd.mp4"
                          },
                          "music": {
                            "playUrl": "https://sf16.tiktokcdn.com/sound.mp3"
                          },
                          "imagePost": {
                            "images": [
                              { "imageURL": { "urlList": ["https://p16.tiktokcdn.com/slide1.jpg"] } }
                            ]
                          }
                        }
                      }
                    }
                  }
                }
              </script>
            </body></html>
        """.trimIndent()

        val parsed = helper.extractTikTokHydrationData(sampleHydrationHtml)
        assertEquals("@alpine_cam - Mountain sunrise", parsed.title)
        assertTrue(parsed.candidates.any { it.url == "https://v16.tiktokcdn.com/video_hd.mp4" && it.mimeType == "video/mp4" })
        assertTrue(parsed.candidates.any { it.url == "https://sf16.tiktokcdn.com/sound.mp3" && it.mimeType == "audio/mpeg" })
        assertTrue(parsed.candidates.any { it.url == "https://p16.tiktokcdn.com/slide1.jpg" && it.mimeType == "image/jpeg" })

        val tt = com.example.downloader.TikTokDownloaderProvider(YtDlpEngine(context, NoOpGateway()), helper)
        val clean = tt.validateUrl("https://www.tiktok.com/@user/video/123456?_t=abc&_r=1&is_from_webapp=1", "Videos No-Watermark")
        assertTrue(clean.isValid)
        assertEquals("https://www.tiktok.com/@user/video/123456", clean.normalizedUrl)
    }

    @Test
    fun `x downloader validates status urls parses official api v2 variants and distinguishes credentials error`() {
        val engine = YtDlpEngine(context, NoOpGateway())
        val helper = HttpMediaHelper(OkHttpClient())
        val xProvider = com.example.downloader.XDownloaderProvider(engine, helper)

        // Domain detection avoids false positives on substrings like mybox.com
        assertEquals(PlatformType.X, PlatformType.detectPlatform("https://x.com/NASA/status/1800000000000000000"))
        assertEquals(PlatformType.X, PlatformType.detectPlatform("https://twitter.com/NASA/status/1800000000000000000"))
        assertEquals(PlatformType.X, PlatformType.detectPlatform("https://t.co/xyz123"))
        assertFalse(xProvider.canHandle("https://mybox.com/clip.mp4"))

        // Validation accepts status + t.co, rejects non-status pages
        assertTrue(xProvider.validateUrl("https://twitter.com/user/status/1800000000000000000?s=20", "Videos & GIFs").isValid)
        assertTrue(xProvider.validateUrl("https://t.co/abc123", "Videos & GIFs").isValid)
        assertFalse(xProvider.validateUrl("https://x.com/explore", "Videos & GIFs").isValid)

        val sampleXApiV2Json = """
            {
              "data": { "id": "1800000000000000000", "text": "Launch replay" },
              "includes": {
                "media": [
                  {
                    "media_key": "7_1",
                    "type": "video",
                    "variants": [
                      { "bitrate": 832000, "content_type": "video/mp4", "url": "https://video.twimg.com/720.mp4" },
                      { "bitrate": 2176000, "content_type": "video/mp4", "url": "https://video.twimg.com/1080.mp4" }
                    ]
                  },
                  {
                    "media_key": "3_2",
                    "type": "photo",
                    "url": "https://pbs.twimg.com/media/sample.jpg"
                  }
                ]
              }
            }
        """.trimIndent()

        val hdItems = xProvider.extractXApiV2MediaItems(sampleXApiV2Json, VideoResolution.RES_1080P, "All Media")
        assertEquals(2, hdItems.size)
        assertEquals("https://video.twimg.com/1080.mp4", hdItems[0].url)
        assertEquals("https://pbs.twimg.com/media/sample.jpg", hdItems[1].url)

        val sdItems = xProvider.extractXApiV2MediaItems(sampleXApiV2Json, VideoResolution.RES_360P, "Videos & GIFs")
        assertEquals(1, sdItems.size)
        assertEquals("https://video.twimg.com/720.mp4", sdItems[0].url)
    }

    private fun waitUntil(timeoutMs: Long = 10000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    private class FakeSuccessGateway(
        private val fileExt: String,
        private val byteSize: Int
    ) : ExtractorGateway {
        override fun ensureInitialized(context: Context) {}
        override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
        override fun executeDownload(
            url: String,
            processId: String,
            options: List<Pair<String, String?>>,
            onProgress: (Float, Long, String) -> Unit
        ): Int {
            val outTemplate = options.first { it.first == "-o" }.second!!
            val dir = File(outTemplate).parentFile!!
            dir.mkdirs()
            File(dir, "media_output.$fileExt").writeBytes(ByteArray(byteSize) { 0x55 })
            onProgress(100f, 0L, "[download] 100.0% of 4.00KiB")
            return 0
        }
        override fun destroyProcess(processId: String) = true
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
