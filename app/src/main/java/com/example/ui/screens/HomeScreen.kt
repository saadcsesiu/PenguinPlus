package com.example.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Transform
import androidx.compose.material.icons.filled.Tune
import com.example.webportal.WebPortalConfig
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.downloader.SiteADetectedMedia
import com.example.model.PlatformType
import com.example.ui.components.SiteABrowserPanel
import com.example.ui.components.VideoUrlParsingBanner
import com.example.ui.motion.HomeAmbientMotionState
import com.example.ui.motion.SignatureLaunchCardState
import com.example.ui.motion.ambientCardFloat
import com.example.ui.motion.quickMagicGlassGlaze
import com.example.ui.motion.rememberHomeAmbientMotionState
import com.example.ui.motion.rememberReducedMotionEnabled
import com.example.ui.motion.rememberSignatureLaunchController
import com.example.ui.motion.rememberSignatureTouchMotion
import com.example.ui.motion.signatureCardClickable
import com.example.ui.motion.signatureCardMotionLayer
import com.example.ui.theme.AmberPro
import com.example.ui.theme.BurgundyAccent
import com.example.ui.theme.BurgundyDeep
import com.example.ui.theme.BurgundyHeader
import com.example.ui.theme.CreamBackground
import com.example.ui.theme.CreamCardBorder
import com.example.ui.theme.DarkCardBorder
import com.example.ui.theme.DarkContainer
import com.example.ui.theme.DarkContainerElevated
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.TextPrimaryDark
import com.example.ui.theme.TextSecondaryDark

