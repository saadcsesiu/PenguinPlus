package com.example.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.BackendService
import com.example.data.DownloadRepository
import com.example.data.ToastEvent
import com.example.data.UserPreferences
import com.example.downloader.MediaFormatOption
import com.example.downloader.ResolvedMediaMetadata
import com.example.downloader.SiteADetectedMedia
import com.example.downloader.SiteAMediaKind
import com.example.model.DownloadHistoryItem
import com.example.model.DownloadItem
import com.example.model.InstagramParsedMedia
import com.example.model.PlatformType
import com.example.ui.components.SiteABrowserDetectionHelper
import com.example.model.SubscriptionPlan
import com.example.model.SubscriptionState
import com.example.model.VideoConversionState
import com.example.model.VideoConversionStatus
import com.example.model.VideoResolution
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

class MainViewModel(application: Application) : AndroidViewModel(application) {

    val userPreferences = UserPreferences(application)
    val backendService = BackendService(userPreferences)
    val repository = DownloadRepository(application, viewModelScope, backendService = backendService)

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

    // YouTube Shorts Quality Inspection & Selection State
    private val _shortAvailableFormats = MutableStateFlow<List<MediaFormatOption>>(emptyList())
    val shortAvailableFormats: StateFlow<List<MediaFormatOption>> = _shortAvailableFormats.asStateFlow()

    private val _selectedShortFormat = MutableStateFlow<MediaFormatOption?>(null)
    val selectedShortFormat: StateFlow<MediaFormatOption?> = _selectedShortFormat.asStateFlow()

    private val _shortDetectedTitle = MutableStateFlow<String?>(null)
    val shortDetectedTitle: StateFlow<String?> = _shortDetectedTitle.asStateFlow()

    private val _shortUnavailable1080pReason = MutableStateFlow<String?>(null)
    val shortUnavailable1080pReason: StateFlow<String?> = _shortUnavailable1080pReason.asStateFlow()

    private val _shortMetadataError = MutableStateFlow<String?>(null)
    val shortMetadataError: StateFlow<String?> = _shortMetadataError.asStateFlow()

    // Instagram Story/Highlight Parsing State
    private val _isParsingStories = MutableStateFlow(false)
    val isParsingStories: StateFlow<Boolean> = _isParsingStories.asStateFlow()

    private val _parsedStories = MutableStateFlow<List<InstagramParsedMedia>>(emptyList())
    val parsedStories: StateFlow<List<InstagramParsedMedia>> = _parsedStories.asStateFlow()

    private val _parsedProfileInfo = MutableStateFlow<String?>(null)
    val parsedProfileInfo: StateFlow<String?> = _parsedProfileInfo.asStateFlow()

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

    private val _videoConversionState = MutableStateFlow(VideoConversionState())
    val videoConversionState: StateFlow<VideoConversionState> = _videoConversionState.asStateFlow()

