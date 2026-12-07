package com.example.data

import android.content.Context
import com.example.converter.VideoToMp4Engine
import com.example.downloader.DirectMediaDownloaderProvider
import com.example.downloader.DownloadFailureReason
import com.example.downloader.DownloadPhase
import com.example.downloader.DownloaderLogger
import com.example.downloader.ExtractorGateway
import com.example.downloader.FacebookDownloaderProvider
import com.example.downloader.HttpMediaHelper
import com.example.downloader.InstagramDownloaderProvider
import com.example.downloader.MediaDimensionProbe
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaIntegrityValidator
import com.example.downloader.MediaMetadataCache
import com.example.downloader.MediaProvider
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.ResolvedMediaMetadata
import com.example.downloader.SiteADetectedMedia
import com.example.downloader.SiteADownloaderProvider
import com.example.downloader.SiteAInspectionOutcome
import com.example.downloader.SiteBDownloaderProvider
import com.example.downloader.StoragePreflight
import com.example.downloader.UrlValidationResult
import com.example.downloader.XDownloaderProvider
import com.example.downloader.YtDlpAndroidGateway
import com.example.downloader.YtDlpEngine
import com.example.downloader.normalizeHttpUrl
import com.example.model.DownloadHistoryItem
import com.example.model.DownloadItem
import com.example.model.DownloadStatus
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.util.MediaStoreSaver
import com.example.util.NotificationHelper
import com.example.webportal.WebPortalConfig
import com.example.webportal.WebPortalDomainPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

sealed class ToastEvent(val message: String, val durationMs: Long = 3500) {
    class Downloading(msg: String = "Downloading bro") : ToastEvent(msg, 3500)
    class Done(msg: String = "Saved to Gallery!") : ToastEvent(msg, 2500)
    class Sorry(reason: String) : ToastEvent("Sorry bro: $reason", 4500)
}

