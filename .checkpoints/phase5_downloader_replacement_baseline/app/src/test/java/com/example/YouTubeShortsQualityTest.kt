package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.DownloadPersistenceStore
import com.example.data.DownloadRepository
import com.example.downloader.ExtractorGateway
import com.example.downloader.MediaDimensionProbe
import com.example.downloader.MediaFormatOption
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.ResolvedMediaMetadata
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YtDlpEngine
import com.example.model.DownloadHistoryItem
import com.example.model.DownloadItem
import com.example.model.DownloadStatus
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.ui.screens.DownloadsScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class YouTubeShortsQualityTest {

    @get:Rule
    val composeTestRule = createComposeRule()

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
    fun `portrait shorts format selector supports 1080x1920 without breaking regular video selector`() {
        val engine = YtDlpEngine(context, emptyGateway())

        // Regular All Videos selector stays height-bounded for existing behavior
        val regular1080 = engine.formatSelectorFor(PlatformType.YOUTUBE, VideoResolution.RES_1080P)
        assertTrue(regular1080.startsWith("bestvideo[height<=1080]"))

        // Shorts selector handles portrait 9:16 dimensions (width<=1080, height<=2400) and preferred itag+audio
        val shorts1080 = engine.formatSelectorForShorts(
            resolution = VideoResolution.RES_1080P,
            preferredFormatId = "299",
            preferredAudioId = "140"
        )
        assertTrue(shorts1080.contains("299+140"))
        assertTrue(shorts1080.contains("bestvideo[width<=1080][height<=2400]+bestaudio[ext=m4a]"))
        assertTrue(shorts1080.contains("bestvideo[height<=1080][width<=2400]+bestaudio[ext=m4a]"))

        val info = VideoInfoSnapshot(
            id = "short123",
            title = "Vertical Short Clip",
            durationSeconds = 32,
            uploader = "Creator",
            thumbnail = null,
            ext = "mp4",
            directUrl = null,
            formats = listOf(
                VideoFormatSnapshot("18", "mp4", 640, 360, 2_000_000L, "avc1.42001E", "mp4a.40.2", null),
                VideoFormatSnapshot("135", "mp4", 854, 480, 3_500_000L, "avc1.4d401f", "none", null),
                VideoFormatSnapshot("136", "mp4", 1280, 720, 6_000_000L, "avc1.4d401f", "none", null),
                VideoFormatSnapshot("248", "webm", 1920, 1080, 11_000_000L, "vp9", "none", null),
                VideoFormatSnapshot("137", "mp4", 1920, 1080, 12_000_000L, "avc1.640028", "none", null),
                VideoFormatSnapshot("140", "m4a", 0, 0, 500_000L, "none", "mp4a.40.2", null)
            )
        )

        val options = engine.buildShortsFormatOptions(info)
        assertEquals(4, options.size)
        assertEquals(VideoResolution.RES_1080P, options[0].resolution)
        assertEquals("137", options[0].formatId)
        assertEquals("140", options[0].audioFormatId)
        assertTrue(options[0].requiresMerge)
        assertEquals("1080×1920", options[0].exactDimensionLabel)
        assertEquals(12_500_000L, options[0].fileSizeBytes)

        assertEquals(VideoResolution.RES_720P, options[1].resolution)
        assertEquals("720×1280", options[1].exactDimensionLabel)

        assertEquals(VideoResolution.RES_360P, options[3].resolution)
        assertFalse(options[3].requiresMerge)
    }

    @Test
    fun `youtube provider upgrades past android_web 360p fallback to deliver verified 1080p short`() = runBlocking {
        val fakeGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second.orEmpty()
                return if (client.contains("android,web")) {
                    // Simulate android,web missing PO token -> only progressive 360p format 18
                    VideoInfoSnapshot(
                        id = "shortHd1",
                        title = "Crisp Dance Short",
                        durationSeconds = 20,
                        uploader = "Studio",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(
                            VideoFormatSnapshot("18", "mp4", 640, 360, 1_800_000L, "avc1", "mp4a", null)
                        )
                    )
                } else {
                    // tv,mweb / android_vr exposes full 1080p adaptive stream + m4a audio
                    VideoInfoSnapshot(
                        id = "shortHd1",
                        title = "Crisp Dance Short",
                        durationSeconds = 20,
                        uploader = "Studio",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = null,
                        formats = listOf(
                            VideoFormatSnapshot("18", "mp4", 640, 360, 1_800_000L, "avc1", "mp4a", null),
                            VideoFormatSnapshot("136", "mp4", 1280, 720, 5_000_000L, "avc1", "none", null),
                            VideoFormatSnapshot("137", "mp4", 1920, 1080, 10_000_000L, "avc1", "none", null),
                            VideoFormatSnapshot("140", "m4a", 0, 0, 400_000L, "none", "mp4a", null)
                        )
                    )
                }
            }

            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second.orEmpty()
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                val tagFile = if (client.contains("android,web")) "low_360.mp4" else "hd_1080.mp4"
                File(dir, tagFile).writeBytes(ByteArray(4096) { 0x1A })
                onProgress(100f, 0L, "[download] 100.0% of 4.00KiB")
                return 0
            }

            override fun destroyProcess(processId: String) = true
        }

        val probe: (File) -> ProbedVideoMetrics = { file ->
            if (file.name.contains("low_360")) {
                ProbedVideoMetrics(width = 360, height = 640, hasVideo = true, hasAudio = true, durationMs = 20_000L)
            } else {
                ProbedVideoMetrics(width = 1080, height = 1920, hasVideo = true, hasAudio = true, durationMs = 20_000L)
            }
        }

        val repo = DownloadRepository(
            context = context,
            scope = TestScope(UnconfinedTestDispatcher()),
            extractorGateway = fakeGateway,
            mediaProbe = probe
        )

        val meta = repo.fetchMetadata(PlatformType.YOUTUBE, "https://www.youtube.com/shorts/shortHd1234", "Shorts").getOrThrow()
        assertTrue(meta.availableFormats.any { it.resolution == VideoResolution.RES_1080P && it.exactDimensionLabel == "1080×1920" })

        val topOption = meta.availableFormats.first { it.resolution == VideoResolution.RES_1080P }
        val started = repo.startYouTubeShortDownload(
            url = "https://www.youtube.com/shorts/shortHd1234",
            resolution = topOption.resolution,
            preferredFormatId = topOption.formatId,
            preferredAudioId = topOption.audioFormatId,
            title = meta.title
        )
        assertTrue(started)

        waitUntil { repo.completedDownloads.value.size == 1 }

        val saved = repo.completedDownloads.value.first()
        assertEquals(VideoResolution.RES_1080P, saved.resolution)
        assertEquals(1080, saved.actualWidth)
        assertEquals(1920, saved.actualHeight)
        assertEquals("1080p Full HD (1080×1920)", saved.verifiedResolutionLabel)
        assertNull(saved.resolutionNote)

        val history = repo.downloadHistory.value.first()
        assertTrue(history.isSuccess)
        assertEquals(VideoResolution.RES_1080P, history.resolution)
        assertEquals(1080, history.actualWidth)
        assertEquals(1920, history.actualHeight)
    }

    @Test
    fun `verified output reports real 720p resolution honestly when 1080p is unavailable`() {
        val gateway720Only = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "short720",
                title = "720p Source Short",
                durationSeconds = 15,
                uploader = "Creator",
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
                File(dir, "only_720.mp4").writeBytes(ByteArray(3072) { 0x2B })
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val probe720: (File) -> ProbedVideoMetrics = {
            ProbedVideoMetrics(width = 720, height = 1280, hasVideo = true, hasAudio = true, durationMs = 15_000L)
        }

        val repo = DownloadRepository(
            context = context,
            scope = TestScope(UnconfinedTestDispatcher()),
            extractorGateway = gateway720Only,
            mediaProbe = probe720
        )

        val started = repo.startYouTubeShortDownload(
            url = "https://youtube.com/shorts/Only720Short",
            resolution = VideoResolution.RES_1080P,
            title = "720p Source Short"
        )
        assertTrue(started)
        waitUntil { repo.completedDownloads.value.size == 1 }

        val saved = repo.completedDownloads.value.first()
        assertEquals(VideoResolution.RES_720P, saved.resolution)
        assertEquals(720, saved.actualWidth)
        assertEquals(1280, saved.actualHeight)
        assertTrue(saved.resolutionNote.orEmpty().contains("720p HD"))
        assertTrue(saved.resolutionNote.orEmpty().contains("720×1280"))
    }

    @Test
    fun `missing audio track after merge fails gracefully instead of saving silent short`() {
        val silentGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "silent", title = "Silent", durationSeconds = 10, uploader = null,
                thumbnail = null, ext = "mp4", directUrl = null, formats = emptyList()
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "muted_1080.mp4").writeBytes(ByteArray(2048) { 0x3C })
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val silentProbe: (File) -> ProbedVideoMetrics = {
            ProbedVideoMetrics(width = 1080, height = 1920, hasVideo = true, hasAudio = false, durationMs = 10_000L)
        }

        val repo = DownloadRepository(
            context = context,
            scope = TestScope(UnconfinedTestDispatcher()),
            extractorGateway = silentGateway,
            mediaProbe = silentProbe
        )

        repo.startYouTubeShortDownload(
            url = "https://youtube.com/shorts/MutedShort1",
            resolution = VideoResolution.RES_1080P,
            title = "Muted Short"
        )
        waitUntil { repo.downloadHistory.value.isNotEmpty() && repo.activeDownloads.value.isEmpty() }

        assertTrue(repo.completedDownloads.value.isEmpty())
        val failedHistory = repo.downloadHistory.value.first()
        assertFalse(failedHistory.isSuccess)
        assertTrue(failedHistory.errorMessage.orEmpty().contains("audio track", ignoreCase = true))
    }

    @Test
    fun `viewmodel selects highest available short quality by default and explains unavailable 1080p`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)

        vm.applyShortMetadata(
            ResolvedMediaMetadata(
                title = "720p Max Short",
                platform = PlatformType.YOUTUBE,
                subCategory = "Shorts",
                originalUrl = "https://www.youtube.com/shorts/AbCdEf12345",
                availableFormats = listOf(
                    MediaFormatOption("136", "720p HD", VideoResolution.RES_720P, "mp4", "video/mp4", 6_000_000L, false, 720, 1280, "avc1", "mp4a", true, "140", "720×1280"),
                    MediaFormatOption("18", "360p", VideoResolution.RES_360P, "mp4", "video/mp4", 2_000_000L, false, 360, 640, "avc1", "mp4a", false, null, "360×640")
                )
            )
        )

        assertEquals(VideoResolution.RES_720P, vm.selectedShortFormat.value?.resolution)
        assertTrue(vm.shortUnavailable1080pReason.value.orEmpty().contains("1080p is not available"))
        assertTrue(vm.shortUnavailable1080pReason.value.orEmpty().contains("720p HD (720×1280)"))
    }

    @Test
    fun `home screen renders selectable shorts quality options and downloads screen shows verified dimensions`() {
        val formats = listOf(
            MediaFormatOption("137", "1080p Full HD", VideoResolution.RES_1080P, "mp4", "video/mp4", 12_000_000L, false, 1080, 1920, "avc1", "mp4a", true, "140", "1080×1920"),
            MediaFormatOption("136", "720p HD", VideoResolution.RES_720P, "mp4", "video/mp4", 6_000_000L, false, 720, 1280, "avc1", "mp4a", true, "140", "720×1280"),
            MediaFormatOption("18", "360p", VideoResolution.RES_360P, "mp4", "video/mp4", 2_000_000L, false, 360, 640, "avc1", "mp4a", false, null, "360×640")
        )
        var pickedOption: MediaFormatOption? = null

        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(
                    selectedPlatform = PlatformType.YOUTUBE,
                    selectedSubCategory = "Shorts",
                    urlInput = "https://www.youtube.com/shorts/AbCdEf12345",
                    isPro = false,
                    isYouTubeShort = true,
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
                    shortAvailableFormats = formats,
                    selectedShortFormat = formats.first(),
                    shortDetectedTitle = "Verified Short",
                    shortUnavailable1080pReason = null,
                    onSelectShortFormat = { pickedOption = it }
                )
            }
        }

        composeTestRule.onNodeWithTag("short_quality_selector_row").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("short_quality_option_RES_1080P").assertIsDisplayed()
        composeTestRule.onNodeWithTag("short_quality_option_RES_720P").assertIsDisplayed().performClick()
        assertEquals(VideoResolution.RES_720P, pickedOption?.resolution)
        composeTestRule.onNodeWithTag("direct_youtube_short_download_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("Download Short in 1080p Full HD (1080×1920)").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `home screen shows 1080p unavailable notice and downloads screen displays verified dimensions`() {
        val formats720 = listOf(
            MediaFormatOption("136", "720p HD", VideoResolution.RES_720P, "mp4", "video/mp4", 6_000_000L, false, 720, 1280, "avc1", "mp4a", true, "140", "720×1280"),
            MediaFormatOption("18", "360p", VideoResolution.RES_360P, "mp4", "video/mp4", 2_000_000L, false, 360, 640, "avc1", "mp4a", false, null, "360×640")
        )

        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(
                    selectedPlatform = PlatformType.YOUTUBE,
                    selectedSubCategory = "Shorts",
                    urlInput = "https://www.youtube.com/shorts/AbCdEf12345",
                    isPro = false,
                    isYouTubeShort = true,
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
                    shortAvailableFormats = formats720,
                    selectedShortFormat = formats720.first(),
                    shortDetectedTitle = "720p Clip",
                    shortUnavailable1080pReason = "1080p is not available from YouTube for this Short. Available resolutions: 720p HD (720×1280), 360p (360×640)."
                )
            }
        }

        composeTestRule.onNodeWithTag("short_unavailable_1080p_notice").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("Download Short in 720p HD (720×1280)").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `persistence store preserves verified dimensions across restart`() {
        val store = DownloadPersistenceStore(context)
        val item = DownloadItem(
            id = "short_item_1",
            title = "HD Short",
            platform = PlatformType.YOUTUBE,
            subCategory = "Shorts",
            originalUrl = "https://www.youtube.com/shorts/AbCdEf12345",
            resolution = VideoResolution.RES_1080P,
            status = DownloadStatus.COMPLETED,
            localFileName = "hd_short.mp4",
            localUri = "content://media/external/video/media/999",
            actualWidth = 1080,
            actualHeight = 1920,
            resolutionNote = null
        )
        val hist = DownloadHistoryItem(
            id = "hist_1",
            title = "HD Short",
            platform = PlatformType.YOUTUBE,
            subCategory = "Shorts",
            originalUrl = "https://www.youtube.com/shorts/AbCdEf12345",
            resolution = VideoResolution.RES_720P,
            isSuccess = true,
            fileSizeBytes = 5_000_000L,
            actualWidth = 720,
            actualHeight = 1280,
            resolutionNote = "1080p unavailable; saved 720p"
        )
        store.saveCompletedDownloads(listOf(item))
        store.saveDownloadHistory(listOf(hist))

        val reloaded = DownloadPersistenceStore(context)
        assertEquals(1080, reloaded.loadCompletedDownloads().first().actualWidth)
        assertEquals(1920, reloaded.loadCompletedDownloads().first().actualHeight)
        assertEquals(720, reloaded.loadDownloadHistory().first().actualWidth)
        assertEquals(1280, reloaded.loadDownloadHistory().first().actualHeight)
        assertEquals("1080p unavailable; saved 720p", reloaded.loadDownloadHistory().first().resolutionNote)
    }

    private fun emptyGateway(): ExtractorGateway = object : ExtractorGateway {
        override fun ensureInitialized(context: Context) {}
        override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
            id = "empty", title = "Empty", durationSeconds = 0, uploader = null,
            thumbnail = null, ext = "mp4", directUrl = null, formats = emptyList()
        )
        override fun executeDownload(
            url: String,
            processId: String,
            options: List<Pair<String, String?>>,
            onProgress: (Float, Long, String) -> Unit
        ) = 0
        override fun destroyProcess(processId: String) = true
    }

    private fun waitUntil(timeoutMs: Long = 10000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }
}
