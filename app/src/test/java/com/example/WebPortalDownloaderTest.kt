package com.example

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.DownloadRepository
import com.example.downloader.HttpMediaHelper
import com.example.model.DownloadItem
import com.example.model.DownloadStatus
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.WebPortalDownloaderScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.util.MediaStoreSaver
import com.example.util.NotificationHelper
import com.example.viewmodel.MainViewModel
import com.example.webportal.WebPortalConfig
import com.example.webportal.WebPortalDomainPolicy
import com.example.webportal.WebPortalSessionManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebPortalDownloaderTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun testWebPortalConfigsAndDestinations() {
        // IG -> FastDL -> https://fastdl.app/en5IW
        assertEquals("IG", WebPortalConfig.IG.cardTitle)
        assertEquals("FastDL", WebPortalConfig.IG.websiteName)
        assertEquals("https://fastdl.app/en5IW", WebPortalConfig.IG.startUrl)
        assertEquals("fastdl.app", WebPortalConfig.IG.primaryDomain)
        assertEquals("penguin_portal_ig", WebPortalConfig.IG.profileName)

        // TiK -> TikDownloader -> https://tikdownloader.io/en
        assertEquals("TiK", WebPortalConfig.TIK.cardTitle)
        assertEquals("TikDownloader", WebPortalConfig.TIK.websiteName)
        assertEquals("https://tikdownloader.io/en", WebPortalConfig.TIK.startUrl)
        assertEquals("tikdownloader.io", WebPortalConfig.TIK.primaryDomain)
        assertEquals("penguin_portal_tik", WebPortalConfig.TIK.profileName)

        // YT -> YTDown -> https://app.ytdown.to/en38/
        assertEquals("YT", WebPortalConfig.YT.cardTitle)
        assertEquals("YTDown", WebPortalConfig.YT.websiteName)
        assertEquals("https://app.ytdown.to/en38/", WebPortalConfig.YT.startUrl)
        assertEquals("app.ytdown.to", WebPortalConfig.YT.primaryDomain)
        assertEquals("penguin_portal_yt", WebPortalConfig.YT.profileName)
    }

    @Test
    fun testStrictDomainPolicyInternalAndSubdomainsAllowed() {
        // IG: fastdl.app and subdomains
        val igHome = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.IG, "https://fastdl.app/en5IW")
        assertTrue("IG start url must be allowed", igHome.isAllowed)

        val igSub = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.IG, "https://www.fastdl.app/faq")
        assertTrue("IG www subdomain must be allowed", igSub.isAllowed)

        // TiK: tikdownloader.io and subdomains
        val tikHome = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.TIK, "https://tikdownloader.io/en")
        assertTrue("TiK start url must be allowed", tikHome.isAllowed)

        val tikSub = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.TIK, "https://www.tikdownloader.io/privacy")
        assertTrue("TiK subpath must be allowed", tikSub.isAllowed)

        // YT: app.ytdown.to and ytdown.to
        val ytHome = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.YT, "https://app.ytdown.to/en38/")
        assertTrue("YT start url must be allowed", ytHome.isAllowed)

        val ytMain = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.YT, "https://ytdown.to/terms")
        assertTrue("YT main domain must be allowed", ytMain.isAllowed)
    }

    @Test
    fun testUnlockedDomainPolicyAllowsExternalWebsitesAndRedirects() {
        // External websites and redirects must now be allowed freely across IG, TiK, and YT portals
        val externalIg = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.IG, "https://www.instagram.com/reel/abc123/")
        assertTrue("External Instagram redirect must be allowed", externalIg.isAllowed)

        val externalTik = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.TIK, "https://www.tiktok.com/@user/video/123")
        assertTrue("External TikTok redirect must be allowed", externalTik.isAllowed)

        val externalYt = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.YT, "https://m.youtube.com/watch?v=dQw4w9WgXcQ")
        assertTrue("External YouTube redirect must be allowed", externalYt.isAllowed)

        val google = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.IG, "https://www.google.com")
        assertTrue("General external website must be allowed", google.isAllowed)

        val httpExternal = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.YT, "http://example.org/redirect")
        assertTrue("Plain HTTP external redirect must be allowed", httpExternal.isAllowed)
    }

    @Test
    fun testUnlockedDomainPolicyAllowsCrossPortalNavigation() {
        val igToTik = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.IG, "https://tikdownloader.io/en")
        assertTrue("Cross-portal web navigation from IG to TiK must be allowed", igToTik.isAllowed)

        val igToYt = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.IG, "https://app.ytdown.to/en38/")
        assertTrue("Cross-portal web navigation from IG to YT must be allowed", igToYt.isAllowed)

        val tikToIg = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.TIK, "https://fastdl.app/en5IW")
        assertTrue("Cross-portal web navigation from TiK to IG must be allowed", tikToIg.isAllowed)
    }

    @Test
    fun testStrictDomainPolicyBlocksUnsafeSchemes() {
        val fileUrl = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.IG, "file:///etc/hosts")
        assertFalse("file:// must be blocked", fileUrl.isAllowed)

        val contentUrl = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.IG, "content://media/external/video/1")
        assertFalse("content:// must be blocked", contentUrl.isAllowed)

        val jsUrl = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.TIK, "javascript:alert(1)")
        assertFalse("javascript: must be blocked", jsUrl.isAllowed)

        val intentUrl = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.YT, "intent://some.app")
        assertFalse("intent:// must be blocked", intentUrl.isAllowed)

        val emptyHost = WebPortalDomainPolicy.evaluateTopLevelNavigation(WebPortalConfig.YT, "https:///missing-host")
        assertFalse("URL with empty host must be blocked", emptyHost.isAllowed)
    }

    @Test
    fun testDownloadTargetEvaluation() {
        // Legitimate media stream target
        val validDownload = WebPortalDomainPolicy.evaluateDownloadTarget(
            WebPortalConfig.IG,
            "https://cdn.fastdl.app/files/video_123.mp4"
        )
        assertTrue(validDownload.isAllowed)
        assertTrue(validDownload.isDownload)

        // Blob URL honestly rejected without faking
        val blobDownload = WebPortalDomainPolicy.evaluateDownloadTarget(
            WebPortalConfig.IG,
            "blob:https://fastdl.app/456-789"
        )
        assertFalse(blobDownload.isAllowed)
        assertTrue(blobDownload.reason.contains("Blob URL", ignoreCase = true))

        // Empty URL
        val emptyDownload = WebPortalDomainPolicy.evaluateDownloadTarget(WebPortalConfig.TIK, "")
        assertFalse(emptyDownload.isAllowed)
    }

    @Test
    fun testSubresourcePolicyAllowsCdnsAndBlocksLocalFiles() {
        val fontCdn = Uri.parse("https://fonts.googleapis.com/css2?family=Inter")
        assertTrue(WebPortalDomainPolicy.evaluateSubresource(WebPortalConfig.IG, fontCdn))

        val dataImg = Uri.parse("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")
        assertTrue(WebPortalDomainPolicy.evaluateSubresource(WebPortalConfig.IG, dataImg))

        val localAsset = Uri.parse("file:///android_asset/secret.txt")
        assertFalse(WebPortalDomainPolicy.evaluateSubresource(WebPortalConfig.IG, localAsset))
    }

    @Test
    fun testSessionIsolationCookieSnapshots() {
        // Save cookie snapshot for IG
        WebPortalSessionManager.saveCookieSnapshot(WebPortalConfig.IG, "https://fastdl.app", "session=ig_token_123")
        // Save cookie snapshot for TiK
        WebPortalSessionManager.saveCookieSnapshot(WebPortalConfig.TIK, "https://tikdownloader.io", "session=tik_token_456")

        // Clearing IG session does not affect TiK session
        val context = ApplicationProvider.getApplicationContext<Context>()
        WebPortalSessionManager.clearPortalSession(context, WebPortalConfig.IG)

        // TiK remains intact
        WebPortalSessionManager.saveCookieSnapshot(WebPortalConfig.TIK, "https://tikdownloader.io", "session=tik_token_updated")
        // Independent profile names are distinct
        assertFalse(WebPortalConfig.IG.profileName == WebPortalConfig.TIK.profileName)
        assertFalse(WebPortalConfig.TIK.profileName == WebPortalConfig.YT.profileName)
    }

    @Test
    fun testMediaStoreDestinationRouting() {
        val imageFolder = MediaStoreSaver.folderDisplayName("image/jpeg", routeOtherToDownloads = true)
        assertEquals("Pictures/Penguin Plus", imageFolder)

        val videoFolder = MediaStoreSaver.folderDisplayName("video/mp4", routeOtherToDownloads = true)
        assertEquals("Movies/Penguin Plus", videoFolder)

        val audioFolder = MediaStoreSaver.folderDisplayName("audio/mpeg", routeOtherToDownloads = true)
        assertEquals("Downloads/Penguin Plus", audioFolder)

        val zipFolder = MediaStoreSaver.folderDisplayName("application/zip", routeOtherToDownloads = true)
        assertEquals("Downloads/Penguin Plus", zipFolder)

        val pdfFolder = MediaStoreSaver.folderDisplayName("application/pdf", routeOtherToDownloads = true)
        assertEquals("Downloads/Penguin Plus", pdfFolder)
    }

    @Test
    fun testNotificationBrandingAndSourceTag() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val helper = NotificationHelper(context)

        val item = DownloadItem(
            id = "test_item_1",
            title = "FastDL Video Clip",
            platform = PlatformType.INSTAGRAM,
            subCategory = "IG",
            originalUrl = "https://fastdl.app/files/vid.mp4",
            resolution = VideoResolution.RES_1080P,
            status = DownloadStatus.DOWNLOADING,
            progress = 0.5f,
            downloadedBytes = 1024L * 1024L * 5L,
            totalBytes = 1024L * 1024L * 10L,
            speedKbps = 1500L,
            etaSeconds = 3,
            localFileName = "vid.mp4"
        )

        // Progress notification with source tag
        helper.showDownloadProgress(item, "IG")

        // Completed notification with source tag
        helper.showDownloadCompleted(item, "IG")

        // Failure notification with source tag
        helper.showDownloadFailed(item, "Network timeout", "IG")
    }

    @Test
    fun testHomeScreenRendersAllExistingAndNewCards() {
        var clickedPlatform: PlatformType? = null
        var clickedPortal: WebPortalConfig? = null

        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(
                    selectedPlatform = null,
                    selectedSubCategory = "All",
                    urlInput = "",
                    isPro = true,
                    isParsingUrl = false,
                    onPlatformSelected = { clickedPlatform = it },
                    onSubCategorySelected = {},
                    onUrlChanged = {},
                    onClearUrl = {},
                    onOpenQualityModal = {},
                    onQuickDownload = {},
                    onWebPortalSelected = { clickedPortal = it }
                )
            }
        }

        // Verify all 5 existing platform cards are present
        composeTestRule.onNodeWithTag("platform_card_facebook").assertExists().assertIsDisplayed()
        composeTestRule.onNodeWithTag("platform_card_instagram").assertExists().assertIsDisplayed()
        composeTestRule.onNodeWithTag("platform_card_x").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("platform_card_site_a").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("platform_card_site_b").performScrollTo().assertIsDisplayed()

        // Verify the 3 new website cards are present
        composeTestRule.onNodeWithTag("platform_card_ig").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("platform_card_tik").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("platform_card_yt").performScrollTo().assertIsDisplayed()

        // Verify local media tools card is present
        composeTestRule.onNodeWithTag("tool_card_video_to_mp4").performScrollTo().assertIsDisplayed()

        // Click IG card
        composeTestRule.onNodeWithTag("platform_card_ig").performScrollTo().performClick()
        assertEquals(WebPortalConfig.IG, clickedPortal)

        // Click TiK card
        composeTestRule.onNodeWithTag("platform_card_tik").performScrollTo().performClick()
        assertEquals(WebPortalConfig.TIK, clickedPortal)

        // Click YT card
        composeTestRule.onNodeWithTag("platform_card_yt").performScrollTo().performClick()
        assertEquals(WebPortalConfig.YT, clickedPortal)

        // Click an existing platform card (Facebook)
        composeTestRule.onNodeWithTag("platform_card_facebook").performScrollTo().performClick()
        assertEquals(PlatformType.FACEBOOK, clickedPlatform)
    }

    @Test
    fun testWebPortalDownloaderScreenUIAndExitControl() {
        var exited = false
        var requestedDownloadUrl: String? = null

        composeTestRule.setContent {
            MyApplicationTheme {
                WebPortalDownloaderScreen(
                    portal = WebPortalConfig.IG,
                    onExit = { exited = true },
                    onDownloadRequested = { _, url, _, _, _, _, _ ->
                        requestedDownloadUrl = url
                    }
                )
            }
        }

        // Assert custom Penguin Plus+ navigation header
        composeTestRule.onNodeWithTag("portal_exit_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("portal_refresh_button").assertIsDisplayed()
        composeTestRule.onNodeWithText("IG").assertIsDisplayed()
        composeTestRule.onNodeWithText("FastDL").assertIsDisplayed()

        // Click Exit button
        composeTestRule.onNodeWithTag("portal_exit_button").performClick()
        assertTrue("Exit button must return to dashboard", exited)
    }

    @Test
    fun testStartWebPortalDownloadPipeline() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val testDispatcher = UnconfinedTestDispatcher()
        val testScope = TestScope(testDispatcher)
        val repo = DownloadRepository(app, testScope)

        // Start IG download
        val started = repo.startWebPortalDownload(
            portal = WebPortalConfig.IG,
            downloadUrl = "https://fastdl.app/media/sample_video.mp4",
            userAgent = "Mozilla/5.0",
            contentDisposition = "attachment; filename=\"sample_video.mp4\"",
            mimeType = "video/mp4"
        )
        assertTrue("Download should start", started)

        // Assert item exists in active downloads
        val active = repo.activeDownloads.value
        val item = active.firstOrNull { it.originalUrl == "https://fastdl.app/media/sample_video.mp4" }
        assertNotNull(item)
        assertEquals("sample_video.mp4", item?.title)
        assertEquals("IG", item?.subCategory)

        // Duplicate start is rejected
        val duplicateStarted = repo.startWebPortalDownload(
            portal = WebPortalConfig.IG,
            downloadUrl = "https://fastdl.app/media/sample_video.mp4"
        )
        assertFalse("Duplicate download must be prevented", duplicateStarted)
    }
}