class DownloadRepository(
    private val context: Context,
    private val scope: CoroutineScope,
    private val persistenceStore: DownloadPersistenceStore = DownloadPersistenceStore(context),
    extractorGateway: ExtractorGateway = YtDlpAndroidGateway(),
    private val httpHelper: HttpMediaHelper = HttpMediaHelper(),
    private val backendService: BackendService? = null,
    mediaProbe: (File) -> ProbedVideoMetrics = MediaDimensionProbe::probeFile,
    internal val metadataCache: MediaMetadataCache = MediaMetadataCache()
) {
    private val notificationHelper = NotificationHelper(context)
    private val ytDlpEngine = YtDlpEngine(context, extractorGateway, mediaProbe)
    val videoToMp4Engine = VideoToMp4Engine(context)

    private val instagramProvider = InstagramDownloaderProvider(ytDlpEngine, httpHelper, metadataCache)
    private val facebookProvider = FacebookDownloaderProvider(ytDlpEngine, httpHelper)
    private val xProvider = XDownloaderProvider(
        ytDlpEngine = ytDlpEngine,
        httpHelper = httpHelper,
        backendTweetLookup = backendService?.let { service ->
            { tweetId -> service.fetchXPostMedia(tweetId) }
        }
    )
    private val siteAProvider = SiteADownloaderProvider(ytDlpEngine, httpHelper, videoToMp4Engine)
    private val siteBProvider = SiteBDownloaderProvider(
        context = context,
        ytDlpEngine = ytDlpEngine,
        extractorGateway = extractorGateway,
        httpHelper = httpHelper,
        mediaProbe = mediaProbe,
        metadataCache = metadataCache
    )
    private val directProvider = DirectMediaDownloaderProvider(httpHelper)

    private val providers: List<MediaProvider> = listOf(
        instagramProvider,
        facebookProvider,
        xProvider,
        siteAProvider,
        siteBProvider,
        directProvider
    )

    private val _activeDownloads = MutableStateFlow<List<DownloadItem>>(emptyList())
    val activeDownloads: StateFlow<List<DownloadItem>> = _activeDownloads.asStateFlow()

    private val _completedDownloads = MutableStateFlow(loadVerifiedCompletedDownloads())
    val completedDownloads: StateFlow<List<DownloadItem>> = _completedDownloads.asStateFlow()

    private val _downloadHistory = MutableStateFlow(persistenceStore.loadDownloadHistory())
    val downloadHistory: StateFlow<List<DownloadHistoryItem>> = _downloadHistory.asStateFlow()

    private val _toastEvents = MutableSharedFlow<ToastEvent>()
    val toastEvents: SharedFlow<ToastEvent> = _toastEvents.asSharedFlow()

    private val downloadJobs = mutableMapOf<String, Job>()
    private val activeProviders = mutableMapOf<String, MediaProvider>()
    private val pausedIds = mutableSetOf<String>()

    fun resolveProvider(url: String, platformHint: PlatformType? = null): MediaProvider {
        val normalized = normalizeHttpUrl(url)
        if (platformHint == PlatformType.SITE_A) return siteAProvider
        if (platformHint == PlatformType.SITE_B) return siteBProvider
        // Explicit platform host match takes precedence over fallback detection
        providers.firstOrNull {
            it != directProvider && it != siteAProvider && it.canHandle(normalized, platformHint)
        }?.let {
            return it
        }
        if (siteAProvider.canHandle(normalized, platformHint)) {
            return siteAProvider
        }
        if (directProvider.canHandle(normalized, platformHint)) {
            return directProvider
        }
        return when (platformHint) {
            PlatformType.INSTAGRAM -> instagramProvider
            PlatformType.FACEBOOK -> facebookProvider
            PlatformType.X -> xProvider
            PlatformType.SITE_A -> siteAProvider
            PlatformType.SITE_B -> siteBProvider
            null -> directProvider
        }
    }

    suspend fun inspectSiteAMedia(url: String): Result<List<SiteADetectedMedia>> {
        return siteAProvider.inspectSiteUrl(url)
    }

    suspend fun inspectSiteAMediaDetailed(url: String): Result<SiteAInspectionOutcome> {
        return siteAProvider.inspectSiteUrlDetailed(url)
    }

    suspend fun enrichBrowserDetectedMedia(item: SiteADetectedMedia): List<SiteADetectedMedia> {
        return siteAProvider.enrichDetectedMedia(item)
    }

    fun startSiteADetectedDownload(
        media: SiteADetectedMedia,
        convertToMp4: Boolean,
        resolution: VideoResolution = VideoResolution.RES_1080P
    ): Boolean {
        if (media.isDrmProtected) {
            scope.launch {
                _toastEvents.emit(
                    ToastEvent.Sorry(media.drmMessage ?: "DRM-protected streams cannot be downloaded.")
                )
            }
            return false
        }

        val cleanUrl = media.url.trim()
        val subCat = if (convertToMp4) "MP4" else media.kindLabel
        val alreadyActive = _activeDownloads.value.any {
            it.originalUrl.equals(cleanUrl, ignoreCase = true)
        }
        if (alreadyActive) {
            scope.launch {
                _toastEvents.emit(ToastEvent.Sorry("This download is already in progress."))
            }
            return false
        }

        val newItem = DownloadItem(
            id = UUID.randomUUID().toString(),
            title = media.title,
            platform = PlatformType.SITE_A,
            subCategory = subCat,
            originalUrl = cleanUrl,
            resolution = resolution,
            status = DownloadStatus.DOWNLOADING,
            progress = 0f,
            downloadedBytes = 0L,
            totalBytes = media.fileSizeBytes.coerceAtLeast(0L),
            speedKbps = 0L,
            etaSeconds = 0
        )

        pausedIds.remove(newItem.id)
        activeProviders[newItem.id] = siteAProvider
        _activeDownloads.value = listOf(newItem) + _activeDownloads.value
        scope.launch { _toastEvents.emit(ToastEvent.Downloading()) }

        executeCustomDownload(newItem, siteAProvider) { workDir, onProgress, isPaused ->
            siteAProvider.downloadDetectedMedia(
                taskId = newItem.id,
                media = media,
                resolution = resolution,
                titleHint = media.title,
                convertToMp4 = convertToMp4,
                workDir = workDir,
                onProgress = onProgress,
                isPaused = isPaused
            )
        }
        return true
    }

    fun validateUrl(
        platform: PlatformType,
        url: String,
        subCategory: String
    ): UrlValidationResult {
        if (url.isBlank()) {
            return UrlValidationResult(false, "", "Please paste a media link first.")
        }
        val provider = resolveProvider(url, platform)
        return provider.validateUrl(url, subCategory)
    }

    fun getCachedMetadata(
        platform: PlatformType,
        url: String,
        subCategory: String
    ): ResolvedMediaMetadata? {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return null
        val provider = resolveProvider(trimmed, platform)
        val validation = provider.validateUrl(trimmed, subCategory)
        val canonicalUrl = if (validation.isValid) validation.normalizedUrl else trimmed
        return metadataCache.getResolvedMetadata(provider.platform, subCategory, canonicalUrl)
    }

    suspend fun fetchMetadata(
        platform: PlatformType,
        url: String,
        subCategory: String
    ): Result<ResolvedMediaMetadata> {
        val trimmed = url.trim()
        if (trimmed.isBlank()) {
            return Result.failure(IllegalArgumentException("Empty URL"))
        }
        val provider = resolveProvider(trimmed, platform)
        val validation = provider.validateUrl(trimmed, subCategory)
        val cacheUrl = if (validation.isValid) validation.normalizedUrl else trimmed

        metadataCache.getResolvedMetadata(provider.platform, subCategory, cacheUrl)?.let { cached ->
            DownloaderLogger.info(
                stage = "metadata_cache_hit",
                platform = provider.platform,
                url = cacheUrl,
                details = mapOf("subCategory" to subCategory, "formats" to cached.availableFormats.size)
            )
            return Result.success(cached)
        }

        val fresh = provider.fetchMetadata(trimmed, subCategory)
        fresh.onSuccess { meta ->
            metadataCache.putResolvedMetadata(provider.platform, subCategory, meta.originalUrl, meta)
            if (!meta.originalUrl.equals(cacheUrl, ignoreCase = true)) {
                metadataCache.putResolvedMetadata(provider.platform, subCategory, cacheUrl, meta)
            }
        }
        return fresh
    }

    fun startDownload(
        platform: PlatformType,
        url: String,
        subCategory: String,
        resolution: VideoResolution,
        title: String? = null,
        allowDuplicate: Boolean = false
    ): Boolean {
        val rawTrimmed = url.trim()
        if (rawTrimmed.isBlank()) {
            scope.launch {
                _toastEvents.emit(ToastEvent.Sorry("Please paste a valid media URL first."))
            }
            return false
        }

        val provider = resolveProvider(rawTrimmed, platform)
        val validation = provider.validateUrl(rawTrimmed, subCategory)
        val cleanUrl = validation.normalizedUrl
        val resolvedPlatform = if (provider != directProvider) provider.platform else platform
        val displayTitle = title?.takeIf { it.isNotBlank() }
            ?: generateDefaultTitle(resolvedPlatform, subCategory, cleanUrl)

        if (!validation.isValid) {
            val reason = validation.errorMessage ?: "Invalid or unsupported ${resolvedPlatform.title} URL."
            recordHistory(
                title = displayTitle,
                platform = resolvedPlatform,
                subCategory = subCategory,
                url = cleanUrl,
                resolution = resolution,
                isSuccess = false,
                fileSizeBytes = 0L,
                error = reason
            )
            scope.launch {
                _toastEvents.emit(ToastEvent.Sorry(reason))
            }
            return false
        }

        // Duplicate concurrent task guard
        val alreadyActive = _activeDownloads.value.any {
            it.originalUrl.equals(cleanUrl, ignoreCase = true) &&
                it.resolution == resolution &&
                it.subCategory.equals(subCategory, ignoreCase = true)
        }
        if (alreadyActive) {
            scope.launch {
                _toastEvents.emit(ToastEvent.Sorry("This download is already in progress."))
            }
            return false
        }

        // Duplicate completed file guard (unless user explicitly requested Re-download from History)
        if (!allowDuplicate) {
            val existingCompleted = _completedDownloads.value.firstOrNull {
                it.originalUrl.equals(cleanUrl, ignoreCase = true) &&
                    it.resolution == resolution &&
                    it.subCategory.equals(subCategory, ignoreCase = true) &&
                    MediaStoreSaver.isUriAccessible(context, it.localUri)
            }
            if (existingCompleted != null) {
                scope.launch {
                    _toastEvents.emit(ToastEvent.Done("Already saved in Offline Files!"))
                }
                return false
            }
        }

        val newItem = DownloadItem(
            id = UUID.randomUUID().toString(),
            title = displayTitle,
            platform = resolvedPlatform,
            subCategory = subCategory,
            originalUrl = cleanUrl,
            resolution = resolution,
            status = DownloadStatus.PREPARING,
            progress = 0f,
            downloadedBytes = 0L,
            totalBytes = 0L,
            speedKbps = 0L,
            etaSeconds = 0,
            statusMessage = "Preparing stream..."
        )

        pausedIds.remove(newItem.id)
        activeProviders[newItem.id] = provider
        _activeDownloads.value = listOf(newItem) + _activeDownloads.value

        scope.launch {
            _toastEvents.emit(ToastEvent.Downloading())
        }

        executeProviderDownload(newItem, provider, titleHint = title)
        return true
    }

    private fun executeProviderDownload(
        initialItem: DownloadItem,
        provider: MediaProvider,
        titleHint: String?
    ) {
        executeCustomDownload(initialItem, provider) { workDir, onProgress, isPaused ->
            provider.download(
                taskId = initialItem.id,
                url = initialItem.originalUrl,
                subCategory = initialItem.subCategory,
                resolution = initialItem.resolution,
                titleHint = titleHint,
                workDir = workDir,
                onProgress = onProgress,
                isPaused = isPaused
            )
        }
    }

    private fun executeCustomDownload(
        initialItem: DownloadItem,
        provider: MediaProvider,
        block: suspend (
            workDir: File,
            onProgress: suspend (com.example.downloader.DownloadProgressUpdate) -> Unit,
            isPaused: () -> Boolean
        ) -> com.example.downloader.MediaDownloadResult
    ) {
        val itemId = initialItem.id
        val job = scope.launch(Dispatchers.IO) {
            var currentItem = initialItem
            val workDir = File(File(context.cacheDir, "ytdl_downloads"), itemId)
            notificationHelper.showDownloadProgress(currentItem)

            try {
                workDir.mkdirs()
                StoragePreflight.ensureSufficientStorage(workDir)

                val result = block(
                    workDir,
                    { update ->
                        if (!isActive) return@block
                        val paused = pausedIds.contains(itemId)
                        val mappedStatus = when {
                            paused -> DownloadStatus.PAUSED
                            update.phase == DownloadPhase.PREPARING -> DownloadStatus.PREPARING
                            update.phase == DownloadPhase.RETRYING -> DownloadStatus.PREPARING
                            else -> DownloadStatus.DOWNLOADING
                        }
                        val effectiveProgress = if (mappedStatus == DownloadStatus.PREPARING && update.progress <= 0f) {
                            currentItem.progress
                        } else {
                            maxOf(currentItem.progress, update.progress.coerceIn(0f, 0.99f))
                        }
                        val stageMessage = when {
                            paused -> "Paused"
                            update.phase == DownloadPhase.PREPARING ->
                                update.statusLine.takeIf { it.isNotBlank() } ?: "Preparing stream..."
                            update.phase == DownloadPhase.RETRYING ->
                                update.statusLine.takeIf { it.isNotBlank() } ?: "Retrying stream..."
                            update.phase == DownloadPhase.MERGING ->
                                update.statusLine.takeIf { it.isNotBlank() } ?: "Merging video & audio..."
                            update.phase == DownloadPhase.DOWNLOADING_AUDIO -> "Downloading audio..."
                            else -> "Downloading video..."
                        }
                        currentItem = currentItem.copy(
                            status = mappedStatus,
                            progress = effectiveProgress,
                            downloadedBytes = maxOf(currentItem.downloadedBytes, update.downloadedBytes),
                            totalBytes = maxOf(currentItem.totalBytes, update.totalBytes.coerceAtLeast(update.downloadedBytes)),
                            speedKbps = if (paused || mappedStatus == DownloadStatus.PREPARING) 0L else update.speedKbps,
                            etaSeconds = if (paused || mappedStatus == DownloadStatus.PREPARING) 0 else update.etaSeconds,
                            statusMessage = stageMessage
                        )
                        updateActiveItem(currentItem)
                        notificationHelper.showDownloadProgress(currentItem)
                    },
                    { pausedIds.contains(itemId) }
                )

                if (!isActive) {
                    throw CancellationException("Download cancelled")
                }

                if (result.artifacts.isEmpty()) {
                    throw MediaDownloadException(
                        DownloadFailureReason.EXTRACTION_FAILURE,
                        "No downloadable media files were produced."
                    )
                }

                val savedItems = mutableListOf<DownloadItem>()
                val expectAudioOnly = currentItem.subCategory.contains("Audio", ignoreCase = true)
                result.artifacts.forEachIndexed { index, artifact ->
                    MediaIntegrityValidator.validateStagedMedia(
                        file = artifact.stagedFile,
                        expectedMime = artifact.mimeType,
                        expectAudioOnly = expectAudioOnly && artifact.mimeType.startsWith("audio/")
                    )

                    val safeBaseTitle = artifact.title
                        .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
                        .trim()
                        .take(50)
                        .ifBlank { "penguin_media" }
                    val uniqueDisplayName = "${safeBaseTitle}_${System.currentTimeMillis()}_${index}.${artifact.ext}"

                    val saved = MediaStoreSaver.saveStagedFile(
                        context = context,
                        stagedFile = artifact.stagedFile,
                        displayName = uniqueDisplayName,
                        mimeType = artifact.mimeType
                    ) ?: throw MediaDownloadException(
                        DownloadFailureReason.STORAGE_PERMISSION_FAILURE,
                        "Unable to save verified file to device MediaStore. Check storage access and free space."
                    )

                    if (!MediaStoreSaver.isUriAccessible(context, saved.uri.toString())) {
                        MediaStoreSaver.deleteSavedMedia(context, saved.uri.toString())
                        throw MediaDownloadException(
                            DownloadFailureReason.STORAGE_PERMISSION_FAILURE,
                            "Saved file URI verification failed."
                        )
                    }

                    DownloaderLogger.info(
                        stage = "mediastore_save_ok",
                        platform = currentItem.platform,
                        url = currentItem.originalUrl,
                        details = mapOf(
                            "taskId" to itemId.take(8),
                            "mimeType" to saved.mimeType,
                            "sizeBytes" to saved.fileSizeBytes,
                            "width" to artifact.actualWidth,
                            "height" to artifact.actualHeight
                        )
                    )

                    val verifiedResolution = if (artifact.actualWidth > 0 && artifact.actualHeight > 0) {
                        MediaDimensionProbe.classifyResolution(artifact.actualWidth, artifact.actualHeight)
                            ?: currentItem.resolution
                    } else {
                        currentItem.resolution
                    }
                    val verifiedNote = artifact.resolutionNote ?: if (
                        artifact.actualWidth > 0 &&
                        artifact.actualHeight > 0 &&
                        verifiedResolution.ordinal < currentItem.resolution.ordinal
                    ) {
                        val dimLabel = MediaDimensionProbe.formatDimensionLabel(artifact.actualWidth, artifact.actualHeight)
                        "${currentItem.resolution.label} was unavailable; saved actual ${verifiedResolution.label} ($dimLabel)."
                    } else {
                        null
                    }

                    val completedItem = currentItem.copy(
                        id = if (index == 0) currentItem.id else UUID.randomUUID().toString(),
                        title = artifact.title,
                        resolution = verifiedResolution,
                        status = DownloadStatus.COMPLETED,
                        progress = 1f,
                        downloadedBytes = saved.fileSizeBytes,
                        totalBytes = saved.fileSizeBytes,
                        fileSizeBytes = saved.fileSizeBytes,
                        localFileName = saved.displayName,
                        localUri = saved.uri.toString(),
                        mimeType = saved.mimeType,
                        durationSeconds = artifact.durationSeconds,
                        speedKbps = 0L,
                        etaSeconds = 0,
                        createdAtMillis = System.currentTimeMillis(),
                        actualWidth = artifact.actualWidth,
                        actualHeight = artifact.actualHeight,
                        resolutionNote = verifiedNote
                    )
                    savedItems.add(completedItem)
                }

                val updatedCompleted = savedItems + _completedDownloads.value
                persistenceStore.saveCompletedDownloads(updatedCompleted)
                _completedDownloads.value = updatedCompleted
                _activeDownloads.value = _activeDownloads.value.filter { it.id != itemId }

                val primaryItem = savedItems.first()
                recordHistory(
                    title = primaryItem.title,
                    platform = primaryItem.platform,
                    subCategory = primaryItem.subCategory,
                    url = primaryItem.originalUrl,
                    resolution = primaryItem.resolution,
                    isSuccess = true,
                    fileSizeBytes = savedItems.sumOf { it.fileSizeBytes },
                    error = null,
                    actualWidth = primaryItem.actualWidth,
                    actualHeight = primaryItem.actualHeight,
                    resolutionNote = primaryItem.resolutionNote
                )

                notificationHelper.showDownloadCompleted(primaryItem)
                val doneMsg = when {
                    savedItems.size > 1 -> "Saved ${savedItems.size} files to Gallery!"
                    primaryItem.actualWidth > 0 && primaryItem.actualHeight > 0 -> {
                        val base = "Saved to Gallery! (${primaryItem.resolution.label} • ${primaryItem.actualWidth}×${primaryItem.actualHeight})"
                        if (!primaryItem.resolutionNote.isNullOrBlank()) {
                            "$base — ${primaryItem.resolutionNote}"
                        } else {
                            base
                        }
                    }
                    else -> "Saved to Gallery!"
                }
                _toastEvents.emit(ToastEvent.Done(doneMsg))
            } catch (e: CancellationException) {
                runCatching { provider.cancel(itemId) }
                throw e
            } catch (e: Exception) {
                metadataCache.invalidateUrl(currentItem.originalUrl)
                DownloaderLogger.warn(
                    stage = "download_repo_failed",
                    platform = currentItem.platform,
                    url = currentItem.originalUrl,
                    details = mapOf("taskId" to itemId.take(8), "resolution" to currentItem.resolution.label),
                    error = e
                )
                val reason = e.message ?: "Unable to download media."
                notificationHelper.showDownloadFailed(currentItem, reason)
                _activeDownloads.value = _activeDownloads.value.filter { it.id != itemId }
                recordHistory(
                    title = currentItem.title,
                    platform = currentItem.platform,
                    subCategory = currentItem.subCategory,
                    url = currentItem.originalUrl,
                    resolution = currentItem.resolution,
                    isSuccess = false,
                    fileSizeBytes = 0L,
                    error = reason
                )

                _toastEvents.emit(ToastEvent.Sorry(reason))
            } finally {
                runCatching { workDir.deleteRecursively() }
                downloadJobs.remove(itemId)
                activeProviders.remove(itemId)
                pausedIds.remove(itemId)
            }
        }

        downloadJobs[itemId] = job
    }

    fun pauseDownload(id: String) {
        pausedIds.add(id)
        _activeDownloads.value = _activeDownloads.value.map {
            if (it.id == id) it.copy(status = DownloadStatus.PAUSED, speedKbps = 0L) else it
        }
    }

    fun resumeDownload(id: String) {
        pausedIds.remove(id)
        _activeDownloads.value = _activeDownloads.value.map {
            if (it.id == id) it.copy(status = DownloadStatus.DOWNLOADING) else it
        }
    }

    fun cancelDownload(id: String, reason: String = "Cancelled by user") {
        val item = _activeDownloads.value.find { it.id == id }
        val provider = activeProviders.remove(id)
        pausedIds.remove(id)
        downloadJobs[id]?.cancel()
        downloadJobs.remove(id)

        if (provider != null) {
            scope.launch(Dispatchers.IO) {
                runCatching { provider.cancel(id) }
            }
        }

        if (item != null) {
            notificationHelper.cancelNotification(item)
            _activeDownloads.value = _activeDownloads.value.filter { it.id != id }

            recordHistory(
                title = item.title,
                platform = item.platform,
                subCategory = item.subCategory,
                url = item.originalUrl,
                resolution = item.resolution,
                isSuccess = false,
                fileSizeBytes = item.downloadedBytes,
                error = reason
            )

            scope.launch {
                _toastEvents.emit(ToastEvent.Sorry(reason))
            }
        }
    }

    fun deleteCompleted(id: String) {
        val target = _completedDownloads.value.find { it.id == id }
        if (target != null) {
            MediaStoreSaver.deleteSavedMedia(context, target.localUri)
        }
        val updated = _completedDownloads.value.filter { it.id != id }
        _completedDownloads.value = updated
        persistenceStore.saveCompletedDownloads(updated)
    }

    fun deleteHistoryItem(id: String) {
        val updated = _downloadHistory.value.filter { it.id != id }
        _downloadHistory.value = updated
        persistenceStore.saveDownloadHistory(updated)
    }

    fun clearAllHistory() {
        _downloadHistory.value = emptyList()
        persistenceStore.saveDownloadHistory(emptyList())
    }

    fun redownloadHistoryItem(item: DownloadHistoryItem) {
        val effectiveResolution = if (
            item.platform == PlatformType.SITE_B &&
            item.resolution.isProRequired &&
            !UserPreferences(context).subscriptionState.value.isPro
        ) {
            VideoResolution.RES_720P
        } else {
            item.resolution
        }
        startDownload(
            platform = item.platform,
            url = item.originalUrl,
            subCategory = item.subCategory,
            resolution = effectiveResolution,
            title = item.title,
            allowDuplicate = true
        )
    }

    fun refreshOfflineFiles() {
        val verified = loadVerifiedCompletedDownloads()
        _completedDownloads.value = verified
    }

    private fun loadVerifiedCompletedDownloads(): List<DownloadItem> {
        val loaded = persistenceStore.loadCompletedDownloads()
        if (loaded.isEmpty()) return emptyList()
        val verified = loaded.filter { item ->
            MediaStoreSaver.isUriAccessible(context, item.localUri)
        }
        if (verified.size != loaded.size) {
            persistenceStore.saveCompletedDownloads(verified)
        }
        return verified
    }

    private fun recordHistory(
        title: String,
        platform: PlatformType,
        subCategory: String,
        url: String,
        resolution: VideoResolution,
        isSuccess: Boolean,
        fileSizeBytes: Long,
        error: String?,
        actualWidth: Int = 0,
        actualHeight: Int = 0,
        resolutionNote: String? = null
    ) {
        val entry = DownloadHistoryItem(
            id = UUID.randomUUID().toString(),
            title = title,
            platform = platform,
            subCategory = subCategory,
            originalUrl = url,
            resolution = resolution,
            isSuccess = isSuccess,
            fileSizeBytes = fileSizeBytes,
            timestampMillis = System.currentTimeMillis(),
            errorMessage = error,
            actualWidth = actualWidth,
            actualHeight = actualHeight,
            resolutionNote = resolutionNote
        )
        val updated = listOf(entry) + _downloadHistory.value
        _downloadHistory.value = updated
        persistenceStore.saveDownloadHistory(updated)
    }

    private fun updateActiveItem(updated: DownloadItem) {
        _activeDownloads.value = _activeDownloads.value.map {
            if (it.id == updated.id) updated else it
        }
    }

    private fun generateDefaultTitle(platform: PlatformType, subCategory: String, url: String): String {
        return when (platform) {
            PlatformType.INSTAGRAM -> "Instagram Photo"
            PlatformType.FACEBOOK -> "Facebook $subCategory"
            PlatformType.X -> "X $subCategory"
            PlatformType.SITE_A -> "Direct Media"
            PlatformType.SITE_B -> "Media Download"
        }
    }

    fun startWebPortalDownload(
        portal: WebPortalConfig,
        downloadUrl: String,
        userAgent: String? = null,
        contentDisposition: String? = null,
        mimeType: String? = null,
        cookies: String? = null,
        referer: String? = null,
        titleHint: String? = null
    ): Boolean {
        val rawTrimmed = downloadUrl.trim()
        val decision = WebPortalDomainPolicy.evaluateDownloadTarget(portal, rawTrimmed)
        if (!decision.isAllowed) {
            val reason = decision.reason.ifBlank { "Invalid or unsupported download target." }
            scope.launch { _toastEvents.emit(ToastEvent.Sorry(reason)) }
            return false
        }

        val alreadyActive = _activeDownloads.value.any {
            it.originalUrl.equals(rawTrimmed, ignoreCase = true)
        }
        if (alreadyActive) {
            scope.launch { _toastEvents.emit(ToastEvent.Sorry("Download already in progress.")) }
            return false
        }

        val dispFilename = httpHelper.parseContentDispositionFilename(contentDisposition)
        val rawNameFromUrl = rawTrimmed.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val initialName = titleHint?.takeIf { it.isNotBlank() }
            ?: dispFilename
            ?: rawNameFromUrl.takeIf { it.isNotBlank() && it.contains('.') }
            ?: "${portal.cardTitle.lowercase()}_file_${System.currentTimeMillis()}"

        val rawMime = mimeType?.takeIf { it.isNotBlank() && !it.contains("octet-stream") } ?: "video/mp4"
        val normalizedMime = httpHelper.normalizeMimeType(rawMime, rawTrimmed)
        val ext = httpHelper.extensionForMime(normalizedMime)
        val safeBase = initialName.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_").trim().ifBlank { "download" }
        val finalFileName = if (safeBase.endsWith(".$ext", ignoreCase = true)) {
            safeBase
        } else {
            "$safeBase.$ext"
        }

        val mappedPlatform = when (portal) {
            WebPortalConfig.IG -> PlatformType.INSTAGRAM
            WebPortalConfig.TIK -> PlatformType.SITE_A
            WebPortalConfig.YT -> PlatformType.SITE_A
        }

        val itemId = UUID.randomUUID().toString()
        val newItem = DownloadItem(
            id = itemId,
            title = finalFileName,
            platform = mappedPlatform,
            subCategory = portal.sourceTag,
            originalUrl = rawTrimmed,
            resolution = VideoResolution.RES_1080P,
            status = DownloadStatus.DOWNLOADING,
            progress = 0f,
            downloadedBytes = 0L,
            totalBytes = 0L,
            speedKbps = 0L,
            etaSeconds = 0,
            localFileName = finalFileName,
            mimeType = normalizedMime,
            statusMessage = "Starting download from ${portal.websiteName}..."
        )

        pausedIds.remove(itemId)
        _activeDownloads.value = listOf(newItem) + _activeDownloads.value
        scope.launch { _toastEvents.emit(ToastEvent.Downloading("Downloading from ${portal.websiteName}")) }
        notificationHelper.showDownloadProgress(newItem, portal.sourceTag)

        val job = scope.launch(Dispatchers.IO) {
            var currentItem = newItem
            val workDir = File(File(context.cacheDir, "portal_downloads"), itemId)
            val destFile = File(workDir, finalFileName)
            try {
                workDir.mkdirs()
                StoragePreflight.ensureSufficientStorage(workDir)

                val extraHeaders = mutableMapOf<String, String>()
                if (!cookies.isNullOrBlank()) {
                    extraHeaders["Cookie"] = cookies
                }
                if (!referer.isNullOrBlank()) {
                    extraHeaders["Referer"] = referer
                }

                val artifact = httpHelper.downloadToFile(
                    mediaUrl = rawTrimmed,
                    destFile = destFile,
                    expectedTitle = finalFileName,
                    fallbackMime = normalizedMime,
                    extraHeaders = extraHeaders,
                    onProgress = { update ->
                        if (!isActive) return@downloadToFile
                        val paused = pausedIds.contains(itemId)
                        val mappedStatus = if (paused) DownloadStatus.PAUSED else DownloadStatus.DOWNLOADING
                        currentItem = currentItem.copy(
                            status = mappedStatus,
                            progress = maxOf(currentItem.progress, update.progress.coerceIn(0f, 0.99f)),
                            downloadedBytes = maxOf(currentItem.downloadedBytes, update.downloadedBytes),
                            totalBytes = maxOf(currentItem.totalBytes, update.totalBytes.coerceAtLeast(update.downloadedBytes)),
                            speedKbps = if (paused) 0L else update.speedKbps,
                            etaSeconds = if (paused) 0 else update.etaSeconds,
                            statusMessage = if (paused) "Paused" else "Downloading..."
                        )
                        updateActiveItem(currentItem)
                        notificationHelper.showDownloadProgress(currentItem, portal.sourceTag)
                    },
                    isPaused = { pausedIds.contains(itemId) },
                    enableSegmentedRange = true
                )

                if (!isActive) throw CancellationException("Download cancelled")

                val isImageOrVideo = artifact.mimeType.startsWith("image/") || artifact.mimeType.startsWith("video/")
                val saved = MediaStoreSaver.saveStagedFile(
                    context = context,
                    stagedFile = artifact.stagedFile,
                    displayName = artifact.stagedFile.name,
                    mimeType = artifact.mimeType,
                    routeOtherToDownloads = true
                ) ?: throw MediaDownloadException(
                    DownloadFailureReason.STORAGE_PERMISSION_FAILURE,
                    "Unable to save downloaded file to storage."
                )

                val completedItem = currentItem.copy(
                    status = DownloadStatus.COMPLETED,
                    progress = 1f,
                    downloadedBytes = saved.fileSizeBytes,
                    totalBytes = saved.fileSizeBytes,
                    fileSizeBytes = saved.fileSizeBytes,
                    localFileName = saved.displayName,
                    localUri = saved.uri.toString(),
                    mimeType = saved.mimeType,
                    speedKbps = 0L,
                    etaSeconds = 0,
                    createdAtMillis = System.currentTimeMillis()
                )

                val updatedCompleted = listOf(completedItem) + _completedDownloads.value
                persistenceStore.saveCompletedDownloads(updatedCompleted)
                _completedDownloads.value = updatedCompleted
                _activeDownloads.value = _activeDownloads.value.filter { it.id != itemId }

                recordHistory(
                    title = completedItem.title,
                    platform = completedItem.platform,
                    subCategory = completedItem.subCategory,
                    url = completedItem.originalUrl,
                    resolution = completedItem.resolution,
                    isSuccess = true,
                    fileSizeBytes = completedItem.fileSizeBytes,
                    error = null
                )

                notificationHelper.showDownloadCompleted(completedItem, portal.sourceTag)
                val targetName = if (isImageOrVideo) "Gallery" else "Downloads"
                _toastEvents.emit(ToastEvent.Done("Saved to $targetName!"))
            } catch (e: CancellationException) {
                _activeDownloads.value = _activeDownloads.value.filter { it.id != itemId }
                notificationHelper.cancelNotification(currentItem)
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: "Unable to download file."
                notificationHelper.showDownloadFailed(currentItem, reason, portal.sourceTag)
                _activeDownloads.value = _activeDownloads.value.filter { it.id != itemId }
                recordHistory(
                    title = currentItem.title,
                    platform = currentItem.platform,
                    subCategory = currentItem.subCategory,
                    url = currentItem.originalUrl,
                    resolution = currentItem.resolution,
                    isSuccess = false,
                    fileSizeBytes = currentItem.downloadedBytes,
                    error = reason
                )
                _toastEvents.emit(ToastEvent.Sorry(reason))
            } finally {
                runCatching { workDir.deleteRecursively() }
                downloadJobs.remove(itemId)
                pausedIds.remove(itemId)
            }
        }
        downloadJobs[itemId] = job
        return true
    }
}
