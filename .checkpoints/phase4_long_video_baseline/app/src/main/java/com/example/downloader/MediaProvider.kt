package com.example.downloader

import com.example.model.PlatformType
import com.example.model.VideoResolution
import java.io.File

interface MediaProvider {
    val platform: PlatformType

    fun canHandle(url: String, platformHint: PlatformType? = null): Boolean

    fun validateUrl(url: String, subCategory: String = ""): UrlValidationResult

    suspend fun fetchMetadata(url: String, subCategory: String = ""): Result<ResolvedMediaMetadata>

    suspend fun download(
        taskId: String,
        url: String,
        subCategory: String,
        resolution: VideoResolution,
        titleHint: String?,
        workDir: File,
        onProgress: suspend (DownloadProgressUpdate) -> Unit,
        isPaused: () -> Boolean
    ): MediaDownloadResult

    suspend fun cancel(taskId: String)
}
