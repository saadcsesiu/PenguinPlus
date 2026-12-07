package com.example.downloader

import android.util.Log
import com.example.model.PlatformType
import java.net.URI

/**
 * Privacy-safe structured Logcat diagnostics for Penguin Plus+ downloader stages.
 *
 * Strictly redacts cookies, CSRF tokens, passwords, auth headers, and signed stream
 * query parameters (`sig`, `lsig`, `n`, `signature`, `token`, `oe`, `oh`, etc.).
 */
object DownloaderLogger {
    const val TAG = "PenguinDownloader"

    @Volatile
    internal var logListener: ((level: String, message: String) -> Unit)? = null

    fun info(
        stage: String,
        platform: PlatformType? = null,
        url: String? = null,
        details: Map<String, Any?> = emptyMap()
    ) {
        val line = formatMessage(stage, platform, url, details)
        logListener?.invoke("I", line)
        runCatching { Log.i(TAG, line) }
    }

    fun warn(
        stage: String,
        platform: PlatformType? = null,
        url: String? = null,
        details: Map<String, Any?> = emptyMap(),
        error: Throwable? = null
    ) {
        val extra = if (error != null) {
            details + mapOf("error" to redactText(error.message ?: error.javaClass.simpleName))
        } else {
            details
        }
        val line = formatMessage(stage, platform, url, extra)
        logListener?.invoke("W", line)
        runCatching { Log.w(TAG, line) }
    }

    fun error(
        stage: String,
        platform: PlatformType? = null,
        url: String? = null,
        details: Map<String, Any?> = emptyMap(),
        error: Throwable? = null
    ) {
        val extra = if (error != null) {
            details + mapOf("error" to redactText(error.message ?: error.javaClass.simpleName))
        } else {
            details
        }
        val line = formatMessage(stage, platform, url, extra)
        logListener?.invoke("E", line)
        runCatching { Log.e(TAG, line) }
    }

    internal fun formatMessage(
        stage: String,
        platform: PlatformType? = null,
        url: String? = null,
        details: Map<String, Any?> = emptyMap()
    ): String {
        val parts = mutableListOf<String>()
        parts.add("stage=$stage")
        if (platform != null) {
            parts.add("platform=${platform.name}")
        }
        if (!url.isNullOrBlank()) {
            parts.add("url=${sanitizeUrl(url)}")
        }
        details.forEach { (k, v) ->
            if (v != null) {
                val maxLen = if (k == "error" || k == "diagnostic") 480 else 240
                val cleanValue = redactText(v.toString()).take(maxLen)
                parts.add("$k=$cleanValue")
            }
        }
        return parts.joinToString(" | ")
    }

    /**
     * Keeps scheme, host, path, and safe non-sensitive parameters (`v`, `list`, `img_index`, `hl`, `t`)
     * while redacting signed CDN tokens, auth params, and unknown long query values.
     */
    fun sanitizeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return ""
        val uri = runCatching { URI(trimmed) }.getOrNull()
        if (uri == null || uri.host.isNullOrBlank()) {
            return redactText(trimmed).take(120)
        }
        val safeParams = uri.rawQuery
            ?.split("&")
            ?.mapNotNull { param ->
                val key = param.substringBefore("=").lowercase()
                when {
                    key in SAFE_QUERY_KEYS -> param
                    key in SENSITIVE_QUERY_KEYS -> "$key=<redacted>"
                    param.contains("=") -> "$key=<omitted>"
                    else -> null
                }
            }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString("&")

        return buildString {
            append(uri.scheme?.lowercase() ?: "https")
            append("://")
            append(uri.host)
            val path = uri.rawPath.orEmpty()
            if (path.isNotBlank()) append(path)
            if (!safeParams.isNullOrBlank()) {
                append("?").append(safeParams)
            }
        }
    }

    fun redactText(input: String): String {
        if (input.isBlank()) return ""
        var out = input
        out = SIGNED_URL_PARAM_REGEX.replace(out) { m -> "${m.groupValues[1]}=<redacted>" }
        out = HEADER_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}: <redacted>" }
        out = SESSION_COOKIE_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}=<redacted>" }
        out = FULL_QUERY_URL_REGEX.replace(out) { m ->
            val schemeHostPath = m.groupValues[1]
            "$schemeHostPath?<redacted>"
        }
        return out
    }

    private val SAFE_QUERY_KEYS = setOf("v", "list", "t", "hl", "img_index", "index")
    private val SENSITIVE_QUERY_KEYS = setOf(
        "sig", "lsig", "signature", "s", "n", "sp", "token", "auth", "authorization",
        "cookie", "cookies", "session", "sessionid", "csrftoken", "oe", "oh",
        "nc_ht", "_nc_ht", "ccb", "efg", "key", "api_key", "apikey", "secret",
        "password", "pass", "code", "access_token", "refresh_token", "id_token",
        "sparams", "ip", "ipbits", "expire", "lmt", "mh", "mm", "mn", "ms", "mv",
        "mvi", "pl", "txp", "fvip", "ei"
    )

    private val SIGNED_URL_PARAM_REGEX = Regex(
        """(?i)\b(sig|lsig|signature|token|auth|sessionid|csrftoken|oe|oh|access_token|refresh_token|api_key|apikey|secret|password|n|s|sp|sparams|ip)=([^&\s"']+)"""
    )
    private val HEADER_SECRET_REGEX = Regex(
        """(?i)\b(Cookie|Set-Cookie|Authorization|X-CSRFToken|X-IG-App-ID|X-FB-LSD)\s*:\s*([^\r\n]+)""",
        RegexOption.IGNORE_CASE
    )
    private val SESSION_COOKIE_KV_REGEX = Regex(
        """(?i)\b(sessionid|ds_user_id|rur|mid|ig_did|datr|csrftoken)=([^;\s"']+)"""
    )
    private val FULL_QUERY_URL_REGEX = Regex(
        """(https?://[^\s"'?#]+)\?([^\s"'#]{24,})"""
    )
}
