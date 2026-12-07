package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.DownloadRepository
import com.example.downloader.DownloadFailureReason
import com.example.downloader.DownloadPhase
import com.example.downloader.DownloadProgressUpdate
import com.example.downloader.DownloaderLogger
import com.example.downloader.ExtractorGateway
import com.example.downloader.MediaDownloadException
import com.example.downloader.MediaMetadataCache
import com.example.downloader.ProbedVideoMetrics
import com.example.downloader.VideoFormatSnapshot
import com.example.downloader.VideoInfoSnapshot
import com.example.downloader.YouTubeDownloaderProvider
import com.example.downloader.YtDlpEngine
import com.example.model.DownloadStatus
import com.example.model.PlatformType
import com.example.model.VideoResolution
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3BYouTubeLongVideoRepairTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("penguin_plus_downloads_store", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        DownloaderLogger.logListener = null
    }

    @Test
    fun `single flight deduplicates concurrent long video extractions stops at 1080p adaptive and strips signed urls`() = runBlocking {
        val getInfoCalls = AtomicInteger(0)
        val cache = MediaMetadataCache()
        val mp4Bytes = validMp4StubBytes(4096)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/videoplayback") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, mp4Bytes.size.toLong())
                ex.responseBody.use { it.write(mp4Bytes) }
            }
            server.start()
            val baseUrl = "http://127.0.0.1:${server.address.port}/videoplayback"
            val sampleFormats = listOf(
                VideoFormatSnapshot("18", "mp4", 360, 640, 2_000_000L, "avc1", "mp4a", "$baseUrl?sig=EXPIRED_SIG", protocol = "https"),
                VideoFormatSnapshot("137", "mp4", 1080, 1920, mp4Bytes.size.toLong(), "avc1.640028", "mp4a.40.2", "$baseUrl?sig=SECRET_SIG", protocol = "https"),
                VideoFormatSnapshot("140", "m4a", 0, 0, 3_000_000L, "none", "mp4a.40.2", "$baseUrl?sig=AUDIO_SIG", protocol = "https")
            )

            val gateway = object : ExtractorGateway {
                override fun ensureInitialized(context: Context) {}
                override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                    getInfoCalls.incrementAndGet()
                    Thread.sleep(150)
                    return VideoInfoSnapshot(
                        id = "sf1080",
                        title = "Single Flight 1080p",
                        durationSeconds = 300,
                        uploader = "Channel",
                        thumbnail = null,
                        ext = "mp4",
                        directUrl = "https://rr1.googlevideo.com/direct?sig=DIRECT_SECRET",
                        formats = sampleFormats
                    )
                }
                override fun executeDownload(
                    url: String,
                    processId: String,
                    options: List<Pair<String, String?>>,
                    onProgress: (Float, Long, String) -> Unit
                ): Int = 0
                override fun destroyProcess(processId: String) = true
            }

            val engine = YtDlpEngine(
                context = context,
                gateway = gateway,
                mediaProbe = { ProbedVideoMetrics(width = 1920, height = 1080, hasVideo = true, hasAudio = true) }
            )
            val provider = YouTubeDownloaderProvider(engine, cache)
            val testUrl = "https://www.youtube.com/watch?v=SingleFlt1080"

            // Concurrent metadata inspection + immediate download start share ONE single-flight getInfo call
            val workDir = File(context.cacheDir, "sf_work_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val deferredMeta = async { provider.fetchMetadata(testUrl, "All Videos") }
                val deferredDownload = async {
                    provider.download(
                        taskId = "sf_dl",
                        url = testUrl,
                        subCategory = "All Videos",
                        resolution = VideoResolution.RES_1080P,
                        titleHint = null,
                        workDir = workDir,
                        onProgress = {},
                        isPaused = { false }
                    )
                }
                val metaRes = deferredMeta.await()
                val dlRes = deferredDownload.await()

                assertTrue(metaRes.isSuccess)
                assertEquals(1, dlRes.artifacts.size)
                assertEquals(
                    "1080p primary + concurrent inspect+download must perform exactly ONE getInfo process call",
                    1,
                    getInfoCalls.get()
                )

                // Verify signed stream URLs were stripped before caching
                val snapshots = cache.getSnapshotsForUrl(testUrl, "All Videos")
                assertEquals(1, snapshots.size)
                assertNull(snapshots.first().snapshot.directUrl)
                assertTrue(snapshots.first().snapshot.formats.all { it.url == null })
                assertNull(metaRes.getOrThrow().directStreamUrl)
            } finally {
                workDir.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `http 403 uses contiguous transfer cleans rejected part and halts without looping on rejected streams`() = runBlocking {
        // Part A: Mid-transfer transient interruption on contiguous transfer resumes via --continue without 10M chunking;
        // whereas 403 on contiguous transfer cleans rejected .part and fails cleanly without same-client looping.
        val seenChunkOptions = mutableListOf<String?>()
        val partExistedOnRetry = mutableListOf<Boolean>()
        val probeMap = mutableMapOf<String, ProbedVideoMetrics>()

        val recoverGateway = object : ExtractorGateway {
            var calls = 0
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                VideoInfoSnapshot(
                    id = "recover403",
                    title = "Recover Contiguous",
                    durationSeconds = 90,
                    uploader = "Creator",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = listOf(
                        VideoFormatSnapshot("136", "mp4", 720, 1280, 12_000_000L, "avc1", "none", null),
                        VideoFormatSnapshot("140", "m4a", 0, 0, 2_000_000L, "none", "mp4a.40.2", null)
                    )
                )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                calls++
                seenChunkOptions.add(options.firstOrNull { it.first == "--http-chunk-size" }?.second)
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                val partFile = File(dir, "video.mp4.part")
                if (calls == 1) {
                    onProgress(20f, 5L, "[download]  20.0% of 14.00MiB at 4.00MiB/s ETA 00:05")
                    partFile.writeBytes(byteArrayOf(1, 2, 3, 4))
                    throw java.io.IOException("Connection reset by peer during contiguous stream")
                }
                partExistedOnRetry.add(partFile.exists())
                partFile.delete()
                val okFile = File(dir, "contiguous_ok.mp4").apply { writeBytes(validMp4StubBytes()) }
                probeMap[okFile.absolutePath] = ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 90_000L, 0L)
                onProgress(100f, 0L, "[download] 100.0% of 14.00MiB at 4.00MiB/s ETA 00:00")
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val recoverEngine = YtDlpEngine(context, recoverGateway, mediaProbe = { probeMap[it.absolutePath] ?: ProbedVideoMetrics() })
        val recoverDir = File(context.cacheDir, "yt_403_rec_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val res = recoverEngine.download(
                taskId = "yt-403-recover",
                url = "https://www.youtube.com/watch?v=Recover403",
                platform = PlatformType.YOUTUBE,
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = "Recover 403",
                workDir = recoverDir,
                onProgress = {}
            )
            assertEquals(listOf(null, null), seenChunkOptions)
            assertEquals(listOf(true), partExistedOnRetry)
            assertEquals(1, res.artifacts.size)
        } finally {
            recoverDir.deleteRecursively()
        }

        // Part B: Persistent 403 MUST stop same-client immediately (1 contiguous attempt per 403 client, clean .part, resolve alt client formats cleanly)
        val persistentAttempts = mutableListOf<Pair<String?, String?>>()
        val persistent403Gateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>): VideoInfoSnapshot {
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second ?: "default"
                return VideoInfoSnapshot(
                    id = "perm403",
                    title = "Permanent 403",
                    durationSeconds = 90,
                    uploader = "Creator",
                    thumbnail = null,
                    ext = "mp4",
                    directUrl = null,
                    formats = if (client.contains("android_vr")) {
                        listOf(
                            VideoFormatSnapshot("vr136", "mp4", 720, 1280, 10_000_000L, "avc1", "none", null),
                            VideoFormatSnapshot("vr140", "m4a", 0, 0, 2_000_000L, "none", "mp4a", null)
                        )
                    } else {
                        listOf(
                            VideoFormatSnapshot("alt136", "mp4", 720, 1280, 10_000_000L, "avc1", "none", null),
                            VideoFormatSnapshot("alt140", "m4a", 0, 0, 2_000_000L, "none", "mp4a", null)
                        )
                    }
                )
            }
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                assertFalse(options.any { it.first == "--http-chunk-size" })
                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                File(dir, "stale_403.mp4.part").writeBytes(byteArrayOf(7, 8, 9))
                val client = options.firstOrNull { it.first == "--extractor-args" }?.second
                val fArg = options.firstOrNull { it.first == "-f" }?.second
                persistentAttempts.add(client to fArg)
                throw IllegalStateException("ERROR: unable to download video data: HTTP Error 403: Forbidden")
            }
            override fun destroyProcess(processId: String) = true
        }

        val cache = MediaMetadataCache()
        val failProvider = YouTubeDownloaderProvider(YtDlpEngine(context, persistent403Gateway), cache)
        val failDir = File(context.cacheDir, "yt_403_fail_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val err = runCatching {
                failProvider.download(
                    taskId = "yt-403-fail",
                    url = "https://www.youtube.com/watch?v=Fail403Vid",
                    subCategory = "All Videos",
                    resolution = VideoResolution.RES_720P,
                    titleHint = "Fail 403",
                    workDir = failDir,
                    onProgress = {},
                    isPaused = { false }
                )
            }.exceptionOrNull()

            assertTrue(err is MediaDownloadException && err.reason == DownloadFailureReason.PRIVATE_OR_RESTRICTED)
            // First client tried ONCE contiguously. After 403 invalidated cache, alternate clients resolve their OWN formats (never vr136!)
            val firstClientCalls = persistentAttempts.filter { it.first?.contains("android_vr") == true }
            assertEquals("Must attempt 1 contiguous attempt only per 403-rejected client", 1, firstClientCalls.size)
            val altCalls = persistentAttempts.filter { it.first?.contains("android_vr") != true }
            assertTrue(altCalls.isNotEmpty())
            assertFalse("Fallback client must NEVER reuse invalidated primary client format ID vr136", altCalls.any { it.second?.startsWith("vr136") == true })
            assertTrue("Fallback client must use its own resolved format alt136", altCalls.any { it.second?.startsWith("alt136+alt140") == true })
            assertFalse("Temp .part files must be cleaned after 403 failure", failDir.walkTopDown().any { it.name.endsWith(".part") })
        } finally {
            failDir.deleteRecursively()
        }
    }

    @Test
    fun `ytdlp progress stays monotonic across video audio merge without 0 percent resets and clears failed active tasks`() = runBlocking {
        val observedUpdates = CopyOnWriteArrayList<DownloadProgressUpdate>()
        val probeMap = mutableMapOf<String, ProbedVideoMetrics>()

        val multiPhaseGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) = VideoInfoSnapshot(
                id = "mono1",
                title = "Monotonic Progress Test",
                durationSeconds = 120,
                uploader = "Creator",
                thumbnail = null,
                ext = "mp4",
                directUrl = null,
                formats = listOf(
                    VideoFormatSnapshot("136", "mp4", 720, 1280, 20_000_000L, "avc1", "none", null),
                    VideoFormatSnapshot("140", "m4a", 0, 0, 3_000_000L, "none", "mp4a", null)
                )
            )
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                // Preparing phase lines
                onProgress(-1f, -1L, "[youtube] Extracting URL: https://www.youtube.com/watch?v=mono1")
                // Video stream track
                onProgress(-1f, -1L, "[download] Destination: video.f136.mp4")
                onProgress(50f, 10L, "[download]  50.0% of  20.00MiB at  2.00MiB/s ETA 00:05")
                Thread.sleep(210)
                onProgress(100f, 0L, "[download] 100.0% of  20.00MiB at  2.50MiB/s ETA 00:00")
                Thread.sleep(210)
                // Audio stream track: yt-dlp drops raw percent back to 0% -> 100%!
                onProgress(-1f, -1L, "[download] Destination: audio.f140.m4a")
                onProgress(5f, 3L, "[download]   5.0% of   3.00MiB at  1.00MiB/s ETA 00:03")
                Thread.sleep(210)
                onProgress(100f, 0L, "[download] 100.0% of   3.00MiB at  1.50MiB/s ETA 00:00")
                Thread.sleep(210)
                // Merge stage
                onProgress(-1f, -1L, "[Merger] Merging formats into \"final.mp4\"")

                val outTemplate = options.first { it.first == "-o" }.second!!
                val dir = File(outTemplate).parentFile!!.apply { mkdirs() }
                val outFile = File(dir, "final.mp4").apply { writeBytes(validMp4StubBytes()) }
                probeMap[outFile.absolutePath] = ProbedVideoMetrics(1280, 720, true, true, "h264", "aac", 120_000L, 0L)
                return 0
            }
            override fun destroyProcess(processId: String) = true
        }

        val engine = YtDlpEngine(context, multiPhaseGateway, mediaProbe = { probeMap[it.absolutePath] ?: ProbedVideoMetrics() })
        val workDir = File(context.cacheDir, "mono_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            engine.download(
                taskId = "mono_1",
                url = "https://www.youtube.com/watch?v=mono1",
                platform = PlatformType.YOUTUBE,
                subCategory = "All Videos",
                resolution = VideoResolution.RES_720P,
                titleHint = "Monotonic Test",
                workDir = workDir,
                extraOptions = listOf("--extractor-args" to "youtube:player_client=android_vr,android_sdkless"),
                preferredFormatId = "136",
                preferredAudioId = "140",
                onProgress = { observedUpdates.add(it) }
            )
        } finally {
            workDir.deleteRecursively()
        }

        // Verify phases include PREPARING -> DOWNLOADING_VIDEO -> DOWNLOADING_AUDIO -> MERGING with strictly non-decreasing progress
        assertEquals(DownloadPhase.PREPARING, observedUpdates.first().phase)
        assertEquals(0f, observedUpdates.first().progress, 0.0001f)
        assertTrue(observedUpdates.any { it.phase == DownloadPhase.DOWNLOADING_VIDEO })
        assertTrue(observedUpdates.any { it.phase == DownloadPhase.DOWNLOADING_AUDIO })
        assertTrue(observedUpdates.any { it.phase == DownloadPhase.MERGING })

        for (i in 1 until observedUpdates.size) {
            assertTrue(
                "Progress must never regress backward (step ${i - 1} -> $i): ${observedUpdates[i - 1].progress} -> ${observedUpdates[i].progress}",
                observedUpdates[i].progress >= observedUpdates[i - 1].progress
            )
        }

        // Verify DownloadRepository starts in PREPARING and cleans up failed tasks without leaving active remnants
        val failingGateway = object : ExtractorGateway {
            override fun ensureInitialized(context: Context) {}
            override fun getInfo(url: String, options: List<Pair<String, String?>>) =
                VideoInfoSnapshot("fail1", "Failing", 60, null, null, "mp4", null, emptyList())
            override fun executeDownload(
                url: String,
                processId: String,
                options: List<Pair<String, String?>>,
                onProgress: (Float, Long, String) -> Unit
            ): Int {
                throw IllegalStateException("ERROR: unable to download video data: HTTP Error 403: Forbidden")
            }
            override fun destroyProcess(processId: String) = true
        }
        val repo = DownloadRepository(context, TestScope(UnconfinedTestDispatcher()), extractorGateway = failingGateway)
        val started = repo.startDownload(
            platform = PlatformType.YOUTUBE,
            url = "https://www.youtube.com/watch?v=RepoClean403",
            subCategory = "All Videos",
            resolution = VideoResolution.RES_720P
        )
        assertTrue(started)
        val deadline = System.currentTimeMillis() + 10_000L
        while (
            (repo.activeDownloads.value.isNotEmpty() ||
                repo.downloadHistory.value.none { !it.isSuccess }) &&
            System.currentTimeMillis() < deadline
        ) {
            delay(25)
        }
        assertTrue("Failed download must be removed from activeDownloads cleanly", repo.activeDownloads.value.isEmpty())
        assertTrue(repo.downloadHistory.value.any { !it.isSuccess && it.errorMessage.orEmpty().contains("403") })
    }

    @Test
    fun `viewmodel url input debounces rapid updates before inspection`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        vm.onUrlChanged("https://www.youtube.com/watch?v=part1")
        assertTrue(vm.isParsingUrl.value)
        vm.onUrlChanged("https://www.youtube.com/watch?v=part2")
        assertTrue(vm.isParsingUrl.value)
        vm.clearUrl()
        assertFalse(vm.isParsingUrl.value)
        assertEquals("", vm.urlInput.value)
    }

    private fun validMp4StubBytes(size: Int = 512): ByteArray {
        return ByteArray(size).also {
            it[3] = 24
            it[4] = 'f'.code.toByte()
            it[5] = 't'.code.toByte()
            it[6] = 'y'.code.toByte()
            it[7] = 'p'.code.toByte()
        }
    }
}
