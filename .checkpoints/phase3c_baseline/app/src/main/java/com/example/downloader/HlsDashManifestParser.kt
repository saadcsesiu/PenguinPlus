package com.example.downloader

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure parser for HLS (.m3u8) master/media playlists and MPEG-DASH (.mpd) manifests.
 * Detects variant resolutions, audio tracks, encryption/DRM schemes, and resolves relative URLs.
 */
object HlsDashManifestParser {

    data class HlsAudioTrack(
        val groupId: String,
        val name: String,
        val language: String?,
        val uri: String?
    )

    data class HlsVariant(
        val url: String,
        val bandwidth: Long,
        val width: Int,
        val height: Int,
        val codecs: String?,
        val audioGroupId: String?
    ) {
        val resolutionLabel: String
            get() = if (height > 0) "${height}p" else if (bandwidth > 0) "${bandwidth / 1000} kbps" else "HLS"
    }

    data class HlsParseResult(
        val isMasterPlaylist: Boolean,
        val variants: List<HlsVariant>,
        val audioTracks: List<HlsAudioTrack>,
        val segmentUrls: List<String>,
        val initSegmentUrl: String?,
        val totalDurationSeconds: Double,
        val isDrmProtected: Boolean,
        val drmReason: String?
    )

    data class DashRepresentation(
        val id: String,
        val contentType: String, // "video" or "audio"
        val mimeType: String,
        val codecs: String?,
        val bandwidth: Long,
        val width: Int,
        val height: Int,
        val baseUrl: String?,
        val hasSegmentTemplate: Boolean
    ) {
        val resolutionLabel: String
            get() = if (height > 0) "${height}p" else if (bandwidth > 0) "${bandwidth / 1000} kbps" else contentType.uppercase()
    }

    data class DashParseResult(
        val videoRepresentations: List<DashRepresentation>,
        val audioRepresentations: List<DashRepresentation>,
        val isDrmProtected: Boolean,
        val drmReason: String?
    )

    fun parseHls(manifestText: String, baseUrl: String): HlsParseResult {
        val lines = manifestText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        var isDrm = false
        var drmReason: String? = null
        val audioTracks = mutableListOf<HlsAudioTrack>()
        val variants = mutableListOf<HlsVariant>()
        val segmentUrls = mutableListOf<String>()
        var initSegmentUrl: String? = null
        var totalDuration = 0.0
        var isMaster = false

        var pendingStreamInf: Map<String, String>? = null
        var pendingSegmentDuration: Double? = null

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                    line.startsWith("#EXT-X-SESSION-KEY", ignoreCase = true) -> {
                    val attrs = parseM3u8Attributes(line.substringAfter(":", ""))
                    val method = attrs["METHOD"]?.uppercase().orEmpty()
                    val keyFormat = attrs["KEYFORMAT"]?.lowercase().orEmpty()
                    val drmDetected = method.startsWith("SAMPLE-AES") ||
                        keyFormat.contains("streamingkeydelivery") ||
                        keyFormat.contains("widevine") ||
                        keyFormat.contains("playready") ||
                        keyFormat.contains("fairplay") ||
                        keyFormat.contains("edef8ba9") ||
                        keyFormat.contains("9a04f079")
                    if (drmDetected) {
                        isDrm = true
                        drmReason = when {
                            keyFormat.contains("streamingkeydelivery") || keyFormat.contains("fairplay") ->
                                "This HLS stream is FairPlay DRM-protected and cannot be downloaded."
                            keyFormat.contains("widevine") || keyFormat.contains("edef8ba9") ->
                                "This HLS stream is Widevine DRM-protected and cannot be downloaded."
                            keyFormat.contains("playready") || keyFormat.contains("9a04f079") ->
                                "This HLS stream is PlayReady DRM-protected and cannot be downloaded."
                            else ->
                                "This HLS stream uses $method encryption/DRM and cannot be downloaded."
                        }
                    }
                }

                line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) -> {
                    isMaster = true
                    val attrs = parseM3u8Attributes(line.substringAfter(":", ""))
                    if (attrs["TYPE"]?.equals("AUDIO", ignoreCase = true) == true) {
                        val rawUri = attrs["URI"]
                        audioTracks.add(
                            HlsAudioTrack(
                                groupId = attrs["GROUP-ID"].orEmpty(),
                                name = attrs["NAME"].orEmpty().ifBlank { "Audio" },
                                language = attrs["LANGUAGE"],
                                uri = rawUri?.let { resolveRelativeUrl(baseUrl, it) }
                            )
                        )
                    }
                }

