package com.example.ui.screens

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.DownloadListener
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.ui.theme.BurgundyDeep
import com.example.ui.theme.BurgundyHeader
import com.example.ui.theme.BurgundySecondary
import com.example.ui.theme.CoralError
import com.example.ui.theme.CreamBackground
import com.example.ui.theme.GoldAccent
import com.example.webportal.WebPortalConfig
import com.example.webportal.WebPortalDomainPolicy
import com.example.webportal.WebPortalSessionManager

/**
 * Reusable, native-feeling in-app website downloader screen for Penguin Plus+.
 * Parameterized by [WebPortalConfig] to host IG (FastDL), TiK (TikDownloader),
 * or YT (YTDown) in a strictly locked, session-isolated environment.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebPortalDownloaderScreen(
    portal: WebPortalConfig,
    onExit: () -> Unit,
    onDownloadRequested: (
        portal: WebPortalConfig,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        cookies: String?,
        referer: String?
    ) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pageProgress by remember { mutableIntStateOf(0) }
    var currentUrl by remember { mutableStateOf(portal.startUrl) }
    var securityNotice by remember { mutableStateOf<String?>(null) }
    var fileChooserCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val latestOnDownload by rememberUpdatedState(onDownloadRequested)

    // Android Photo/File Picker for WebChromeClient.onShowFileChooser
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        fileChooserCallback?.onReceiveValue(uris.toTypedArray())
        fileChooserCallback = null
    }

    // Navigation Rule (Section 5):
    // Android Back navigates backward within the current website's WebView history.
    // If website history is empty, do NOT automatically exit the downloader.
    BackHandler(enabled = true) {
        val view = webViewRef
        if (view != null && view.canGoBack()) {
            view.goBack()
        } else {
            securityNotice = "Tap the Home/Exit button above to return to dashboard."
        }
    }

    DisposableEffect(portal) {
        onDispose {
            runCatching { fileChooserCallback?.onReceiveValue(null) }
            fileChooserCallback = null
            webViewRef?.let { view ->
                runCatching { view.stopLoading() }
                runCatching { view.onPause() }
                runCatching { view.setDownloadListener(null) }
                runCatching { view.webChromeClient = null }
                runCatching { view.webViewClient = WebViewClient() }
                runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                runCatching { view.removeAllViews() }
                runCatching { view.clearHistory() }
                runCatching { view.destroy() }
            }
            webViewRef = null
        }
    }

    // Outer container with opening spring transition
    AnimatedVisibility(
        visible = true,
        enter = fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) +
            slideInVertically(spring(stiffness = Spring.StiffnessMediumLow)) { it / 6 },
        exit = fadeOut() + slideOutVertically { it / 6 }
    ) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(CreamBackground)
        ) {
            // 1. Custom Penguin Plus+ Top Bar (No browser URL bar or browser branding!)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(elevation = 10.dp, shape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp))
                    .background(
                        brush = Brush.verticalGradient(
                            listOf(
                                BurgundyDeep,
                                BurgundyHeader,
                                BurgundySecondary
                            )
                        ),
                        shape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left: Dedicated Penguin Plus+ Home/Exit Button
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        IconButton(
                            onClick = onExit,
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.15f))
                                .border(1.dp, GoldAccent.copy(alpha = 0.4f), CircleShape)
                                .testTag("portal_exit_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Home,
                                contentDescription = "Exit to Dashboard",
                                tint = GoldAccent,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        // Portal Branding Badge: Card Title & Website Name
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(portal.brandColor.copy(alpha = 0.25f))
                                    .border(1.dp, portal.brandColor.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = portal.cardTitle,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Black,
                                    letterSpacing = 0.5.sp
                                )
                            }

                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Lock,
                                        contentDescription = "Secured",
                                        tint = GoldAccent,
                                        modifier = Modifier.size(11.dp)
                                    )
                                    Text(
                                        text = portal.websiteName,
                                        color = Color.White,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Text(
                                    text = portal.primaryDomain,
                                    color = Color.White.copy(alpha = 0.65f),
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    // Right: Refresh Button
                    IconButton(
                        onClick = {
                            securityNotice = null
                            webViewRef?.reload()
                        },
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.12f))
                            .testTag("portal_refresh_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reload Page",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // 2. Subtle Page Loading Bar
            if (pageProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { pageProgress / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = GoldAccent,
                    trackColor = BurgundySecondary
                )
            }

            // 3. Security & Navigation Notice Bar (if external link was safely blocked)
            AnimatedVisibility(visible = securityNotice != null) {
                securityNotice?.let { notice ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(BurgundyDeep)
                            .border(1.dp, GoldAccent.copy(alpha = 0.3f))
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = GoldAccent,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = notice,
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            IconButton(
                                onClick = { securityNotice = null },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Dismiss Notice",
                                    tint = Color.White.copy(alpha = 0.8f),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 4. Shared Isolated Android WebView Container
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f)
                    .testTag("portal_webview_container_${portal.cardTitle.lowercase()}")
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )

                            // Apply strict session isolation & security configuration
                            WebPortalSessionManager.configurePortalWebView(this, portal)

                            // Native Download Listener (Prompt Section 6)
                            setDownloadListener { downloadUrl, userAgent, contentDisposition, mimetype, _ ->
                                val decision = WebPortalDomainPolicy.evaluateDownloadTarget(portal, downloadUrl)
                                if (decision.isAllowed) {
                                    val sessionCookies = WebPortalSessionManager.getCookiesForUrl(this, portal, downloadUrl)
                                    val currentReferer = url ?: portal.startUrl
                                    latestOnDownload(
                                        portal,
                                        downloadUrl,
                                        userAgent,
                                        contentDisposition,
                                        mimetype,
                                        sessionCookies,
                                        currentReferer
                                    )
                                } else {
                                    securityNotice = decision.reason
                                }
                            }

                            // WebViewClient allowing web redirects/external links while blocking unsafe schemes & invalid SSL
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val dest = request?.url?.toString().orEmpty()
                                    if (dest.isBlank()) return true

                                    val decision = WebPortalDomainPolicy.evaluateTopLevelNavigation(portal, dest)
                                    if (decision.isAllowed) {
                                        return false // Allow http/https navigation and redirects freely
                                    }

                                    if (decision.isDownload) {
                                        val sessionCookies = WebPortalSessionManager.getCookiesForUrl(view, portal, dest)
                                        latestOnDownload(
                                            portal,
                                            dest,
                                            settings.userAgentString,
                                            null,
                                            null,
                                            sessionCookies,
                                            view?.url ?: portal.startUrl
                                        )
                                        return true
                                    }

                                    // Unsafe scheme or invalid URL blocked cleanly
                                    securityNotice = decision.reason
                                    return true
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val reqUri = request?.url
                                    if (!WebPortalDomainPolicy.evaluateSubresource(portal, reqUri)) {
                                        // Block unsafe schemes (e.g. file:// or content://)
                                        return WebResourceResponse("text/plain", "UTF-8", null)
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    if (!url.isNullOrBlank()) {
                                        currentUrl = url
                                        val cookies = WebPortalSessionManager.getCookiesForUrl(view, portal, url)
                                        WebPortalSessionManager.saveCookieSnapshot(portal, url, cookies)
                                    }
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    super.onReceivedError(view, request, error)
                                    if (request?.isForMainFrame == true) {
                                        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                            error?.errorCode ?: 0
                                        } else {
                                            0
                                        }
                                        if (code != ERROR_UNKNOWN) {
                                            securityNotice = "Unable to connect to ${portal.websiteName}. Check internet connection."
                                        }
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    // SECURITY MANDATE (Section 8): NEVER call handler.proceed() on SSL error!
                                    handler?.cancel()
                                    securityNotice = "SSL certificate validation failed. Secure connection cancelled."
                                }
                            }

                            // WebChromeClient for Progress & File Uploads
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    pageProgress = newProgress
                                }

                                override fun onShowFileChooser(
                                    webView: WebView?,
                                    filePathCallback: ValueCallback<Array<Uri>>?,
                                    fileChooserParams: FileChooserParams?
                                ): Boolean {
                                    fileChooserCallback?.onReceiveValue(null)
                                    fileChooserCallback = filePathCallback
                                    return try {
                                        filePickerLauncher.launch(arrayOf("*/*"))
                                        true
                                    } catch (_: ActivityNotFoundException) {
                                        fileChooserCallback?.onReceiveValue(null)
                                        fileChooserCallback = null
                                        false
                                    }
                                }
                            }

                            loadUrl(portal.startUrl)
                            webViewRef = this
                        }
                    },
                    update = { view ->
                        webViewRef = view
                    }
                )
            }
        }
    }
}
