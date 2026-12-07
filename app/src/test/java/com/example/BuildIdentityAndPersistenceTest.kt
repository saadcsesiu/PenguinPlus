package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.DownloadPersistenceStore
import com.example.data.DownloadRepository
import com.example.model.DownloadHistoryItem
import com.example.model.DownloadItem
import com.example.model.DownloadStatus
import com.example.model.PlatformType
import com.example.model.SubscriptionState
import com.example.model.VideoResolution
import com.example.ui.components.DebugBuildDiagnosticsDialog
import com.example.ui.components.DebugBuildIdentityCard
import com.example.ui.components.TopHeader
import com.example.ui.theme.MyApplicationTheme
import com.example.util.BuildIdentityInspector
import com.example.util.MediaStoreSaver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
@Config(sdk = [34], qualifiers = "w412dp-h915dp")
class BuildIdentityAndPersistenceTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `fresh installation starts with genuinely empty offline files and history`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("penguin_plus_downloads_store", Context.MODE_PRIVATE)
            .edit().clear().commit()

        val scope = TestScope(UnconfinedTestDispatcher())
        val repo = DownloadRepository(context, scope)

        assertTrue(repo.completedDownloads.value.isEmpty())
        assertTrue(repo.downloadHistory.value.isEmpty())
        assertTrue(repo.activeDownloads.value.isEmpty())
    }

    @Test
    fun `normal upgrade preserves genuine user downloads and history while scrubbing confirmed prototype entries`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pending = MediaStoreSaver.openPendingMedia(
            context = context,
            displayName = "user_real_clip.mp4",
            mimeType = "video/mp4"
        )!!
        pending.outputStream.write(byteArrayOf(1, 2, 3, 4))
        MediaStoreSaver.finalizeMedia(context, pending)
        val finalizedUri = pending.uri.toString()

        try {
            val prefs = context.getSharedPreferences("penguin_plus_downloads_store", Context.MODE_PRIVATE)
            val genuineCompletedJson = """
                [
                  {
                    "id":"user_real_1",
                    "title":"User Real Clip",
                    "platform":"FACEBOOK",
                    "subCategory":"Reels",
                    "originalUrl":"https://www.facebook.com/reel/998877",
                    "resolution":"RES_1080P",
                    "localFileName":"user_real_clip.mp4",
                    "localUri":"$finalizedUri",
                    "mimeType":"video/mp4",
                    "fileSizeBytes":4096
                  },
                  {
                    "id":"demo_seed_1",
                    "title":"Fake Offline",
                    "platform":"INSTAGRAM",
                    "originalUrl":"https://example.com/demo.mp4",
                    "resolution":"RES_720P",
                    "localUri":"file:///fake.mp4",
                    "fileSizeBytes":999
                  }
                ]
            """.trimIndent()

            val genuineHistoryJson = """
                [
                  {
                    "id":"hist_real_1",
                    "title":"User Real Clip",
                    "platform":"FACEBOOK",
                    "subCategory":"Reels",
                    "originalUrl":"https://www.facebook.com/reel/998877",
                    "resolution":"RES_1080P",
                    "isSuccess":true,
                    "fileSizeBytes":4096
                  },
                  {
                    "id":"legacy_proto_hist",
                    "title":"Fake Sample",
                    "platform":"X",
                    "originalUrl":"https://example.org/proto.mp4",
                    "resolution":"RES_720P",
                    "isSuccess":true,
                    "fileSizeBytes":123
                  }
                ]
            """.trimIndent()

            prefs.edit()
                .putInt("store_schema_version", 2)
                .putString("completed_downloads_json", genuineCompletedJson)
                .putString("download_history_json", genuineHistoryJson)
                .commit()

            val store = DownloadPersistenceStore(context)
            assertEquals(3, store.getSchemaVersion())

            val completed = store.loadCompletedDownloads()
            assertEquals(1, completed.size)
            assertEquals("user_real_1", completed[0].id)

            val history = store.loadDownloadHistory()
            assertEquals(1, history.size)
            assertEquals("hist_real_1", history[0].id)

            // Verify DownloadRepository keeps genuine user file across restart
            val scope = TestScope(UnconfinedTestDispatcher())
            val repo = DownloadRepository(context, scope, persistenceStore = store)
            assertEquals(1, repo.completedDownloads.value.size)
            assertEquals("User Real Clip", repo.completedDownloads.value[0].title)
            assertEquals(1, repo.downloadHistory.value.size)
        } finally {
            MediaStoreSaver.deleteSavedMedia(context, finalizedUri)
        }
    }

    @Test
    fun `genuine user downloads survive repeated store initialization without clearing on startup`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store1 = DownloadPersistenceStore(context)
        val userItem = DownloadItem(
            id = "real_dl_1",
            title = "Saved Photo",
            platform = PlatformType.INSTAGRAM,
            subCategory = "Instagram Photo Downloader",
            originalUrl = "https://www.instagram.com/p/C9RealUser123/",
            resolution = VideoResolution.RES_1080P,
            status = DownloadStatus.COMPLETED,
            progress = 1f,
            downloadedBytes = 8192L,
            totalBytes = 8192L,
            speedKbps = 0L,
            etaSeconds = 0,
            localFileName = "saved_photo.jpg",
            localUri = "content://media/external/images/media/42",
            mimeType = "image/jpeg",
            fileSizeBytes = 8192L
        )
        val userHist = DownloadHistoryItem(
            id = "real_hist_1",
            title = "Saved Photo",
            platform = PlatformType.INSTAGRAM,
            subCategory = "Instagram Photo Downloader",
            originalUrl = "https://www.instagram.com/p/C9RealUser123/",
            resolution = VideoResolution.RES_1080P,
            isSuccess = true,
            fileSizeBytes = 8192L
        )

        store1.saveCompletedDownloads(listOf(userItem))
        store1.saveDownloadHistory(listOf(userHist))

        // Simulate app restart / returning session
        val store2 = DownloadPersistenceStore(context)
        assertEquals(1, store2.loadCompletedDownloads().size)
        assertEquals("real_dl_1", store2.loadCompletedDownloads()[0].id)
        assertEquals(1, store2.loadDownloadHistory().size)
        assertEquals("real_hist_1", store2.loadDownloadHistory()[0].id)
    }

    @Test
    fun `build identity inspector exposes non-empty deterministic build fields`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snapshot = BuildIdentityInspector.inspect(context)

        assertEquals("com.aistudio.penguinplus.dwnldr", snapshot.applicationId)
        assertEquals(BuildConfig.VERSION_NAME, snapshot.versionName)
        assertEquals(BuildConfig.VERSION_CODE.toLong(), snapshot.versionCode)
        assertEquals("debug", snapshot.buildVariant)
        assertTrue(snapshot.uniqueBuildId.startsWith("penguin-${BuildConfig.VERSION_NAME}-c${BuildConfig.VERSION_CODE}-debug-"))
        assertTrue(snapshot.sourceRevision.isNotBlank())
        assertTrue(snapshot.buildTimestampUtc.endsWith("Z"))
        assertTrue(snapshot.isRuntimeIdentityConsistent)
        assertFalse(snapshot.shortBadgeLabel.isBlank())
    }

    @Test
    fun `debug build badge, card, and diagnostics dialog display current build identity`() {
        composeTestRule.setContent {
            val openDialog = androidx.compose.runtime.remember {
                androidx.compose.runtime.mutableStateOf(false)
            }
            MyApplicationTheme {
                androidx.compose.foundation.layout.Column {
                    TopHeader(
                        subscriptionState = SubscriptionState(),
                        onProBadgeClick = {},
                        onDebugBuildClick = { openDialog.value = true }
                    )
                    DebugBuildIdentityCard()
                }
                DebugBuildDiagnosticsDialog(
                    isOpen = openDialog.value,
                    onDismiss = { openDialog.value = false }
                )
            }
        }

        composeTestRule.onNodeWithTag("debug_build_identity_card").assertIsDisplayed()
        composeTestRule.onNodeWithTag("debug_build_badge").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("debug_build_diagnostics_dialog").assertIsDisplayed()
        composeTestRule.onAllNodes(
            androidx.compose.ui.test.hasText(BuildConfig.UNIQUE_BUILD_ID)
        )[1].assertIsDisplayed()
        composeTestRule.onAllNodes(
            androidx.compose.ui.test.hasText(BuildConfig.SOURCE_REVISION)
        )[1].assertIsDisplayed()
    }
}