                line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) -> {
                    isMaster = true
                    pendingStreamInf = parseM3u8Attributes(line.substringAfter(":", ""))
                }

                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val attrs = parseM3u8Attributes(line.substringAfter(":", ""))
                    attrs["URI"]?.let { initSegmentUrl = resolveRelativeUrl(baseUrl, it) }
                }

                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val dur = line.substringAfter(":", "").substringBefore(",").trim().toDoubleOrNull()
                    if (dur != null && dur > 0.0) {
                        pendingSegmentDuration = dur
                    }
                }

                line.startsWith("#") -> Unit

                else -> {
                    val resolved = resolveRelativeUrl(baseUrl, line)
                    if (pendingStreamInf != null) {
                        val resParts = pendingStreamInf["RESOLUTION"]?.lowercase()?.split("x")
                        val w = resParts?.getOrNull(0)?.toIntOrNull() ?: 0
                        val h = resParts?.getOrNull(1)?.toIntOrNull() ?: 0
                        val bw = pendingStreamInf["BANDWIDTH"]?.toLongOrNull()
                            ?: pendingStreamInf["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                            ?: 0L
                        variants.add(
                            HlsVariant(
                                url = resolved,
                                bandwidth = bw,
                                width = w,
                                height = h,
                                codecs = pendingStreamInf["CODECS"],
                                audioGroupId = pendingStreamInf["AUDIO"]
                            )
                        )
                        pendingStreamInf = null
                    } else {
                        segmentUrls.add(resolved)
                        if (pendingSegmentDuration != null) {
                            totalDuration += pendingSegmentDuration
                            pendingSegmentDuration = null
                        }
                    }
                }
            }
        }

        val sortedVariants = variants.sortedWith(
            compareByDescending<HlsVariant> { it.height }.thenByDescending { it.bandwidth }
        )

        return HlsParseResult(
            isMasterPlaylist = isMaster || sortedVariants.isNotEmpty(),
            variants = sortedVariants,
            audioTracks = audioTracks,
            segmentUrls = segmentUrls,
            initSegmentUrl = initSegmentUrl,
            totalDurationSeconds = totalDuration,
            isDrmProtected = isDrm,
            drmReason = drmReason
        )
    }

    fun parseDash(mpdXml: String, baseUrl: String): DashParseResult {
        val videos = mutableListOf<DashRepresentation>()
        val audios = mutableListOf<DashRepresentation>()
        var isDrm = false
        var drmReason: String? = null

        val lower = mpdXml.lowercase()
        if (lower.contains("urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")) {
            isDrm = true
            drmReason = "This MPEG-DASH stream is Widevine DRM-protected and cannot be downloaded."
        } else if (lower.contains("urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95")) {
            isDrm = true
            drmReason = "This MPEG-DASH stream is PlayReady DRM-protected and cannot be downloaded."
        } else if (lower.contains("<contentprotection") || lower.contains("cenc:default_kid")) {
            isDrm = true
            drmReason = "This MPEG-DASH stream contains DRM ContentProtection and cannot be downloaded."
        }

        runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(mpdXml)))
            val mpdBase = firstDirectChildText(doc.documentElement, "BaseURL")?.let {
                resolveRelativeUrl(baseUrl, it)
            } ?: baseUrl

            val adaptationSets = doc.getElementsByTagName("AdaptationSet")
            for (i in 0 until adaptationSets.length) {
                val adSet = adaptationSets.item(i) as? Element ?: continue
                val cpList = adSet.getElementsByTagName("ContentProtection")
                if (cpList.length > 0 && !isDrm) {
                    isDrm = true
                    drmReason = "This MPEG-DASH stream declares DRM ContentProtection and cannot be downloaded."
                }

                val adMime = adSet.getAttribute("mimeType").trim().lowercase()
                val adContentType = adSet.getAttribute("contentType").trim().lowercase()
                val adCodecs = adSet.getAttribute("codecs").trim().takeIf { it.isNotBlank() }
                val adBase = firstDirectChildText(adSet, "BaseURL")?.let {
                    resolveRelativeUrl(mpdBase, it)
                } ?: mpdBase
                val adHasTemplate = adSet.getElementsByTagName("SegmentTemplate").length > 0

                val reps = adSet.getElementsByTagName("Representation")
                for (j in 0 until reps.length) {
                    val rep = reps.item(j) as? Element ?: continue
                    val repMime = rep.getAttribute("mimeType").trim().lowercase().ifBlank { adMime }
                    val repContentType = when {
                        repMime.startsWith("video/") || adContentType == "video" -> "video"
                        repMime.startsWith("audio/") || adContentType == "audio" -> "audio"
                        else -> continue
                    }
                    val repId = rep.getAttribute("id").trim().ifBlank { "rep_${i}_$j" }
                    val bw = rep.getAttribute("bandwidth").trim().toLongOrNull() ?: 0L
                    val w = rep.getAttribute("width").trim().toIntOrNull()
                        ?: adSet.getAttribute("width").trim().toIntOrNull() ?: 0
                    val h = rep.getAttribute("height").trim().toIntOrNull()
                        ?: adSet.getAttribute("height").trim().toIntOrNull() ?: 0
                    val codecs = rep.getAttribute("codecs").trim().takeIf { it.isNotBlank() } ?: adCodecs
                    val repBase = firstDirectChildText(rep, "BaseURL")?.let {
                        resolveRelativeUrl(adBase, it)
                    } ?: if (adBase != baseUrl && adHasTemplate.not() && rep.getElementsByTagName("SegmentTemplate").length == 0) {
                        adBase
                    } else {
                        null
                    }
                    val hasTemplate = adHasTemplate ||
                        rep.getElementsByTagName("SegmentTemplate").length > 0 ||
                        rep.getElementsByTagName("SegmentList").length > 0

                    val model = DashRepresentation(
                        id = repId,
                        contentType = repContentType,
                        mimeType = repMime.ifBlank { if (repContentType == "video") "video/mp4" else "audio/mp4" },
                        codecs = codecs,
                        bandwidth = bw,
                        width = w,
                        height = h,
                        baseUrl = repBase,
                        hasSegmentTemplate = hasTemplate
                    )
                    if (repContentType == "video") videos.add(model) else audios.add(model)
                }
            }
        }

        return DashParseResult(
            videoRepresentations = videos.sortedWith(
                compareByDescending<DashRepresentation> { it.height }.thenByDescending { it.bandwidth }
            ),
            audioRepresentations = audios.sortedByDescending { it.bandwidth },
            isDrmProtected = isDrm,
            drmReason = drmReason
        )
    }

    private fun firstDirectChildText(parent: Element, tagName: String): String? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName.equals(tagName, ignoreCase = true)) {
                val text = node.textContent?.trim()
                if (!text.isNullOrBlank()) return text
            }
        }
        return null
    }

    internal fun parseM3u8Attributes(raw: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        var i = 0
        while (i < raw.length) {
            while (i < raw.length && (raw[i] == ',' || raw[i].isWhitespace())) i++
            if (i >= raw.length) break
            val eqIdx = raw.indexOf('=', i)
            if (eqIdx == -1) break
            val key = raw.substring(i, eqIdx).trim().uppercase()
            var valStart = eqIdx + 1
            if (valStart >= raw.length) break
            if (raw[valStart] == '"') {
                valStart++
                val closeQuote = raw.indexOf('"', valStart)
                val valEnd = if (closeQuote == -1) raw.length else closeQuote
                map[key] = raw.substring(valStart, valEnd)
                i = if (closeQuote == -1) raw.length else closeQuote + 1
            } else {
                val comma = raw.indexOf(',', valStart)
                val valEnd = if (comma == -1) raw.length else comma
                map[key] = raw.substring(valStart, valEnd).trim()
                i = valEnd + 1
            }
        }
        return map
    }

    internal fun resolveRelativeUrl(baseUrl: String, ref: String): String {
        val trimmed = ref.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        return runCatching {
            URI(baseUrl).resolve(trimmed).toString()
        }.getOrDefault(trimmed)
    }
}