@Composable
fun HomeScreen(
    selectedPlatform: PlatformType?,
    selectedSubCategory: String,
    urlInput: String,
    isPro: Boolean,
    isParsingUrl: Boolean,
    onPlatformSelected: (PlatformType?) -> Unit,
    onSubCategorySelected: (String) -> Unit,
    onUrlChanged: (String) -> Unit,
    onClearUrl: () -> Unit,
    onOpenQualityModal: () -> Unit,
    onQuickDownload: () -> Unit,
    isInspectingSiteA: Boolean = false,
    siteADetectedMedia: List<SiteADetectedMedia> = emptyList(),
    siteADetectionNotice: String? = null,
    onInspectSiteAMedia: (String) -> Unit = {},
    onBrowserMediaDetected: (List<SiteADetectedMedia>) -> Unit = {},
    onBrowserDiagnosticNotice: (String?) -> Unit = {},
    onSiteAPageNavigated: () -> Unit = {},
    onDownloadSiteADetected: (SiteADetectedMedia, Boolean) -> Unit = { _, _ -> },
    onOpenVideoToMp4: () -> Unit = {},
    onWebPortalSelected: (WebPortalConfig) -> Unit = {},
    isLaunchAnimationReady: Boolean = true,
    hasPlayedLaunchAnimation: Boolean = false,
    onLaunchAnimationPlayed: () -> Unit = {},
    isAmbientMotionActive: Boolean = true,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotionEnabled()
    var localHasPlayedLaunchAnimation by rememberSaveable { mutableStateOf(false) }
    val launchAlreadyPlayed = hasPlayedLaunchAnimation || localHasPlayedLaunchAnimation
    val launchController = rememberSignatureLaunchController(
        isReadyToAnimate = isLaunchAnimationReady && selectedPlatform == null,
        hasAlreadyPlayed = launchAlreadyPlayed,
        onAnimationFinishedOrStarted = {
            localHasPlayedLaunchAnimation = true
            onLaunchAnimationPlayed()
        },
        reducedMotion = reducedMotion
    )
    val ambientMotionState = rememberHomeAmbientMotionState(
        isHomeVisibleAndActive = isAmbientMotionActive && isLaunchAnimationReady && selectedPlatform == null,
        reducedMotion = reducedMotion
    )

    BackHandler(enabled = selectedPlatform != null) {
        onPlatformSelected(null)
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                launchController.updateViewport(coords)
            }
            .background(CreamBackground)
    ) {
        val availableViewportHeight = maxHeight
        if (selectedPlatform == null) {
            // Main Platform Selector View
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp)
                    .padding(bottom = 100.dp)
            ) {
                // Heading text: "Which website you wanna download from?"
                Text(
                    text = "Which website you wanna download from?",
                    color = BurgundyHeader,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.5).sp,
                    lineHeight = 30.sp
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = "Tap a platform to start, or paste any video link for instant magic.",
                    color = TextSecondaryDark,
                    fontSize = 13.sp
                )

                Spacer(modifier = Modifier.height(18.dp))

                // Direct Quick Paste Bar
                QuickPasteBar(
                    urlInput = urlInput,
                    isParsingUrl = isParsingUrl,
                    ambientMotionState = ambientMotionState,
                    onUrlChanged = onUrlChanged,
                    onClearUrl = onClearUrl,
                    onOpenQuality = onOpenQualityModal,
                    onQuickDownload = onQuickDownload
                )

                Spacer(modifier = Modifier.height(24.dp))

                Text(
                    text = "SUPPORTED PLATFORMS",
                    color = TextSecondaryDark,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Grid of supported platform cards (Preserving all 6 existing features + adding 3 website cards)
                Column(
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Row 1: Facebook, Instagram
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        PlatformCard(
                            platform = PlatformType.FACEBOOK,
                            onClick = { onPlatformSelected(PlatformType.FACEBOOK) },
                            launchState = launchController.slotFor("facebook", horizontalBias = 1, verticalBias = 1, groupOrder = 0),
                            ambientMotionState = ambientMotionState,
                            ambientSlotIndex = 0,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.weight(1f)
                        )
                        PlatformCard(
                            platform = PlatformType.INSTAGRAM,
                            onClick = { onPlatformSelected(PlatformType.INSTAGRAM) },
                            launchState = launchController.slotFor("instagram", horizontalBias = -1, verticalBias = 1, groupOrder = 1),
                            ambientMotionState = ambientMotionState,
                            ambientSlotIndex = 1,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Row 2: X (Twitter), Site A
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        PlatformCard(
                            platform = PlatformType.X,
                            onClick = { onPlatformSelected(PlatformType.X) },
                            launchState = launchController.slotFor("x", horizontalBias = 1, verticalBias = 1, groupOrder = 2),
                            ambientMotionState = ambientMotionState,
                            ambientSlotIndex = 2,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.weight(1f)
                        )
                        PlatformCard(
                            platform = PlatformType.SITE_A,
                            onClick = { onPlatformSelected(PlatformType.SITE_A) },
                            launchState = launchController.slotFor("site_a", horizontalBias = -1, verticalBias = 1, groupOrder = 3),
                            ambientMotionState = ambientMotionState,
                            ambientSlotIndex = 3,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Row 3: Site B, IG (FastDL)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        PlatformCard(
                            platform = PlatformType.SITE_B,
                            onClick = { onPlatformSelected(PlatformType.SITE_B) },
                            launchState = launchController.slotFor("site_b", horizontalBias = 1, verticalBias = 0, groupOrder = 4),
                            ambientMotionState = ambientMotionState,
                            ambientSlotIndex = 4,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.weight(1f)
                        )
                        WebPortalCard(
                            portal = WebPortalConfig.IG,
                            onClick = { onWebPortalSelected(WebPortalConfig.IG) },
                            launchState = launchController.slotFor("ig", horizontalBias = -1, verticalBias = 0, groupOrder = 5),
                            ambientMotionState = ambientMotionState,
                            ambientSlotIndex = 5,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Row 4: TiK (TikDownloader), YT (YTDown)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        WebPortalCard(
                            portal = WebPortalConfig.TIK,
                            onClick = { onWebPortalSelected(WebPortalConfig.TIK) },
                            launchState = launchController.slotFor("tik", horizontalBias = 1, verticalBias = -1, groupOrder = 6),
                            ambientMotionState = ambientMotionState,
                            ambientSlotIndex = 6,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.weight(1f)
                        )
                        WebPortalCard(
                            portal = WebPortalConfig.YT,
                            onClick = { onWebPortalSelected(WebPortalConfig.YT) },
                            launchState = launchController.slotFor("yt", horizontalBias = -1, verticalBias = -1, groupOrder = 7),
                            ambientMotionState = ambientMotionState,
                            ambientSlotIndex = 7,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(22.dp))

                Text(
                    text = "LOCAL MEDIA TOOLS",
                    color = TextSecondaryDark,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )

                Spacer(modifier = Modifier.height(12.dp))

                VideoToMp4ToolCard(
                    onClick = onOpenVideoToMp4,
                    launchState = launchController.slotFor("video_to_mp4", horizontalBias = 0, verticalBias = -1, groupOrder = 8),
                    ambientMotionState = ambientMotionState,
                    ambientSlotIndex = 8,
                    reducedMotion = reducedMotion
                )
            }
        } else {
            // Specific Platform Downloader View
            PlatformDownloaderView(
                platform = selectedPlatform,
                selectedSubCategory = selectedSubCategory,
                urlInput = urlInput,
                isPro = isPro,
                isParsingUrl = isParsingUrl,
                isInspectingSiteA = isInspectingSiteA,
                siteADetectedMedia = siteADetectedMedia,
                siteADetectionNotice = siteADetectionNotice,
                onBack = { onPlatformSelected(null) },
                onSubCategorySelected = onSubCategorySelected,
                onUrlChanged = onUrlChanged,
                onClearUrl = onClearUrl,
                onOpenQualityModal = onOpenQualityModal,
                onQuickDownload = onQuickDownload,
                onInspectSiteAMedia = onInspectSiteAMedia,
                onBrowserMediaDetected = onBrowserMediaDetected,
                onBrowserDiagnosticNotice = onBrowserDiagnosticNotice,
                onSiteAPageNavigated = onSiteAPageNavigated,
                onDownloadSiteADetected = onDownloadSiteADetected,
                availableViewportHeight = availableViewportHeight
            )
        }
    }
}

@Composable
private fun VideoToMp4ToolCard(
    onClick: () -> Unit,
    launchState: SignatureLaunchCardState? = null,
    ambientMotionState: HomeAmbientMotionState? = null,
    ambientSlotIndex: Int = 8,
    reducedMotion: Boolean = false,
    modifier: Modifier = Modifier
) {
    val touchMotion = rememberSignatureTouchMotion(reducedMotion = reducedMotion)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .ambientCardFloat(ambientState = ambientMotionState, slotIndex = ambientSlotIndex)
            .signatureCardMotionLayer(touchState = touchMotion, launchState = launchState)
            .shadow(10.dp, RoundedCornerShape(24.dp), spotColor = BurgundyDeep.copy(alpha = 0.28f))
            .clip(RoundedCornerShape(24.dp))
            .background(
                brush = Brush.horizontalGradient(
                    listOf(DarkContainerElevated, DarkContainer)
                )
            )
            .border(
                width = 1.2.dp,
                brush = Brush.linearGradient(
                    listOf(
                        GoldAccent.copy(alpha = 0.55f),
                        BurgundyAccent.copy(alpha = 0.55f),
                        Color.White.copy(alpha = 0.15f)
                    )
                ),
                shape = RoundedCornerShape(24.dp)
            )
            .signatureCardClickable(touchState = touchMotion, onClick = onClick)
            .padding(18.dp)
            .testTag("tool_card_video_to_mp4")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(GoldAccent.copy(alpha = 0.18f))
                    .border(1.dp, GoldAccent.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Transform,
                    contentDescription = "Video to MP4",
                    tint = GoldAccent,
                    modifier = Modifier.size(24.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Video to MP4",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Convert local MKV, MOV, WEBM, AVI, FLV & 3GP videos cleanly to MP4",
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
        }
    }
}

@Composable
private fun PlatformCard(
    platform: PlatformType,
    onClick: () -> Unit,
    launchState: SignatureLaunchCardState? = null,
    ambientMotionState: HomeAmbientMotionState? = null,
    ambientSlotIndex: Int = 0,
    reducedMotion: Boolean = false,
    modifier: Modifier = Modifier
) {
    val touchMotion = rememberSignatureTouchMotion(reducedMotion = reducedMotion)

    Box(
        modifier = modifier
            .ambientCardFloat(ambientState = ambientMotionState, slotIndex = ambientSlotIndex)
            .signatureCardMotionLayer(touchState = touchMotion, launchState = launchState)
            .shadow(10.dp, RoundedCornerShape(24.dp), spotColor = BurgundyDeep.copy(alpha = 0.3f))
            .clip(RoundedCornerShape(24.dp))
            .background(
                brush = Brush.verticalGradient(
                    listOf(DarkContainerElevated, DarkContainer)
                )
            )
            .border(
                width = 1.2.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = 0.25f),
                        platform.brandColor.copy(alpha = 0.4f),
                        Color.White.copy(alpha = 0.1f)
                    )
                ),
                shape = RoundedCornerShape(24.dp)
            )
            .signatureCardClickable(touchState = touchMotion, onClick = onClick)
            .padding(18.dp)
            .testTag("platform_card_${platform.name.lowercase()}"),
        contentAlignment = Alignment.TopStart
    ) {
        Column {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(platform.brandColor.copy(alpha = 0.2f))
                    .border(1.dp, platform.brandColor.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = when (platform) {
                        PlatformType.INSTAGRAM -> Icons.Default.Share
                        PlatformType.FACEBOOK -> Icons.Default.OndemandVideo
                        PlatformType.X -> Icons.Default.AlternateEmail
                        PlatformType.SITE_A -> Icons.Default.Tune
                        PlatformType.SITE_B -> Icons.Default.Bolt
                    },
                    contentDescription = platform.title,
                    tint = platform.brandColor,
                    modifier = Modifier.size(24.dp)
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = platform.title,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = platform.subtitle,
                color = Color.White.copy(alpha = 0.65f),
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
        }
    }
}

