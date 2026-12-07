package com.example.downloader.youtube.longvideo

import com.example.downloader.MediaDimensionProbe
import com.example.downloader.MediaFormatOption
import com.example.downloader.VideoFormatSnapshot
import com.example.model.VideoResolution

internal object YouTubeLongVideoFormatSelector {

    private val IMAGE_EXTENSIONS = setOf("mhtml", "jpg", "jpeg", "png", "webp")

    fun buildUiFormatOptions(formats: List<YouTubeLongVideoFormat>): List<MediaFormatOption> {
        val validVideos = validVideoStreams(formats)
        val bestAudio = selectBestAudioStream(formats)
        val maxDetectedShortSide = validVideos.maxOfOrNull { it.effectiveShortSide } ?: 1080

        return VideoResolution.values().mapNotNull { res ->
            val threshold = maxAllowedShortSideFor(res)
            val eligible = when {
                validVideos.isEmpty() -> res.ordinal <= VideoResolution.RES_1080P.ordinal
                res == VideoResolution.RES_360P -> true
                res == VideoResolution.RES_4K -> maxDetectedShortSide >= 1400
                else -> threshold <= maxDetectedShortSide
            }
            if (!eligible) return@mapNotNull null

            val matchingVideo = validVideos
                .filter { it.effectiveShortSide in 1..threshold }
                .maxWithOrNull(videoRankComparator())

            val hasInlineAudio = matchingVideo?.hasAudio == true
            val needsMux = matchingVideo != null && !hasInlineAudio && bestAudio != null
            val pairedAudio = if (needsMux) bestAudio else null
            val totalSize = if ((matchingVideo?.fileSizeBytes ?: 0L) > 0L) {
                (matchingVideo?.fileSizeBytes ?: 0L) + (pairedAudio?.fileSizeBytes ?: 0L)
            } else {
                0L
            }
            val dimLabel = matchingVideo?.let {
                MediaDimensionProbe.formatDimensionLabel(it.width, it.height)
            }.orEmpty()

            MediaFormatOption(
                formatId = matchingVideo?.formatId ?: if (threshold == Int.MAX_VALUE) "best" else "best[height<=$threshold]",
                label = res.label,
                resolution = res,
                ext = if (needsMux) "mp4" else (matchingVideo?.ext ?: "mp4"),
                mimeType = if (needsMux) "video/mp4" else guessMimeForExt(matchingVideo?.ext),
                fileSizeBytes = totalSize,
                isAudioOnly = false,
                width = matchingVideo?.width ?: 0,
                height = matchingVideo?.height ?: 0,
                vcodec = matchingVideo?.vcodec,
                acodec = if (hasInlineAudio) matchingVideo?.acodec else pairedAudio?.acodec,
                requiresMerge = needsMux,
                audioFormatId = pairedAudio?.formatId,
                exactDimensionLabel = dimLabel
            )
        }
    }

    fun selectStreamPlan(
        formats: List<YouTubeLongVideoFormat>,
        requestedResolution: VideoResolution
    ): YouTubeLongVideoStreamPlan? {
        val validVideos = validVideoStreams(formats)
        if (validVideos.isEmpty()) return null

        val maxAllowedShortSide = maxAllowedShortSideFor(requestedResolution)
        val withinCap = validVideos.filter { it.effectiveShortSide <= maxAllowedShortSide }
        val candidatePool = withinCap.ifEmpty {
            listOfNotNull(validVideos.minByOrNull { it.effectiveShortSide })
        }

        val bestVideo = candidatePool.maxWithOrNull(videoRankComparator()) ?: return null
        val maxSourceShortSide = validVideos.maxOfOrNull { it.effectiveShortSide } ?: bestVideo.effectiveShortSide

        if (bestVideo.hasAudio) {
            // Check whether a higher-quality adaptive stream exists at the exact same resolution;
            // candidatePool comparator already placed adaptive 720p+ ahead if higher resolution,
            // and inline audio progressive ahead when same resolution & same protocol.
            return YouTubeLongVideoStreamPlan(
                videoFormat = bestVideo,
                audioFormat = null,
                requiresMux = false,
                targetResolution = requestedResolution,
                maxSourceShortSide = maxSourceShortSide
            )
        }

        val pairedAudio = selectBestAudioStream(formats)
        return YouTubeLongVideoStreamPlan(
            videoFormat = bestVideo,
            audioFormat = pairedAudio,
            requiresMux = pairedAudio != null,
            targetResolution = requestedResolution,
            maxSourceShortSide = maxSourceShortSide
        )
    }

