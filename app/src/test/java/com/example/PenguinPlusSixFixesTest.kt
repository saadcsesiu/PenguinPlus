package com.example

import android.content.Context
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.example.converter.VideoConversionPlanner
import com.example.data.DownloadRepository
import com.example.downloader.ExtractorGateway
import com.example.downloader.FacebookDownloaderProvider
import com.example.downloader.HttpMediaHelper
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.XDownloaderProvider
import com.example.downloader.YtDlpEngine
import com.example.model.ConversionStrategy
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.ui.components.InteractiveSiteAWebView
import com.example.ui.components.safeDestroyWebView
import com.example.util.FfmpegRuntimeInstaller
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PenguinPlusSixFixesTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `ffmpeg runtime installer detects symlink text stubs and repairs ELF shared libs`() {
        val tempRoot = File(context.cacheDir, "ffmpeg_symlink_test_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        try {
            val zipFile = File(tempRoot, "libffmpeg.zip.so")
            val destDir = File(tempRoot, "ffmpeg_out")

            // Build synthetic ELF payload (must start with 0x7F ELF and be >= 1024 bytes)
            val elfPayload = ByteArray(2048) { idx ->
                when (idx) {
                    0 -> 0x7F.toByte()
                    1 -> 'E'.code.toByte()
                    2 -> 'L'.code.toByte()
                    3 -> 'F'.code.toByte()
                    else -> (idx % 251).toByte()
                }
            }

            val baos = ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("usr/lib/libavcodec.so.61.19.100"))
                zos.write(elfPayload)
                zos.closeEntry()

                // Symlink entry pointing to libavcodec.so.61.19.100
                zos.putNextEntry(ZipEntry("usr/lib/libavcodec.so.61"))
                zos.write("libavcodec.so.61.19.100".toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            val zipBytes = patchZipEntryAsUnixSymlink(baos.toByteArray(), "usr/lib/libavcodec.so.61")
            zipFile.writeBytes(zipBytes)

            // Simulate youtubedl-android ZipUtils bug: plant an ASCII text stub file at libavcodec.so.61
            val brokenStub = File(destDir, "usr/lib/libavcodec.so.61").apply {
                parentFile?.mkdirs()
                writeText("libavcodec.so.61.19.100")
            }
            assertFalse(
                "ASCII symlink stub must fail ELF shared-lib validation",
                FfmpegRuntimeInstaller.isValidSharedLibFile(brokenStub)
            )

            val ok = FfmpegRuntimeInstaller.ensurePackageExtracted(
                zipFile = zipFile,
                destDir = destDir,
                requiredLibs = listOf("usr/lib/libavcodec.so.61")
            )
            assertTrue("ensurePackageExtracted must repair stub into valid ELF library", ok)
            assertTrue(
                "Repaired libavcodec.so.61 must pass ELF shared-lib validation",
                FfmpegRuntimeInstaller.isValidSharedLibFile(File(destDir, "usr/lib/libavcodec.so.61"))
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `video conversion planner provides minimal SDR fallback args for HEVC when zscale or colorspace fail`() {
        val assessment = VideoConversionPlanner.assessConversionStrategy(
            videoCodec = "hevc",
            audioCodec = "aac",
            containerFormat = "mp4",
            width = 3840,
            height = 2160,
            isHdr = true,
            pixelFormat = "yuv420p10le"
        )
        assertEquals(ConversionStrategy.FULL_TRANSCODE, assessment.strategy)

        val fallbackArgs = VideoConversionPlanner.buildFfmpegArgs(
            inputPath = "/tmp/input_hevc.mp4",
            outputPath = "/tmp/output_sdr.mp4",
            strategy = ConversionStrategy.FULL_TRANSCODE,
            assessment = assessment,
            sourceFps = 60.0,
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020",
            colorSpace = "bt2020nc",
            audioChannels = 2,
            audioSampleRate = 48000,
            hasAudio = true,
            useHardwareEncoder = false,
            useModernFpsModeFlag = false,
            useFallbackColorspaceFilter = false,
            useMinimalSdrFilterFallback = true
        )
        val vf = fallbackArgs[fallbackArgs.indexOf("-vf") + 1]
        assertFalse("Minimal SDR fallback must skip zscale", vf.contains("zscale"))
        assertFalse("Minimal SDR fallback must skip colorspace filter", vf.contains("colorspace="))
        assertTrue("Minimal SDR fallback must convert to 8-bit yuv420p", vf.contains("format=yuv420p"))
        assertTrue("Legacy vsync flag should be emitted when useModernFpsModeFlag=false", fallbackArgs.contains("-vsync"))
    }

    @Test
    fun `facebook yt-dlp omits http-chunk-size 10M and retries contiguous on HTTP 400`() = runTest {
        val capturedOptions = mutableListOf<List<Pair<String, String?>>>()
        val gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "fb1", title = "FB Clip", durationSeconds = 12, uploader = "Page",
                thumbnail = null, ext = "mp4", directUrl = null, formats = emptyList()
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                capturedOptions.add(options)
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "fb_video.mp4").writeBytes(ByteArray(2048) { 0x22 })
                onProgress(100f, 0L, "[download] 100.0% of 2.00KiB")
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(context, gateway)
        val workDir = File(context.cacheDir, "fb_chunk_test_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = engine.download(
                taskId = "fb_task_1",
                url = "https://www.facebook.com/watch/?v=123456789",
                platform = PlatformType.FACEBOOK,
                subCategory = "Watch Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = "FB Video",
                workDir = workDir,
                onProgress = {}
            )
            assertEquals(1, res.artifacts.size)
            assertTrue(capturedOptions.isNotEmpty())
            assertFalse(
                "Facebook downloads must omit --http-chunk-size 10M to avoid HTTP 400 CDN rejections",
                capturedOptions.first().any { it.first == "--http-chunk-size" }
            )
        } finally {
            workDir.deleteRecursively()
        }

        // Verify HTTP 400 also triggers non-chunked retry on non-Facebook platforms
        var attempts = 0
        val retryOptions = mutableListOf<List<Pair<String, String?>>>()
        val retryGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = gateway.getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                attempts++
                retryOptions.add(options)
                if (attempts == 1) {
                    throw IOException("ERROR: unable to download video data: HTTP Error 400: Bad Request")
                }
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!
                dir.mkdirs()
                File(dir, "ok.mp4").writeBytes(ByteArray(2048) { 0x33 })
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }
        val retryWorkDir = File(context.cacheDir, "http400_retry_test_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = YtDlpEngine(context, retryGateway).download(
                taskId = "retry_400_task",
                url = "https://example.org/video",
                platform = PlatformType.SITE_B,
                subCategory = "Video",
                resolution = VideoResolution.RES_720P,
                titleHint = "Clip",
                workDir = retryWorkDir,
                onProgress = {}
            )
            assertEquals(1, res.artifacts.size)
            assertEquals(2, attempts)
            assertTrue(retryOptions[0].any { it.first == "--http-chunk-size" })
            assertFalse(
                "Retry after HTTP 400 must disable --http-chunk-size",
                retryOptions[1].any { it.first == "--http-chunk-size" }
            )
        } finally {
            retryWorkDir.deleteRecursively()
        }
    }

    @Test
    fun `facebook html extractor extracts relay HD video urls and rejects thumbnails`() {
        val helper = HttpMediaHelper(OkHttpClient())
        val fbProvider = FacebookDownloaderProvider(YtDlpEngine(context, NoOpGateway()), helper)

        val relayHtml = """
            <html>
              <head>
                <meta property="og:image" content="https://scontent.xx.fbcdn.net/v/thumb.jpg" />
              </head>
              <script>
                {"playable_url":"https:\/\/video.xx.fbcdn.net\/sd_video.mp4?efg=123","playable_url_quality_hd":"https:\/\/video.xx.fbcdn.net\/hd_video.mp4?efg=456"}
              </script>
            </html>
        """.trimIndent()

        val candidates = fbProvider.extractVideoCandidatesFromFacebookHtml(relayHtml)
        assertTrue(candidates.isNotEmpty())
        assertEquals("https://video.xx.fbcdn.net/hd_video.mp4?efg=456", candidates.first().url)
        assertTrue(candidates.all { it.mimeType.startsWith("video/") })
        assertEquals(
            "https://www.facebook.com/watch/?v=12345",
            fbProvider.canonicalizeFacebookHost("https://m.facebook.com/watch/?v=12345")
        )
    }

    @Test
    fun `x downloader extracts syndication mp4 variants and strictly rejects video thumbnails`() {
        val helper = HttpMediaHelper(OkHttpClient())
        val xProvider = XDownloaderProvider(YtDlpEngine(context, NoOpGateway()), helper)

        val syndicationJson = """
            {
              "text": "Orbital booster landing",
              "mediaDetails": [
                {
                  "type": "video",
                  "media_url_https": "https://pbs.twimg.com/ext_tw_video_thumb/180/pu/img/thumb.jpg",
                  "video_info": {
                    "variants": [
                      { "content_type": "application/x-mpegURL", "url": "https://video.twimg.com/ext_tw_video/180/pu/pl/master.m3u8" },
                      { "bitrate": 832000, "content_type": "video/mp4", "url": "https://video.twimg.com/ext_tw_video/180/pu/vid/720x1280/low.mp4" },
                      { "bitrate": 2176000, "content_type": "video/mp4", "url": "https://video.twimg.com/ext_tw_video/180/pu/vid/1080x1920/hd.mp4" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val hdItems = xProvider.extractSyndicationMediaItems(syndicationJson, VideoResolution.RES_1080P, "Videos & GIFs")
        assertEquals(1, hdItems.size)
        assertEquals("https://video.twimg.com/ext_tw_video/180/pu/vid/1080x1920/hd.mp4", hdItems[0].url)
        assertEquals("video/mp4", hdItems[0].mimeType)

        val sdItems = xProvider.extractSyndicationMediaItems(syndicationJson, VideoResolution.RES_360P, "Videos & GIFs")
        assertEquals(1, sdItems.size)
        assertEquals("https://video.twimg.com/ext_tw_video/180/pu/vid/720x1280/low.mp4", sdItems[0].url)

        // Ensure OpenGraph thumbnail URLs are rejected when Videos & GIFs or All Media seeks video
        val thumbCandidate = HttpMediaHelper.HttpStreamCandidate(
            url = "https://pbs.twimg.com/ext_tw_video_thumb/180000/pu/img/poster.jpg",
            mimeType = "image/jpeg"
        )
        val videoFiltered = xProvider.filterPublicPageCandidates(listOf(thumbCandidate), "Videos & GIFs")
        assertTrue("Video thumbnail image must NOT pass video filter", videoFiltered.isEmpty())

        val allMediaFiltered = xProvider.filterPublicPageCandidates(listOf(thumbCandidate), "All Media")
        assertTrue("Video thumbnail image must NOT be downloaded even in All Media fallback", allMediaFiltered.isEmpty())

        assertTrue(xProvider.computeSyndicationToken("1800000000000000000").isNotBlank())
    }

    @Test
    fun `site a safeDestroyWebView detaches webview and clears parent without crashing`() {
        val parent = FrameLayout(context)
        val webView = InteractiveSiteAWebView(context)
        parent.addView(webView)
        assertEquals(1, parent.childCount)
        assertNotNull(webView.parent)

        safeDestroyWebView(webView)

        assertEquals("safeDestroyWebView must detach WebView from its parent container before destroy", 0, parent.childCount)
    }

    @Test
    fun `download repository catches runtime Errors cleanly instead of crashing process`() {
        val failingGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = NoOpGateway().getInfo(url, options)
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                throw UnsatisfiedLinkError("Simulated broken native libffmpeg link")
            }
            override fun destroyProcess(processId: String) = true
        }

        val repo = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = failingGateway)
        val started = repo.startDownload(
            platform = PlatformType.SITE_A,
            url = "https://example.com/stream/playlist.m3u8",
            subCategory = "HLS / DASH",
            resolution = VideoResolution.RES_720P,
            title = "Crash Resilience Test"
        )
        assertTrue(started)

        val deadline = System.currentTimeMillis() + 5000L
        while (repo.activeDownloads.value.isNotEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        assertTrue("Active download should clear after Error is caught", repo.activeDownloads.value.isEmpty())
        assertTrue("Failed history should record caught Error reason", repo.downloadHistory.value.isNotEmpty())
        assertFalse(repo.downloadHistory.value.first().isSuccess)
    }

    private class NoOpGateway : ExtractorGateway {
        override fun ensureInitialized(context: Context) {}
        override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
            id = "noop", title = "Sample", durationSeconds = 10, uploader = "Tester",
            thumbnail = null, ext = "mp4", directUrl = null, formats = emptyList()
        )
        override fun executeDownload(
            url: String,
            processId: String,
            options: List<Pair<String, String?>>,
            onProgress: (Float, Long, String) -> Unit
        ) = 1
        override fun destroyProcess(processId: String) = true
    }

    private fun patchZipEntryAsUnixSymlink(rawZip: ByteArray, entryName: String): ByteArray {
        val out = rawZip.copyOf()
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        while (pos + 46 <= out.size) {
            if (buf.getInt(pos) == 0x02014b50) {
                val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
                val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
                val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
                if (pos + 46 + nameLen <= out.size) {
                    val name = String(out, pos + 46, nameLen, StandardCharsets.UTF_8)
                    if (name == entryName) {
                        buf.putShort(pos + 4, 0x031E.toShort()) // Unix host OS (3), zip 3.0
                        buf.putInt(pos + 38, (0xA1FF shl 16))  // S_IFLNK | 0777
                    }
                    pos += 46 + nameLen + extraLen + commentLen
                    continue
                }
            }
            pos++
        }
        return out
    }
}
