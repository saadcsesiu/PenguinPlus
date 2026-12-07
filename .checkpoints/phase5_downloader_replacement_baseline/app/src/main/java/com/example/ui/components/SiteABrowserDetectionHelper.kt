package com.example.ui.components

import com.example.downloader.SiteADetectedMedia
import com.example.downloader.SiteAMediaKind
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * Pure-Kotlin helper for Site A browser network request classification,
 * live DOM/JS media monitor payload parsing, resolution formatting,
 * and canonical deduplication/merging.
 */
object SiteABrowserDetectionHelper {

    data class InterceptedClassification(
        val kind: SiteAMediaKind,
        val mimeType: String,
        val sourceDetail: String,
        val needsRemoteProbe: Boolean = false
    )

    data class DomMonitorResult(
        val items: List<SiteADetectedMedia>,
        val diagnosticNotice: String? = null
    )

    private val SEGMENT_OR_JUNK_EXTS = setOf(
        ".ts", ".m4s", ".cmfv", ".cmfa", ".vtt", ".srt", ".ttml",
        ".js", ".mjs", ".css", ".svg", ".woff", ".woff2", ".ttf", ".eot", ".ico", ".map"
    )

    private val SEGMENT_PATH_HINT_REGEX = Regex(
        """/(?:seg(?:ment)?|chunk|frag(?:ment)?)[-_]?\d+|\b(?:seg|chunk|frag)[-_]?\d+\.(?:m4s|mp4|ts)\b""",
        RegexOption.IGNORE_CASE
    )

    private val QUERY_MIME_OR_FORMAT_REGEX = Regex(
        """(?:^|[?&])(?:mime|type|content_type|ct|format|fmt|ext)=([^&#]+)""",
        RegexOption.IGNORE_CASE
    )