@Composable
private fun WebPortalCard(
    portal: WebPortalConfig,
    onClick: () -> Unit,
    launchState: SignatureLaunchCardState? = null,
    ambientMotionState: HomeAmbientMotionState? = null,
    ambientSlotIndex: Int = 0,
    reducedMotion: Boolean = false,
    modifier: Modifier = Modifier
) {
    val touchMotion = rememberSignatureTouchMotion(reducedMotion = reducedMotion)

    Box(
        modifier = modifier
            .ambientCardFloat(ambientState = ambientMotionState, slotIndex = ambientSlotIndex)
            .signatureCardMotionLayer(touchState = touchMotion, launchState = launchState)
            .shadow(10.dp, RoundedCornerShape(24.dp), spotColor = BurgundyDeep.copy(alpha = 0.3f))
            .clip(RoundedCornerShape(24.dp))
            .background(
                brush = Brush.verticalGradient(
                    listOf(DarkContainerElevated, DarkContainer)
                )
            )
            .border(
                width = 1.2.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = 0.25f),
                        portal.brandColor.copy(alpha = 0.4f),
                        Color.White.copy(alpha = 0.1f)
                    )
                ),
                shape = RoundedCornerShape(24.dp)
            )
            .signatureCardClickable(touchState = touchMotion, onClick = onClick)
            .padding(18.dp)
            .testTag("platform_card_${portal.cardTitle.lowercase()}"),
        contentAlignment = Alignment.TopStart
    ) {
        Column {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(portal.brandColor.copy(alpha = 0.2f))
                    .border(1.dp, portal.brandColor.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = when (portal) {
                        WebPortalConfig.IG -> Icons.Default.Download
                        WebPortalConfig.TIK -> Icons.Default.MusicNote
                        WebPortalConfig.YT -> Icons.Default.PlayArrow
                    },
                    contentDescription = portal.websiteName,
                    tint = portal.brandColor,
                    modifier = Modifier.size(24.dp)
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = portal.cardTitle,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = portal.subtitle,
                color = Color.White.copy(alpha = 0.65f),
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
        }
    }
}

