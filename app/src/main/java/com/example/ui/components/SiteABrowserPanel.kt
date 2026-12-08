package com.example.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.downloader.SiteADetectedMedia
import com.example.downloader.SiteAMediaKind
import com.example.downloader.normalizeHttpUrl
import com.example.ui.theme.CoralError
import com.example.ui.theme.DarkCardBorder
import com.example.ui.theme.DarkContainer
import com.example.ui.theme.DarkContainerElevated
import com.example.ui.theme.EmeraldDone
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.SiteAPurple
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun SiteABrowserPanel(
    urlInput: String,
    isInspecting: Boolean,
    detectedMedia: List<SiteADetectedMedia>,
    onUrlChanged: (String) -> Unit,
    onInspectUrl: (String) -> Unit,
    onBrowserMediaSniffed: (List<SiteADetectedMedia>) -> Unit,
    onDownloadMedia: (SiteADetectedMedia, Boolean) -> Unit,
    availableViewportHeight: Dp = 680.dp,
    detectionNotice: String? = null,
    onBrowserDiagnosticNotice: (String?) -> Unit = {},
    onNewPageNavigation: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showWebView by remember { mutableStateOf(false) }
    var isFullscreenBrowser by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<InteractiveSiteAWebView?>(null) }
    var pageProgress by remember { mutableIntStateOf(0) }
    var currentBrowserUrl by remember { mutableStateOf("") }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var convertNonMp4ToMp4 by remember { mutableStateOf(true) }
    var customVideoView by remember { mutableStateOf<View?>(null) }
    var customVideoCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    val seenInterceptedUrls = remember { ConcurrentHashMap.newKeySet<String>() }
    val isDisposed = remember { AtomicBoolean(false) }

    val latestOnDetected by rememberUpdatedState(onBrowserMediaSniffed)
    val latestOnInspectUrl by rememberUpdatedState(onInspectUrl)
    val latestOnNotice by rememberUpdatedState(onBrowserDiagnosticNotice)
    val latestOnNewPage by rememberUpdatedState(onNewPageNavigation)

    val responsiveInlineHeight = (availableViewportHeight * 0.72f)
        .coerceAtLeast(320.dp)
        .coerceAtMost((availableViewportHeight - 96.dp).coerceAtLeast(320.dp))
        .coerceAtMost(720.dp)

    fun syncHistoryFlags(view: WebView?) {
        if (isDisposed.get()) return
        canGoBack = view?.canGoBack() == true
        canGoForward = view?.canGoForward() == true
        val liveUrl = view?.url.orEmpty()
        if (liveUrl.startsWith("http://") || liveUrl.startsWith("https://")) {
            currentBrowserUrl = liveUrl
        }
    }

    fun getOrCreateWebView(initialUrl: String): InteractiveSiteAWebView {
        webViewRef?.let { return it }
        isDisposed.set(false)
        return createSiteAWebView(
            context = context,
            initialUrl = initialUrl,
            seenInterceptedUrls = seenInterceptedUrls,
            isDisposed = isDisposed,
            onUrlUpdated = { updatedUrl ->
                if (!isDisposed.get()) {
                    currentBrowserUrl = updatedUrl
                }
            },
            onHistoryUpdated = { view ->
                syncHistoryFlags(view)
            },
            onProgressChanged = { progress ->
                if (!isDisposed.get()) {
                    pageProgress = progress
                }
            },
            onDetectedFromBrowser = { items, notice ->
                if (!isDisposed.get()) {
                    if (items.isNotEmpty()) {
                        latestOnDetected(items)
                    }
                    if (notice != null) {
                        latestOnNotice(notice)
                    }
                }
            },
            onPageNavigated = {
                if (!isDisposed.get()) {
                    seenInterceptedUrls.clear()
                    latestOnNewPage()
                }
            },
            onEnterCustomFullscreen = { view, callback ->
                if (!isDisposed.get()) {
                    customVideoCallback?.onCustomViewHidden()
                    customVideoView = view
                    customVideoCallback = callback
                } else {
                    runCatching { callback.onCustomViewHidden() }
                }
            },
            onExitCustomFullscreen = {
                if (!isDisposed.get()) {
                    customVideoView = null
                    customVideoCallback = null
                }
            }
        ).also { webViewRef = it }
    }

    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
            runCatching { customVideoCallback?.onCustomViewHidden() }
            customVideoView = null
            customVideoCallback = null
            webViewRef?.let { safeDestroyWebView(it) }
            webViewRef = null
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Browser & Deep Scan Toolbar Card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(DarkContainer)
                .border(1.dp, SiteAPurple.copy(alpha = 0.45f), RoundedCornerShape(22.dp))
                .padding(16.dp)
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Language,
                            contentDescription = "Site A Browser",
                            tint = SiteAPurple,
                            modifier = Modifier.size(20.dp)
                        )
                        Column {
                            Text(
                                text = "In-App Browser & Stream Sniffer",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Detects MP4, WEBM, HLS (.m3u8), DASH (.mpd), MP3, Images & PDFs",
                                color = Color.White.copy(alpha = 0.65f),
                                fontSize = 11.sp
                            )
                        }
                    }

                    IconButton(
                        onClick = { showWebView = !showWebView },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("site_a_toggle_browser_button")
                    ) {
                        Icon(
                            imageVector = if (showWebView) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (showWebView) "Collapse Browser" else "Expand Browser",
                            tint = GoldAccent
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            val target = normalizeHttpUrl(urlInput.ifBlank { "https://example.com" })
                            showWebView = true
                            currentBrowserUrl = target
                            seenInterceptedUrls.clear()
                            latestOnNewPage()
                            webViewRef?.loadUrl(target)
                        },
                        enabled = urlInput.isNotBlank(),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("site_a_open_browser_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = SiteAPurple),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) {
                        Icon(Icons.Default.Language, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (showWebView) "Load in Browser" else "Open Browser",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Button(
                        onClick = {
                            val target = currentBrowserUrl.ifBlank { urlInput }
                            val activeWebView = webViewRef
                            if (activeWebView != null) {
                                val pageUrlNow = activeWebView.url ?: target
                                activeWebView.evaluateJavascript(SiteABrowserDetectionHelper.DOM_SCAN_JS) { raw ->
                                    val cookie = runCatching { CookieManager.getInstance().getCookie(pageUrlNow) }.getOrNull()
                                    val parsed = SiteABrowserDetectionHelper.parseDomMonitorPayload(raw, pageUrlNow, cookie)
                                    if (parsed.items.isNotEmpty()) {
                                        latestOnDetected(parsed.items)
                                    }
                                    if (parsed.diagnosticNotice != null) {
                                        latestOnNotice(parsed.diagnosticNotice)
                                    }
                                }
                            }
                            if (target.isNotBlank()) {
                                latestOnInspectUrl(target)
                            }
                        },
                        enabled = !isInspecting && (urlInput.isNotBlank() || currentBrowserUrl.isNotBlank()),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("site_a_scan_media_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = DarkContainerElevated),
                        shape = RoundedCornerShape(14.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, GoldAccent.copy(alpha = 0.5f)),
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) {
                        Icon(Icons.Default.Search, contentDescription = null, tint = GoldAccent, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isInspecting) "Scanning..." else "Scan Media",
                            color = GoldAccent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                if (isInspecting) {
                    Spacer(modifier = Modifier.height(10.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape),
                        color = SiteAPurple,
                        trackColor = Color.White.copy(alpha = 0.12f)
                    )
                }

                if (showWebView) {
                    Spacer(modifier = Modifier.height(12.dp))

                    BrowserControlsBar(
                        currentUrl = currentBrowserUrl.ifBlank { urlInput.ifBlank { "Ready" } },
                        canGoBack = canGoBack,
                        canGoForward = canGoForward,
                        isFullscreen = false,
                        onBack = {
                            if (webViewRef?.canGoBack() == true) {
                                webViewRef?.goBack()
                                syncHistoryFlags(webViewRef)
                            }
                        },
                        onForward = {
                            if (webViewRef?.canGoForward() == true) {
                                webViewRef?.goForward()
                                syncHistoryFlags(webViewRef)
                            }
                        },
                        onReload = { webViewRef?.reload() },
                        onToggleFullscreen = { isFullscreenBrowser = true }
                    )

                    if (pageProgress in 1..99) {
                        LinearProgressIndicator(
                            progress = { pageProgress / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp),
                            color = GoldAccent,
                            trackColor = Color.Transparent
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    if (!isFullscreenBrowser) {
                        val initialTarget = normalizeHttpUrl(urlInput.ifBlank { currentBrowserUrl.ifBlank { "https://example.com" } })
                        SiteAEmbeddedWebViewHost(
                            getOrCreateWebView = { getOrCreateWebView(initialTarget) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(responsiveInlineHeight)
                                .clip(RoundedCornerShape(14.dp))
                                .border(1.dp, DarkCardBorder, RoundedCornerShape(14.dp))
                                .testTag("site_a_webview")
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(120.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(DarkContainerElevated)
                                .border(1.dp, DarkCardBorder, RoundedCornerShape(14.dp))
                                .clickable { isFullscreenBrowser = false },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Browser expanded to Full Screen • Tap to return inline",
                                color = GoldAccent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        // Detected Media Sources List & Diagnostic Notice
        if (detectedMedia.isNotEmpty() || !detectionNotice.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(DarkContainer)
                    .border(1.dp, DarkCardBorder, RoundedCornerShape(22.dp))
                    .padding(16.dp)
                    .testTag("site_a_detected_list")
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Detected Media (${detectedMedia.size})",
                            color = GoldAccent,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )

                        if (detectedMedia.isNotEmpty()) {
                            // Format option for non-MP4 direct videos
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(DarkContainerElevated)
                                    .border(1.dp, DarkCardBorder, RoundedCornerShape(10.dp))
                                    .clickable { convertNonMp4ToMp4 = !convertNonMp4ToMp4 }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                    .testTag("site_a_mp4_toggle"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (convertNonMp4ToMp4) "Format: Convert -> MP4" else "Format: Original",
                                    color = if (convertNonMp4ToMp4) EmeraldDone else Color.White.copy(alpha = 0.8f),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    if (!detectionNotice.isNullOrBlank()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(GoldAccent.copy(alpha = 0.12f))
                                .border(1.dp, GoldAccent.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                .padding(10.dp)
                                .testTag("site_a_detection_notice"),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = "Detection Info",
                                tint = GoldAccent,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = detectionNotice,
                                color = Color.White.copy(alpha = 0.9f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }
                    }

                    detectedMedia.forEachIndexed { idx, media ->
                        SiteADetectedMediaRow(
                            media = media,
                            index = idx,
                            onDownload = { onDownloadMedia(media, convertNonMp4ToMp4) }
                        )
                    }
                }
            }
        }
    }

    // Expanded Full-Screen Browser Dialog (preserves live WebView state without reloading)
    if (showWebView && isFullscreenBrowser) {
        Dialog(
            onDismissRequest = { isFullscreenBrowser = false },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = true
            )
        ) {
            BackHandler(enabled = true) {
                when {
                    customVideoView != null -> {
                        customVideoCallback?.onCustomViewHidden()
                        customVideoView = null
                        customVideoCallback = null
                    }
                    webViewRef?.canGoBack() == true -> {
                        webViewRef?.goBack()
                        syncHistoryFlags(webViewRef)
                    }
                    else -> isFullscreenBrowser = false
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(DarkContainer)
                    .testTag("site_a_fullscreen_browser_dialog")
            ) {
                BrowserControlsBar(
                    currentUrl = currentBrowserUrl.ifBlank { urlInput.ifBlank { "Ready" } },
                    canGoBack = canGoBack,
                    canGoForward = canGoForward,
                    isFullscreen = true,
                    onBack = {
                        if (webViewRef?.canGoBack() == true) {
                            webViewRef?.goBack()
                            syncHistoryFlags(webViewRef)
                        }
                    },
                    onForward = {
                        if (webViewRef?.canGoForward() == true) {
                            webViewRef?.goForward()
                            syncHistoryFlags(webViewRef)
                        }
                    },
                    onReload = { webViewRef?.reload() },
                    onToggleFullscreen = { isFullscreenBrowser = false },
                    onScanMedia = {
                        val target = currentBrowserUrl.ifBlank { urlInput }
                        val activeWebView = webViewRef
                        if (activeWebView != null) {
                            val pageUrlNow = activeWebView.url ?: target
                            activeWebView.evaluateJavascript(SiteABrowserDetectionHelper.DOM_SCAN_JS) { raw ->
                                val cookie = runCatching { CookieManager.getInstance().getCookie(pageUrlNow) }.getOrNull()
                                val parsed = SiteABrowserDetectionHelper.parseDomMonitorPayload(raw, pageUrlNow, cookie)
                                if (parsed.items.isNotEmpty()) {
                                    latestOnDetected(parsed.items)
                                }
                                if (parsed.diagnosticNotice != null) {
                                    latestOnNotice(parsed.diagnosticNotice)
                                }
                            }
                        }
                        if (target.isNotBlank()) {
                            latestOnInspectUrl(target)
                        }
                    },
                    isInspecting = isInspecting
                )

                if (pageProgress in 1..99 || isInspecting) {
                    LinearProgressIndicator(
                        progress = { if (pageProgress in 1..99) pageProgress / 100f else 0.65f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp),
                        color = if (isInspecting) SiteAPurple else GoldAccent,
                        trackColor = Color.Transparent
                    )
                }

                val initialTarget = normalizeHttpUrl(urlInput.ifBlank { currentBrowserUrl.ifBlank { "https://example.com" } })
                SiteAEmbeddedWebViewHost(
                    getOrCreateWebView = { getOrCreateWebView(initialTarget) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .testTag("site_a_webview")
                )
            }
        }
    }

    // HTML5 Video Custom Fullscreen Overlay (for webpage player fullscreen buttons)
    val activeCustomVideo = customVideoView
    if (activeCustomVideo != null) {
        Dialog(
            onDismissRequest = {
                customVideoCallback?.onCustomViewHidden()
                customVideoView = null
                customVideoCallback = null
            },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = true
            )
        ) {
            BackHandler(enabled = true) {
                customVideoCallback?.onCustomViewHidden()
                customVideoView = null
                customVideoCallback = null
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            (activeCustomVideo.parent as? ViewGroup)?.removeView(activeCustomVideo)
                            addView(
                                activeCustomVideo,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    }
                )

                IconButton(
                    onClick = {
                        customVideoCallback?.onCustomViewHidden()
                        customVideoView = null
                        customVideoCallback = null
                    },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp)
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.65f))
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Exit Video Fullscreen",
                        tint = Color.White
                    )
                }
            }
        }
    }
}

@Composable
private fun SiteADetectedMediaRow(
    media: SiteADetectedMedia,
    index: Int,
    onDownload: () -> Unit
) {
    val badgeColor = when {
        media.isDrmProtected -> CoralError
        media.kind == SiteAMediaKind.HLS_STREAM || media.kind == SiteAMediaKind.DASH_STREAM -> SiteAPurple
        media.kind == SiteAMediaKind.VIDEO -> EmeraldDone
        media.kind == SiteAMediaKind.AUDIO -> GoldAccent
        else -> Color(0xFF38BDF8)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(DarkContainerElevated)
            .border(1.dp, DarkCardBorder, RoundedCornerShape(14.dp))
            .padding(12.dp)
            .testTag("site_a_detected_item_$index")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(badgeColor.copy(alpha = 0.2f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = if (media.isDrmProtected) "DRM LOCKED" else media.kindLabel,
                            color = badgeColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (!media.resolutionLabel.isNullOrBlank()) {
                        Text(
                            text = media.resolutionLabel,
                            color = GoldAccent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    if (media.supportsRangeResume) {
                        Text(
                            text = "Resumable",
                            color = EmeraldDone,
                            fontSize = 10.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    text = media.title,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                val detailText = media.drmMessage ?: buildList {
                    add(media.mimeType)
                    add(media.sizeFormatted)
                    media.sourceDetail?.takeIf { it.isNotBlank() }?.let { add(it) }
                }.joinToString(" • ")

                Text(
                    text = detailText,
                    color = if (media.isDrmProtected) CoralError else Color.White.copy(alpha = 0.65f),
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Button(
                onClick = onDownload,
                enabled = !media.isDrmProtected,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("site_a_download_detected_$index"),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (media.isDrmProtected) Color.Gray else SiteAPurple
                ),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp)
            ) {
                Icon(
                    imageVector = if (media.isDrmProtected) Icons.Default.Lock else Icons.Default.Download,
                    contentDescription = if (media.isDrmProtected) "DRM Protected" else "Download ${media.title}",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun BrowserControlsBar(
    currentUrl: String,
    canGoBack: Boolean,
    canGoForward: Boolean,
    isFullscreen: Boolean,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onReload: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onScanMedia: (() -> Unit)? = null,
    isInspecting: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(if (isFullscreen) RoundedCornerShape(0.dp) else RoundedCornerShape(12.dp))
            .background(DarkContainerElevated)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onBack,
                enabled = canGoBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(if (isFullscreen) "site_a_fullscreen_back" else "site_a_browser_back")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Browser Back",
                    tint = if (canGoBack) Color.White else Color.White.copy(alpha = 0.35f),
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(
                onClick = onForward,
                enabled = canGoForward,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(if (isFullscreen) "site_a_fullscreen_forward" else "site_a_browser_forward")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = "Browser Forward",
                    tint = if (canGoForward) Color.White else Color.White.copy(alpha = 0.35f),
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(
                onClick = onReload,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(if (isFullscreen) "site_a_fullscreen_reload" else "site_a_browser_reload")
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Reload Page",
                    tint = GoldAccent,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Text(
            text = currentUrl,
            color = Color.White.copy(alpha = 0.8f),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 6.dp)
                .testTag(if (isFullscreen) "site_a_fullscreen_url" else "site_a_browser_url")
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onScanMedia != null) {
                IconButton(
                    onClick = onScanMedia,
                    enabled = !isInspecting,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("site_a_fullscreen_scan")
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = "Scan Media",
                        tint = GoldAccent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            IconButton(
                onClick = onToggleFullscreen,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(if (isFullscreen) "site_a_fullscreen_close" else "site_a_browser_fullscreen")
            ) {
                Icon(
                    imageVector = if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                    contentDescription = if (isFullscreen) "Exit Fullscreen Browser" else "Expand Browser Fullscreen",
                    tint = GoldAccent,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

/**
 * WebView subclass tuned for smooth Compose-embedded scrolling and unrestricted webpage interaction:
 * prevents ancestor Compose verticalScroll from hijacking vertical, horizontal, zoom, or dialog drags.
 */
internal class InteractiveSiteAWebView(context: Context) : WebView(context) {
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onOverScrolled(scrollX: Int, scrollY: Int, clampedX: Boolean, clampedY: Boolean) {
        super.onOverScrolled(scrollX, scrollY, clampedX, clampedY)
    }
}

@Composable
private fun SiteAEmbeddedWebViewHost(
    getOrCreateWebView: () -> InteractiveSiteAWebView,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            FrameLayout(ctx).apply {
                val webView = getOrCreateWebView()
                if (webView.parent !== this) {
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    addView(
                        webView,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
            }
        },
        update = { container ->
            val webView = getOrCreateWebView()
            if (webView.parent !== container) {
                (webView.parent as? ViewGroup)?.removeView(webView)
                container.removeAllViews()
                container.addView(
                    webView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        },
        onRelease = { container ->
            container.removeAllViews()
        }
    )
}

internal fun safeDestroyWebView(webView: WebView) {
    runCatching { webView.stopLoading() }
    runCatching { webView.onPause() }
    runCatching { webView.removeJavascriptInterface("PenguinMediaBridge") }
    runCatching { webView.setDownloadListener(null) }
    runCatching { webView.webChromeClient = null }
    runCatching { webView.webViewClient = WebViewClient() }
    runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
    runCatching { webView.removeAllViews() }
    runCatching { webView.clearHistory() }
    runCatching { webView.destroy() }
}

private class SiteAMediaJsBridge(
    private val onPayload: (String) -> Unit
) {
    @JavascriptInterface
    fun onMediaDetected(jsonPayload: String) {
        onPayload(jsonPayload)
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createSiteAWebView(
    context: Context,
    initialUrl: String,
    seenInterceptedUrls: MutableSet<String>,
    isDisposed: AtomicBoolean,
    onUrlUpdated: (String) -> Unit,
    onHistoryUpdated: (WebView?) -> Unit,
    onProgressChanged: (Int) -> Unit,
    onDetectedFromBrowser: (List<SiteADetectedMedia>, String?) -> Unit,
    onPageNavigated: () -> Unit,
    onEnterCustomFullscreen: (View, WebChromeClient.CustomViewCallback) -> Unit,
    onExitCustomFullscreen: () -> Unit
): InteractiveSiteAWebView {
    var lastMainPageUrl = initialUrl

    return InteractiveSiteAWebView(context).apply {
        isVerticalScrollBarEnabled = true
        isHorizontalScrollBarEnabled = true
        scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        isNestedScrollingEnabled = false
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        isFocusable = true
        isFocusableInTouchMode = true

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
        }
        val webViewUserAgent = settings.userAgentString.orEmpty()

        // Enable first- and third-party cookies so consent dialogs and players work normally
        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, true)
        }

        addJavascriptInterface(
            SiteAMediaJsBridge { payload ->
                if (isDisposed.get()) return@SiteAMediaJsBridge
                post {
                    if (isDisposed.get()) return@post
                    val livePage = url ?: lastMainPageUrl
                    val cookie = runCatching { CookieManager.getInstance().getCookie(livePage) }.getOrNull()
                    val parsed = SiteABrowserDetectionHelper.parseDomMonitorPayload(payload, livePage, cookie)
                    val enrichedUaItems = if (webViewUserAgent.isNotBlank()) {
                        parsed.items.map { item ->
                            if (item.headers.containsKey("User-Agent")) item
                            else item.copy(headers = item.headers + ("User-Agent" to webViewUserAgent))
                        }
                    } else {
                        parsed.items
                    }
                    if (!isDisposed.get() && (enrichedUaItems.isNotEmpty() || parsed.diagnosticNotice != null)) {
                        onDetectedFromBrowser(enrichedUaItems, parsed.diagnosticNotice)
                    }
                }
            },
            "PenguinMediaBridge"
        )

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgressChanged(newProgress)
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view != null && callback != null) {
                    onEnterCustomFullscreen(view, callback)
                }
            }

            override fun onHideCustomView() {
                onExitCustomFullscreen()
            }
        }

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return true
                val scheme = uri.scheme?.lowercase()
                return scheme != "http" && scheme != "https"
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    if (url != lastMainPageUrl) {
                        lastMainPageUrl = url
                        onPageNavigated()
                    }
                    onUrlUpdated(url)
                }
                onHistoryUpdated(view)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    lastMainPageUrl = url
                    onUrlUpdated(url)
                }
                onHistoryUpdated(view)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (isDisposed.get()) return null
                val reqUrl = request?.url?.toString().orEmpty()
                val reqHeaders = request?.requestHeaders.orEmpty()
                val classified = SiteABrowserDetectionHelper.classifyInterceptedRequest(reqUrl, reqHeaders)
                if (classified != null) {
                    val dedupKey = SiteABrowserDetectionHelper.canonicalUrlKey(reqUrl)
                    if (seenInterceptedUrls.add(dedupKey)) {
                        val referer = reqHeaders["Referer"] ?: reqHeaders["referer"] ?: lastMainPageUrl
                        val origin = reqHeaders["Origin"] ?: reqHeaders["origin"]
                        val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
                        val ua = reqHeaders["User-Agent"] ?: reqHeaders["user-agent"] ?: webViewUserAgent
                        val headers = buildMap {
                            if (!referer.isNullOrBlank()) put("Referer", referer)
                            if (!origin.isNullOrBlank()) put("Origin", origin)
                            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                            if (ua.isNotBlank()) put("User-Agent", ua)
                        }
                        val item = SiteADetectedMedia(
                            id = reqUrl,
                            url = reqUrl,
                            title = SiteABrowserDetectionHelper.deriveTitleFromUrl(reqUrl, "Detected Stream"),
                            kind = classified.kind,
                            mimeType = classified.mimeType,
                            resolutionLabel = SiteABrowserDetectionHelper.extractResolutionFromUrl(reqUrl),
                            headers = headers,
                            sourceDetail = classified.sourceDetail
                        )
                        if (!isDisposed.get()) {
                            view?.post {
                                if (!isDisposed.get()) {
                                    onDetectedFromBrowser(listOf(item), null)
                                }
                            }
                        }
                    }
                }
                return null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (isDisposed.get()) return
                if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    lastMainPageUrl = url
                    onUrlUpdated(url)
                }
                onHistoryUpdated(view)
                view?.evaluateJavascript(SiteABrowserDetectionHelper.MEDIA_MONITOR_JS, null)
                view?.evaluateJavascript(SiteABrowserDetectionHelper.DOM_SCAN_JS) { raw ->
                    if (isDisposed.get()) return@evaluateJavascript
                    val pageUrl = url ?: lastMainPageUrl
                    val cookie = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
                    val parsed = SiteABrowserDetectionHelper.parseDomMonitorPayload(raw, pageUrl, cookie)
                    if (!isDisposed.get() && (parsed.items.isNotEmpty() || parsed.diagnosticNotice != null)) {
                        onDetectedFromBrowser(parsed.items, parsed.diagnosticNotice)
                    }
                }
            }
        }

        loadUrl(initialUrl)
    }
}
