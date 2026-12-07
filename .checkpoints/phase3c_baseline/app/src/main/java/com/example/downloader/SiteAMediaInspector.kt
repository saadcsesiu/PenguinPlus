package com.example.downloader

import kotlinx.coroutines.CancellationException
import java.net.URI
import java.net.URLDecoder

enum class SiteAMediaKind {
    VIDEO,
    AUDIO,
    IMAGE,
    DOCUMENT,
    HLS_STREAM,
    DASH_STREAM
}

data class SiteADetectedMedia(
    val id: String,
    val url: String,
    val title: String,
    val kind: SiteAMediaKind,
    val mimeType: String,
    val resolutionLabel: String? = null,
    val fileSizeBytes: Long = -1L,
    val supportsRangeResume: Boolean = false,
    val isDrmProtected: Boolean = false,
    val drmMessage: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val sourceDetail: String? = null,
    val hasSeparateAudioTrack: Boolean = false
) {
    val sizeFormatted: String
        get() = when {
            fileSizeBytes <= 0L -> if (kind == SiteAMediaKind.HLS_STREAM || kind == SiteAMediaKind.DASH_STREAM) "Adaptive stream" else "Size unknown"
            fileSizeBytes >= 1024L * 1024L -> String.format("%.2f MB", fileSizeBytes / (1024.0 * 1024.0))
            else -> String.format("%.0f KB", fileSizeBytes / 1024.0)
        }

    val kindLabel: String
        get() = when (kind) {
            SiteAMediaKind.VIDEO -> "VIDEO"
            SiteAMediaKind.AUDIO -> "AUDIO"
            SiteAMediaKind.IMAGE -> "IMAGE"
            SiteAMediaKind.DOCUMENT -> "DOC"
            SiteAMediaKind.HLS_STREAM -> "HLS"
            SiteAMediaKind.DASH_STREAM -> "DASH"
        }
}

data class SiteAInspectionOutcome(
    val items: List<SiteADetectedMedia>,
    val diagnosticNotice: String? = null
)

/**
 * Inspects arbitrary public URLs (direct media, documents, HLS .m3u8, DASH .mpd, or HTML webpages)
 * and extracts verified downloadable media items with metadata & DRM detection.
 */
