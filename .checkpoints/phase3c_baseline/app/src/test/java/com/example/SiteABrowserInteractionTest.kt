package com.example

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.core.app.ApplicationProvider
import com.example.model.PlatformType
import com.example.ui.components.InteractiveSiteAWebView
import com.example.ui.components.SiteABrowserPanel
import com.example.ui.screens.HomeScreen
import com.example.ui.theme.MyApplicationTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp")
class SiteABrowserInteractionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `interactive webview claims touch disallow on down and move and releases on up and cancel`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val disallowCalls = mutableListOf<Boolean>()
        val spyParent = object : FrameLayout(context) {
            override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
                disallowCalls.add(disallowIntercept)
                super.requestDisallowInterceptTouchEvent(disallowIntercept)
            }
        }
        val webView = InteractiveSiteAWebView(context)
        spyParent.addView(webView)

        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
        val move = MotionEvent.obtain(now, now + 16, MotionEvent.ACTION_MOVE, 50f, 180f, 0)
        val up = MotionEvent.obtain(now, now + 32, MotionEvent.ACTION_UP, 50f, 180f, 0)
        val cancel = MotionEvent.obtain(now, now + 48, MotionEvent.ACTION_CANCEL, 50f, 180f, 0)

        try {
            webView.onTouchEvent(down)
            webView.onTouchEvent(move)
            webView.onTouchEvent(up)
            webView.onTouchEvent(cancel)
        } finally {
            down.recycle()
            move.recycle()
            up.recycle()
            cancel.recycle()
        }

        assertEquals(listOf(true, true, false, false), disallowCalls)
    }

    @Test
    fun `site a browser panel scales inline viewport responsively and toggles fullscreen without losing webview`() {
        var inspectedUrl: String? = null
        var urlChangedCount = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                ) {
                    SiteABrowserPanel(
                        urlInput = "https://example.org/watch",
                        isInspecting = false,
                        detectedMedia = emptyList(),
                        onUrlChanged = { urlChangedCount++ },
                        onInspectUrl = { inspectedUrl = it },
                        onBrowserMediaSniffed = {},
                        onDownloadMedia = { _, _ -> },
                        availableViewportHeight = 800.dp
                    )
                }
            }
        }

        composeTestRule.onNodeWithTag("site_a_open_browser_button").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        // Inline browser controls & WebView are shown; height scales beyond old fixed 340.dp
        composeTestRule.onNodeWithText("Load in Browser").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_browser_back").assertIsDisplayed().assertIsNotEnabled()
        composeTestRule.onNodeWithTag("site_a_browser_forward").assertIsDisplayed().assertIsNotEnabled()
        composeTestRule.onNodeWithTag("site_a_browser_reload").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_browser_url").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_browser_fullscreen").assertIsDisplayed()

        val inlineWebViewBounds = composeTestRule.onNodeWithTag("site_a_webview")
            .performScrollTo()
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Inline WebView height (${inlineWebViewBounds.height}) should be larger than old fixed 340.dp",
            inlineWebViewBounds.height >= 500.dp
        )

        // Expand to Fullscreen Browser Dialog
        composeTestRule.onNodeWithTag("site_a_browser_fullscreen").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("site_a_fullscreen_browser_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_fullscreen_back").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_fullscreen_forward").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_fullscreen_reload").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_fullscreen_url").assertIsDisplayed()
        composeTestRule.onNodeWithTag("site_a_fullscreen_scan").assertIsDisplayed().performClick()
        composeTestRule.onNodeWithTag("site_a_webview").assertIsDisplayed()

        assertEquals("https://example.org/watch", inspectedUrl)

        // Collapse back to inline mode
        composeTestRule.onNodeWithTag("site_a_fullscreen_close").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("site_a_fullscreen_browser_dialog").assertDoesNotExist()
        composeTestRule.onNodeWithTag("site_a_webview").performScrollTo().assertIsDisplayed()
        assertEquals("Opening browser must not fire ViewModel onUrlChanged side-effects", 0, urlChangedCount)
    }

    @Test
    fun `home screen passes bounded viewport height into site a browser panel`() {
        var inspectedUrl: String? = null
        var urlChangeCalls = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(modifier = Modifier.width(400.dp).height(760.dp)) {
                    HomeScreen(
                        selectedPlatform = PlatformType.SITE_A,
                        selectedSubCategory = "Auto Detect",
                        urlInput = "https://cdn.example.com/media",
                        isPro = false,
                        isYouTubeShort = false,
                        isParsingUrl = false,
                        isParsingStories = false,
                        parsedStories = emptyList(),
                        parsedProfileInfo = null,
                        onPlatformSelected = {},
                        onSubCategorySelected = {},
                        onUrlChanged = { urlChangeCalls++ },
                        onClearUrl = {},
                        onOpenQualityModal = {},
                        onQuickDownload = {},
                        onDownloadShortDirect = {},
                        onParseStories = { _, _ -> },
                        onToggleStorySelection = {},
                        onSelectAllStories = {},
                        onDownloadSelectedStories = {},
                        onInspectSiteAMedia = { inspectedUrl = it }
                    )
                }
            }
        }

        composeTestRule.onNodeWithTag("site_a_open_browser_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("site_a_webview")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(500.dp)

        composeTestRule.onNodeWithTag("site_a_scan_media_button")
            .performScrollTo()
            .performClick()

        assertEquals("https://cdn.example.com/media", inspectedUrl)
        assertEquals(0, urlChangeCalls)
    }

    @Test
    fun `compact landscape viewport avoids overflowing screen height`() {
        composeTestRule.setContent {
            MyApplicationTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                ) {
                    SiteABrowserPanel(
                        urlInput = "https://example.org",
                        isInspecting = false,
                        detectedMedia = emptyList(),
                        onUrlChanged = {},
                        onInspectUrl = {},
                        onBrowserMediaSniffed = {},
                        onDownloadMedia = { _, _ -> },
                        availableViewportHeight = 360.dp
                    )
                }
            }
        }

        composeTestRule.onNodeWithTag("site_a_open_browser_button").performClick()
        composeTestRule.waitForIdle()

        val bounds = composeTestRule.onNodeWithTag("site_a_webview")
            .performScrollTo()
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Compact viewport height (${bounds.height}) should stay <= 360.dp",
            bounds.height <= 360.dp
        )
        assertFalse(bounds.height < 300.dp)
    }

    @Test
    fun `site a browser panel configures live webview settings safely and preserves instance across fullscreen`() {
        var rootView: View? = null

        composeTestRule.setContent {
            rootView = LocalView.current
            MyApplicationTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                ) {
                    SiteABrowserPanel(
                        urlInput = "https://example.org",
                        isInspecting = false,
                        detectedMedia = emptyList(),
                        onUrlChanged = {},
                        onInspectUrl = {},
                        onBrowserMediaSniffed = {},
                        onDownloadMedia = { _, _ -> }
                    )
                }
            }
        }

        composeTestRule.onNodeWithTag("site_a_open_browser_button").performClick()
        composeTestRule.waitForIdle()

        fun findWebView(view: View?): InteractiveSiteAWebView? {
            if (view is InteractiveSiteAWebView) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    findWebView(view.getChildAt(i))?.let { return it }
                }
            }
            return null
        }

        val liveWebView = findWebView(rootView)
        assertTrue("Expected InteractiveSiteAWebView to be mounted", liveWebView != null)
        liveWebView!!

        assertTrue(liveWebView.isVerticalScrollBarEnabled)
        assertTrue(liveWebView.isHorizontalScrollBarEnabled)
        assertFalse(liveWebView.isNestedScrollingEnabled)
        assertTrue(liveWebView.settings.javaScriptEnabled)
        assertTrue(liveWebView.settings.domStorageEnabled)
        assertTrue(liveWebView.settings.useWideViewPort)
        assertTrue(liveWebView.settings.loadWithOverviewMode)
        assertTrue(liveWebView.settings.supportZoom())
        assertTrue(liveWebView.settings.builtInZoomControls)
        assertFalse(liveWebView.settings.displayZoomControls)
        assertFalse(liveWebView.settings.mediaPlaybackRequiresUserGesture)
        assertFalse(liveWebView.settings.allowFileAccess)
        assertFalse(liveWebView.settings.allowContentAccess)

        // Toggle fullscreen and back; ensure same WebView instance is reused (no reload/destruction)
        composeTestRule.onNodeWithTag("site_a_browser_fullscreen").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("site_a_fullscreen_close").performClick()
        composeTestRule.waitForIdle()

        val afterToggleWebView = findWebView(rootView)
        assertTrue(afterToggleWebView === liveWebView)
    }
}
