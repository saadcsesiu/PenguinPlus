package com.example.downloader

import android.content.Context
import com.example.converter.VideoToMp4Engine
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

interface ExtractorGateway {
    fun ensureInitialized(context: Context)

    fun getInfo(url: String, options: List<Pair<String, String?>> = emptyList()): VideoInfoSnapshot

    fun executeDownload(
        url: String,
        processId: String,
        options: List<Pair<String, String?>>,
        onProgress: (progressPercent: Float, etaSeconds: Long, line: String) -> Unit
    ): Int

    fun destroyProcess(processId: String): Boolean
}

/**
 * Real Android gateway backed by io.github.junkfood02.youtubedl-android (GPL-3.0)
 * and bundled FFmpeg binaries. Never downloads executable updates at runtime
 * to comply with Google Play System Integrity / DCL policy.
 */
class YtDlpAndroidGateway : ExtractorGateway {
    private val initLock = Any()
    @Volatile
    private var initialized = false
    @Volatile
    private var persistentCacheDir: File? = null

    override fun ensureInitialized(context: Context) {
        val appContext = context.applicationContext
        val cacheDir = File(appContext.cacheDir, "ytdlp_cache").apply { mkdirs() }
        persistentCacheDir = cacheDir

        val packagesRoot = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
        val pythonDir = File(packagesRoot, "python")
        val ffmpegDir = File(packagesRoot, "ffmpeg")

        if (!initialized ||
            !hasAllRequiredFiles(pythonDir, VideoToMp4Engine.PYTHON_SHARED_DEP_PATHS) ||
            !hasAllRequiredFiles(ffmpegDir, VideoToMp4Engine.FFMPEG_SHARED_DEP_PATHS)
        ) {
            synchronized(initLock) {
                val pythonValid = hasAllRequiredFiles(pythonDir, VideoToMp4Engine.PYTHON_SHARED_DEP_PATHS)
                val ffmpegValid = hasAllRequiredFiles(ffmpegDir, VideoToMp4Engine.FFMPEG_SHARED_DEP_PATHS)
                if (!initialized || !pythonValid || !ffmpegValid) {
                    if (pythonDir.exists() && !pythonValid) {
                        runCatching { pythonDir.deleteRecursively() }
                    }
                    if (ffmpegDir.exists() && !ffmpegValid) {
                        runCatching { ffmpegDir.deleteRecursively() }
                    }
                    YoutubeDL.getInstance().init(appContext)
                    FFmpeg.getInstance().init(appContext)
                    if (!hasAllRequiredFiles(pythonDir, VideoToMp4Engine.PYTHON_SHARED_DEP_PATHS)) {
                        runCatching { pythonDir.deleteRecursively() }
                        runCatching { YoutubeDL.getInstance().initPython(appContext, pythonDir) }
                    }
                    initialized = true
                }
            }
        }
    }

    private fun hasAllRequiredFiles(baseDir: File, relativePaths: List<String>): Boolean {
        return relativePaths.all { rel ->
            val target = File(baseDir, rel)
            target.exists() && target.length() > 0L
        }
    }

    override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
        val effectiveOptions = appendPersistentCacheDirIfMissing(options, persistentCacheDir)
        val request = buildYoutubeDLRequest(url, effectiveOptions)
        val info = YoutubeDL.getInstance().getInfo(request)
        val mappedFormats = info.formats.orEmpty().map { fmt ->
            val inferredProtocol = inferFormatProtocol(
                ext = fmt.ext,
                manifestUrl = fmt.manifestUrl,
                url = fmt.url,
                formatNote = fmt.formatNote,
                format = fmt.format
            )
            VideoFormatSnapshot(
                formatId = fmt.formatId,
                ext = fmt.ext,
                height = fmt.height,
                width = fmt.width,
                fileSize = fmt.fileSize.takeIf { it > 0L } ?: fmt.fileSizeApproximate.coerceAtLeast(0L),
                vcodec = fmt.vcodec,
                acodec = fmt.acodec,
                url = fmt.url,
                protocol = inferredProtocol,
                tbr = fmt.tbr.coerceAtLeast(0),
                manifestUrl = fmt.manifestUrl,
                httpHeaders = fmt.httpHeaders.orEmpty()
            )
        }
        return VideoInfoSnapshot(
            id = info.id,
            title = info.title,
            durationSeconds = info.duration.coerceAtLeast(0),
            uploader = info.uploader,
            thumbnail = info.thumbnail,
            ext = info.ext,
            directUrl = info.url,
            formats = mappedFormats
        )
    }

    private fun inferFormatProtocol(
        ext: String?,
        manifestUrl: String?,
        url: String?,
        formatNote: String?,
        format: String?
    ): String? {
        val extLower = ext?.lowercase()?.trim().orEmpty()
        val manifestLower = manifestUrl?.lowercase().orEmpty()
        val urlLower = url?.lowercase().orEmpty()
        val noteLower = "${formatNote.orEmpty()} ${format.orEmpty()}".lowercase()

        return when {
            extLower == "m3u8" ||
                manifestLower.contains(".m3u8") ||
                manifestLower.contains("hls") ||
                urlLower.contains(".m3u8") ||
                urlLower.contains("hls_playlist") ||
                urlLower.contains("mpegurl") ||
                noteLower.contains("hls") -> "m3u8_native"
            extLower == "mpd" ||
                manifestLower.isNotBlank() ||
                urlLower.contains(".mpd") ||
                urlLower.contains("/dash/") ||
                noteLower.contains("dash") -> "http_dash_segments"
            urlLower.startsWith("https://") -> "https"
            urlLower.startsWith("http://") -> "http"
            else -> null
        }
    }

    override fun executeDownload(
        url: String,
        processId: String,
        options: List<Pair<String, String?>>,
        onProgress: (progressPercent: Float, etaSeconds: Long, line: String) -> Unit
    ): Int {
        val effectiveOptions = appendPersistentCacheDirIfMissing(options, persistentCacheDir)
        val request = buildYoutubeDLRequest(url, effectiveOptions)
        val response = YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
            onProgress(progress, etaInSeconds, line.orEmpty())
        }
        return response.exitCode
    }

    override fun destroyProcess(processId: String): Boolean {
        return runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
        }.getOrDefault(false)
    }

    internal companion object {
        fun appendPersistentCacheDirIfMissing(
            options: List<Pair<String, String?>>,
            cacheDir: java.io.File?
        ): List<Pair<String, String?>> {
            if (cacheDir == null) return options
            val hasCacheDir = options.any { (key, value) ->
                key == "--cache-dir" && !value.isNullOrBlank()
            }
            if (hasCacheDir) return options
            val filtered = options.filterNot { it.first == "--no-cache-dir" }
            return filtered + ("--cache-dir" to cacheDir.absolutePath)
        }

        fun buildYoutubeDLRequest(
            url: String,
            options: List<Pair<String, String?>>
        ): YoutubeDLRequest = YoutubeDLRequest(url).apply {
            options.forEach { (key, value) ->
                if (value == null) addOption(key) else addOption(key, value)
            }
        }
    }
}