    fun classifyInterceptedRequest(
        url: String,
        requestHeaders: Map<String, String> = emptyMap()
    ): InterceptedClassification? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }

        val lowerNoQuery = trimmed.lowercase().substringBefore("?").substringBefore("#")
        if (SEGMENT_OR_JUNK_EXTS.any { lowerNoQuery.endsWith(it) }) return null
        if (SEGMENT_PATH_HINT_REGEX.containsMatchIn(lowerNoQuery)) return null

        val lowerFull = trimmed.lowercase()
        if (lowerFull.contains("favicon") ||
            lowerFull.contains("/analytics") ||
            lowerFull.contains("/telemetry") ||
            lowerFull.contains("/metrics") ||
            lowerFull.contains("doubleclick.net") ||
            lowerFull.contains("googlesyndication")
        ) {
            return null
        }

        // 1. Path extension classification
        classifyByPathExtension(lowerNoQuery)?.let { return it }

        // 2. Query-string MIME / format hints (e.g., /play?mime=video/mp4 or /stream?format=m3u8)
        val query = trimmed.substringAfter("?", "").substringBefore("#")
        if (query.isNotBlank()) {
            val decodedHints = QUERY_MIME_OR_FORMAT_REGEX.findAll(query)
                .mapNotNull { m ->
                    runCatching { URLDecoder.decode(m.groupValues[1], "UTF-8").lowercase() }.getOrNull()
                }
                .toList()

            for (hint in decodedHints) {
                when {
                    hint.contains("mpegurl") || hint == "m3u8" || hint == "hls" ->
                        return InterceptedClassification(
                            kind = SiteAMediaKind.HLS_STREAM,
                            mimeType = "application/vnd.apple.mpegurl",
                            sourceDetail = "Browser Network (HLS query hint)"
                        )
                    hint.contains("dash+xml") || hint == "mpd" || hint == "dash" ->
                        return InterceptedClassification(
                            kind = SiteAMediaKind.DASH_STREAM,
                            mimeType = "application/dash+xml",
                            sourceDetail = "Browser Network (DASH query hint)"
                        )
                    hint.startsWith("video/") || hint in setOf("mp4", "webm", "mov", "mkv", "m4v", "3gp") -> {
                        val mime = if (hint.startsWith("video/")) hint else mimeForExtToken(hint)
                        return InterceptedClassification(
                            kind = SiteAMediaKind.VIDEO,
                            mimeType = mime,
                            sourceDetail = "Browser Network ($mime)",
                            needsRemoteProbe = true
                        )
                    }
                    hint.startsWith("audio/") || hint in setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac") -> {
                        val mime = if (hint.startsWith("audio/")) hint else mimeForExtToken(hint)
                        return InterceptedClassification(
                            kind = SiteAMediaKind.AUDIO,
                            mimeType = mime,
                            sourceDetail = "Browser Network ($mime)",
                            needsRemoteProbe = true
                        )
                    }
                }
            }
        }

        // 3. Request header cues: Accept: video/* or Range: bytes=... on non-image media requests
        val accept = requestHeaders.entries
            .firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value?.lowercase().orEmpty()
        val range = requestHeaders.entries
            .firstOrNull { it.key.equals("Range", ignoreCase = true) }
            ?.value?.lowercase().orEmpty()

        // Skip partial range requests for tiny known non-media paths or adaptive byte-range chunks
        val looksLikeChunkRange = query.contains("range=") || query.contains("bytestart=") || query.contains("sq=")
        if (!looksLikeChunkRange) {
            if (accept.contains("application/vnd.apple.mpegurl") || accept.contains("application/x-mpegurl")) {
                return InterceptedClassification(
                    kind = SiteAMediaKind.HLS_STREAM,
                    mimeType = "application/vnd.apple.mpegurl",
                    sourceDetail = "Browser Network (HLS Accept)"
                )
            }
            if (accept.contains("application/dash+xml")) {
                return InterceptedClassification(
                    kind = SiteAMediaKind.DASH_STREAM,
                    mimeType = "application/dash+xml",
                    sourceDetail = "Browser Network (DASH Accept)"
                )
            }
            if (accept.startsWith("video/")) {
                return InterceptedClassification(
                    kind = SiteAMediaKind.VIDEO,
                    mimeType = accept.substringBefore(",").substringBefore(";").trim().ifBlank { "video/mp4" },
                    sourceDetail = "Browser Network (Video request)",
                    needsRemoteProbe = true
                )
            }
            if (accept.startsWith("audio/")) {
                return InterceptedClassification(
                    kind = SiteAMediaKind.AUDIO,
                    mimeType = accept.substringBefore(",").substringBefore(";").trim().ifBlank { "audio/mpeg" },
                    sourceDetail = "Browser Network (Audio request)",
                    needsRemoteProbe = true
                )
            }
            // HTML5 <video> element fetches in Chromium often send Accept: */* with Range: bytes=0-
            if (range.startsWith("bytes=0-") &&
                !lowerNoQuery.endsWith(".jpg") &&
                !lowerNoQuery.endsWith(".jpeg") &&
                !lowerNoQuery.endsWith(".png") &&
                !lowerNoQuery.endsWith(".webp") &&
                !lowerNoQuery.endsWith(".gif") &&
                !lowerNoQuery.endsWith(".html") &&
                !lowerNoQuery.endsWith(".htm") &&
                !lowerNoQuery.endsWith(".php")
            ) {
                return InterceptedClassification(
                    kind = SiteAMediaKind.VIDEO,
                    mimeType = "video/mp4",
                    sourceDetail = "Browser Range Stream (unverified)",
                    needsRemoteProbe = true
                )
            }
        }

        return null
    }

    private fun classifyByPathExtension(lowerNoQuery: String): InterceptedClassification? {
        return when {
            lowerNoQuery.endsWith(".m3u8") -> InterceptedClassification(
                kind = SiteAMediaKind.HLS_STREAM,
                mimeType = "application/vnd.apple.mpegurl",
                sourceDetail = "HLS (.m3u8)"
            )
            lowerNoQuery.endsWith(".mpd") -> InterceptedClassification(
                kind = SiteAMediaKind.DASH_STREAM,
                mimeType = "application/dash+xml",
                sourceDetail = "MPEG-DASH (.mpd)"
            )
            lowerNoQuery.endsWith(".mp4") || lowerNoQuery.endsWith(".m4v") -> InterceptedClassification(
                kind = SiteAMediaKind.VIDEO,
                mimeType = "video/mp4",
                sourceDetail = "Direct MP4"
            )
            lowerNoQuery.endsWith(".webm") -> InterceptedClassification(
                kind = SiteAMediaKind.VIDEO,
                mimeType = "video/webm",
                sourceDetail = "Direct WEBM"
            )
            lowerNoQuery.endsWith(".mov") -> InterceptedClassification(
                kind = SiteAMediaKind.VIDEO,
                mimeType = "video/quicktime",
                sourceDetail = "Direct MOV"
            )
            lowerNoQuery.endsWith(".mkv") -> InterceptedClassification(
                kind = SiteAMediaKind.VIDEO,
                mimeType = "video/x-matroska",
                sourceDetail = "Direct MKV"
            )
            lowerNoQuery.endsWith(".3gp") -> InterceptedClassification(
                kind = SiteAMediaKind.VIDEO,
                mimeType = "video/3gpp",
                sourceDetail = "Direct 3GP"
            )
            lowerNoQuery.endsWith(".mp3") -> InterceptedClassification(
                kind = SiteAMediaKind.AUDIO,
                mimeType = "audio/mpeg",
                sourceDetail = "Direct MP3"
            )
            lowerNoQuery.endsWith(".m4a") -> InterceptedClassification(
                kind = SiteAMediaKind.AUDIO,
                mimeType = "audio/mp4",
                sourceDetail = "Direct M4A"
            )
            lowerNoQuery.endsWith(".aac") -> InterceptedClassification(
                kind = SiteAMediaKind.AUDIO,
                mimeType = "audio/aac",
                sourceDetail = "Direct AAC"
            )
            lowerNoQuery.endsWith(".ogg") || lowerNoQuery.endsWith(".opus") -> InterceptedClassification(
                kind = SiteAMediaKind.AUDIO,
                mimeType = "audio/ogg",
                sourceDetail = "Direct OGG"
            )
            lowerNoQuery.endsWith(".wav") -> InterceptedClassification(
                kind = SiteAMediaKind.AUDIO,
                mimeType = "audio/wav",
                sourceDetail = "Direct WAV"
            )
            lowerNoQuery.endsWith(".flac") -> InterceptedClassification(
                kind = SiteAMediaKind.AUDIO,
                mimeType = "audio/flac",
                sourceDetail = "Direct FLAC"
            )
            lowerNoQuery.endsWith(".pdf") -> InterceptedClassification(
                kind = SiteAMediaKind.DOCUMENT,
                mimeType = "application/pdf",
                sourceDetail = "Document (PDF)"
            )
            else -> null
        }
    }

    private fun mimeForExtToken(token: String): String {
        return when (token) {
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "3gp" -> "video/3gpp"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            else -> "video/mp4"
        }
    }

    fun parseDomMonitorPayload(
        rawJson: String?,
        pageUrl: String,
        cookieHeader: String? = null
    ): DomMonitorResult {
        if (rawJson.isNullOrBlank() || rawJson == "null") {
            return DomMonitorResult(emptyList(), null)
        }
        return runCatching {
            val trimmed = rawJson.trim()
            val normalizedJson = if (trimmed.startsWith("\"")) {
                org.json.JSONTokener(trimmed).nextValue()?.toString().orEmpty()
            } else {
                trimmed
            }
            if (normalizedJson.isBlank()) return DomMonitorResult(emptyList(), null)

            val headers = buildMap {
                if (pageUrl.startsWith("http://") || pageUrl.startsWith("https://")) {
                    put("Referer", pageUrl)
                }
                if (!cookieHeader.isNullOrBlank()) {
                    put("Cookie", cookieHeader)
                }
            }

            if (normalizedJson.startsWith("[")) {
                val arr = JSONArray(normalizedJson)
                val out = mutableListOf<SiteADetectedMedia>()
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim()
                    if (!u.startsWith("http://") && !u.startsWith("https://")) continue
                    val cls = classifyInterceptedRequest(u) ?: continue
                    out.add(
                        SiteADetectedMedia(
                            id = u,
                            url = u,
                            title = deriveTitleFromUrl(u, "Page Media"),
                            kind = cls.kind,
                            mimeType = cls.mimeType,
                            sourceDetail = cls.sourceDetail,
                            headers = headers
                        )
                    )
                }
                return DomMonitorResult(out.distinctBy { canonicalUrlKey(it.url) }, null)
            }

            val root = JSONObject(normalizedJson)
            val mediaArr = root.optJSONArray("media") ?: JSONArray()
            val hasBlobVideo = root.optBoolean("hasBlobVideo", false)
            val hasIframePlayer = root.optBoolean("hasIframePlayer", false)
            val out = mutableListOf<SiteADetectedMedia>()

            for (i in 0 until mediaArr.length()) {
                val obj = mediaArr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (url.startsWith("blob:", ignoreCase = true) ||
                    url.startsWith("data:", ignoreCase = true) ||
                    url.startsWith("javascript:", ignoreCase = true)
                ) {
                    continue
                }
                if (!url.startsWith("http://") && !url.startsWith("https://")) continue

                val rawMime = obj.optString("mime").trim().lowercase()
                val rawKind = obj.optString("kind").trim().lowercase()
                val sourceTag = obj.optString("source").trim()
                val width = obj.optInt("width", 0)
                val height = obj.optInt("height", 0)
                val customTitle = obj.optString("title").trim()

                val classified = classifyDomEntry(url, rawKind, rawMime, sourceTag) ?: continue
                val resLabel = formatResolutionLabel(width, height) ?: extractResolutionFromUrl(url)
                val title = customTitle.takeIf { it.isNotBlank() }
                    ?: deriveTitleFromUrl(
                        url,
                        when (classified.kind) {
                            SiteAMediaKind.HLS_STREAM -> "HLS Video Stream"
                            SiteAMediaKind.DASH_STREAM -> "DASH Video Stream"
                            SiteAMediaKind.VIDEO -> "Web Video"
                            SiteAMediaKind.AUDIO -> "Web Audio"
                            SiteAMediaKind.IMAGE -> "Page Image"
                            SiteAMediaKind.DOCUMENT -> "Page Document"
                        }
                    )

                out.add(
                    SiteADetectedMedia(
                        id = url,
                        url = url,
                        title = title,
                        kind = classified.kind,
                        mimeType = classified.mimeType,
                        resolutionLabel = resLabel,
                        sourceDetail = classified.sourceDetail,
                        headers = headers
                    )
                )
            }

            val deduped = mergeAndPrioritizeDetectedMedia(out, emptyList())
            val hasPlayableVideo = deduped.any {
                it.kind == SiteAMediaKind.VIDEO ||
                    it.kind == SiteAMediaKind.HLS_STREAM ||
                    it.kind == SiteAMediaKind.DASH_STREAM
            }

            val notice = when {
                !hasPlayableVideo && hasBlobVideo ->
                    "This page plays video through a temporary browser MediaSource (blob:) stream without exposing a direct MP4/WEBM or .m3u8/.mpd manifest URL. Tap Play inside the browser or scan again if the player loads a manifest dynamically."
                !hasPlayableVideo && hasIframePlayer ->
                    "Video appears to be inside a cross-origin embedded player frame whose media URLs cannot be read directly from the parent page."
                else -> null
            }

            DomMonitorResult(deduped, notice)
        }.getOrDefault(DomMonitorResult(emptyList(), null))
    }

    private fun classifyDomEntry(
        url: String,
        rawKind: String,
        rawMime: String,
        sourceTag: String
    ): InterceptedClassification? {
        val urlCls = classifyInterceptedRequest(url)
        val sourceLabel = when (sourceTag) {
            "xhr", "fetch" -> "Dynamic JS ($sourceTag)"
            "video_element" -> "HTML5 <video>"
            "source_element" -> "HTML5 <source>"
            "meta" -> "Page Metadata"
            else -> "Page DOM"
        }

        if (rawMime.contains("mpegurl") || rawKind == "hls" || urlCls?.kind == SiteAMediaKind.HLS_STREAM) {
            return InterceptedClassification(
                kind = SiteAMediaKind.HLS_STREAM,
                mimeType = "application/vnd.apple.mpegurl",
                sourceDetail = "HLS Stream • $sourceLabel"
            )
        }
        if (rawMime.contains("dash+xml") || rawKind == "dash" || urlCls?.kind == SiteAMediaKind.DASH_STREAM) {
            return InterceptedClassification(
                kind = SiteAMediaKind.DASH_STREAM,
                mimeType = "application/dash+xml",
                sourceDetail = "MPEG-DASH • $sourceLabel"
            )
        }
        if (rawKind == "video" || rawMime.startsWith("video/") || urlCls?.kind == SiteAMediaKind.VIDEO) {
            val mime = when {
                rawMime.startsWith("video/") -> rawMime
                urlCls != null -> urlCls.mimeType
                else -> "video/mp4"
            }
            return InterceptedClassification(
                kind = SiteAMediaKind.VIDEO,
                mimeType = mime,
                sourceDetail = "$sourceLabel (${mime.substringAfter("/").uppercase()})"
            )
        }
        if (rawKind == "audio" || rawMime.startsWith("audio/") || urlCls?.kind == SiteAMediaKind.AUDIO) {
            val mime = when {
                rawMime.startsWith("audio/") -> rawMime
                urlCls != null -> urlCls.mimeType
                else -> "audio/mpeg"
            }
            return InterceptedClassification(
                kind = SiteAMediaKind.AUDIO,
                mimeType = mime,
                sourceDetail = "$sourceLabel (${mime.substringAfter("/").uppercase()})"
            )
        }
        if (rawKind == "document" || urlCls?.kind == SiteAMediaKind.DOCUMENT) {
            return urlCls ?: InterceptedClassification(
                kind = SiteAMediaKind.DOCUMENT,
                mimeType = "application/pdf",
                sourceDetail = sourceLabel
            )
        }
        val lowerNoQuery = url.lowercase().substringBefore("?").substringBefore("#")
        if (rawKind == "image" || rawMime.startsWith("image/") ||
            lowerNoQuery.endsWith(".jpg") || lowerNoQuery.endsWith(".jpeg") ||
            lowerNoQuery.endsWith(".png") || lowerNoQuery.endsWith(".webp") ||
            lowerNoQuery.endsWith(".gif")
        ) {
            val imgMime = when {
                rawMime.startsWith("image/") -> rawMime
                lowerNoQuery.endsWith(".png") -> "image/png"
                lowerNoQuery.endsWith(".webp") -> "image/webp"
                lowerNoQuery.endsWith(".gif") -> "image/gif"
                else -> "image/jpeg"
            }
            return InterceptedClassification(
                kind = SiteAMediaKind.IMAGE,
                mimeType = imgMime,
                sourceDetail = sourceLabel
            )
        }
        return null
    }

    fun mergeAndPrioritizeDetectedMedia(
        incoming: List<SiteADetectedMedia>,
        existing: List<SiteADetectedMedia>,
        maxItems: Int = 25
    ): List<SiteADetectedMedia> {
        val byKey = linkedMapOf<String, SiteADetectedMedia>()

        fun upsert(item: SiteADetectedMedia) {
            val key = canonicalUrlKey(item.url)
            val prev = byKey[key]
            if (prev == null) {
                byKey[key] = item
            } else {
                byKey[key] = mergeItems(prev, item)
            }
        }

        incoming.forEach(::upsert)
        existing.forEach(::upsert)

        return byKey.values
            .sortedWith(compareBy<SiteADetectedMedia> { kindPriority(it.kind) })
            .take(maxItems)
    }

    private fun mergeItems(a: SiteADetectedMedia, b: SiteADetectedMedia): SiteADetectedMedia {
        val preferredTitle = when {
            !isGenericTitle(b.title) && isGenericTitle(a.title) -> b.title
            b.title.length > a.title.length && !isGenericTitle(b.title) -> b.title
            else -> a.title
        }
        val preferredResolution = b.resolutionLabel?.takeIf { it.isNotBlank() }
            ?: a.resolutionLabel?.takeIf { it.isNotBlank() }
        val preferredSize = maxOf(a.fileSizeBytes, b.fileSizeBytes)
        val preferredMime = when {
            a.mimeType == "video/mp4" && b.mimeType != "video/mp4" && b.mimeType.startsWith("video/") -> b.mimeType
            b.kind == SiteAMediaKind.HLS_STREAM || b.kind == SiteAMediaKind.DASH_STREAM -> b.mimeType
            a.mimeType.isBlank() -> b.mimeType
            else -> a.mimeType
        }
        val preferredKind = when {
            b.kind == SiteAMediaKind.HLS_STREAM || b.kind == SiteAMediaKind.DASH_STREAM -> b.kind
            a.kind == SiteAMediaKind.HLS_STREAM || a.kind == SiteAMediaKind.DASH_STREAM -> a.kind
            else -> a.kind
        }
        val preferredDetail = b.sourceDetail?.takeIf { it.length >= (a.sourceDetail?.length ?: 0) }
            ?: a.sourceDetail

        return a.copy(
            title = preferredTitle,
            kind = preferredKind,
            mimeType = preferredMime,
            resolutionLabel = preferredResolution,
            fileSizeBytes = preferredSize,
            supportsRangeResume = a.supportsRangeResume || b.supportsRangeResume,
            isDrmProtected = a.isDrmProtected || b.isDrmProtected,
            drmMessage = b.drmMessage ?: a.drmMessage,
            headers = a.headers + b.headers,
            sourceDetail = preferredDetail,
            hasSeparateAudioTrack = a.hasSeparateAudioTrack || b.hasSeparateAudioTrack
        )
    }

    private fun isGenericTitle(title: String): Boolean {
        val lower = title.trim().lowercase()
        return lower.isBlank() ||
            lower == "detected stream" ||
            lower == "page media" ||
            lower == "web video" ||
            lower == "direct media" ||
            lower == "play" ||
            lower == "stream" ||
            lower == "video"
    }

    private fun kindPriority(kind: SiteAMediaKind): Int {
        return when (kind) {
            SiteAMediaKind.HLS_STREAM -> 0
            SiteAMediaKind.DASH_STREAM -> 1
            SiteAMediaKind.VIDEO -> 2
            SiteAMediaKind.AUDIO -> 3
            SiteAMediaKind.DOCUMENT -> 4
            SiteAMediaKind.IMAGE -> 5
        }
    }

    internal fun canonicalUrlKey(url: String): String {
        val trimmed = url.trim().substringBefore("#")
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: "https"
            val host = uri.host?.lowercase().orEmpty()
            val port = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
            val path = uri.rawPath.orEmpty()
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            "$scheme://$host$port$path$query"
        }.getOrDefault(trimmed)
    }

    fun formatResolutionLabel(width: Int, height: Int): String? {
        if (width <= 0 && height <= 0) return null
        val shortEdge = when {
            width > 0 && height > 0 -> minOf(width, height)
            height > 0 -> height
            else -> width
        }
        val tier = when {
            shortEdge >= 2160 -> "4K"
            shortEdge >= 1440 -> "1440p"
            shortEdge >= 1080 -> "1080p"
            shortEdge >= 720 -> "720p"
            shortEdge >= 480 -> "480p"
            shortEdge >= 360 -> "360p"
            else -> "${shortEdge}p"
        }
        return if (width > 0 && height > 0) "$tier (${width}x$height)" else tier
    }

    fun extractResolutionFromUrl(url: String): String? {
        val m = Regex("""(?:^|[^0-9])(2160p|1440p|1080p|720p|480p|360p)(?:[^0-9a-z]|$)""", RegexOption.IGNORE_CASE)
            .find(url)
        return m?.groupValues?.getOrNull(1)?.lowercase()
    }

    fun deriveTitleFromUrl(url: String, fallback: String): String {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val lastSeg = path.substringAfterLast("/").substringBefore("?").trim()
        return if (lastSeg.isNotBlank() && lastSeg.contains(".") && lastSeg.length <= 64) {
            lastSeg
        } else {
            fallback
        }
    }

    const val DOM_SCAN_JS: String = """
(function() {
  try {
    var media = [];
    var seen = {};
    var hasBlobVideo = false;
    var hasIframePlayer = false;

    function addItem(url, kind, mime, width, height, title, source) {
      if (!url || typeof url !== 'string') return;
      var u = url.trim();
      if (!u) return;
      if (u.indexOf('blob:') === 0) {
        if (kind === 'video' || !kind) hasBlobVideo = true;
        return;
      }
      if (u.indexOf('http://') !== 0 && u.indexOf('https://') !== 0) return;
      if (seen[u]) {
        if (width > 0 && !seen[u].width) seen[u].width = width;
        if (height > 0 && !seen[u].height) seen[u].height = height;
        if (mime && !seen[u].mime) seen[u].mime = mime;
        return;
      }
      var item = {
        url: u,
        kind: kind || '',
        mime: mime || '',
        width: width || 0,
        height: height || 0,
        title: (title || '').slice(0, 64),
        source: source || 'dom'
      };
      seen[u] = item;
      media.push(item);
    }

    function scanDoc(doc) {
      if (!doc) return;
      var docTitle = (doc.title || '').trim();
      doc.querySelectorAll('video').forEach(function(v) {
        var vw = v.videoWidth || parseInt(v.getAttribute('width') || '0', 10) || 0;
        var vh = v.videoHeight || parseInt(v.getAttribute('height') || '0', 10) || 0;
        var vTitle = v.getAttribute('title') || v.getAttribute('aria-label') || docTitle;
        if (v.currentSrc) addItem(v.currentSrc, 'video', '', vw, vh, vTitle, 'video_element');
        if (v.src) addItem(v.src, 'video', v.getAttribute('type') || '', vw, vh, vTitle, 'video_element');
        ['data-src', 'data-video-src', 'data-mp4', 'data-webm', 'data-hls', 'data-dash', 'data-url'].forEach(function(attr) {
          var dv = v.getAttribute(attr);
          if (dv) {
            try { addItem(new URL(dv, doc.baseURI).href, 'video', '', vw, vh, vTitle, 'video_element'); } catch(e) {}
          }
        });
        v.querySelectorAll('source').forEach(function(s) {
          var st = s.getAttribute('type') || '';
          var sUrl = s.src || s.getAttribute('src') || s.getAttribute('data-src') || '';
          if (sUrl) {
            try { addItem(new URL(sUrl, doc.baseURI).href, 'video', st, vw, vh, vTitle, 'source_element'); } catch(e) {}
          }
        });
      });

      doc.querySelectorAll('audio').forEach(function(a) {
        var aTitle = a.getAttribute('title') || docTitle;
        if (a.currentSrc) addItem(a.currentSrc, 'audio', '', 0, 0, aTitle, 'audio_element');
        if (a.src) addItem(a.src, 'audio', a.getAttribute('type') || '', 0, 0, aTitle, 'audio_element');
        a.querySelectorAll('source').forEach(function(s) {
          var sUrl = s.src || s.getAttribute('src') || s.getAttribute('data-src') || '';
          if (sUrl) {
            try { addItem(new URL(sUrl, doc.baseURI).href, 'audio', s.getAttribute('type') || '', 0, 0, aTitle, 'source_element'); } catch(e) {}
          }
        });
      });

      doc.querySelectorAll('meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"], meta[name="twitter:player:stream"]').forEach(function(m) {
        var c = m.getAttribute('content');
        if (c) {
          try { addItem(new URL(c, doc.baseURI).href, 'video', '', 0, 0, docTitle, 'meta'); } catch(e) {}
        }
      });

      doc.querySelectorAll('a[href]').forEach(function(a) {
        if (/\.(mp4|webm|mov|mkv|m4v|mp3|m4a|aac|ogg|wav|flac|pdf|zip|m3u8|mpd)(\?|#|$)/i.test(a.href)) {
          addItem(a.href, '', '', 0, 0, (a.textContent || '').trim() || docTitle, 'anchor');
        }
      });

      doc.querySelectorAll('img[src]').forEach(function(img) {
        var iw = img.naturalWidth || img.width || 0;
        var ih = img.naturalHeight || img.height || 0;
        if (iw >= 120 || ih >= 120 || /\.(jpg|jpeg|png|webp)(\?|$)/i.test(img.src)) {
          if (iw === 0 || iw >= 64) {
            addItem(img.src, 'image', '', iw, ih, img.alt || docTitle, 'img');
          }
        }
      });

      doc.querySelectorAll('iframe').forEach(function(fr) {
        try {
          if (fr.contentDocument) {
            scanDoc(fr.contentDocument);
          } else if (fr.src) {
            hasIframePlayer = true;
          }
        } catch (e) {
          hasIframePlayer = true;
        }
      });
    }

    scanDoc(document);
    return JSON.stringify({
      media: media.slice(0, 30),
      hasBlobVideo: hasBlobVideo,
      hasIframePlayer: hasIframePlayer
    });
  } catch (e) {
    return JSON.stringify({ media: [], hasBlobVideo: false, hasIframePlayer: false });
  }
})();
"""

    val MEDIA_MONITOR_JS: String = """
(function() {
  try {
    if (window.__penguinMediaMonitorInstalled) {
      if (window.__penguinEmitScan) window.__penguinEmitScan();
      return;
    }
    window.__penguinMediaMonitorInstalled = true;

    var dynamicBuffer = [];
    var dynamicSeen = {};
    var emitTimer = null;

    function pushDynamic(url, kind, mime, source) {
      if (!url || typeof url !== 'string') return;
      var u = url.trim();
      if (!u || u.indexOf('blob:') === 0) return;
      if (u.indexOf('http://') !== 0 && u.indexOf('https://') !== 0) return;
      if (/\.(ts|m4s|cmfv|cmfa|vtt|srt|js|css|svg|woff2?)(\?|#|$)/i.test(u)) return;
      var lowMime = (mime || '').toLowerCase();
      var looksMedia = /\.(m3u8|mpd|mp4|webm|mov|mkv|m4v|mp3|m4a|aac|ogg|wav|flac)(\?|#|$)/i.test(u) ||
        lowMime.indexOf('mpegurl') !== -1 ||
        lowMime.indexOf('dash+xml') !== -1 ||
        lowMime.indexOf('video/') === 0 ||
        lowMime.indexOf('audio/') === 0 ||
        /[?&](mime|type|format)=(video|audio|m3u8|mpd|hls|dash)/i.test(u);
      if (!looksMedia) return;
      if (!dynamicSeen[u]) {
        dynamicSeen[u] = true;
        dynamicBuffer.push({
          url: u,
          kind: kind || '',
          mime: lowMime,
          width: 0,
          height: 0,
          title: (document.title || '').slice(0, 64),
          source: source || 'dynamic'
        });
        scheduleEmit();
      }
    }

    function emitNow() {
      emitTimer = null;
      if (!window.PenguinMediaBridge || !window.PenguinMediaBridge.onMediaDetected) return;
      var scanJson = $DOM_SCAN_JS;
      var parsed = JSON.parse(scanJson);
      var combined = (parsed.media || []).concat(dynamicBuffer);
      window.PenguinMediaBridge.onMediaDetected(JSON.stringify({
        media: combined.slice(0, 35),
        hasBlobVideo: !!parsed.hasBlobVideo,
        hasIframePlayer: !!parsed.hasIframePlayer
      }));
    }

    function scheduleEmit() {
      if (emitTimer) return;
      emitTimer = setTimeout(emitNow, 300);
    }

    window.__penguinEmitScan = emitNow;

    document.addEventListener('loadedmetadata', scheduleEmit, true);
    document.addEventListener('play', scheduleEmit, true);
    document.addEventListener('playing', scheduleEmit, true);
    document.addEventListener('canplay', scheduleEmit, true);

    if (typeof MutationObserver !== 'undefined' && document.documentElement) {
      var obs = new MutationObserver(function(mutations) {
        var relevant = false;
        for (var i = 0; i < mutations.length; i++) {
          var m = mutations[i];
          if (m.type === 'attributes') { relevant = true; break; }
          if (m.addedNodes && m.addedNodes.length > 0) {
            for (var j = 0; j < m.addedNodes.length; j++) {
              var n = m.addedNodes[j];
              if (n.nodeType === 1 && (n.tagName === 'VIDEO' || n.tagName === 'AUDIO' || n.tagName === 'SOURCE' || (n.querySelector && n.querySelector('video,audio,source')))) {
                relevant = true;
                break;
              }
            }
          }
          if (relevant) break;
        }
        if (relevant) scheduleEmit();
      });
      obs.observe(document.documentElement, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ['src', 'data-src']
      });
    }

    if (window.fetch) {
      var origFetch = window.fetch;
      window.fetch = function(input, init) {
        var reqUrl = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
        return origFetch.apply(this, arguments).then(function(resp) {
          try {
            var ct = resp && resp.headers ? (resp.headers.get('content-type') || '') : '';
            var finalU = (resp && resp.url) ? resp.url : reqUrl;
            if (finalU) {
              var resolvedU = new URL(finalU, document.baseURI).href;
              pushDynamic(resolvedU, '', ct, 'fetch');
            }
          } catch (e) {}
          return resp;
        });
      };
    }

    if (window.XMLHttpRequest) {
      var origOpen = XMLHttpRequest.prototype.open;
      XMLHttpRequest.prototype.open = function(method, url) {
        this.__penguinUrl = url;
        return origOpen.apply(this, arguments);
      };
      var origSend = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.send = function() {
        this.addEventListener('load', function() {
          try {
            var ct = this.getResponseHeader('content-type') || '';
            var finalU = this.responseURL || this.__penguinUrl || '';
            if (finalU) {
              var resolvedU = new URL(finalU, document.baseURI).href;
              pushDynamic(resolvedU, '', ct, 'xhr');
            }
          } catch (e) {}
        });
        return origSend.apply(this, arguments);
      };
    }

    emitNow();
  } catch (e) {}
})();
""".trimIndent()
}