    private var toastJob: Job? = null
    private var parseUrlJob: Job? = null
    private var storyLookupJob: Job? = null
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
        }
    }

    fun openVideoToMp4() {
        _currentTab.value = AppTab.HOME
        _showVideoToMp4.value = true
    }

    fun closeVideoToMp4() {
        _showVideoToMp4.value = false
    }

    fun selectPlatform(platform: PlatformType?) {
        _selectedPlatform.value = platform
        if (platform != null) {
            _selectedSubCategory.value = platform.subCategories.firstOrNull() ?: "All"
            // Reset story & Shorts parsed state when switching platforms
            _parsedStories.value = emptyList()
            _parsedProfileInfo.value = null
            _siteADetectedMedia.value = emptyList()
            _siteADetectionNotice.value = null
            enrichedSiteAUrls.clear()
            if (platform != PlatformType.YOUTUBE) {
                clearShortInspectionState()
            }
        }
    }

    fun selectSubCategory(sub: String) {
        _selectedSubCategory.value = sub
        // If switched away from Story/Highlight, clear parsed list
        if (sub != "Story" && sub != "Highlights") {
            _parsedStories.value = emptyList()
            _parsedProfileInfo.value = null
        }
        if (isYouTubeShort() && _urlInput.value.isNotBlank() && _shortAvailableFormats.value.isEmpty() && !_isParsingUrl.value) {
            inspectYouTubeShortUrl(_urlInput.value.trim())
        } else if (!isYouTubeShort()) {
            clearShortInspectionState()
        }
    }

    fun onUrlChanged(newUrl: String) {
        _urlInput.value = newUrl
        parseUrlJob?.cancel()
        clearShortInspectionState()

        val trimmed = newUrl.trim()
        if (trimmed.isBlank()) {
            _isParsingUrl.value = false
            return
        }

        // Auto detect platform if on Home and link is pasted
        if (_selectedPlatform.value == null) {
            val detected = PlatformType.detectPlatform(trimmed)
            _selectedPlatform.value = detected
            if (trimmed.contains("shorts", ignoreCase = true)) {
                _selectedSubCategory.value = "Shorts"
            } else if (detected == PlatformType.INSTAGRAM && trimmed.contains("/stories/highlights/", ignoreCase = true)) {
                _selectedSubCategory.value = "Highlights"
            } else if (detected == PlatformType.INSTAGRAM && trimmed.contains("stories", ignoreCase = true)) {
                _selectedSubCategory.value = "Story"
            } else {
                _selectedSubCategory.value = detected.subCategories.firstOrNull() ?: "All"
            }
        }

        val looksLikeVideoUrl = trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            (trimmed.contains(".") && !trimmed.contains(" ") && trimmed.length >= 8)

        val isStorySubCat = _selectedPlatform.value == PlatformType.INSTAGRAM &&
            (_selectedSubCategory.value == "Story" || _selectedSubCategory.value == "Highlights")

        if (looksLikeVideoUrl && !isStorySubCat) {
            val isShortUrl = isYouTubeShort()
            val targetPlatform = _selectedPlatform.value ?: PlatformType.detectPlatform(trimmed)
            val targetSubCat = if (isShortUrl) "Shorts" else _selectedSubCategory.value

            val existingMeta = cachedResolvedMetadata?.takeIf {
                it.first == trimmed && it.second.platform == targetPlatform
            }?.second ?: repository.getCachedMetadata(targetPlatform, trimmed, targetSubCat)
            if (existingMeta != null) {
                cachedResolvedTitle = trimmed to existingMeta.title
                cachedResolvedMetadata = trimmed to existingMeta
                if (isShortUrl) {
                    applyShortMetadata(existingMeta)
                }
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
                            if (isShortUrl) {
                                applyShortMetadata(meta)
                            }
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            if (isShortUrl) {
                                _shortMetadataError.value = err.message ?: "Unable to inspect Short qualities."
                            }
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

    fun retryInspectShort() {
        val trimmed = _urlInput.value.trim()
        if (trimmed.isNotBlank() && isYouTubeShort()) {
            repository.metadataCache.invalidateUrl(trimmed)
            val validation = repository.validateUrl(PlatformType.YOUTUBE, trimmed, "Shorts")
            if (validation.normalizedUrl.isNotBlank()) {
                repository.metadataCache.invalidateUrl(validation.normalizedUrl)
            }
            cachedResolvedMetadata = null
            inspectYouTubeShortUrl(trimmed)
        }
    }

    private fun inspectYouTubeShortUrl(trimmedUrl: String) {
        parseUrlJob?.cancel()
        clearShortInspectionState()
        _isParsingUrl.value = true
        parseUrlJob = viewModelScope.launch {
            try {
                val metaResult = repository.fetchMetadata(PlatformType.YOUTUBE, trimmedUrl, "Shorts")
                if (_urlInput.value.trim() == trimmedUrl) {
                    metaResult.onSuccess { meta ->
                        cachedResolvedTitle = trimmedUrl to meta.title
                        cachedResolvedMetadata = trimmedUrl to meta
                        applyShortMetadata(meta)
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        _shortMetadataError.value = err.message ?: "Unable to inspect Short qualities."
                    }
                }
            } finally {
                _isParsingUrl.value = false
            }
        }
    }

    internal fun applyShortMetadata(meta: ResolvedMediaMetadata) {
        val formats = meta.availableFormats.filter { !it.isAudioOnly }
        _shortAvailableFormats.value = formats
        _shortDetectedTitle.value = meta.title.takeIf { it.isNotBlank() }
        _shortMetadataError.value = null

        val isPro = subscriptionState.value.isPro
        val eligibleFormats = if (isPro) {
            formats
        } else {
            formats.filter { it.resolution != VideoResolution.RES_4K }.ifEmpty { formats }
        }
        val defaultFormat = eligibleFormats.maxByOrNull { it.resolution.ordinal } ?: formats.firstOrNull()
        _selectedShortFormat.value = defaultFormat

        val has1080OrHigher = formats.any { it.resolution.ordinal >= VideoResolution.RES_1080P.ordinal }
        _shortUnavailable1080pReason.value = if (formats.isNotEmpty() && !has1080OrHigher) {
            val availableSummary = formats.joinToString(", ") { fmt ->
                if (fmt.exactDimensionLabel.isNotBlank()) "${fmt.label} (${fmt.exactDimensionLabel})" else fmt.label
            }
            "1080p is not available from YouTube for this Short. Available resolutions: $availableSummary."
        } else {
            null
        }
    }

    fun selectShortFormat(option: MediaFormatOption) {
        if (option.resolution == VideoResolution.RES_4K && !subscriptionState.value.isPro) {
            openSubscriptionModal()
            return
        }
        _selectedShortFormat.value = option
    }

    private fun clearShortInspectionState() {
        _shortAvailableFormats.value = emptyList()
        _selectedShortFormat.value = null
        _shortDetectedTitle.value = null
        _shortUnavailable1080pReason.value = null
        _shortMetadataError.value = null
    }

    fun clearUrl() {
        parseUrlJob?.cancel()
        siteAInspectJob?.cancel()
        _isParsingUrl.value = false
        _isInspectingSiteA.value = false
        _urlInput.value = ""
        cachedResolvedTitle = null
        cachedResolvedMetadata = null
        clearShortInspectionState()
        _parsedStories.value = emptyList()
        _parsedProfileInfo.value = null
        _siteADetectedMedia.value = emptyList()
        _siteADetectionNotice.value = null
        enrichedSiteAUrls.clear()
    }

    // Check if the current URL or context is an individual YouTube Short (not Audio MP3 or channel tab)
    fun isYouTubeShort(): Boolean {
        if (_selectedSubCategory.value.contains("Audio", ignoreCase = true)) return false
        val url = _urlInput.value.trim().lowercase()
        val isYouTube = _selectedPlatform.value == PlatformType.YOUTUBE ||
            url.contains("youtube") ||
            url.contains("youtu.be")
        if (!isYouTube) return false
        val hasSingleShortId = Regex("""/shorts/[a-z0-9_-]{6,}""").containsMatchIn(url)
        return hasSingleShortId || (_selectedSubCategory.value == "Shorts" && !url.contains("/@"))
    }

    // Direct YouTube Short Download using detected/selected Short quality (defaults to highest available)
    fun downloadYouTubeShortDirect() {
        val trimmedUrl = _urlInput.value.trim()
        if (trimmedUrl.isBlank()) {
            showToast("Paste a YouTube Shorts link first bro!", 2500, isError = true)
            return
        }

        val isPro = subscriptionState.value.isPro
        val chosen = _selectedShortFormat.value
            ?: _shortAvailableFormats.value.firstOrNull { isPro || it.resolution != VideoResolution.RES_4K }
            ?: _shortAvailableFormats.value.firstOrNull()

        if (chosen?.resolution == VideoResolution.RES_4K && !isPro) {
            openSubscriptionModal()
            return
        }

        val targetResolution = chosen?.resolution ?: if (isPro) VideoResolution.RES_4K else VideoResolution.RES_1080P
        val titleHint = _shortDetectedTitle.value
            ?: cachedResolvedTitle?.takeIf { it.first == trimmedUrl }?.second

        val started = repository.startYouTubeShortDownload(
            url = trimmedUrl,
            resolution = targetResolution,
            preferredFormatId = chosen?.formatId,
            preferredAudioId = chosen?.audioFormatId,
            title = titleHint
        )

        if (started) {
            _currentTab.value = AppTab.PROGRESS
        }
    }

    // Instagram Profile & Highlights Real Lookup
    fun parseInstagramStoriesOrHighlights(input: String, isHighlight: Boolean) {
        val trimmed = input.trim()
        if (trimmed.isBlank()) {
            showToast("Please enter an Instagram profile URL or @username bro!", 2500, isError = true)
            return
        }

        val isHighlightsLink = trimmed.contains("/stories/highlights/", ignoreCase = true)
        if (!isHighlight && !isHighlightsLink) {
            storyLookupJob?.cancel()
            _isParsingStories.value = false
            _parsedStories.value = emptyList()
            _parsedProfileInfo.value = null
            showToast(
                message = "Instagram active Stories require an authenticated account session and are not publicly accessible without sign-in. Switch to Highlights to inspect public Story Highlights.",
                durationMs = 4500,
                isError = true
            )
            return
        }

        storyLookupJob?.cancel()
        _isParsingStories.value = true
        _parsedStories.value = emptyList()
        _parsedProfileInfo.value = null

        storyLookupJob = viewModelScope.launch {
            val result = repository.fetchInstagramHighlights(trimmed, true)
            _isParsingStories.value = false
            result.onSuccess { res ->
                _parsedProfileInfo.value = res.profileSummary
                _parsedStories.value = res.items
                showToast("Found ${res.items.size} public highlight item(s)!", 2500, isDone = true)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                showToast(
                    message = err.message ?: "Instagram requires login to access Story Highlights.",
                    durationMs = 4500,
                    isError = true
                )
            }
        }
    }

    fun toggleStorySelection(id: String) {
        _parsedStories.value = _parsedStories.value.map {
            if (it.id == id) it.copy(isSelected = !it.isSelected) else it
        }
    }

    fun selectAllStories(select: Boolean) {
        _parsedStories.value = _parsedStories.value.map { it.copy(isSelected = select) }
    }

    fun downloadSelectedStories() {
        val selected = _parsedStories.value.filter { it.isSelected && it.mediaUrl.isNotBlank() }
        if (selected.isEmpty()) {
            showToast("Please select at least one valid story/highlight item bro!", 2500, isError = true)
            return
        }

        val isPro = subscriptionState.value.isPro
        val res = if (isPro) VideoResolution.RES_1080P else VideoResolution.RES_720P

        var startedCount = 0
        selected.forEach { media ->
            val subCat = if (media.mimeType.startsWith("image/", ignoreCase = true)) "Photos" else "Reels"
            val ok = repository.startDownload(
                platform = PlatformType.INSTAGRAM,
                url = media.mediaUrl,
                subCategory = subCat,
                resolution = res,
                title = "${_parsedProfileInfo.value?.split(" • ")?.firstOrNull() ?: "Instagram"} - ${media.title}"
            )
            if (ok) startedCount++
        }

        if (startedCount > 0) {
            showToast("Started $startedCount download(s)!", 2500)
            _currentTab.value = AppTab.PROGRESS
        }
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

        // Check if it is a YouTube Short
        if (isYouTubeShort()) {
            downloadYouTubeShortDirect()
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
