package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.DownloadRepository
import com.example.data.UserPreferences
import com.example.model.DownloadHistoryItem
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.model.DownloadItem
import com.example.ui.components.LaunchSplashPopup
import com.example.ui.theme.MyApplicationTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Penguin Plus", appName)
  }

  @Test
  fun `verify secret upgrade logic and persistence`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = UserPreferences(context)

    assertFalse(prefs.subscriptionState.value.isPro)

    prefs.activateLifetimePro(email = "tester@example.org", isSecret = true)

    val updatedState = prefs.subscriptionState.value
    assertTrue(updatedState.isPro)
    assertEquals("Active Lifetime User", updatedState.statusLabel)
    assertEquals("tester@example.org", updatedState.email)
  }

  @Test
  fun `verify platform detection and resolution lock state`() {
    val platformNames = PlatformType.entries.map { it.name }.toSet()
    assertFalse("YOUTUBE must be removed", "YOUTUBE" in platformNames)
    assertFalse("TIKTOK must be removed", "TIKTOK" in platformNames)
    assertEquals(setOf("INSTAGRAM", "FACEBOOK", "X", "SITE_A", "SITE_B"), platformNames)

    assertEquals(PlatformType.INSTAGRAM, PlatformType.detectPlatform("https://instagram.com/p/123"))
    assertEquals(PlatformType.FACEBOOK, PlatformType.detectPlatform("https://www.facebook.com/watch/?v=998877"))
    assertEquals(PlatformType.X, PlatformType.detectPlatform("https://x.com/user/status/456"))
    assertEquals(PlatformType.SITE_A, PlatformType.detectPlatform("https://youtube.com/shorts/xyz"))
    assertEquals(PlatformType.SITE_A, PlatformType.detectPlatform("https://tiktok.com/@user/video/456"))

    assertFalse(VideoResolution.RES_360P.isProRequired)
    assertFalse(VideoResolution.RES_720P.isProRequired)

    assertTrue(VideoResolution.RES_1080P.isProRequired)
    assertTrue(VideoResolution.RES_4K.isProRequired)
  }

  @Test
  fun `verify download history and redownload capability without fake sample data`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testDispatcher = UnconfinedTestDispatcher()
    val testScope = TestScope(testDispatcher)
    val fakeGateway = object : com.example.downloader.ExtractorGateway {
      override fun ensureInitialized(context: Context) {}
      override fun getInfo(url: String, options: List<Pair<String, String?>>) =
        com.example.downloader.VideoInfoSnapshot(
          id = "abc123",
          title = "Sample Real Video",
          durationSeconds = 42,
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
        val outIndex = options.indexOfFirst { it.first == "-o" }
        val template = options.getOrNull(outIndex)?.second.orEmpty()
        val dir = java.io.File(template).parentFile!!
        dir.mkdirs()
        java.io.File(dir, "video_abc123.mp4").writeBytes(ByteArray(2048) { 0x2A })
        onProgress(50f, 1L, "[download]  50.0% of 2.00KiB at 1.00KiB/s ETA 00:01")
        onProgress(100f, 0L, "[download] 100.0% of 2.00KiB in 00:02")
        return 0
      }
      override fun destroyProcess(processId: String) = true
    }

    val repo = DownloadRepository(
      context = context,
      scope = testScope,
      extractorGateway = fakeGateway
    )

    assertTrue("Fresh install history should start empty (no fake sample data)", repo.downloadHistory.value.isEmpty())
    assertTrue("Fresh install completed downloads should start empty", repo.completedDownloads.value.isEmpty())

    // Perform a real staged download
    val started = repo.startDownload(
      platform = PlatformType.FACEBOOK,
      url = "https://www.facebook.com/watch/?v=998877",
      subCategory = "Watch Videos",
      resolution = VideoResolution.RES_720P,
      title = "Verified Clip"
    )
    assertTrue(started)

    // Wait briefly for IO dispatcher completion
    val deadline = System.currentTimeMillis() + 5000
    while (repo.completedDownloads.value.isEmpty() && System.currentTimeMillis() < deadline) {
      Thread.sleep(25)
    }

    assertEquals(1, repo.completedDownloads.value.size)
    assertEquals(1, repo.downloadHistory.value.size)
    val firstHistory = repo.downloadHistory.value.first()
    assertTrue(firstHistory.isSuccess)

    // Redownload from history
    repo.redownloadHistoryItem(firstHistory)
    val deadline2 = System.currentTimeMillis() + 5000
    while (repo.downloadHistory.value.size < 2 && System.currentTimeMillis() < deadline2) {
      Thread.sleep(25)
    }
    assertEquals(2, repo.completedDownloads.value.size)

    // Test delete single history item
    repo.deleteHistoryItem(firstHistory.id)
    assertFalse(repo.downloadHistory.value.any { it.id == firstHistory.id })

    // Test clear all history
    repo.clearAllHistory()
    assertTrue(repo.downloadHistory.value.isEmpty())
  }

  @Test
  fun `verify backend url validation rejects cleartext http and placeholder values`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = UserPreferences(context)

    prefs.appsScriptUrl = "invalid-token"
    assertFalse(prefs.isBackendConfigured())

    prefs.appsScriptUrl = "http://script.google.com/macros/s/AKfycbxRealDeploymentId123/exec"
    assertFalse(prefs.isBackendConfigured())

    prefs.appsScriptUrl = "https://script.google.com/macros/s/YOUR_SCRIPT_ID_HERE/exec"
    assertFalse(prefs.isBackendConfigured())

    prefs.appsScriptUrl = "https://script.google.com/macros/s/AKfycbxRealDeploymentId123/exec"
    assertTrue(prefs.isBackendConfigured())
  }

  @Test
  fun `verify url parsing progress triggers on valid url and resets on clear`() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val viewModel = MainViewModel(app)

    assertFalse(viewModel.isParsingUrl.value)

    viewModel.onUrlChanged("https://www.facebook.com/watch/?v=998877")
    assertTrue(viewModel.isParsingUrl.value)

    viewModel.clearUrl()
    assertFalse(viewModel.isParsingUrl.value)
  }

  @Test
  fun `verify secret upgrade validation rejects invalid input and does not bypass locally`() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val viewModel = MainViewModel(app)

    viewModel.verifySecretUpgrade("invalid-email", "code")
    assertFalse(viewModel.subscriptionState.value.isPro)
    assertEquals("Please enter a valid authorized email.", viewModel.secretUpgradeError.value)

    viewModel.verifySecretUpgrade("user@example.org", "")
    assertFalse(viewModel.subscriptionState.value.isPro)
    assertEquals("Please enter your access code.", viewModel.secretUpgradeError.value)
  }

  @Test
  fun `verify media store saver creates pending gallery entry`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testScope = TestScope(UnconfinedTestDispatcher())
    val repo = DownloadRepository(context, testScope)
    assertTrue(repo.completedDownloads.value.isEmpty())

    val pending = com.example.util.MediaStoreSaver.openPendingMedia(
      context = context,
      displayName = "penguin_test_video.mp4",
      mimeType = "video/mp4"
    )
    assertTrue(pending != null)
    pending?.let {
      it.outputStream.write(byteArrayOf(0x00, 0x01, 0x02))
      com.example.util.MediaStoreSaver.finalizeMedia(context, it)
      com.example.util.MediaStoreSaver.deleteSavedMedia(context, it.uri.toString())
    }
  }

  @Test
  fun `verify launch splash popup shows powered by Sonnet and dismisses after 3 seconds`() {
    var dismissed = false
    composeTestRule.mainClock.autoAdvance = false

    composeTestRule.setContent {
      MyApplicationTheme {
        LaunchSplashPopup(
          visible = !dismissed,
          onDismiss = { dismissed = true }
        )
      }
    }

    composeTestRule.mainClock.advanceTimeBy(300)
    composeTestRule.onNodeWithTag("launch_splash_popup").assertIsDisplayed()
    composeTestRule.onNodeWithText("powered by Sonnet").assertIsDisplayed()
    assertFalse(dismissed)

    composeTestRule.mainClock.advanceTimeBy(3200)
    composeTestRule.waitForIdle()
    assertTrue("Launch splash popup should dismiss after 3 seconds", dismissed)
  }

  @Test
  fun `verify get pro modal renders about section at bottom and opens github link`() {
    composeTestRule.setContent {
      MyApplicationTheme {
        com.example.ui.components.SubscriptionModal(
          isOpen = true,
          isSubmitting = false,
          feedbackMessage = null,
          onDismiss = {},
          onSubmitPayment = { _, _, _, _ -> },
          onOpenSecretUpgrade = {}
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("subscription_about_section")
      .performScrollTo()
      .assertIsDisplayed()

    composeTestRule.onNodeWithText("Penguin Plus+").assertIsDisplayed()
    composeTestRule.onNodeWithText("Powered by Sonnet Technologies").assertIsDisplayed()
    composeTestRule.onNodeWithText("Saad").assertIsDisplayed()
    composeTestRule.onNodeWithText("Founder | Sonnet").assertIsDisplayed()
    composeTestRule.onNodeWithText("GitHub").assertIsDisplayed()
    composeTestRule.onNodeWithTag("about_github_link")
      .performScrollTo()
      .assertIsDisplayed()
      .performClick()

    val app = ApplicationProvider.getApplicationContext<Application>()
    val launched = org.robolectric.Shadows.shadowOf(app).nextStartedActivity
    assertEquals(android.content.Intent.ACTION_VIEW, launched?.action)
    assertEquals("https://github.com/saadcsesiu", launched?.dataString)
  }

  @Test
  fun `verify instagram screen shows only Instagram Photo Downloader and home hides youtube and tiktok`() {
    assertEquals(listOf("Instagram Photo Downloader"), PlatformType.INSTAGRAM.subCategories)

    composeTestRule.setContent {
      MyApplicationTheme {
        com.example.ui.screens.HomeScreen(
          selectedPlatform = PlatformType.INSTAGRAM,
          selectedSubCategory = "Instagram Photo Downloader",
          urlInput = "",
          isPro = false,
          isParsingUrl = false,
          onPlatformSelected = {},
          onSubCategorySelected = {},
          onUrlChanged = {},
          onClearUrl = {},
          onOpenQualityModal = {},
          onQuickDownload = {}
        )
      }
    }

    composeTestRule.onNodeWithTag("subcat_Instagram_Photo_Downloader").assertIsDisplayed()
    composeTestRule.onAllNodes(hasText("Instagram Photo Downloader")).assertCountEquals(2)
    composeTestRule.onNodeWithText("Reels").assertDoesNotExist()
    composeTestRule.onNodeWithText("Highlights").assertDoesNotExist()
    composeTestRule.onNodeWithText("Profile Pictures").assertDoesNotExist()
    composeTestRule.onNodeWithText("Story").assertDoesNotExist()
  }

  @Test
  fun `verify home screen displays x downloader omits youtube and tiktok and clears legacy prototype store`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val legacyPrefs = context.getSharedPreferences("penguin_plus_downloads_store", Context.MODE_PRIVATE)
    legacyPrefs.edit()
      .remove("store_schema_version")
      .putString("download_history_json", """[{"id":"legacy1","title":"Fake Sample","platform":"FACEBOOK","originalUrl":"https://example.com/fake.mp4","resolution":"RES_1080P","isSuccess":true,"fileSizeBytes":12345}]""")
      .putString("completed_downloads_json", """[{"id":"legacy2","title":"Fake Offline","platform":"INSTAGRAM","originalUrl":"https://example.com/fake2.mp4","resolution":"RES_720P","localUri":"file:///fake.mp4","fileSizeBytes":12345}]""")
      .commit()

    val migratedStore = com.example.data.DownloadPersistenceStore(context)
    assertTrue("Legacy prototype completed files should be purged", migratedStore.loadCompletedDownloads().isEmpty())
    assertTrue("Legacy prototype history should be purged", migratedStore.loadDownloadHistory().isEmpty())

    composeTestRule.setContent {
      MyApplicationTheme {
        com.example.ui.screens.HomeScreen(
          selectedPlatform = null,
          selectedSubCategory = "All",
          urlInput = "",
          isPro = false,
          isParsingUrl = false,
          onPlatformSelected = {},
          onSubCategorySelected = {},
          onUrlChanged = {},
          onClearUrl = {},
          onOpenQualityModal = {},
          onQuickDownload = {}
        )
      }
    }

    composeTestRule.onNodeWithTag("platform_card_instagram").assertIsDisplayed()
    composeTestRule.onNodeWithTag("platform_card_facebook").assertIsDisplayed()
    composeTestRule.onNodeWithTag("platform_card_x")
      .performScrollTo()
      .assertIsDisplayed()
    composeTestRule.onNodeWithText("X (Twitter)")
      .performScrollTo()
      .assertIsDisplayed()
    composeTestRule.onNodeWithTag("platform_card_site_a").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("platform_card_site_b").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("tool_card_video_to_mp4").performScrollTo().assertIsDisplayed()

    composeTestRule.onNodeWithTag("platform_card_youtube").assertDoesNotExist()
    composeTestRule.onNodeWithTag("platform_card_tiktok").assertDoesNotExist()
    composeTestRule.onNodeWithText("YouTube").assertDoesNotExist()
    composeTestRule.onNodeWithText("TikTok").assertDoesNotExist()
  }

  @Test
  fun `verify downloads screen shows Reels filter pill without Shorts`() {
    val sampleCompleted = listOf(
      DownloadItem(
        id = "dl_sample_1",
        title = "Sample Reel",
        platform = PlatformType.FACEBOOK,
        originalUrl = "https://www.facebook.com/reel/123456/",
        subCategory = "Reels",
        resolution = VideoResolution.RES_1080P,
        fileSizeBytes = 2048L,
        localUri = "content://media/external/video/media/1"
      )
    )
    composeTestRule.setContent {
      MyApplicationTheme {
        com.example.ui.screens.DownloadsScreen(
          completedDownloads = sampleCompleted,
          downloadHistory = emptyList(),
          onItemClick = {},
          onDeleteCompleted = {},
          onDeleteHistoryItem = {},
          onClearAllHistory = {},
          onRedownload = {},
          onGoToHome = {}
        )
      }
    }

    composeTestRule.onNodeWithTag("filter_Reels").assertIsDisplayed()
    composeTestRule.onNodeWithText("Reels & Shorts").assertDoesNotExist()
  }
}