    fun selectFromSnapshots(
        snapshots: List<VideoFormatSnapshot>,
        requestedResolution: VideoResolution
    ): Pair<VideoFormatSnapshot?, VideoFormatSnapshot?> {
        val converted = snapshots.mapNotNull { fmt ->
            val id = fmt.formatId?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            YouTubeLongVideoFormat(
                formatId = id,
                ext = fmt.ext?.lowercase()?.trim().orEmpty().ifBlank { "mp4" },
                width = fmt.width,
                height = fmt.height,
                fileSizeBytes = fmt.fileSize.coerceAtLeast(0L),
                tbr = fmt.tbr.coerceAtLeast(0),
                vcodec = fmt.vcodec,
                acodec = fmt.acodec,
                streamUrl = fmt.url,
                manifestUrl = fmt.manifestUrl,
                protocol = StreamTransportProtocol.classify(fmt.protocol, fmt.url, fmt.manifestUrl, fmt.ext),
                rawProtocolLabel = fmt.protocol,
                httpHeaders = fmt.httpHeaders
            )
        }
        val plan = selectStreamPlan(converted, requestedResolution) ?: return null to null
        val vidSnap = snapshots.firstOrNull { it.formatId == plan.videoFormat.formatId }
        val audSnap = plan.audioFormat?.let { aud -> snapshots.firstOrNull { it.formatId == aud.formatId } }
        return vidSnap to audSnap
    }

    fun maxAllowedShortSideFor(resolution: VideoResolution): Int = when (resolution) {
        VideoResolution.RES_360P -> 360
        VideoResolution.RES_480P -> 480
        VideoResolution.RES_720P -> 720
        VideoResolution.RES_1080P -> 1080
        VideoResolution.RES_4K -> Int.MAX_VALUE
    }

    fun desiredTargetShortSideFor(resolution: VideoResolution): Int = when (resolution) {
        VideoResolution.RES_360P -> 360
        VideoResolution.RES_480P -> 480
        VideoResolution.RES_720P -> 720
        VideoResolution.RES_1080P -> 1080
        VideoResolution.RES_4K -> 2160
    }

    fun minExpectedShortSideFor(resolution: VideoResolution): Int = when (resolution) {
        VideoResolution.RES_360P -> 320
        VideoResolution.RES_480P -> 440
        VideoResolution.RES_720P -> 680
        VideoResolution.RES_1080P -> 1000
        VideoResolution.RES_4K -> 2000
    }

    private fun validVideoStreams(formats: List<YouTubeLongVideoFormat>): List<YouTubeLongVideoFormat> {
        return formats.filter { fmt ->
            fmt.ext !in IMAGE_EXTENSIONS && fmt.hasVideo
        }
    }

    private fun selectBestAudioStream(formats: List<YouTubeLongVideoFormat>): YouTubeLongVideoFormat? {
        val audioOnly = formats.filter { it.isAudioOnly }
        val pool = audioOnly.ifEmpty { formats.filter { it.hasAudio } }
        val comparator = compareBy<YouTubeLongVideoFormat>(
            { it.protocol.rank },
            {
                if (it.ext.equals("m4a", ignoreCase = true) || (it.acodec?.contains("mp4a", ignoreCase = true) == true)) 1 else 0
            },
            { if (it.fileSizeBytes > 0L) 1 else 0 },
            { it.fileSizeBytes },
            { it.tbr }
        )
        return pool.maxWithOrNull(comparator)
    }

    private fun videoRankComparator(): Comparator<YouTubeLongVideoFormat> = compareBy<YouTubeLongVideoFormat>(
        { it.effectiveShortSide },
        { it.protocol.rank },
        { maxOf(it.width, it.height) },
        {
            val vc = it.vcodec?.lowercase().orEmpty()
            when {
                vc.startsWith("avc") || vc.contains("h264") -> 4
                vc.startsWith("vp9") -> 3
                it.ext.equals("mp4", ignoreCase = true) -> 2
                vc.startsWith("av01") || vc.contains("av1") -> 1
                else -> 0
            }
        },
        { if (it.hasAudio) 1 else 0 },
        { it.fileSizeBytes },
        { it.tbr }
    )

    private fun guessMimeForExt(ext: String?): String = when (ext?.lowercase()?.trim('.')) {
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "m4a", "aac" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        else -> "video/mp4"
    }
}
