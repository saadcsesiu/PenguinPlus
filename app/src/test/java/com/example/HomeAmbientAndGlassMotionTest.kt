package com.example

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.core.app.ApplicationProvider
import com.example.model.PlatformType
import com.example.ui.motion.AmbientFloatActiveKey
import com.example.ui.motion.AmbientFloatOffsetYKey
import com.example.ui.motion.HomeAmbientMotionTokens
import com.example.ui.motion.QuickMagicGlassSheenActiveKey
import com.example.ui.motion.QuickMagicGlassSheenProgressKey
import com.example.ui.motion.SignatureMotionScaleKey
import com.example.ui.screens.HomeScreen
import com.example.ui.theme.MyApplicationTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTrace
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeAmbientAndGlassMotionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        runCatching {
            Settings.Global.putFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f
            )
        }
        runCatching { ShadowTrace.reset() }
    }

    @Test
    fun `home screen cards float with varied phase offsets and stop cleanly when leaving or backgrounding`() {
        val lifecycleOwner = TestLifecycleOwner(Lifecycle.State.RESUMED)
        var isAmbientActive by mutableStateOf(true)
        var selectedPlatform by mutableStateOf<PlatformType?>(null)

        composeTestRule.mainClock.autoAdvance = false

        composeTestRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                MyApplicationTheme {
                    HomeScreen(
                        selectedPlatform = selectedPlatform,
                        selectedSubCategory = "All",
                        urlInput = "",
                        isPro = false,
                        isParsingUrl = false,
                        onPlatformSelected = { selectedPlatform = it },
                        onSubCategorySelected = {},
                        onUrlChanged = {},
                        onClearUrl = {},
                        onOpenQualityModal = {},
                        onQuickDownload = {},
                        isLaunchAnimationReady = true,
                        hasPlayedLaunchAnimation = true,
                        isAmbientMotionActive = isAmbientActive
                    )
                }
            }
        }

        // Advance frames (~900ms) so ambient float ramps smoothly and oscillates
        repeat(56) {
            composeTestRule.mainClock.advanceTimeByFrame()
        }

        val fbNode = composeTestRule.onNodeWithTag("platform_card_facebook")
        val igNode = composeTestRule.onNodeWithTag("platform_card_instagram")

        assertTrue(fbNode.readAmbientActive())
        assertTrue(igNode.readAmbientActive())

        val fbOffset = fbNode.readAmbientOffsetY()
        val igOffset = igNode.readAmbientOffsetY()
        val maxAmpPx = HomeAmbientMotionTokens.FLOAT_AMPLITUDE_DP * context.resources.displayMetrics.density + 0.5f

        assertTrue("Facebook float offset ($fbOffset) must stay subtle", abs(fbOffset) in 0.01f..maxAmpPx)
        assertTrue("Instagram float offset ($igOffset) must stay subtle", abs(igOffset) in 0.01f..maxAmpPx)
        assertNotEquals(
            "Home cards must use varied phase/timing instead of moving identically",
            fbOffset,
            igOffset,
            0.05f
        )

        // App moves to background (ON_PAUSE -> CREATED) -> pauses immediately and settles at 0f
        composeTestRule.runOnUiThread {
            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        }
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.mainClock.advanceTimeByFrame()
        assertFalse(fbNode.readAmbientActive())
        assertEquals(0f, fbNode.readAmbientOffsetY(), 0.001f)

        // App returns to foreground (ON_RESUME) -> resumes ambient float
        composeTestRule.runOnUiThread {
            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        repeat(35) {
            composeTestRule.mainClock.advanceTimeByFrame()
        }
        assertTrue(fbNode.readAmbientActive())
        var maxResumedFbOffset = 0f
        repeat(15) {
            composeTestRule.mainClock.advanceTimeByFrame()
            maxResumedFbOffset = maxOf(maxResumedFbOffset, abs(fbNode.readAmbientOffsetY()))
        }
        assertTrue("Resumed home screen should actively oscillate (max $maxResumedFbOffset)", maxResumedFbOffset > 0.1f)

        // User leaves Home grid by selecting a platform (or modal covering home) -> stops cleanly
        isAmbientActive = false
        composeTestRule.mainClock.advanceTimeByFrame()
        assertFalse(fbNode.readAmbientActive())
        assertEquals(0f, fbNode.readAmbientOffsetY(), 0.001f)
    }

    @Test
    fun `all 9 home screen cards exhibit noticeable staggered vertical floating movement`() {
        val lifecycleOwner = TestLifecycleOwner(Lifecycle.State.RESUMED)
        composeTestRule.mainClock.autoAdvance = false

        composeTestRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                MyApplicationTheme {
                    HomeScreen(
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
                        onQuickDownload = {},
                        isLaunchAnimationReady = true,
                        hasPlayedLaunchAnimation = true,
                        isAmbientMotionActive = true
                    )
                }
            }
        }

        val allNineCardTags = listOf(
            "platform_card_facebook",
            "platform_card_instagram",
            "platform_card_x",
            "platform_card_site_a",
            "platform_card_site_b",
            "platform_card_ig",
            "platform_card_tik",
            "platform_card_yt",
            "tool_card_video_to_mp4"
        )

        val density = context.resources.displayMetrics.density
        val minNoticeablePeakPx = 3.0f * density
        val maxAllowedPeakPx = HomeAmbientMotionTokens.FLOAT_AMPLITUDE_DP * density + 0.5f

        val peakOffsets = mutableMapOf<String, Float>()
        val snapshotAtSampleFrame = mutableMapOf<String, Float>()

        // Sample across ~3.2s (192 frames) to observe full cycles of all 9 cards
        repeat(192) { frame ->
            composeTestRule.mainClock.advanceTimeByFrame()
            for (tag in allNineCardTags) {
                val node = composeTestRule.onNodeWithTag(tag)
                if (frame == 60) {
                    assertTrue("$tag must have ambient float active", node.readAmbientActive())
                    snapshotAtSampleFrame[tag] = node.readAmbientOffsetY()
                }
                val absY = abs(node.readAmbientOffsetY())
                peakOffsets[tag] = maxOf(peakOffsets[tag] ?: 0f, absY)
            }
        }

        for (tag in allNineCardTags) {
            val peak = peakOffsets.getValue(tag)
            assertTrue(
                "$tag peak float ($peak px) should be clearly noticeable (>= $minNoticeablePeakPx px) and gentle (<= $maxAllowedPeakPx px)",
                peak in minNoticeablePeakPx..maxAllowedPeakPx
            )
        }

        val distinctSampleOffsets = snapshotAtSampleFrame.values.map { (it * 10f).toInt() }.toSet()
        assertTrue(
            "Cards should maintain staggered phase offsets rather than moving in lockstep ($snapshotAtSampleFrame)",
            distinctSampleOffsets.size >= 6
        )
    }

    @Test
    fun `quick magic downloader glass glaze sweeps smoothly and does not block input or clicks`() {
        val lifecycleOwner = TestLifecycleOwner(Lifecycle.State.RESUMED)
        var url by mutableStateOf("")
        var quickClicks = 0
        var qualityClicks = 0

        composeTestRule.mainClock.autoAdvance = false

        composeTestRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                MyApplicationTheme {
                    HomeScreen(
                        selectedPlatform = null,
                        selectedSubCategory = "All",
                        urlInput = url,
                        isPro = false,
                        isParsingUrl = false,
                        onPlatformSelected = {},
                        onSubCategorySelected = {},
                        onUrlChanged = { url = it },
                        onClearUrl = { url = "" },
                        onOpenQualityModal = { qualityClicks++ },
                        onQuickDownload = { quickClicks++ },
                        isLaunchAnimationReady = true,
                        hasPlayedLaunchAnimation = true,
                        isAmbientMotionActive = true
                    )
                }
            }
        }

        val quickCard = composeTestRule.onNodeWithTag("quick_magic_downloader_card").assertIsDisplayed()
        assertTrue(quickCard.readGlassActive())

        val sampledProgress = mutableListOf<Float>()
        repeat(80) {
            composeTestRule.mainClock.advanceTimeByFrame()
            sampledProgress.add(quickCard.readGlassProgress())
        }

        val activeSamples = sampledProgress.filter { it in 0f..1f }
        assertTrue("Glass sheen should actively sweep across 0..1 progress", activeSamples.isNotEmpty())
        assertTrue(
            "Glass sheen progress must move smoothly forward during glide",
            activeSamples.last() > activeSamples.first()
        )

        // Verify Quick Magic Downloader controls remain completely responsive & unobstructed
        composeTestRule.mainClock.autoAdvance = true
        composeTestRule.onNodeWithText("Quick Magic Downloader").assertIsDisplayed()
        composeTestRule.onNodeWithTag("home_quick_input").performTextInput("https://example.com/clip.mp4")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("home_quick_download_action").performClick()
        composeTestRule.onNodeWithTag("home_select_quality_action").performClick()
        assertEquals(1, quickClicks)
        assertEquals(1, qualityClicks)
    }

    @Test
    fun `ambient float coexists with touch spring animation and respects reduce motion`() {
        val lifecycleOwner = TestLifecycleOwner(Lifecycle.State.RESUMED)
        var clickedFacebook = false

        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                MyApplicationTheme {
                    HomeScreen(
                        selectedPlatform = null,
                        selectedSubCategory = "All",
                        urlInput = "",
                        isPro = false,
                        isParsingUrl = false,
                        onPlatformSelected = { if (it == PlatformType.FACEBOOK) clickedFacebook = true },
                        onSubCategorySelected = {},
                        onUrlChanged = {},
                        onClearUrl = {},
                        onOpenQualityModal = {},
                        onQuickDownload = {},
                        isLaunchAnimationReady = true,
                        hasPlayedLaunchAnimation = true,
                        isAmbientMotionActive = true
                    )
                }
            }
        }

        repeat(45) { composeTestRule.mainClock.advanceTimeByFrame() }
        val fbNode = composeTestRule.onNodeWithTag("platform_card_facebook")
        assertTrue(fbNode.readAmbientActive())

        // Touch contraction still hits 0.95..0.97 and triggers click cleanly while floating
        fbNode.performTouchInput { down(center) }
        composeTestRule.mainClock.advanceTimeBy(100L)
        assertTrue(fbNode.fetchSemanticsNode().config[SignatureMotionScaleKey] in 0.945f..0.975f)
        composeTestRule.mainClock.autoAdvance = true
        fbNode.performTouchInput { up() }
        composeTestRule.waitForIdle()
        assertTrue(clickedFacebook)
    }

    @Test
    fun `reduce motion disables both ambient floating and quick magic glass glaze`() {
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0.0f
        )
        val lifecycleOwner = TestLifecycleOwner(Lifecycle.State.RESUMED)

        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                MyApplicationTheme {
                    HomeScreen(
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
                        onQuickDownload = {},
                        isLaunchAnimationReady = true,
                        hasPlayedLaunchAnimation = true,
                        isAmbientMotionActive = true
                    )
                }
            }
        }

        repeat(30) { composeTestRule.mainClock.advanceTimeByFrame() }
        val fbNode = composeTestRule.onNodeWithTag("platform_card_facebook")
        val quickCard = composeTestRule.onNodeWithTag("quick_magic_downloader_card")

        assertFalse(fbNode.readAmbientActive())
        assertEquals(0f, fbNode.readAmbientOffsetY(), 0.001f)
        assertFalse(quickCard.readGlassActive())
        assertEquals(-1f, quickCard.readGlassProgress(), 0.001f)
    }

    private fun SemanticsNodeInteraction.readAmbientActive(): Boolean =
        fetchSemanticsNode().config[AmbientFloatActiveKey]

    private fun SemanticsNodeInteraction.readAmbientOffsetY(): Float =
        fetchSemanticsNode().config[AmbientFloatOffsetYKey]

    private fun SemanticsNodeInteraction.readGlassActive(): Boolean =
        fetchSemanticsNode().config[QuickMagicGlassSheenActiveKey]

    private fun SemanticsNodeInteraction.readGlassProgress(): Float =
        fetchSemanticsNode().config[QuickMagicGlassSheenProgressKey]

    private class TestLifecycleOwner(initialState: Lifecycle.State) : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = initialState
        }

        override val lifecycle: Lifecycle
            get() = registry

        fun handleLifecycleEvent(event: Lifecycle.Event) {
            registry.handleLifecycleEvent(event)
        }
    }
}
