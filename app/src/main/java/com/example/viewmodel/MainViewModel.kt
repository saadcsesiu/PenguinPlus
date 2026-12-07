package com.example.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.BackendService
import com.example.data.DownloadRepository
import com.example.data.ToastEvent
import com.example.data.UserPreferences
import com.example.downloader.ResolvedMediaMetadata
import com.example.downloader.SiteADetectedMedia
import com.example.downloader.SiteAMediaKind
import com.example.model.DownloadHistoryItem
import com.example.model.DownloadItem
import com.example.model.PlatformType
import com.example.ui.components.SiteABrowserDetectionHelper
import com.example.model.SubscriptionPlan
import com.example.model.SubscriptionState
import com.example.model.VideoConversionState
import com.example.model.VideoConversionStatus
import com.example.model.VideoResolution
import com.example.webportal.WebPortalConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

enum class AppTab(val title: String) {
    HOME("Home"),
    PROGRESS("Progress"),
    DOWNLOADS("Downloads")
}

data class ActiveToast(
    val message: String,
    val isError: Boolean = false,
    val isDone: Boolean = false
)

class MainViewModel internal constructor(
    application: Application,
    repositoryOverride: DownloadRepository?
) : AndroidViewModel(application) {

    constructor(application: Application) : this(application, null)

    val userPreferences = UserPreferences(application)
    val backendService = BackendService(userPreferences)
    val repository = repositoryOverride ?: DownloadRepository(application, viewModelScope, backendService = backendService)

    // Navigation & Tabs
    private val _currentTab = MutableStateFlow(AppTab.HOME)
    val currentTab: StateFlow<AppTab> = _currentTab.asStateFlow()

    // Home Section Platform Selection
    private val _selectedPlatform = MutableStateFlow<PlatformType?>(null)
    val selectedPlatform: StateFlow<PlatformType?> = _selectedPlatform.asStateFlow()

    private val _selectedSubCategory = MutableStateFlow("All")
    val selectedSubCategory: StateFlow<String> = _selectedSubCategory.asStateFlow()

    private val _urlInput = MutableStateFlow("")
    val urlInput: StateFlow<String> = _urlInput.asStateFlow()

    // Video URL Parsing State (drives custom Animatable circular progress feedback)
    private val _isParsingUrl = MutableStateFlow(false)
    val isParsingUrl: StateFlow<Boolean> = _isParsingUrl.asStateFlow()

    // Modals
    private val _showQualityModal = MutableStateFlow(false)
    val showQualityModal: StateFlow<Boolean> = _showQualityModal.asStateFlow()

    private val _showSubscriptionModal = MutableStateFlow(false)
    val showSubscriptionModal: StateFlow<Boolean> = _showSubscriptionModal.asStateFlow()

    private val _showSecretUpgradeDialog = MutableStateFlow(false)
    val showSecretUpgradeDialog: StateFlow<Boolean> = _showSecretUpgradeDialog.asStateFlow()

    private val _previewItem = MutableStateFlow<DownloadItem?>(null)
    val previewItem: StateFlow<DownloadItem?> = _previewItem.asStateFlow()

    // Toast UI state
    private val _activeToast = MutableStateFlow<ActiveToast?>(null)
    val activeToast: StateFlow<ActiveToast?> = _activeToast.asStateFlow()

    // Subscription & Payment state
    val subscriptionState: StateFlow<SubscriptionState> = userPreferences.subscriptionState

    private val _isSubmittingPayment = MutableStateFlow(false)
    val isSubmittingPayment: StateFlow<Boolean> = _isSubmittingPayment.asStateFlow()

    private val _paymentFeedbackMessage = MutableStateFlow<String?>(null)
    val paymentFeedbackMessage: StateFlow<String?> = _paymentFeedbackMessage.asStateFlow()

    private val _isVerifyingSecret = MutableStateFlow(false)
    val isVerifyingSecret: StateFlow<Boolean> = _isVerifyingSecret.asStateFlow()

    private val _secretUpgradeError = MutableStateFlow<String?>(null)
    val secretUpgradeError: StateFlow<String?> = _secretUpgradeError.asStateFlow()

    // Site A Browser & Detected Media State
    private val _isInspectingSiteA = MutableStateFlow(false)
    val isInspectingSiteA: StateFlow<Boolean> = _isInspectingSiteA.asStateFlow()

    private val _siteADetectedMedia = MutableStateFlow<List<SiteADetectedMedia>>(emptyList())
    val siteADetectedMedia: StateFlow<List<SiteADetectedMedia>> = _siteADetectedMedia.asStateFlow()

    private val _siteADetectionNotice = MutableStateFlow<String?>(null)
    val siteADetectionNotice: StateFlow<String?> = _siteADetectionNotice.asStateFlow()

    // Dedicated Video to MP4 Tool State
    private val _showVideoToMp4 = MutableStateFlow(false)
    val showVideoToMp4: StateFlow<Boolean> = _showVideoToMp4.asStateFlow()

    // Dedicated Website-Powered Downloader Portal State (IG, TiK, YT)
    private val _activeWebPortal = MutableStateFlow<WebPortalConfig?>(null)
    val activeWebPortal: StateFlow<WebPortalConfig?> = _activeWebPortal.asStateFlow()

    private val _videoConversionState = MutableStateFlow(VideoConversionState())
    val videoConversionState: StateFlow<VideoConversionState> = _videoConversionState.asStateFlow()

    private var toastJob: Job? = null
    private var parseUrlJob: Job? = null
    private var siteAInspectJob: Job? = null
    private var videoConversionJob: Job? = null
    private var activeVideoConversionTaskId: String? = null
    private var latestConvertedFile: File? = null
    private var cachedResolvedTitle: Pair<String, String>? = null
    private var cachedResolvedMetadata: Pair<String, ResolvedMediaMetadata>? = null
    private val enrichedSiteAUrls = mutableSetOf<String>()

    init {
        // Collect repository toast events
        viewModelScope.launch {
            repository.toastEvents.collectLatest { event ->
                showToast(
                    message = event.message,
                    durationMs = event.durationMs,
                    isError = event is ToastEvent.Sorry,
                    isDone = event is ToastEvent.Done
                )
            }
        }
    }

    fun selectTab(tab: AppTab) {
        _currentTab.value = tab
        if (tab != AppTab.HOME) {
            _showVideoToMp4.value = false
            _activeWebPortal.value = null
        }
    }

    fun openVideoToMp4() {
        _currentTab.value = AppTab.HOME
        _showVideoToMp4.value = true
        _activeWebPortal.value = null
    }

    fun closeVideoToMp4() {
        _showVideoToMp4.value = false
    }

    fun openWebPortal(portal: WebPortalConfig) {
        _currentTab.value = AppTab.HOME
        _showVideoToMp4.value = false
        _selectedPlatform.value = null
        _activeWebPortal.value = portal
    }

    fun closeWebPortal() {
        _activeWebPortal.value = null
    }

    fun startWebPortalDownload(
        portal: WebPortalConfig,
        downloadUrl: String,
        userAgent: String? = null,
        contentDisposition: String? = null,
        mimeType: String? = null,
        cookies: String? = null,
        referer: String? = null
    ): Boolean {
        return repository.startWebPortalDownload(
            portal = portal,
            downloadUrl = downloadUrl,
            userAgent = userAgent,
            contentDisposition = contentDisposition,
            mimeType = mimeType,
            cookies = cookies,
            referer = referer
        )
    }

    fun selectPlatform(platform: PlatformType?) {
        _selectedPlatform.value = platform
        if (platform != null) {
            _selectedSubCategory.value = platform.subCategories.firstOrNull() ?: "All"
            _siteADetectedMedia.value = emptyList()
            _siteADetectionNotice.value = null
            enrichedSiteAUrls.clear()
        }
    }

    fun selectSubCategory(sub: String) {
        _selectedSubCategory.value = sub
    }

    fun onUrlChanged(newUrl: String) {
        _urlInput.value = newUrl
        parseUrlJob?.cancel()

        val trimmed = newUrl.trim()
        if (trimmed.isBlank()) {
            _isParsingUrl.value = false
            return
        }

        // Auto detect platform if on Home and link is pasted
        if (_selectedPlatform.value == null) {
            val detected = PlatformType.detectPlatform(trimmed)
            _selectedPlatform.value = detected
            _selectedSubCategory.value = detected.subCategories.firstOrNull() ?: "All"
        }

        val looksLikeVideoUrl = trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            (trimmed.contains(".") && !trimmed.contains(" ") && trimmed.length >= 8)

        val targetPlatform = _selectedPlatform.value ?: PlatformType.detectPlatform(trimmed)
        val skipAutoMetadataFetch = targetPlatform == PlatformType.INSTAGRAM

        if (looksLikeVideoUrl && !skipAutoMetadataFetch) {
            val targetSubCat = _selectedSubCategory.value

            val existingMeta = cachedResolvedMetadata?.takeIf {
                it.first == trimmed && it.second.platform == targetPlatform
            }?.second ?: repository.getCachedMetadata(targetPlatform, trimmed, targetSubCat)
            if (existingMeta != null) {
                cachedResolvedTitle = trimmed to existingMeta.title
                cachedResolvedMetadata = trimmed to existingMeta
                _isParsingUrl.value = false
                return
            }

            _isParsingUrl.value = true
            parseUrlJob = viewModelScope.launch {
                try {
                    delay(URL_PARSE_DEBOUNCE_MS)
                    val metaResult = repository.fetchMetadata(targetPlatform, trimmed, targetSubCat)
                    if (_urlInput.value.trim() == trimmed) {
                        metaResult.onSuccess { meta ->
                            cachedResolvedTitle = trimmed to meta.title
                            cachedResolvedMetadata = trimmed to meta
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                        }
                    }
                } finally {
                    if (_urlInput.value.trim() == trimmed || parseUrlJob?.isActive != true) {
                        _isParsingUrl.value = false
                    }
                }
            }
        } else {
            _isParsingUrl.value = false
        }
    }

    fun clearUrl() {
        parseUrlJob?.cancel()
        siteAInspectJob?.cancel()
        _isParsingUrl.value = false
        _isInspectingSiteA.value = false
        _urlInput.value = ""
        cachedResolvedTitle = null
        cachedResolvedMetadata = null
        _siteADetectedMedia.value = emptyList()
        _siteADetectionNotice.value = null
        enrichedSiteAUrls.clear()
    }

    // Site A Deep Inspection & Browser Sniffer Handlers
    fun inspectSiteAMedia(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) {
            showToast("Enter a website or media link first bro!", 2500, isError = true)
            return
        }
        siteAInspectJob?.cancel()
        _isInspectingSiteA.value = true
        siteAInspectJob = viewModelScope.launch {
            val result = repository.inspectSiteAMediaDetailed(trimmed)
            _isInspectingSiteA.value = false
            result.onSuccess { outcome ->
                val merged = SiteABrowserDetectionHelper.mergeAndPrioritizeDetectedMedia(
                    incoming = outcome.items,
                    existing = _siteADetectedMedia.value
                )
                _siteADetectedMedia.value = merged
                val hasPlayableVideo = merged.any {
                    !it.isDrmProtected && (
                        it.kind == SiteAMediaKind.VIDEO ||
                            it.kind == SiteAMediaKind.HLS_STREAM ||
                            it.kind == SiteAMediaKind.DASH_STREAM
                        )
                }
                _siteADetectionNotice.value = when {
                    hasPlayableVideo -> null
                    !outcome.diagnosticNotice.isNullOrBlank() -> outcome.diagnosticNotice
                    merged.any { it.isDrmProtected } -> merged.first { it.isDrmProtected }.drmMessage
                    merged.isNotEmpty() ->
                        "Detected ${merged.size} non-video asset(s), but no downloadable video stream was found yet. If the page plays video via JavaScript, press Play inside the browser and tap Scan Media again."
                    else ->
                        "No downloadable media found on that page. Try opening it in the Browser and playing the video first."
                }
                if (outcome.items.isEmpty() && merged.isEmpty()) {
                    showToast("No downloadable media found on that page. Try opening it in the Browser!", 3500, isError = true)
                } else {
                    showToast("Detected ${merged.size} media source(s)!", 2500, isDone = true)
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _siteADetectionNotice.value = err.message ?: "Unable to scan URL."
                showToast(err.message ?: "Unable to scan URL.", 3500, isError = true)
            }
        }
    }

    fun addBrowserDetectedMedia(items: List<SiteADetectedMedia>) {
        if (items.isEmpty()) return

        val immediate = items.filterNot { it.sourceDetail?.contains("unverified", ignoreCase = true) == true }
        if (immediate.isNotEmpty()) {
            val merged = SiteABrowserDetectionHelper.mergeAndPrioritizeDetectedMedia(
                incoming = immediate,
                existing = _siteADetectedMedia.value
            )
            _siteADetectedMedia.value = merged
            if (merged.any {
                    !it.isDrmProtected && (
                        it.kind == SiteAMediaKind.VIDEO ||
                            it.kind == SiteAMediaKind.HLS_STREAM ||
                            it.kind == SiteAMediaKind.DASH_STREAM
                        )
                }
            ) {
                _siteADetectionNotice.value = null
            }
        }

        val toEnrich = items.filter { candidate ->
            val key = SiteABrowserDetectionHelper.canonicalUrlKey(candidate.url)
            val needsEnrichment = candidate.kind == SiteAMediaKind.HLS_STREAM ||
                candidate.kind == SiteAMediaKind.DASH_STREAM ||
                candidate.kind == SiteAMediaKind.VIDEO ||
                candidate.kind == SiteAMediaKind.AUDIO
            needsEnrichment && candidate.fileSizeBytes <= 0L && enrichedSiteAUrls.add(key)
        }

        if (toEnrich.isNotEmpty()) {
            viewModelScope.launch {
                toEnrich.forEach { candidate ->
                    val enriched = repository.enrichBrowserDetectedMedia(candidate)
                    if (enriched.isNotEmpty()) {
                        val updated = SiteABrowserDetectionHelper.mergeAndPrioritizeDetectedMedia(
                            incoming = enriched,
                            existing = _siteADetectedMedia.value
                        )
                        _siteADetectedMedia.value = updated
                        val hasPlayable = updated.any {
                            !it.isDrmProtected && (
                                it.kind == SiteAMediaKind.VIDEO ||
                                    it.kind == SiteAMediaKind.HLS_STREAM ||
                                    it.kind == SiteAMediaKind.DASH_STREAM
                                )
                        }
                        if (hasPlayable) {
                            _siteADetectionNotice.value = null
                        } else if (enriched.any { it.isDrmProtected }) {
                            _siteADetectionNotice.value = enriched.first { it.isDrmProtected }.drmMessage
                        }
                    }
                }
            }
        }
    }

    fun onSiteABrowserNotice(notice: String?) {
        val hasPlayableVideo = _siteADetectedMedia.value.any {
            !it.isDrmProtected && (
                it.kind == SiteAMediaKind.VIDEO ||
                    it.kind == SiteAMediaKind.HLS_STREAM ||
                    it.kind == SiteAMediaKind.DASH_STREAM
                )
        }
        if (!hasPlayableVideo) {
            _siteADetectionNotice.value = notice
        }
    }

    fun onSiteAPageNavigated() {
        _siteADetectedMedia.value = emptyList()
        _siteADetectionNotice.value = null
        enrichedSiteAUrls.clear()
    }

    fun downloadSiteADetectedMedia(media: SiteADetectedMedia, convertToMp4: Boolean) {
        val isPro = subscriptionState.value.isPro
        val resolution = if (isPro) VideoResolution.RES_4K else VideoResolution.RES_1080P
        val started = repository.startSiteADetectedDownload(
            media = media,
            convertToMp4 = convertToMp4,
            resolution = resolution
        )
        if (started) {
            _currentTab.value = AppTab.PROGRESS
        }
    }

    // Dedicated Local Video to MP4 Actions
    fun inspectVideoForMp4(uri: Uri) {
        videoConversionJob?.cancel()
        latestConvertedFile = null
        _videoConversionState.value = VideoConversionState(
            status = VideoConversionStatus.INSPECTING,
            progress = 0.1f,
            statusMessage = "Inspecting local video metadata & codecs..."
        )
        viewModelScope.launch {
            val result = repository.videoToMp4Engine.inspectUri(uri)
            result.onSuccess { info ->
                _videoConversionState.value = VideoConversionState(
                    sourceInfo = info,
                    status = VideoConversionStatus.READY,
                    progress = 0f,
                    statusMessage = "${info.strategyLabel} ready.",
                    compatibilityNote = info.droppedTrackNotes.takeIf { it.isNotEmpty() }?.joinToString(" ")
                )
            }.onFailure { err ->
                _videoConversionState.value = VideoConversionState(
                    status = VideoConversionStatus.FAILED,
                    statusMessage = "Failed to inspect selected video.",
                    errorMessage = err.message ?: "Unable to read selected video metadata."
                )
            }
        }
    }

    fun startVideoToMp4Conversion() {
        val info = _videoConversionState.value.sourceInfo ?: return
        val sourceUri = runCatching { Uri.parse(info.uriString) }.getOrNull() ?: return
        val taskId = UUID.randomUUID().toString()
        activeVideoConversionTaskId = taskId
        latestConvertedFile = null

        _videoConversionState.value = _videoConversionState.value.copy(
            status = VideoConversionStatus.CONVERTING,
            progress = 0.02f,
            statusMessage = "Starting MP4 conversion...",
            outputFileName = null,
            outputUriString = null,
            outputSizeBytes = 0L,
            isSavedToGallery = false,
            errorMessage = null,
            validation = null
        )

        videoConversionJob?.cancel()
        videoConversionJob = viewModelScope.launch {
            try {
                val result = repository.videoToMp4Engine.convertUriToMp4(
                    taskId = taskId,
                    sourceUri = sourceUri,
                    sourceInfo = info,
                    onProgress = { progress, msg ->
                        _videoConversionState.value = _videoConversionState.value.copy(
                            status = VideoConversionStatus.CONVERTING,
                            progress = progress.coerceIn(0f, 0.99f),
                            statusMessage = msg
                        )
                    }
                )
                result.onSuccess { conv ->
                    latestConvertedFile = conv.outputFile
                    _videoConversionState.value = _videoConversionState.value.copy(
                        status = VideoConversionStatus.COMPLETED,
                        progress = 1f,
                        statusMessage = "Conversion completed & verified!",
                        outputFileName = conv.outputFileName,
                        outputUriString = conv.shareUriString,
                        outputSizeBytes = conv.outputSizeBytes,
                        usedRemux = conv.usedRemux,
                        isSavedToGallery = false,
                        errorMessage = null,
                        validation = conv.validation,
                        compatibilityNote = conv.compatibilityNote ?: _videoConversionState.value.compatibilityNote
                    )
                    showToast("Converted to MP4 cleanly!", 2500, isDone = true)
                }.onFailure { err ->
                    _videoConversionState.value = _videoConversionState.value.copy(
                        status = VideoConversionStatus.FAILED,
                        progress = 0f,
                        statusMessage = "Conversion failed.",
                        errorMessage = err.message ?: "Unable to convert selected video to MP4.",
                        validation = null
                    )
                    showToast(err.message ?: "Conversion failed.", 3500, isError = true)
                }
            } catch (e: CancellationException) {
                _videoConversionState.value = _videoConversionState.value.copy(
                    status = VideoConversionStatus.CANCELLED,
                    progress = 0f,
                    statusMessage = "Conversion cancelled. Temporary files cleaned up.",
                    errorMessage = null,
                    validation = null
                )
                throw e
            } finally {
                activeVideoConversionTaskId = null
            }
        }
    }

    fun cancelVideoToMp4Conversion() {
        activeVideoConversionTaskId?.let { repository.videoToMp4Engine.cancel(it) }
        videoConversionJob?.cancel()
        videoConversionJob = null
        _videoConversionState.value = _videoConversionState.value.copy(
            status = VideoConversionStatus.CANCELLED,
            progress = 0f,
            statusMessage = "Conversion cancelled.",
            errorMessage = null
        )
    }

    fun saveConvertedVideoToGallery() {
        val current = _videoConversionState.value
        val file = latestConvertedFile
        val displayName = current.outputFileName ?: return
        if (file == null || !file.exists()) {
            showToast("Converted MP4 file is no longer in temporary storage.", 3000, isError = true)
            return
        }
        viewModelScope.launch {
            val saved = repository.videoToMp4Engine.saveConvertedFileToGallery(file, displayName)
            if (saved != null) {
                _videoConversionState.value = _videoConversionState.value.copy(
                    outputUriString = saved.uri.toString(),
                    isSavedToGallery = true,
                    statusMessage = "Saved to Movies/Penguin Plus!"
                )
                showToast("Saved MP4 to Movies/Penguin Plus!", 2500, isDone = true)
            } else {
                showToast("Unable to save MP4 to device Gallery.", 3000, isError = true)
            }
        }
    }

    fun openQualitySelector() {
        if (_urlInput.value.isBlank()) {
            showToast("Please paste a link first bro!", 2500, isError = true)
            return
        }
        _showQualityModal.value = true
    }

    fun closeQualitySelector() {
        _showQualityModal.value = false
    }

    fun openSubscriptionModal() {
        _showSubscriptionModal.value = true
    }

    fun closeSubscriptionModal() {
        _showSubscriptionModal.value = false
        _paymentFeedbackMessage.value = null
    }

    fun openSecretUpgradeDialog() {
        _secretUpgradeError.value = null
        _showSecretUpgradeDialog.value = true
    }

    fun closeSecretUpgradeDialog() {
        _showSecretUpgradeDialog.value = false
        _secretUpgradeError.value = null
        _isVerifyingSecret.value = false
    }

    fun clearSecretUpgradeError() {
        _secretUpgradeError.value = null
    }

    fun setPreviewItem(item: DownloadItem?) {
        _previewItem.value = item
    }

    fun triggerQuickDownload() {
        val trimmedUrl = _urlInput.value.trim()
        if (trimmedUrl.isBlank()) {
            showToast("Paste a link first for magic!", 2500, isError = true)
            return
        }

        val platform = _selectedPlatform.value ?: PlatformType.detectPlatform(trimmedUrl)
        val isPro = subscriptionState.value.isPro
        val bestResolution = if (isPro) VideoResolution.RES_4K else VideoResolution.RES_720P
        val titleHint = cachedResolvedMetadata?.takeIf { it.first == trimmedUrl }?.second?.title
            ?: cachedResolvedTitle?.takeIf { it.first == trimmedUrl }?.second

        val started = repository.startDownload(
            platform = platform,
            url = trimmedUrl,
            subCategory = _selectedSubCategory.value,
            resolution = bestResolution,
            title = titleHint
        )

        closeQualitySelector()
        if (started) {
            _currentTab.value = AppTab.PROGRESS
        }
    }

    fun onResolutionSelected(resolution: VideoResolution) {
        val isPro = subscriptionState.value.isPro
        if (resolution.isProRequired && !isPro) {
            closeQualitySelector()
            openSubscriptionModal()
            return
        }

        val trimmedUrl = _urlInput.value.trim()
        val platform = _selectedPlatform.value ?: PlatformType.detectPlatform(trimmedUrl)
        val titleHint = cachedResolvedMetadata?.takeIf { it.first == trimmedUrl }?.second?.title
            ?: cachedResolvedTitle?.takeIf { it.first == trimmedUrl }?.second

        val started = repository.startDownload(
            platform = platform,
            url = trimmedUrl,
            subCategory = _selectedSubCategory.value,
            resolution = resolution,
            title = titleHint
        )

        closeQualitySelector()
        if (started) {
            _currentTab.value = AppTab.PROGRESS
        }
    }

    fun submitBkashPayment(plan: SubscriptionPlan, email: String, senderNumber: String, trxId: String) {
        if (email.isBlank() || !email.contains("@")) {
            _paymentFeedbackMessage.value = "Please enter a valid email address."
            return
        }
        if (senderNumber.isBlank() || senderNumber.length < 11) {
            _paymentFeedbackMessage.value = "Please enter valid 11-digit bKash sender number."
            return
        }
        if (trxId.isBlank() || trxId.length < 6) {
            _paymentFeedbackMessage.value = "Please enter a valid Transaction ID (TrxID)."
            return
        }

        viewModelScope.launch {
            _isSubmittingPayment.value = true
            _paymentFeedbackMessage.value = null

            val result = backendService.submitPayment(
                planTitle = plan.title,
                amountBdt = plan.priceBdt,
                email = email.trim(),
                senderNumber = senderNumber.trim(),
                trxId = trxId.trim()
            )

            _isSubmittingPayment.value = false
            result.onSuccess { msg ->
                _paymentFeedbackMessage.value = "Payment submitted! Status: PENDING VERIFICATION.\nOur admin will verify TrxID ($trxId) and activate your subscription."
                showToast("Payment submitted for verification!", 3500, isDone = true)
                delay(3000)
                closeSubscriptionModal()
            }.onFailure { err ->
                _paymentFeedbackMessage.value = "${err.message ?: "Submission failed"}. Please verify TrxID."
            }
        }
    }

    fun verifySecretUpgrade(email: String, code: String) {
        val trimmedEmail = email.trim().lowercase()
        val trimmedCode = code.trim()

        if (trimmedEmail.isBlank() || !trimmedEmail.contains("@")) {
            _secretUpgradeError.value = "Please enter a valid authorized email."
            return
        }
        if (trimmedCode.isBlank()) {
            _secretUpgradeError.value = "Please enter your access code."
            return
        }

        viewModelScope.launch {
            _isVerifyingSecret.value = true
            _secretUpgradeError.value = null

            val result = backendService.verifyAndRedeemSecretUpgrade(trimmedEmail, trimmedCode)

            _isVerifyingSecret.value = false
            result.onSuccess {
                userPreferences.activateLifetimePro(email = trimmedEmail, isSecret = true)
                closeSecretUpgradeDialog()
                closeSubscriptionModal()
                showToast("Lifetime Pro Activated! Enjoy 4K & 1080p!", 3500, isDone = true)
            }.onFailure { err ->
                val msg = err.message ?: "Invalid credentials or redeem is unavailable."
                _secretUpgradeError.value = msg
                showToast(msg, 2500, isError = true)
            }
        }
    }

    fun updateAppsScriptUrl(newUrl: String) {
        userPreferences.appsScriptUrl = newUrl.trim()
        showToast("Apps Script Web App URL updated!", 2500, isDone = true)
    }

    private fun showToast(message: String, durationMs: Long = 3000, isError: Boolean = false, isDone: Boolean = false) {
        toastJob?.cancel()
        _activeToast.value = ActiveToast(message, isError, isDone)
        toastJob = viewModelScope.launch {
            delay(durationMs)
            _activeToast.value = null
        }
    }

    companion object {
        internal const val URL_PARSE_DEBOUNCE_MS = 250L
    }
}