class SiteAMediaInspector(
    private val httpHelper: HttpMediaHelper
) {
    private data class CandidateExtraction(
        val items: List<SiteADetectedMedia>,
        val unverifiedUrls: Set<String>,
        val sawBlobOrMse: Boolean,
        val sawIframePlayer: Boolean
    )

    suspend fun inspectUrl(
        rawUrl: String,
        refererHeaders: Map<String, String> = emptyMap(),
        probeDirectMetadata: Boolean = true
    ): List<SiteADetectedMedia> {
        return inspectUrlDetailed(rawUrl, refererHeaders, probeDirectMetadata).items
    }

    suspend fun inspectUrlDetailed(
        rawUrl: String,
        refererHeaders: Map<String, String> = emptyMap(),
        probeDirectMetadata: Boolean = true
    ): SiteAInspectionOutcome {
        val normalized = normalizeHttpUrl(rawUrl)
        val lower = normalized.lowercase().substringBefore("?").substringBefore("#")

        // 1. HLS manifest URL
        if (lower.endsWith(".m3u8")) {
            val items = inspectHlsManifest(normalized, refererHeaders)
            val drmNotice = items.firstOrNull { it.isDrmProtected }?.drmMessage
            return SiteAInspectionOutcome(items, drmNotice)
        }

        // 2. DASH manifest URL
        if (lower.endsWith(".mpd")) {
            val items = inspectDashManifest(normalized, refererHeaders)
            val drmNotice = items.firstOrNull { it.isDrmProtected }?.drmMessage
            return SiteAInspectionOutcome(items, drmNotice)
        }

        // 3. Probe headers / Content-Type for direct files or HTML pages
        val probe = runCatching { httpHelper.probeRemoteResource(normalized, refererHeaders) }.getOrNull()
        val ct = probe?.contentType.orEmpty()
        val finalUrl = probe?.finalUrl ?: normalized
        val finalLower = finalUrl.lowercase().substringBefore("?").substringBefore("#")

        if (ct.contains("mpegurl") || finalLower.endsWith(".m3u8")) {
            val items = inspectHlsManifest(finalUrl, refererHeaders)
            val drmNotice = items.firstOrNull { it.isDrmProtected }?.drmMessage
            return SiteAInspectionOutcome(items, drmNotice)
        }
        if (ct.contains("dash+xml") || finalLower.endsWith(".mpd")) {
            val items = inspectDashManifest(finalUrl, refererHeaders)
            val drmNotice = items.firstOrNull { it.isDrmProtected }?.drmMessage
            return SiteAInspectionOutcome(items, drmNotice)
        }

        if (httpHelper.isSupportedDirectMime(ct, finalUrl)) {
            val mime = httpHelper.normalizeMimeType(ct, finalUrl)
            val title = probe?.fileNameHint ?: deriveFileTitleFromUrl(finalUrl, "Direct Media")
            val kind = kindForMime(mime)
            return SiteAInspectionOutcome(
                items = listOf(
                    SiteADetectedMedia(
                        id = finalUrl,
                        url = finalUrl,
                        title = title,
                        kind = kind,
                        mimeType = mime,
                        resolutionLabel = extractResolutionHint(finalUrl),
                        fileSizeBytes = probe?.contentLength ?: -1L,
                        supportsRangeResume = probe?.acceptRanges == true,
                        headers = refererHeaders,
                        sourceDetail = "Direct ${httpHelper.extensionForMime(mime).uppercase()}"
                    )
                )
            )
        }

        // 4. HTML Webpage inspection
        val response = httpHelper.fetchTextWithHeaders(
            url = finalUrl,
            headers = refererHeaders
        )
        if (response.code !in 200..299) {
            throw MediaDownloadException(
                classifyHttpStatus(response.code),
                "Website returned HTTP ${response.code}."
            )
        }

        if (response.contentType.contains("mpegurl")) {
            val items = parseHlsResultToMedia(
                HlsDashManifestParser.parseHls(response.body, response.finalUrl),
                response.finalUrl,
                deriveFileTitleFromUrl(response.finalUrl, "HLS Stream"),
                refererHeaders
            )
            return SiteAInspectionOutcome(items, items.firstOrNull { it.isDrmProtected }?.drmMessage)
        }
        if (response.contentType.contains("dash+xml")) {
            val items = parseDashResultToMedia(
                HlsDashManifestParser.parseDash(response.body, response.finalUrl),
                response.finalUrl,
                deriveFileTitleFromUrl(response.finalUrl, "DASH Stream"),
                refererHeaders
            )
            return SiteAInspectionOutcome(items, items.firstOrNull { it.isDrmProtected }?.drmMessage)
        }

        val pageTitle = extractHtmlTitle(response.body) ?: deriveFileTitleFromUrl(response.finalUrl, "Web Media")
        val extraction = extractCandidatesFromHtml(response.body, response.finalUrl, pageTitle, refererHeaders)
        val found = extraction.items.toMutableList()
        val unverified = extraction.unverifiedUrls

        // Verify / upgrade unconfirmed extensionless <video>/<source> candidates via HTTP probe
        if (probeDirectMetadata && unverified.isNotEmpty()) {
            val iterator = found.listIterator()
            var probedCount = 0
            while (iterator.hasNext() && probedCount < 5) {
                val item = iterator.next()
                if (item.url !in unverified) continue
                probedCount++
                val itemProbe = runCatching { httpHelper.probeRemoteResource(item.url, refererHeaders) }.getOrNull()
                if (itemProbe == null || itemProbe.statusCode !in 200..299) {
                    iterator.remove()
                    continue
                }
                val probeCt = itemProbe.contentType.lowercase()
                when {
                    probeCt.contains("mpegurl") -> {
                        iterator.set(
                            item.copy(
                                kind = SiteAMediaKind.HLS_STREAM,
                                mimeType = "application/vnd.apple.mpegurl",
                                sourceDetail = "HLS Stream"
                            )
                        )
                    }
                    probeCt.contains("dash+xml") -> {
                        iterator.set(
                            item.copy(
                                kind = SiteAMediaKind.DASH_STREAM,
                                mimeType = "application/dash+xml",
                                sourceDetail = "MPEG-DASH Stream"
                            )
                        )
                    }
                    probeCt.startsWith("video/") || probeCt.startsWith("audio/") ||
                        (probeCt == "application/octet-stream" && (itemProbe.contentLength > 0L || itemProbe.acceptRanges)) -> {
                        val resolvedKind = if (probeCt.startsWith("audio/")) SiteAMediaKind.AUDIO else item.kind
                        val resolvedMime = if (probeCt.startsWith("video/") || probeCt.startsWith("audio/")) {
                            probeCt
                        } else {
                            item.mimeType
                        }
                        iterator.set(
                            item.copy(
                                kind = resolvedKind,
                                mimeType = resolvedMime,
                                fileSizeBytes = itemProbe.contentLength,
                                supportsRangeResume = itemProbe.acceptRanges,
                                sourceDetail = item.sourceDetail ?: "Verified ${httpHelper.extensionForMime(resolvedMime).uppercase()}"
                            )
                        )
                    }
                    else -> {
                        // Returned text/html, application/json, etc. instead of media
                        iterator.remove()
                    }
                }
            }
        }

        // Expand up to 2 discovered HLS/DASH manifests so the user sees actual variants & DRM status
        val manifestsToExpand = found.filter {
            it.kind == SiteAMediaKind.HLS_STREAM || it.kind == SiteAMediaKind.DASH_STREAM
        }.take(2)
        if (manifestsToExpand.isNotEmpty()) {
            manifestsToExpand.forEach { manifestItem ->
                val expanded = runCatching {
                    if (manifestItem.kind == SiteAMediaKind.HLS_STREAM) {
                        inspectHlsManifest(manifestItem.url, refererHeaders, pageTitle)
                    } else {
                        inspectDashManifest(manifestItem.url, refererHeaders, pageTitle)
                    }
                }.getOrNull()
                if (!expanded.isNullOrEmpty()) {
                    found.removeAll { it.url == manifestItem.url }
                    found.addAll(0, expanded)
                }
            }
        }

        val deduped = found.distinctBy { it.url }
        val finalItems = if (probeDirectMetadata && deduped.isNotEmpty()) {
            deduped.take(15).mapIndexed { idx, item ->
                if (idx < 4 && item.fileSizeBytes <= 0L &&
                    item.kind != SiteAMediaKind.HLS_STREAM && item.kind != SiteAMediaKind.DASH_STREAM
                ) {
                    val itemProbe = runCatching { httpHelper.probeRemoteResource(item.url, refererHeaders) }.getOrNull()
                    if (itemProbe != null && itemProbe.statusCode in 200..299) {
                        val keepExistingMime = item.kind == SiteAMediaKind.AUDIO &&
                            !itemProbe.contentType.startsWith("audio/") &&
                            itemProbe.contentType != "application/octet-stream"
                        item.copy(
                            fileSizeBytes = itemProbe.contentLength,
                            supportsRangeResume = itemProbe.acceptRanges,
                            mimeType = if (!keepExistingMime && itemProbe.contentType.isNotBlank() &&
                                httpHelper.isSupportedDirectMime(itemProbe.contentType, item.url)
                            ) {
                                httpHelper.normalizeMimeType(itemProbe.contentType, item.url, item.mimeType)
                            } else {
                                item.mimeType
                            }
                        )
                    } else {
                        item
                    }
                } else {
                    item
                }
            }
        } else {
            deduped
        }

        val hasPlayableVideo = finalItems.any {
            !it.isDrmProtected && (
                it.kind == SiteAMediaKind.VIDEO ||
                    it.kind == SiteAMediaKind.HLS_STREAM ||
                    it.kind == SiteAMediaKind.DASH_STREAM
                )
        }
        val drmItem = finalItems.firstOrNull { it.isDrmProtected }
        val notice = when {
            drmItem != null && !hasPlayableVideo -> drmItem.drmMessage
            !hasPlayableVideo && extraction.sawBlobOrMse ->
                "This page uses a dynamic JavaScript/MSE (blob:) video player whose video URL isn't in static HTML. Open the page in the In-App Browser and press Play, then tap Scan Media."
            !hasPlayableVideo && extraction.sawIframePlayer ->
                "Video on this page appears inside an embedded player frame. Open in the In-App Browser to inspect loaded media streams."
            else -> null
        }

        return SiteAInspectionOutcome(finalItems, notice)
    }

    suspend fun expandAdaptiveManifest(media: SiteADetectedMedia): List<SiteADetectedMedia> {
        return when (media.kind) {
            SiteAMediaKind.HLS_STREAM -> inspectHlsManifest(media.url, media.headers, media.title)
            SiteAMediaKind.DASH_STREAM -> inspectDashManifest(media.url, media.headers, media.title)
            else -> listOf(media)
        }
    }

    /**
     * Verifies and enriches a browser-intercepted candidate (e.g., extensionless video URLs
     * or items missing size/MIME/Range support). Returns null only if an unverified candidate
     * clearly resolves to non-media (e.g., text/html) or HTTP 404/410.
     */
    suspend fun probeDetectedCandidate(
        media: SiteADetectedMedia,
        dropIfHtmlOrMissing: Boolean = false
    ): SiteADetectedMedia? {
        if (media.kind == SiteAMediaKind.HLS_STREAM || media.kind == SiteAMediaKind.DASH_STREAM) {
            return expandAdaptiveManifest(media).firstOrNull() ?: media
        }
        val probe = runCatching { httpHelper.probeRemoteResource(media.url, media.headers) }.getOrNull()
            ?: return if (dropIfHtmlOrMissing) null else media

        if (probe.statusCode !in 200..299) {
            return if (dropIfHtmlOrMissing || probe.statusCode == 404 || probe.statusCode == 410) null else media
        }

        val ct = probe.contentType.lowercase()
        if (ct.contains("mpegurl")) {
            return inspectHlsManifest(probe.finalUrl, media.headers, media.title).firstOrNull()
                ?: media.copy(kind = SiteAMediaKind.HLS_STREAM, mimeType = "application/vnd.apple.mpegurl")
        }
        if (ct.contains("dash+xml")) {
            return inspectDashManifest(probe.finalUrl, media.headers, media.title).firstOrNull()
                ?: media.copy(kind = SiteAMediaKind.DASH_STREAM, mimeType = "application/dash+xml")
        }

        val isHtmlOrText = ct.contains("html") || ct.contains("json") || ct == "text/plain" || ct.contains("javascript")
        if (isHtmlOrText && dropIfHtmlOrMissing) {
            return null
        }

        val resolvedMime = if (ct.isNotBlank() && httpHelper.isSupportedDirectMime(ct, probe.finalUrl, media.mimeType)) {
            httpHelper.normalizeMimeType(ct, probe.finalUrl, media.mimeType)
        } else {
            media.mimeType
        }
        val resolvedKind = if (ct.startsWith("video/") || ct.startsWith("audio/") || ct.startsWith("image/")) {
            kindForMime(resolvedMime)
        } else {
            media.kind
        }
        val resolvedTitle = if (media.title.startsWith("Detected") || media.title.startsWith("Browser")) {
            probe.fileNameHint ?: deriveFileTitleFromUrl(probe.finalUrl, media.title)
        } else {
            media.title
        }

        return media.copy(
            url = probe.finalUrl,
            title = resolvedTitle,
            kind = resolvedKind,
            mimeType = resolvedMime,
            fileSizeBytes = if (probe.contentLength > 0L) probe.contentLength else media.fileSizeBytes,
            supportsRangeResume = probe.acceptRanges || media.supportsRangeResume,
            sourceDetail = media.sourceDetail?.replace(" (unverified)", "")
                ?: "Verified ${httpHelper.extensionForMime(resolvedMime).uppercase()}"
        )
    }

    suspend fun inspectHlsManifest(
        manifestUrl: String,
        headers: Map<String, String> = emptyMap(),
        titleOverride: String? = null
    ): List<SiteADetectedMedia> {
        val resp = httpHelper.fetchTextWithHeaders(manifestUrl, headers = headers)
        if (resp.code !in 200..299) {
            throw MediaDownloadException(classifyHttpStatus(resp.code), "HLS manifest returned HTTP ${resp.code}.")
        }
        val parsed = HlsDashManifestParser.parseHls(resp.body, resp.finalUrl)
        return parseHlsResultToMedia(
            parsed = parsed,
            manifestUrl = resp.finalUrl,
            title = titleOverride ?: deriveFileTitleFromUrl(resp.finalUrl, "HLS Stream"),
            headers = headers
        )
    }

    suspend fun inspectDashManifest(
        manifestUrl: String,
        headers: Map<String, String> = emptyMap(),
        titleOverride: String? = null
    ): List<SiteADetectedMedia> {
        val resp = httpHelper.fetchTextWithHeaders(manifestUrl, headers = headers)
        if (resp.code !in 200..299) {
            throw MediaDownloadException(classifyHttpStatus(resp.code), "DASH manifest returned HTTP ${resp.code}.")
        }
        val parsed = HlsDashManifestParser.parseDash(resp.body, resp.finalUrl)
        return parseDashResultToMedia(
            parsed = parsed,
            manifestUrl = resp.finalUrl,
            title = titleOverride ?: deriveFileTitleFromUrl(resp.finalUrl, "DASH Stream"),
            headers = headers
        )
    }

    internal fun extractLinksFromHtml(
        html: String,
        baseUrl: String,
        pageTitle: String,
        headers: Map<String, String>
    ): List<SiteADetectedMedia> {
        return extractCandidatesFromHtml(html, baseUrl, pageTitle, headers).items
    }

    private fun extractCandidatesFromHtml(
        html: String,
        baseUrl: String,
        pageTitle: String,
        headers: Map<String, String>
    ): CandidateExtraction {
        val items = mutableListOf<SiteADetectedMedia>()
        val seen = linkedSetOf<String>()
        val unverifiedUrls = linkedSetOf<String>()
        var sawBlobOrMse = false
        var sawIframePlayer = false

        fun registerUrl(
            rawUrl: String?,
            explicitKind: SiteAMediaKind? = null,
            explicitMime: String? = null,
            resolutionHint: String? = null,
            sourceDetail: String? = null,
            markUnverifiedIfExtensionless: Boolean = false
        ) {
            val cleaned = httpHelper.cleanExtractedUrl(rawUrl)
            if (cleaned.isBlank() || cleaned.startsWith("data:", ignoreCase = true) ||
                cleaned.startsWith("javascript:", ignoreCase = true)
            ) {
                return
            }
            if (cleaned.startsWith("blob:", ignoreCase = true)) {
                sawBlobOrMse = true
                return
            }
            val resolved = HlsDashManifestParser.resolveRelativeUrl(baseUrl, cleaned)
            if (!resolved.startsWith("http://") && !resolved.startsWith("https://")) return
            val lower = resolved.lowercase().substringBefore("?").substringBefore("#")
            if (lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".svg") ||
                lower.endsWith(".ts") || lower.endsWith(".m4s") || lower.endsWith(".vtt") ||
                lower.contains("favicon")
            ) {
                return
            }

            val urlKind = classifyUrlKind(resolved)
            val kind = explicitKind ?: urlKind ?: return
            val mime = explicitMime?.takeIf { it.isNotBlank() } ?: when (kind) {
                SiteAMediaKind.HLS_STREAM -> "application/vnd.apple.mpegurl"
                SiteAMediaKind.DASH_STREAM -> "application/dash+xml"
                SiteAMediaKind.VIDEO -> {
                    val guessed = httpHelper.normalizeMimeType("", resolved, "video/mp4")
                    if (guessed.startsWith("video/")) guessed else "video/mp4"
                }
                SiteAMediaKind.AUDIO -> {
                    val guessed = httpHelper.normalizeMimeType("", resolved, "audio/mpeg")
                    if (guessed.startsWith("audio/")) guessed else "audio/mpeg"
                }
                else -> httpHelper.normalizeMimeType("", resolved)
            }
            if (seen.add(resolved)) {
                if (markUnverifiedIfExtensionless && urlKind == null) {
                    unverifiedUrls.add(resolved)
                }
                val title = deriveFileTitleFromUrl(resolved, pageTitle)
                items.add(
                    SiteADetectedMedia(
                        id = resolved,
                        url = resolved,
                        title = title,
                        kind = kind,
                        mimeType = mime,
                        resolutionLabel = resolutionHint ?: extractResolutionHint(resolved),
                        headers = headers,
                        sourceDetail = sourceDetail
                    )
                )
            }
        }

        // 1. OpenGraph / Twitter meta tags
        META_STREAM_PATTERNS.forEach { regex ->
            regex.findAll(html).forEach { m ->
                val url = m.groupValues.getOrNull(1)
                registerUrl(
                    url,
                    explicitKind = classifyUrlKind(url.orEmpty()) ?: SiteAMediaKind.VIDEO,
                    sourceDetail = "Page Metadata"
                )
            }
        }

        // 2. <video>, <audio>, <source> tags (supports src, data-src, data-video-src, type, width/height + enclosing <video> dimensions)
        var activeVideoResHint: String? = null
        HTML_MEDIA_TAG_BLOCK_REGEX.findAll(html).forEach { m ->
            val fullTag = m.value
            val rawTag = m.groupValues.getOrNull(1)?.lowercase().orEmpty()
            if (rawTag == "/video") {
                activeVideoResHint = null
                return@forEach
            }
            if (rawTag.startsWith("/")) {
                return@forEach
            }
            val tagName = rawTag
            val attrs = m.groupValues.getOrNull(2).orEmpty()

            val typeAttr = extractHtmlAttribute(attrs, "type")?.lowercase()?.substringBefore(";")?.trim()
            val widthVal = extractHtmlAttribute(attrs, "width")?.toIntOrNull() ?: 0
            val heightVal = extractHtmlAttribute(attrs, "height")?.toIntOrNull() ?: 0
            val ownResHint = if (widthVal > 0 && heightVal > 0) {
                val tier = when {
                    minOf(widthVal, heightVal) >= 2160 -> "4K"
                    minOf(widthVal, heightVal) >= 1080 -> "1080p"
                    minOf(widthVal, heightVal) >= 720 -> "720p"
                    minOf(widthVal, heightVal) >= 480 -> "480p"
                    else -> "${minOf(widthVal, heightVal)}p"
                }
                "$tier (${widthVal}x$heightVal)"
            } else {
                null
            }
            if (tagName == "video") {
                activeVideoResHint = ownResHint
            }
            val resHint = ownResHint ?: if (tagName == "source") activeVideoResHint else null

            val candidateSrcs = listOfNotNull(
                extractHtmlAttribute(attrs, "src"),
                extractHtmlAttribute(attrs, "data-src"),
                extractHtmlAttribute(attrs, "data-video-src"),
                extractHtmlAttribute(attrs, "data-mp4"),
                extractHtmlAttribute(attrs, "data-webm"),
                extractHtmlAttribute(attrs, "data-hls"),
                extractHtmlAttribute(attrs, "data-dash"),
                extractHtmlAttribute(attrs, "data-url")
            )

            candidateSrcs.forEach { rawSrc ->
                if (rawSrc.startsWith("blob:", ignoreCase = true)) {
                    sawBlobOrMse = true
                    return@forEach
                }
                val urlKind = classifyUrlKind(rawSrc)
                val kindFromType = when {
                    typeAttr == null -> null
                    typeAttr.contains("mpegurl") -> SiteAMediaKind.HLS_STREAM
                    typeAttr.contains("dash+xml") -> SiteAMediaKind.DASH_STREAM
                    typeAttr.startsWith("video/") -> SiteAMediaKind.VIDEO
                    typeAttr.startsWith("audio/") -> SiteAMediaKind.AUDIO
                    else -> null
                }
                val kindHint = urlKind ?: kindFromType ?: when (tagName) {
                    "audio" -> SiteAMediaKind.AUDIO
                    "video" -> SiteAMediaKind.VIDEO
                    "source" -> if (fullTag.contains("audio/", ignoreCase = true)) SiteAMediaKind.AUDIO else SiteAMediaKind.VIDEO
                    else -> null
                }
                val detail = when (kindHint) {
                    SiteAMediaKind.HLS_STREAM -> "HTML5 <$tagName> (HLS)"
                    SiteAMediaKind.DASH_STREAM -> "HTML5 <$tagName> (DASH)"
                    else -> "HTML5 <$tagName>"
                }
                registerUrl(
                    rawUrl = rawSrc,
                    explicitKind = kindHint,
                    explicitMime = typeAttr,
                    resolutionHint = resHint,
                    sourceDetail = detail,
                    markUnverifiedIfExtensionless = (tagName == "video" || tagName == "source" || tagName == "audio")
                )
            }
        }

        // Detect MSE / MediaSource markers in inline JS
        if (html.contains("MediaSource", ignoreCase = true) ||
            html.contains("URL.createObjectURL", ignoreCase = true) ||
            html.contains("src=\"blob:", ignoreCase = true) ||
            html.contains("src='blob:", ignoreCase = true)
        ) {
            sawBlobOrMse = true
        }
        if (HTML_IFRAME_REGEX.containsMatchIn(html)) {
            sawIframePlayer = true
        }

        // 3. JSON-LD / inline script URLs (.m3u8, .mpd, .mp4, .webm, .mov, .mkv, .mp3, .pdf, or query hints)
        val unescapedHtml = httpHelper.cleanExtractedUrl(html)
        INLINE_MEDIA_URL_REGEX.findAll(unescapedHtml).forEach { m ->
            registerUrl(m.groupValues.getOrNull(1), sourceDetail = "Embedded Script")
        }
        INLINE_QUERY_MEDIA_REGEX.findAll(unescapedHtml).forEach { m ->
            registerUrl(m.groupValues.getOrNull(1), sourceDetail = "Embedded Stream Query")
        }

        // 4. <a href="...pdf/mp4/mp3/zip/doc...">
        HTML_ANCHOR_HREF_REGEX.findAll(html).forEach { m ->
            registerUrl(m.groupValues.getOrNull(1), sourceDetail = "Page Link")
        }

        // 5. <img> tags & og:image (registered after videos so videos appear first)
        HTML_IMG_REGEX.findAll(html).forEach { m ->
            registerUrl(m.groupValues.getOrNull(1), explicitKind = SiteAMediaKind.IMAGE, sourceDetail = "Page Image")
        }

        return CandidateExtraction(
            items = items,
            unverifiedUrls = unverifiedUrls,
            sawBlobOrMse = sawBlobOrMse,
            sawIframePlayer = sawIframePlayer
        )
    }

    private fun extractHtmlAttribute(attrs: String, name: String): String? {
        val pattern = Regex("""(?:^|\s)${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""", RegexOption.IGNORE_CASE)
        val match = pattern.find(attrs) ?: return null
        return (match.groupValues[1].ifEmpty { match.groupValues[2].ifEmpty { match.groupValues[3] } })
            .trim()
            .takeIf { it.isNotBlank() }
    }

    private fun parseHlsResultToMedia(
        parsed: HlsDashManifestParser.HlsParseResult,
        manifestUrl: String,
        title: String,
        headers: Map<String, String>
    ): List<SiteADetectedMedia> {
        if (parsed.isDrmProtected) {
            return listOf(
                SiteADetectedMedia(
                    id = manifestUrl,
                    url = manifestUrl,
                    title = title,
                    kind = SiteAMediaKind.HLS_STREAM,
                    mimeType = "application/vnd.apple.mpegurl",
                    resolutionLabel = "DRM Protected",
                    isDrmProtected = true,
                    drmMessage = parsed.drmReason,
                    headers = headers,
                    sourceDetail = "HLS DRM-Protected"
                )
            )
        }
        val hasAudioTrack = parsed.audioTracks.isNotEmpty()
        val detail = buildString {
            append("HLS Adaptive")
            if (parsed.variants.isNotEmpty()) append(" • ${parsed.variants.size} qualities")
            else if (parsed.segmentUrls.isNotEmpty()) append(" • ${parsed.segmentUrls.size} segments")
            if (hasAudioTrack) append(" • Separate Audio+Video")
        }
        val items = mutableListOf<SiteADetectedMedia>()
        items.add(
            SiteADetectedMedia(
                id = manifestUrl,
                url = manifestUrl,
                title = "$title (Best Auto HLS -> MP4)",
                kind = SiteAMediaKind.HLS_STREAM,
                mimeType = "video/mp4",
                resolutionLabel = parsed.variants.firstOrNull()?.resolutionLabel ?: "HLS",
                headers = headers,
                sourceDetail = detail,
                hasSeparateAudioTrack = hasAudioTrack
            )
        )
        parsed.variants.forEach { variant ->
            val dimLabel = if (variant.width > 0 && variant.height > 0) {
                "${variant.resolutionLabel} (${variant.width}x${variant.height})"
            } else {
                variant.resolutionLabel
            }
            items.add(
                SiteADetectedMedia(
                    id = variant.url,
                    url = variant.url,
                    title = "$title (${variant.resolutionLabel})",
                    kind = SiteAMediaKind.HLS_STREAM,
                    mimeType = "video/mp4",
                    resolutionLabel = dimLabel,
                    headers = headers,
                    sourceDetail = detail,
                    hasSeparateAudioTrack = hasAudioTrack || !variant.audioGroupId.isNullOrBlank()
                )
            )
        }
        return items.distinctBy { it.url }
    }

    private fun parseDashResultToMedia(
        parsed: HlsDashManifestParser.DashParseResult,
        manifestUrl: String,
        title: String,
        headers: Map<String, String>
    ): List<SiteADetectedMedia> {
        if (parsed.isDrmProtected) {
            return listOf(
                SiteADetectedMedia(
                    id = manifestUrl,
                    url = manifestUrl,
                    title = title,
                    kind = SiteAMediaKind.DASH_STREAM,
                    mimeType = "application/dash+xml",
                    resolutionLabel = "DRM Protected",
                    isDrmProtected = true,
                    drmMessage = parsed.drmReason,
                    headers = headers,
                    sourceDetail = "DASH DRM-Protected"
                )
            )
        }
        val bestVideo = parsed.videoRepresentations.firstOrNull()
        val bestRes = if (bestVideo != null && bestVideo.width > 0 && bestVideo.height > 0) {
            "${bestVideo.resolutionLabel} (${bestVideo.width}x${bestVideo.height})"
        } else {
            bestVideo?.resolutionLabel ?: "DASH"
        }
        val hasSeparateAudio = parsed.audioRepresentations.isNotEmpty() && parsed.videoRepresentations.isNotEmpty()
        val detail = if (hasSeparateAudio) {
            "MPEG-DASH • Separate Video + Audio (auto-muxed)"
        } else {
            "MPEG-DASH Adaptive (${parsed.videoRepresentations.size} video tracks)"
        }
        return listOf(
            SiteADetectedMedia(
                id = manifestUrl,
                url = manifestUrl,
                title = "$title (DASH ${bestVideo?.resolutionLabel ?: "Auto"} -> MP4)",
                kind = SiteAMediaKind.DASH_STREAM,
                mimeType = "video/mp4",
                resolutionLabel = bestRes,
                headers = headers,
                sourceDetail = detail,
                hasSeparateAudioTrack = hasSeparateAudio
            )
        )
    }

    internal fun classifyUrlKind(url: String): SiteAMediaKind? {
        val lower = url.lowercase().substringBefore("?").substringBefore("#")
        when {
            lower.endsWith(".m3u8") -> return SiteAMediaKind.HLS_STREAM
            lower.endsWith(".mpd") -> return SiteAMediaKind.DASH_STREAM
            lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mov") ||
                lower.endsWith(".mkv") || lower.endsWith(".m4v") || lower.endsWith(".3gp") -> return SiteAMediaKind.VIDEO
            lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".aac") ||
                lower.endsWith(".ogg") || lower.endsWith(".opus") || lower.endsWith(".wav") ||
                lower.endsWith(".flac") -> return SiteAMediaKind.AUDIO
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".bmp") -> return SiteAMediaKind.IMAGE
            lower.endsWith(".pdf") || lower.endsWith(".zip") || lower.endsWith(".doc") ||
                lower.endsWith(".docx") || lower.endsWith(".txt") || lower.endsWith(".csv") -> return SiteAMediaKind.DOCUMENT
        }

        // Check query parameters (e.g., ?mime=video/mp4 or ?format=m3u8)
        val query = url.substringAfter("?", "").substringBefore("#")
        if (query.isNotBlank()) {
            QUERY_HINT_REGEX.findAll(query).forEach { match ->
                val token = runCatching { URLDecoder.decode(match.groupValues[1], "UTF-8").lowercase() }.getOrDefault("")
                when {
                    token.contains("mpegurl") || token == "m3u8" || token == "hls" -> return SiteAMediaKind.HLS_STREAM
                    token.contains("dash+xml") || token == "mpd" || token == "dash" -> return SiteAMediaKind.DASH_STREAM
                    token.startsWith("video/") || token in setOf("mp4", "webm", "mov", "mkv", "m4v") -> return SiteAMediaKind.VIDEO
                    token.startsWith("audio/") || token in setOf("mp3", "m4a", "aac", "ogg", "wav", "flac") -> return SiteAMediaKind.AUDIO
                }
            }
        }
        return null
    }

    private fun extractResolutionHint(url: String): String? {
        val m = Regex("""(?:^|[^0-9])(2160p|1440p|1080p|720p|480p|360p)(?:[^0-9a-z]|$)""", RegexOption.IGNORE_CASE)
            .find(url)
        return m?.groupValues?.getOrNull(1)?.lowercase()
    }

    private fun kindForMime(mime: String): SiteAMediaKind {
        val lower = mime.lowercase()
        return when {
            lower.contains("mpegurl") -> SiteAMediaKind.HLS_STREAM
            lower.contains("dash+xml") -> SiteAMediaKind.DASH_STREAM
            lower.startsWith("video/") -> SiteAMediaKind.VIDEO
            lower.startsWith("audio/") -> SiteAMediaKind.AUDIO
            lower.startsWith("image/") -> SiteAMediaKind.IMAGE
            else -> SiteAMediaKind.DOCUMENT
        }
    }

    private fun classifyHttpStatus(code: Int): DownloadFailureReason {
        return when (code) {
            401, 403 -> DownloadFailureReason.PRIVATE_OR_RESTRICTED
            404, 410 -> DownloadFailureReason.MEDIA_UNAVAILABLE
            429 -> DownloadFailureReason.RATE_LIMITED
            in 500..599 -> DownloadFailureReason.PROVIDER_UNAVAILABLE
            else -> DownloadFailureReason.NETWORK_FAILURE
        }
    }

    private fun extractHtmlTitle(html: String): String? {
        val match = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)
        return match?.groupValues?.getOrNull(1)?.replace(Regex("\\s+"), " ")?.trim()?.take(60)
            ?.takeIf { it.isNotBlank() }
    }

    private fun deriveFileTitleFromUrl(url: String, fallback: String): String {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val lastSeg = path.substringAfterLast("/").substringBefore("?").trim()
        return if (lastSeg.isNotBlank() && lastSeg.contains(".")) {
            lastSeg.take(64)
        } else {
            fallback
        }
    }

    companion object {
        private val META_STREAM_PATTERNS = listOf(
            Regex("""<meta[^>]+property=["']og:video(?::secure_url|:url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video(?::secure_url|:url)?["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+name=["']twitter:player:stream["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        )
        private val HTML_MEDIA_TAG_BLOCK_REGEX = Regex(
            """<(/?(?:video|audio|source))\b([^>]*)>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val HTML_IFRAME_REGEX = Regex(
            """<iframe\b[^>]+src=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val HTML_ANCHOR_HREF_REGEX = Regex(
            """<a[^>]+href=["']([^"']+\.(?:mp4|webm|mov|mkv|m4v|mp3|m4a|wav|flac|ogg|aac|pdf|zip|docx?|csv|txt|m3u8|mpd)(?:\?[^"']*)?)["']""",
            RegexOption.IGNORE_CASE
        )
        private val HTML_IMG_REGEX = Regex(
            """<img[^>]+src=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val INLINE_MEDIA_URL_REGEX = Regex(
            """["'](https?://[^"'\s<>]+\.(?:m3u8|mpd|mp4|webm|mov|mkv|m4v|mp3|m4a|aac|ogg|wav|flac|pdf)(?:\?[^"'\s<>]*)?)["']""",
            RegexOption.IGNORE_CASE
        )
        private val INLINE_QUERY_MEDIA_REGEX = Regex(
            """["'](https?://[^"'\s<>]+\?[^"'\s<>]*(?:mime|type|format)=(?:video|audio|m3u8|mpd|hls|dash)[^"'\s<>]*)["']""",
            RegexOption.IGNORE_CASE
        )
        private val QUERY_HINT_REGEX = Regex(
            """(?:^|&)(?:mime|type|content_type|ct|format|fmt|ext)=([^&]+)""",
            RegexOption.IGNORE_CASE
        )
    }
}
