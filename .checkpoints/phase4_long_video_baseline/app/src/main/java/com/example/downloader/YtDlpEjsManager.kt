package com.example.downloader

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

data class EjsSolverStatus(
    val isReady: Boolean,
    val cacheDirPath: String,
    val quickJsBinaryPresent: Boolean,
    val libScriptValid: Boolean,
    val coreScriptValid: Boolean,
    val diagnosticReason: String? = null
)

/**
 * Manages persistent `yt-dlp` cache directory (`--cache-dir`) and verified bundled
 * QuickJS EJS YouTube challenge-solver scripts (`yt.solver.lib.min.js`, `yt.solver.core.min.js`)
 * seeded cleanly into `<cacheDir>/challenge-solver/{lib,core}.json` so `youtubedl-android`
 * solves YouTube `n` and `sig` challenges locally without runtime remote downloads.
 */
object YtDlpEjsManager {
    const val EJS_SCRIPT_VERSION = "0.3.1"
    const val YTDLP_CACHE_VERSION = "2025.11.12"
    const val ASSET_LIB_PATH = "ytdlp_ejs/yt.solver.lib.min.js"
    const val ASSET_CORE_PATH = "ytdlp_ejs/yt.solver.core.min.js"

    // SHA-256 digests of the verified v0.3.1 scripts from yt-dlp/ejs (verified against SHA3-512 vendor hashes).
    const val EXPECTED_LIB_SHA256 = "c55987fe697e5b9ee18830163f7af85327e9bb5c3e674b969d38c8d205eaa577"
    const val EXPECTED_CORE_SHA256 = "8d28ee906fd0acf07aa7a482135e38b6ee706392d46cd4ab0b51503d4cc18f18"

    private const val CACHE_DIR_NAME = "ytdlp_cache"
    private const val CHALLENGE_SOLVER_SECTION = "challenge-solver"
    private const val MAX_NON_SOLVER_CACHE_BYTES = 24L * 1024L * 1024L
    private const val MAX_NON_SOLVER_CACHE_AGE_MS = 24L * 60L * 60L * 1000L

    private val syncLock = Any()

    fun defaultCacheDir(context: Context): File = File(context.cacheDir, CACHE_DIR_NAME)

    fun ensureReady(
        context: Context,
        cacheDir: File = defaultCacheDir(context),
        nativeLibDir: File? = context.applicationInfo?.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let(::File),
        assetOpener: (String) -> InputStream = { path -> context.assets.open(path) },
        requireQuickJsBinary: Boolean = nativeLibDir != null
    ): EjsSolverStatus = synchronized(syncLock) {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }

        val solverDir = File(cacheDir, CHALLENGE_SOLVER_SECTION).apply { mkdirs() }
        val libFile = File(solverDir, "lib.json")
        val coreFile = File(solverDir, "core.json")

        val libResult = ensureSolverCacheFile(
            targetFile = libFile,
            assetPath = ASSET_LIB_PATH,
            expectedSha256 = EXPECTED_LIB_SHA256,
            assetOpener = assetOpener
        )
        val coreResult = ensureSolverCacheFile(
            targetFile = coreFile,
            assetPath = ASSET_CORE_PATH,
            expectedSha256 = EXPECTED_CORE_SHA256,
            assetOpener = assetOpener
        )

        pruneNonSolverCache(cacheDir)

        val quickJsFile = nativeLibDir?.let { File(it, "libqjs.so") }
        val quickJsPresent = quickJsFile != null && quickJsFile.isFile && quickJsFile.length() > 0L

        val failureReasons = buildList {
            if (libResult.isFailure) add("lib: ${libResult.exceptionOrNull()?.message}")
            if (coreResult.isFailure) add("core: ${coreResult.exceptionOrNull()?.message}")
            if (requireQuickJsBinary && !quickJsPresent) {
                add("QuickJS native binary (libqjs.so) missing in ${nativeLibDir?.absolutePath ?: "<null>"}")
            }
        }

        val ready = libResult.isSuccess && coreResult.isSuccess && (!requireQuickJsBinary || quickJsPresent)
        val status = EjsSolverStatus(
            isReady = ready,
            cacheDirPath = cacheDir.absolutePath,
            quickJsBinaryPresent = quickJsPresent,
            libScriptValid = libResult.isSuccess,
            coreScriptValid = coreResult.isSuccess,
            diagnosticReason = failureReasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
        )

