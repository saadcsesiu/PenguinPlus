package com.example.downloader

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest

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
    private var persistentCacheDir: java.io.File? = null
    @Volatile
    private var appContextRef: Context? = null
    @Volatile
    internal var lastEjsStatus: EjsSolverStatus? = null
        private set

    override fun ensureInitialized(context: Context) {
        val appContext = context.applicationContext
        appContextRef = appContext
        val cacheDir = YtDlpEjsManager.defaultCacheDir(appContext)
        persistentCacheDir = cacheDir

        if (!initialized) {
            synchronized(initLock) {
                if (!initialized) {
                    YoutubeDL.getInstance().init(appContext)
                    FFmpeg.getInstance().init(appContext)
                    lastEjsStatus = YtDlpEjsManager.ensureReady(appContext, cacheDir = cacheDir)
                    initialized = true
                }
            }
        } else {
            // Re-verify solver scripts in case Android cleared app cacheDir while backgrounded
            val status = YtDlpEjsManager.verifyStatus(appContext, cacheDir = cacheDir)
            if (!status.isReady) {
                lastEjsStatus = YtDlpEjsManager.ensureReady(appContext, cacheDir = cacheDir)
            }
        }
    }

    override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
        ensureSolverCacheStillPresent()
        val effectiveOptions = appendPersistentCacheDirIfMissing(options, persistentCacheDir)
        val request = buildYoutubeDLRequest(url, effectiveOptions)
        val info = YoutubeDL.getInstance().getInfo(request)
        val mappedFormats = info.formats.orEmpty().map { fmt ->
            VideoFormatSnapshot(
                formatId = fmt.formatId,
                ext = fmt.ext,
                height = fmt.height,
                width = fmt.width,
                fileSize = fmt.fileSize.takeIf { it > 0L } ?: fmt.fileSizeApproximate.coerceAtLeast(0L),
                vcodec = fmt.vcodec,
                acodec = fmt.acodec,
                url = fmt.url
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

    override fun executeDownload(
        url: String,
        processId: String,
        options: List<Pair<String, String?>>,
        onProgress: (progressPercent: Float, etaSeconds: Long, line: String) -> Unit
    ): Int {
        ensureSolverCacheStillPresent()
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

    private fun ensureSolverCacheStillPresent() {
        val ctx = appContextRef ?: return
        val cacheDir = persistentCacheDir ?: return
        val status = YtDlpEjsManager.verifyStatus(ctx, cacheDir = cacheDir)
        if (!status.isReady) {
            lastEjsStatus = YtDlpEjsManager.ensureReady(ctx, cacheDir = cacheDir)
        }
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
