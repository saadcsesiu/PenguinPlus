package com.example

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.model.PlatformType
import com.example.model.SubscriptionState
import com.example.ui.components.TopHeader
import com.example.ui.motion.SignatureLaunchAnimatedKey
import com.example.ui.motion.SignatureMotionScaleKey
import com.example.ui.motion.SignatureMotionTranslationXKey
import com.example.ui.motion.SignatureMotionTranslationYKey
import com.example.ui.screens.HomeScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.webportal.WebPortalConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTrace

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SignatureSpringMotionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun restoreAnimatorScale() {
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
    fun `launch animation contracts visible cards inward, skips offscreen cards, and settles cleanly`() {
        composeTestRule.mainClock.autoAdvance = false
        var playedCallbackCount = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(modifier = Modifier.size(380.dp, 500.dp)) {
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
                        hasPlayedLaunchAnimation = false,
                        onLaunchAnimationPlayed = { playedCallbackCount++ }
                    )
                }
            }
        }

        // Advance past layout frames + contraction phase (~90ms)
        composeTestRule.mainClock.advanceTimeBy(120L)

        val fbScaleMid = composeTestRule.onNodeWithTag("platform_card_facebook").readMotionScale()
        val igScaleMid = composeTestRule.onNodeWithTag("platform_card_instagram").readMotionScale()
        val fbTxMid = composeTestRule.onNodeWithTag("platform_card_facebook").readTranslationX()
        val igTxMid = composeTestRule.onNodeWithTag("platform_card_instagram").readTranslationX()

        assertTrue("Visible card Facebook should animate on launch", composeTestRule.onNodeWithTag("platform_card_facebook").readLaunchAnimated())
        assertTrue("Facebook should contract slightly on launch (was $fbScaleMid)", fbScaleMid in 0.93f..0.99f)
        assertTrue("Instagram should contract slightly on launch (was $igScaleMid)", igScaleMid in 0.93f..0.99f)
        assertTrue("Left-column card should move slightly inward (+X) during launch (was $fbTxMid)", fbTxMid > 0f)
        assertTrue("Right-column card should move slightly inward (-X) during launch (was $igTxMid)", igTxMid < 0f)

        // Video to MP4 card sits below the 500dp viewport and must NOT animate while invisible
        assertFalse(
            "Offscreen card must not run launch animation while invisible",
            composeTestRule.onNodeWithTag("tool_card_video_to_mp4").readLaunchAnimated()
        )
        assertEquals(1.0f, composeTestRule.onNodeWithTag("tool_card_video_to_mp4").readMotionScale(), 0.001f)

        // Advance through spring expansion and settling
        composeTestRule.mainClock.autoAdvance = true
        composeTestRule.waitForIdle()

        assertEquals(1, playedCallbackCount)
        assertEquals(1.0f, composeTestRule.onNodeWithTag("platform_card_facebook").readMotionScale(), 0.002f)
        assertEquals(1.0f, composeTestRule.onNodeWithTag("platform_card_instagram").readMotionScale(), 0.002f)
        assertEquals(0f, composeTestRule.onNodeWithTag("platform_card_facebook").readTranslationX(), 0.1f)
        assertEquals(0f, composeTestRule.onNodeWithTag("platform_card_facebook").readTranslationY(), 0.1f)
    }

    @Test
    fun `launch animation waits for splash ready signal and does not replay on navigation or recomposition`() {
        composeTestRule.mainClock.autoAdvance = false
        var isReady by mutableStateOf(false)
        var hasPlayed by mutableStateOf(false)
        var selectedPlatform by mutableStateOf<PlatformType?>(null)
        var urlInput by mutableStateOf("")

        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(
                    selectedPlatform = selectedPlatform,
                    selectedSubCategory = "All",
                    urlInput = urlInput,
                    isPro = false,
                    isParsingUrl = false,
                    onPlatformSelected = { selectedPlatform = it },
                    onSubCategorySelected = {},
                    onUrlChanged = { urlInput = it },
                    onClearUrl = {},
                    onOpenQualityModal = {},
                    onQuickDownload = {},
                    isLaunchAnimationReady = isReady,
                    hasPlayedLaunchAnimation = hasPlayed,
                    onLaunchAnimationPlayed = { hasPlayed = true }
                )
            }
        }

        // Behind splash (isReady=false): home cards stay static
        composeTestRule.mainClock.advanceTimeBy(200L)
        assertFalse(composeTestRule.onNodeWithTag("platform_card_facebook").readLaunchAnimated())
        assertEquals(1.0f, composeTestRule.onNodeWithTag("platform_card_facebook").readMotionScale(), 0.001f)

        // Splash dismisses -> launch animation triggers once
        isReady = true
        var minObservedScale = 1.0f
        repeat(12) {
            composeTestRule.mainClock.advanceTimeByFrame()
            minObservedScale = minOf(minObservedScale, composeTestRule.onNodeWithTag("platform_card_facebook").readMotionScale())
        }
        assertTrue(composeTestRule.onNodeWithTag("platform_card_facebook").readLaunchAnimated())
        assertTrue("Expected contraction scale < 0.99f (min observed $minObservedScale)", minObservedScale < 0.99f)

        composeTestRule.mainClock.autoAdvance = true
        composeTestRule.waitForIdle()
        assertTrue(hasPlayed)
        assertEquals(1.0f, composeTestRule.onNodeWithTag("platform_card_facebook").readMotionScale(), 0.002f)

        // Navigate into Facebook and back + trigger recomposition
        composeTestRule.mainClock.autoAdvance = false
        selectedPlatform = PlatformType.FACEBOOK
        composeTestRule.mainClock.advanceTimeBy(100L)
        selectedPlatform = null
        urlInput = "https://example.com/v.mp4"
        composeTestRule.mainClock.advanceTimeBy(120L)

        // Must NOT replay contraction
        assertEquals(1.0f, composeTestRule.onNodeWithTag("platform_card_facebook").readMotionScale(), 0.002f)
    }

    @Test
    fun `all 10 primary cards apply signature touch spring contraction, settle cleanly, and preserve clicks`() {
        var proClicks = 0
        val platformClicks = mutableMapOf<PlatformType, Int>()
        val portalClicks = mutableMapOf<WebPortalConfig, Int>()
        var mp4Clicks = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                androidx.compose.foundation.layout.Column {
                    TopHeader(
                        subscriptionState = SubscriptionState(isPro = false),
                        onProBadgeClick = { proClicks++ }
                    )
                    HomeScreen(
                        selectedPlatform = null,
                        selectedSubCategory = "All",
                        urlInput = "",
                        isPro = false,
                        isParsingUrl = false,
                        onPlatformSelected = { platform ->
                            if (platform != null) {
                                platformClicks[platform] = (platformClicks[platform] ?: 0) + 1
                            }
                        },
                        onSubCategorySelected = {},
                        onUrlChanged = {},
                        onClearUrl = {},
                        onOpenQualityModal = {},
                        onQuickDownload = {},
                        onOpenVideoToMp4 = { mp4Clicks++ },
                        onWebPortalSelected = { portal ->
                            portalClicks[portal] = (portalClicks[portal] ?: 0) + 1
                        },
                        hasPlayedLaunchAnimation = true
                    )
                }
            }
        }

        composeTestRule.waitForIdle()

        val cardTags = listOf(
            "status_badge_button",           // 1. GET PRO (4K)
            "platform_card_facebook",        // 2. Facebook
            "platform_card_instagram",       // 3. Instagram
            "platform_card_x",               // 4. X (Twitter)
            "platform_card_site_a",          // 5. Site A
            "platform_card_site_b",          // 6. Site B
            "platform_card_ig",              // 7. IG
            "platform_card_tik",             // 8. TIK
            "platform_card_yt",              // 9. YT
            "tool_card_video_to_mp4"         // 10. Video to MP4
        )

        cardTags.forEachIndexed { index, tag ->
            composeTestRule.mainClock.autoAdvance = true
            val node = if (tag == "status_badge_button") {
                composeTestRule.onNodeWithTag(tag).assertIsDisplayed()
            } else {
                composeTestRule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
            }

            composeTestRule.mainClock.autoAdvance = false
            node.performTouchInput { down(center) }
            composeTestRule.mainClock.advanceTimeBy(100L)

            val pressedScale = node.readMotionScale()
            assertTrue(
                "Card #${index + 1} ($tag) must contract to ~0.95-0.97 on press (was $pressedScale)",
                pressedScale in 0.945f..0.975f
            )

            composeTestRule.mainClock.autoAdvance = true
            node.performTouchInput { up() }
            composeTestRule.waitForIdle()

            val releasedScale = node.readMotionScale()
            assertEquals(
                "Card #${index + 1} ($tag) must settle back cleanly to 1.0f",
                1.0f,
                releasedScale,
                0.002f
            )
            runCatching { ShadowTrace.reset() }
        }

        assertEquals(1, proClicks)
        assertEquals(1, platformClicks[PlatformType.FACEBOOK])
        assertEquals(1, platformClicks[PlatformType.INSTAGRAM])
        assertEquals(1, platformClicks[PlatformType.X])
        assertEquals(1, platformClicks[PlatformType.SITE_A])
        assertEquals(1, platformClicks[PlatformType.SITE_B])
        assertEquals(1, portalClicks[WebPortalConfig.IG])
        assertEquals(1, portalClicks[WebPortalConfig.TIK])
        assertEquals(1, portalClicks[WebPortalConfig.YT])
        assertEquals(1, mp4Clicks)
    }

    @Test
    fun `touch cancel recovers to 1_0 without click and duplicate click guard blocks accidental double tap`() {
        composeTestRule.mainClock.autoAdvance = false
        var facebookClicks = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(
                    selectedPlatform = null,
                    selectedSubCategory = "All",
                    urlInput = "",
                    isPro = false,
                    isParsingUrl = false,
                    onPlatformSelected = { if (it == PlatformType.FACEBOOK) facebookClicks++ },
                    onSubCategorySelected = {},
                    onUrlChanged = {},
                    onClearUrl = {},
                    onOpenQualityModal = {},
                    onQuickDownload = {},
                    hasPlayedLaunchAnimation = true
                )
            }
        }

        val fbCard = composeTestRule.onNodeWithTag("platform_card_facebook").assertIsDisplayed()

        // Touch down -> cancel
        fbCard.performTouchInput { down(center) }
        composeTestRule.mainClock.advanceTimeBy(100L)
        assertTrue(fbCard.readMotionScale() in 0.945f..0.975f)
        composeTestRule.mainClock.autoAdvance = true
        fbCard.performTouchInput { cancel() }
        composeTestRule.waitForIdle()
        assertEquals(1.0f, fbCard.readMotionScale(), 0.002f)
        assertEquals("Cancelled touch must not fire navigation click", 0, facebookClicks)

        // Rapid double click within duplicate-guard window -> only 1 click
        fbCard.performClick()
        fbCard.performClick()
        composeTestRule.waitForIdle()
        assertEquals("Duplicate rapid clicks should trigger single navigation", 1, facebookClicks)

        // After cooldown elapses, clicking again works cleanly
        SystemClock.sleep(280L)
        fbCard.performClick()
        composeTestRule.waitForIdle()
        assertEquals(2, facebookClicks)
    }

    @Test
    fun `reduce motion disables scale contraction and keeps cards immediately interactive`() {
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0.0f
        )

        var igClicks = 0
        composeTestRule.setContent {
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
                    onWebPortalSelected = { if (it == WebPortalConfig.IG) igClicks++ },
                    isLaunchAnimationReady = true,
                    hasPlayedLaunchAnimation = false
                )
            }
        }

        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.mainClock.advanceTimeBy(120L)
        assertEquals(1.0f, composeTestRule.onNodeWithTag("platform_card_facebook").readMotionScale(), 0.001f)
        assertEquals(0f, composeTestRule.onNodeWithTag("platform_card_facebook").readTranslationX(), 0.01f)

        composeTestRule.mainClock.autoAdvance = true
        val igCard = composeTestRule.onNodeWithTag("platform_card_ig").performScrollTo()
        composeTestRule.mainClock.autoAdvance = false
        igCard.performTouchInput { down(center) }
        composeTestRule.mainClock.advanceTimeBy(120L)
        assertEquals(
            "Reduce Motion must keep card at 1.0x during touch",
            1.0f,
            igCard.readMotionScale(),
            0.001f
        )
        composeTestRule.mainClock.autoAdvance = true
        igCard.performTouchInput { up() }
        composeTestRule.waitForIdle()
        assertEquals(1, igClicks)
    }

    private fun SemanticsNodeInteraction.readMotionScale(): Float {
        val node = fetchSemanticsNode()
        return node.config[SignatureMotionScaleKey]
    }

    private fun SemanticsNodeInteraction.readTranslationX(): Float {
        val node = fetchSemanticsNode()
        return node.config[SignatureMotionTranslationXKey]
    }

    private fun SemanticsNodeInteraction.readTranslationY(): Float {
        val node = fetchSemanticsNode()
        return node.config[SignatureMotionTranslationYKey]
    }

    private fun SemanticsNodeInteraction.readLaunchAnimated(): Boolean {
        val node = fetchSemanticsNode()
        return if (SemanticsProperties.TestTag in node.config) {
            node.config[SignatureLaunchAnimatedKey]
        } else {
            false
        }
    }
}