        if (ready) {
            DownloaderLogger.info(
                stage = "ejs_init_ok",
                details = mapOf(
                    "cacheDir" to cacheDir.name,
                    "ejsVersion" to EJS_SCRIPT_VERSION,
                    "qjsPresent" to quickJsPresent
                )
            )
        } else {
            DownloaderLogger.warn(
                stage = "ejs_init_degraded",
                details = mapOf(
                    "cacheDir" to cacheDir.name,
                    "qjsPresent" to quickJsPresent,
                    "libValid" to libResult.isSuccess,
                    "coreValid" to coreResult.isSuccess,
                    "reason" to (status.diagnosticReason ?: "unknown")
                )
            )
        }
        return status
    }

    fun verifyStatus(
        context: Context,
        cacheDir: File = defaultCacheDir(context),
        nativeLibDir: File? = context.applicationInfo?.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let(::File)
    ): EjsSolverStatus {
        val solverDir = File(cacheDir, CHALLENGE_SOLVER_SECTION)
        val libValid = isCachedSolverFileValid(File(solverDir, "lib.json"), EXPECTED_LIB_SHA256)
        val coreValid = isCachedSolverFileValid(File(solverDir, "core.json"), EXPECTED_CORE_SHA256)
        val quickJsFile = nativeLibDir?.let { File(it, "libqjs.so") }
        val quickJsPresent = quickJsFile != null && quickJsFile.isFile && quickJsFile.length() > 0L

        val reasons = buildList {
            if (!libValid) add("lib.json missing or corrupted")
            if (!coreValid) add("core.json missing or corrupted")
            if (nativeLibDir != null && !quickJsPresent) add("libqjs.so missing in nativeLibraryDir")
        }
        return EjsSolverStatus(
            isReady = libValid && coreValid && (nativeLibDir == null || quickJsPresent),
            cacheDirPath = cacheDir.absolutePath,
            quickJsBinaryPresent = quickJsPresent,
            libScriptValid = libValid,
            coreScriptValid = coreValid,
            diagnosticReason = reasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
        )
    }

    internal fun buildCachedSolverPayload(code: String): String {
        val dataObj = JSONObject().apply {
            put("version", EJS_SCRIPT_VERSION)
            put("variant", "minified")
            put("code", code)
        }
        return JSONObject().apply {
            put("yt-dlp_version", YTDLP_CACHE_VERSION)
            put("data", dataObj)
        }.toString()
    }

    internal fun isCachedSolverFileValid(file: File, expectedSha256: String): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val ytdlpVer = root.optString("yt-dlp_version")
            val data = root.optJSONObject("data") ?: return false
            val ver = data.optString("version")
            val variant = data.optString("variant")
            val code = data.optString("code")
            ytdlpVer == YTDLP_CACHE_VERSION &&
                ver == EJS_SCRIPT_VERSION &&
                variant == "minified" &&
                code.isNotEmpty() &&
                sha256Hex(code.toByteArray(Charsets.UTF_8)) == expectedSha256
        }.getOrDefault(false)
    }

    private fun ensureSolverCacheFile(
        targetFile: File,
        assetPath: String,
        expectedSha256: String,
        assetOpener: (String) -> InputStream
    ): Result<Unit> {
        if (isCachedSolverFileValid(targetFile, expectedSha256)) {
            return Result.success(Unit)
        }
        return runCatching {
            val rawBytes = assetOpener(assetPath).use { it.readBytes() }
            val actualSha = sha256Hex(rawBytes)
            if (actualSha != expectedSha256) {
                throw IllegalStateException(
                    "EJS solver script checksum mismatch for $assetPath (expected ${expectedSha256.take(12)}, actual ${actualSha.take(12)})"
                )
            }
            val code = String(rawBytes, Charsets.UTF_8)
            val payload = buildCachedSolverPayload(code)
            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
            tmpFile.writeText(payload, Charsets.UTF_8)
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            Unit
        }
    }

    /**
     * Bounds persistent yt-dlp cache storage (e.g., cached YouTube player JS files)
     * without touching the verified challenge-solver script entries.
     */
    internal fun pruneNonSolverCache(
        cacheDir: File,
        nowMillis: Long = System.currentTimeMillis(),
        maxTotalBytes: Long = MAX_NON_SOLVER_CACHE_BYTES,
        maxAgeMillis: Long = MAX_NON_SOLVER_CACHE_AGE_MS
    ) {
        if (!cacheDir.isDirectory) return
        val nonSolverFiles = cacheDir.walkTopDown()
            .filter { file ->
                file.isFile &&
                    !file.relativeTo(cacheDir).invariantSeparatorsPath.startsWith("$CHALLENGE_SOLVER_SECTION/")
            }
            .toList()

        val surviving = mutableListOf<File>()
        nonSolverFiles.forEach { file ->
            if (nowMillis - file.lastModified() > maxAgeMillis) {
                runCatching { file.delete() }
            } else {
                surviving.add(file)
            }
        }

        var totalBytes = surviving.sumOf { it.length() }
        if (totalBytes > maxTotalBytes) {
            surviving.sortedBy { it.lastModified() }.forEach { file ->
                if (totalBytes <= maxTotalBytes) return@forEach
                val size = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    totalBytes -= size
                }
            }
        }
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
