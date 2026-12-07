package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.components.DebugBuildDiagnosticsDialog
import com.example.ui.components.FloatingLiquidDock
import com.example.ui.components.InAppToastBanner
import com.example.ui.components.LaunchSplashPopup
import com.example.ui.components.MediaPreviewModal
import com.example.ui.components.QualitySelectorModal
import com.example.ui.components.SecretUpgradeDialog
import com.example.ui.components.SubscriptionModal
import com.example.ui.components.TopHeader
import com.example.ui.screens.DownloadsScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ProgressScreen
import com.example.ui.screens.VideoToMp4Screen
import com.example.ui.theme.CreamBackground
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.AppTab
import com.example.viewmodel.MainViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                PenguinPlusApp()
            }
        }
    }
}

@Composable
fun PenguinPlusApp(viewModel: MainViewModel = viewModel()) {
    val currentTab by viewModel.currentTab.collectAsState()
    val activeDownloads by viewModel.repository.activeDownloads.collectAsState()
    val completedDownloads by viewModel.repository.completedDownloads.collectAsState()
    val downloadHistory by viewModel.repository.downloadHistory.collectAsState()
    val subscriptionState by viewModel.subscriptionState.collectAsState()

    val selectedPlatform by viewModel.selectedPlatform.collectAsState()
    val selectedSubCategory by viewModel.selectedSubCategory.collectAsState()
    val urlInput by viewModel.urlInput.collectAsState()

    val isParsingUrl by viewModel.isParsingUrl.collectAsState()
    val shortAvailableFormats by viewModel.shortAvailableFormats.collectAsState()
    val selectedShortFormat by viewModel.selectedShortFormat.collectAsState()
    val shortDetectedTitle by viewModel.shortDetectedTitle.collectAsState()
    val shortUnavailable1080pReason by viewModel.shortUnavailable1080pReason.collectAsState()
    val shortMetadataError by viewModel.shortMetadataError.collectAsState()
    val isParsingStories by viewModel.isParsingStories.collectAsState()
    val parsedStories by viewModel.parsedStories.collectAsState()
    val parsedProfileInfo by viewModel.parsedProfileInfo.collectAsState()

    val showQualityModal by viewModel.showQualityModal.collectAsState()
    val showSubscriptionModal by viewModel.showSubscriptionModal.collectAsState()
    val showSecretUpgradeDialog by viewModel.showSecretUpgradeDialog.collectAsState()
    val previewItem by viewModel.previewItem.collectAsState()

    val activeToast by viewModel.activeToast.collectAsState()
    val isSubmittingPayment by viewModel.isSubmittingPayment.collectAsState()
    val paymentFeedbackMessage by viewModel.paymentFeedbackMessage.collectAsState()
    val isVerifyingSecret by viewModel.isVerifyingSecret.collectAsState()
    val secretUpgradeError by viewModel.secretUpgradeError.collectAsState()
    val isInspectingSiteA by viewModel.isInspectingSiteA.collectAsState()
    val siteADetectedMedia by viewModel.siteADetectedMedia.collectAsState()
    val siteADetectionNotice by viewModel.siteADetectionNotice.collectAsState()
    val showVideoToMp4 by viewModel.showVideoToMp4.collectAsState()
    val videoConversionState by viewModel.videoConversionState.collectAsState()
    var showLaunchSplash by rememberSaveable { mutableStateOf(true) }
    var showDebugDiagnostics by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = CreamBackground,
        topBar = {
            TopHeader(
                subscriptionState = subscriptionState,
                onProBadgeClick = { viewModel.openSubscriptionModal() },
                onDebugBuildClick = { if (BuildConfig.DEBUG) showDebugDiagnostics = true }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(CreamBackground)
        ) {
            when (currentTab) {
                AppTab.HOME -> {
                    if (showVideoToMp4) {
                        VideoToMp4Screen(
                            state = videoConversionState,
                            onBack = { viewModel.closeVideoToMp4() },
                            onVideoPicked = { viewModel.inspectVideoForMp4(it) },
                            onStartConversion = { viewModel.startVideoToMp4Conversion() },
                            onCancelConversion = { viewModel.cancelVideoToMp4Conversion() },
                            onSaveToGallery = { viewModel.saveConvertedVideoToGallery() }
                        )
                    } else {
                        HomeScreen(
                            selectedPlatform = selectedPlatform,
                            selectedSubCategory = selectedSubCategory,
                            urlInput = urlInput,
                            isPro = subscriptionState.isPro,
                            isYouTubeShort = viewModel.isYouTubeShort(),
                            isParsingUrl = isParsingUrl,
                            isParsingStories = isParsingStories,
                            parsedStories = parsedStories,
                            parsedProfileInfo = parsedProfileInfo,
                            onPlatformSelected = { viewModel.selectPlatform(it) },
                            onSubCategorySelected = { viewModel.selectSubCategory(it) },
                            onUrlChanged = { viewModel.onUrlChanged(it) },
                            onClearUrl = { viewModel.clearUrl() },
                            onOpenQualityModal = { viewModel.openQualitySelector() },
                            onQuickDownload = { viewModel.triggerQuickDownload() },
                            onDownloadShortDirect = { viewModel.downloadYouTubeShortDirect() },
                            onParseStories = { input, isHighlight ->
                                viewModel.parseInstagramStoriesOrHighlights(input, isHighlight)
                            },
                            onToggleStorySelection = { viewModel.toggleStorySelection(it) },
                            onSelectAllStories = { viewModel.selectAllStories(it) },
                            onDownloadSelectedStories = { viewModel.downloadSelectedStories() },
                            isInspectingSiteA = isInspectingSiteA,
                            siteADetectedMedia = siteADetectedMedia,
                            siteADetectionNotice = siteADetectionNotice,
                            onInspectSiteAMedia = { viewModel.inspectSiteAMedia(it) },
                            onBrowserMediaDetected = { viewModel.addBrowserDetectedMedia(it) },
                            onBrowserDiagnosticNotice = { viewModel.onSiteABrowserNotice(it) },
                            onSiteAPageNavigated = { viewModel.onSiteAPageNavigated() },
                            onDownloadSiteADetected = { media, convertToMp4 ->
                                viewModel.downloadSiteADetectedMedia(media, convertToMp4)
                            },
                            onOpenVideoToMp4 = { viewModel.openVideoToMp4() },
                            shortAvailableFormats = shortAvailableFormats,
                            selectedShortFormat = selectedShortFormat,
                            shortDetectedTitle = shortDetectedTitle,
                            shortUnavailable1080pReason = shortUnavailable1080pReason,
                            shortMetadataError = shortMetadataError,
                            onSelectShortFormat = { viewModel.selectShortFormat(it) },
                            onRetryInspectShort = { viewModel.retryInspectShort() }
                        )
                    }
                }

                AppTab.PROGRESS -> {
                    ProgressScreen(
                        activeDownloads = activeDownloads,
                        onPause = { viewModel.repository.pauseDownload(it) },
                        onResume = { viewModel.repository.resumeDownload(it) },
                        onCancel = { viewModel.repository.cancelDownload(it) },
                        onGoToHome = { viewModel.selectTab(AppTab.HOME) }
                    )
                }

                AppTab.DOWNLOADS -> {
                    DownloadsScreen(
                        completedDownloads = completedDownloads,
                        downloadHistory = downloadHistory,
                        onItemClick = { viewModel.setPreviewItem(it) },
                        onDeleteCompleted = { viewModel.repository.deleteCompleted(it) },
                        onDeleteHistoryItem = { viewModel.repository.deleteHistoryItem(it) },
                        onClearAllHistory = { viewModel.repository.clearAllHistory() },
                        onRedownload = { viewModel.repository.redownloadHistoryItem(it) },
                        onGoToHome = { viewModel.selectTab(AppTab.HOME) }
                    )
                }
            }

            // In-App Toast Banner ("Downloading bro", "Done", "Sorry bro")
            InAppToastBanner(
                toast = activeToast,
                modifier = Modifier.align(Alignment.BottomCenter)
            )

            // Floating Liquid Dock at Bottom (Home, Progress, Downloads)
            FloatingLiquidDock(
                currentTab = currentTab,
                activeDownloadsCount = activeDownloads.size,
                completedDownloadsCount = completedDownloads.size,
                onTabSelected = { viewModel.selectTab(it) },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }

    // Modal: Quality Selector
    QualitySelectorModal(
        isOpen = showQualityModal,
        isPro = subscriptionState.isPro,
        onDismiss = { viewModel.closeQualitySelector() },
        onResolutionSelected = { viewModel.onResolutionSelected(it) },
        onQuickDownload = { viewModel.triggerQuickDownload() }
    )

    // Modal: Pro Subscription & bKash Payment
    SubscriptionModal(
        isOpen = showSubscriptionModal,
        isSubmitting = isSubmittingPayment,
        feedbackMessage = paymentFeedbackMessage,
        onDismiss = { viewModel.closeSubscriptionModal() },
        onSubmitPayment = { plan, email, phone, trxId ->
            viewModel.submitBkashPayment(plan, email, phone, trxId)
        },
        onOpenSecretUpgrade = {
            viewModel.openSecretUpgradeDialog()
        }
    )

    // Modal: Secret Free Upgrade
    SecretUpgradeDialog(
        isOpen = showSecretUpgradeDialog,
        isVerifying = isVerifyingSecret,
        errorMessage = secretUpgradeError,
        onClearError = { viewModel.clearSecretUpgradeError() },
        onDismiss = { viewModel.closeSecretUpgradeDialog() },
        onVerify = { email, pass ->
            viewModel.verifySecretUpgrade(email, pass)
        }
    )

    // Modal: Media Preview & Player
    MediaPreviewModal(
        item = previewItem,
        onDismiss = { viewModel.setPreviewItem(null) },
        onDelete = { viewModel.repository.deleteCompleted(it) }
    )

    // 3-Second Launch Splash Popup ("powered by Sonnet")
    LaunchSplashPopup(
        visible = showLaunchSplash,
        onDismiss = { showLaunchSplash = false }
    )

    if (BuildConfig.DEBUG) {
        DebugBuildDiagnosticsDialog(
            isOpen = showDebugDiagnostics,
            onDismiss = { showDebugDiagnostics = false }
        )
    }
}