@Composable
private fun QuickPasteBar(
    urlInput: String,
    isParsingUrl: Boolean,
    ambientMotionState: HomeAmbientMotionState? = null,
    onUrlChanged: (String) -> Unit,
    onClearUrl: () -> Unit,
    onOpenQuality: () -> Unit,
    onQuickDownload: () -> Unit
) {
    val context = LocalContext.current

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(DarkContainer)
            .quickMagicGlassGlaze(ambientState = ambientMotionState)
            .border(1.dp, DarkCardBorder, RoundedCornerShape(22.dp))
            .padding(16.dp)
            .testTag("quick_magic_downloader_card")
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Quick Magic Downloader",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )

                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(GoldAccent.copy(alpha = 0.2f))
                        .border(1.dp, GoldAccent.copy(alpha = 0.5f), CircleShape)
                        .clickable {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                            if (clipText.isNotBlank()) {
                                onUrlChanged(clipText)
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("home_quick_paste_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentPaste,
                            contentDescription = "Paste",
                            tint = GoldAccent,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "PASTE",
                            color = GoldAccent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Black
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = urlInput,
                onValueChange = onUrlChanged,
                placeholder = {
                    Text("Paste any video link for magic...", color = Color.White.copy(alpha = 0.45f), fontSize = 13.sp)
                },
                trailingIcon = {
                    if (urlInput.isNotBlank()) {
                        IconButton(onClick = onClearUrl) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear", tint = Color.White.copy(alpha = 0.7f))
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_quick_input"),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = GoldAccent,
                    unfocusedBorderColor = DarkCardBorder,
                    focusedLabelColor = GoldAccent,
                    unfocusedLabelColor = Color.White.copy(alpha = 0.6f)
                ),
                shape = RoundedCornerShape(16.dp),
                singleLine = true
            )

            if (urlInput.isNotBlank()) {
                Spacer(modifier = Modifier.height(12.dp))

                if (isParsingUrl) {
                    VideoUrlParsingBanner(
                        title = "Parsing Video URL...",
                        subtitle = "Detecting source & available HD streams",
                        accentColor = GoldAccent
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onQuickDownload,
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                                .testTag("home_quick_download_action"),
                            colors = ButtonDefaults.buttonColors(containerColor = BurgundyAccent),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(Icons.Default.Bolt, contentDescription = null, tint = GoldAccent, modifier = Modifier.size(16.dp))
                                Text("Quick Download", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Button(
                            onClick = onOpenQuality,
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                                .testTag("home_select_quality_action"),
                            colors = ButtonDefaults.buttonColors(containerColor = DarkContainerElevated),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("Select Quality", color = GoldAccent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlatformDownloaderView(
    platform: PlatformType,
    selectedSubCategory: String,
    urlInput: String,
    isPro: Boolean,
    isParsingUrl: Boolean,
    isInspectingSiteA: Boolean,
    siteADetectedMedia: List<SiteADetectedMedia>,
    siteADetectionNotice: String?,
    onBack: () -> Unit,
    onSubCategorySelected: (String) -> Unit,
    onUrlChanged: (String) -> Unit,
    onClearUrl: () -> Unit,
    onOpenQualityModal: () -> Unit,
    onQuickDownload: () -> Unit,
    onInspectSiteAMedia: (String) -> Unit,
    onBrowserMediaDetected: (List<SiteADetectedMedia>) -> Unit,
    onBrowserDiagnosticNotice: (String?) -> Unit,
    onSiteAPageNavigated: () -> Unit,
    onDownloadSiteADetected: (SiteADetectedMedia, Boolean) -> Unit,
    availableViewportHeight: Dp = 680.dp
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .padding(bottom = 100.dp)
    ) {
        // Platform Top Bar with Back Button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(1.dp, CreamCardBorder, CircleShape)
                    .testTag("platform_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = BurgundyHeader,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column {
                Text(
                    text = "${platform.title} Downloader",
                    color = BurgundyHeader,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    text = platform.subtitle,
                    color = TextSecondaryDark,
                    fontSize = 12.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        // Subcategory Pills (including Instagram's single Instagram Photo Downloader option)
        if (platform.subCategories.size > 1 || platform == PlatformType.INSTAGRAM) {
            Text(
                text = "SELECT DOWNLOAD TYPE:",
                color = TextSecondaryDark,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(end = 8.dp)
            ) {
                items(platform.subCategories) { category ->
                    val isSelected = category == selectedSubCategory
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                if (isSelected) platform.brandColor
                                else Color.White
                            )
                            .border(
                                1.dp,
                                if (isSelected) platform.brandColor else CreamCardBorder,
                                RoundedCornerShape(16.dp)
                            )
                            .clickable { onSubCategorySelected(category) }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                            .testTag("subcat_${category.replace(" ", "_")}")
                    ) {
                        Text(
                            text = category,
                            color = if (isSelected) Color.White else TextPrimaryDark,
                            fontSize = 13.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
        }

        StandardLinkDownloaderCard(
            platform = platform,
            urlInput = urlInput,
            isPro = isPro,
            isParsingUrl = isParsingUrl,
            onUrlChanged = onUrlChanged,
            onClearUrl = onClearUrl,
            onOpenQualityModal = onOpenQualityModal,
            onQuickDownload = onQuickDownload
        )

        if (platform == PlatformType.SITE_A) {
            Spacer(modifier = Modifier.height(16.dp))
            SiteABrowserPanel(
                urlInput = urlInput,
                isInspecting = isInspectingSiteA,
                detectedMedia = siteADetectedMedia,
                onUrlChanged = onUrlChanged,
                onInspectUrl = onInspectSiteAMedia,
                onBrowserMediaSniffed = onBrowserMediaDetected,
                onDownloadMedia = onDownloadSiteADetected,
                availableViewportHeight = availableViewportHeight,
                detectionNotice = siteADetectionNotice,
                onBrowserDiagnosticNotice = onBrowserDiagnosticNotice,
                onNewPageNavigation = onSiteAPageNavigated
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Pro Tip Card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Color.White)
                .border(1.dp, CreamCardBorder, RoundedCornerShape(20.dp))
                .padding(16.dp)
        ) {
            Column {
                Text(
                    text = "Pro Tip for ${platform.title} (${selectedSubCategory}):",
                    color = BurgundyHeader,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = when (platform) {
                        PlatformType.SITE_A -> "Paste any direct file, HLS (.m3u8), DASH (.mpd), or webpage URL, or tap Open Browser to browse and auto-detect playable media and PDFs. DRM-protected streams are blocked cleanly."
                        PlatformType.INSTAGRAM -> "Paste any public Instagram Photo post link (/p/...) or carousel link. Multi-photo carousels and single photo posts are downloaded at full available resolution."
                        PlatformType.X -> "Paste any public X / Twitter /status/ post link for videos, GIFs, or photos."
                        else -> "High-speed multi-threaded chunks deliver instant downloads on 120Hz/60Hz devices."
                    },
                    color = TextSecondaryDark,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }
        }
    }
}

@Composable
private fun StandardLinkDownloaderCard(
    platform: PlatformType,
    urlInput: String,
    isPro: Boolean,
    isParsingUrl: Boolean,
    onUrlChanged: (String) -> Unit,
    onClearUrl: () -> Unit,
    onOpenQualityModal: () -> Unit,
    onQuickDownload: () -> Unit
) {
    val context = LocalContext.current

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(12.dp, RoundedCornerShape(26.dp), ambientColor = BurgundyDeep.copy(alpha = 0.25f))
            .clip(RoundedCornerShape(26.dp))
            .background(DarkContainer)
            .border(1.dp, DarkCardBorder, RoundedCornerShape(26.dp))
            .padding(20.dp)
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Paste the link for magic:",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )

                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.White.copy(alpha = 0.25f),
                                    Color.White.copy(alpha = 0.08f)
                                )
                            )
                        )
                        .border(1.dp, Color.White.copy(alpha = 0.4f), CircleShape)
                        .clickable {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                            if (clipText.isNotBlank()) {
                                onUrlChanged(clipText)
                            }
                        }
                        .testTag("liquid_paste_icon"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentPaste,
                        contentDescription = "Paste from Clipboard",
                        tint = GoldAccent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = urlInput,
                onValueChange = onUrlChanged,
                placeholder = {
                    Text(platform.placeholderUrl, color = Color.White.copy(alpha = 0.4f), fontSize = 12.sp)
                },
                trailingIcon = {
                    if (urlInput.isNotBlank()) {
                        IconButton(onClick = onClearUrl) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear", tint = Color.White.copy(alpha = 0.6f))
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("platform_url_input"),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = GoldAccent,
                    unfocusedBorderColor = DarkCardBorder,
                    focusedLabelColor = GoldAccent,
                    unfocusedLabelColor = Color.White.copy(alpha = 0.6f)
                ),
                shape = RoundedCornerShape(16.dp),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(18.dp))

            // Show Animatable parsing progress banner while analyzing pasted URL
            if (isParsingUrl) {
                VideoUrlParsingBanner(
                    title = "Parsing ${platform.title} Link...",
                    subtitle = "Extracting video metadata & stream resolutions",
                    accentColor = platform.brandColor
                )
            } else {
                // Standard Regular Video Flow: Quick Download & Select Quality
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onQuickDownload,
                        modifier = Modifier
                            .weight(1.1f)
                            .height(50.dp)
                            .testTag("platform_quick_download_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(BurgundyAccent, AmberPro)
                                    ),
                                    shape = RoundedCornerShape(16.dp)
                                )
                                .border(1.dp, GoldAccent.copy(alpha = 0.5f), RoundedCornerShape(16.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(Icons.Default.Bolt, contentDescription = null, tint = GoldAccent, modifier = Modifier.size(18.dp))
                                Text(
                                    text = if (isPro) "Quick (4K Ultra)" else "Quick Download",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    Button(
                        onClick = onOpenQualityModal,
                        modifier = Modifier
                            .weight(0.9f)
                            .height(50.dp)
                            .testTag("platform_select_quality_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = DarkContainerElevated),
                        shape = RoundedCornerShape(16.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, DarkCardBorder)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Default.Tune, contentDescription = null, tint = GoldAccent, modifier = Modifier.size(16.dp))
                            Text("Quality", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}


