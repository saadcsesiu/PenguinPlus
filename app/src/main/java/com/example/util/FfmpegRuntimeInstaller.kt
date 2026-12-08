package com.example.util

import android.content.Context
import android.system.Os
import com.example.converter.VideoToMp4Engine
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Safely installs and repairs the bundled FFmpeg and Python shared-library packages
 * packaged inside nativeLibraryDir as libffmpeg.zip.so and libpython.zip.so.
 *
 * Replaces youtubedl-android 0.18.1's ZipUtils.unzip for these archives because
 * ZipUtils ignores Unix symlinks in the ZIP central directory and writes tiny
 * ASCII target-path text stubs instead of symlinks/libraries, causing linker64
 * to fail loading libavcodec.so.61, libx264.so.164, libx265.so, libexpat.so.1, etc.
 */
object FfmpegRuntimeInstaller {

    data class InstallResult(
        val ffmpegBin: File,
        val ffprobeBin: File,
        val ffmpegPackageDir: File,
        val pythonPackageDir: File,
        val ldLibraryPath: String,
        val isHealthy: Boolean
    )

    private const val SEAL_FILE_NAME = ".penguin_seal"
    private const val FFMPEG_ZIP_NAME = "libffmpeg.zip.so"
    private const val PYTHON_ZIP_NAME = "libpython.zip.so"

    private const val EOCD_SIGNATURE = 0x06054b50
    private const val CD_HEADER_SIGNATURE = 0x02014b50
    private const val UNIX_HOST_OS = 3
    private const val OSX_HOST_OS = 19
    private const val UNIX_FILE_TYPE_MASK = 0xF000
    private const val UNIX_SYMLINK_TYPE = 0xA000

    internal val FFMPEG_REQUIRED_LIBS = listOf(
        "usr/lib/libavcodec.so.61",
        "usr/lib/libavdevice.so.61",
        "usr/lib/libavfilter.so.10",
        "usr/lib/libavformat.so.61",
        "usr/lib/libavutil.so.59",
        "usr/lib/libpostproc.so.58",
        "usr/lib/libswresample.so.5",
        "usr/lib/libswscale.so.8",
        "usr/lib/libx264.so.164",
        "usr/lib/libx265.so",
        "usr/lib/libdav1d.so",
        "usr/lib/libzimg.so",
        "usr/lib/libmp3lame.so"
    )

    internal val PYTHON_REQUIRED_LIBS = listOf(
        "usr/lib/libexpat.so.1",
        "usr/lib/libc++_shared.so",
        "usr/lib/libcrypto.so.3",
        "usr/lib/libandroid-support.so",
        "usr/lib/libandroid-posix-semaphore.so"
    )

    private val installLock = Any()

    fun ensureInstalled(context: Context): InstallResult? {
        val appContext = context.applicationContext ?: context
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val ffmpegBin = File(nativeDir, "libffmpeg.so")
        val ffprobeBin = File(nativeDir, "libffprobe.so")
        if (!ffmpegBin.exists()) {
            return null
        }

        val noBackupDir = appContext.noBackupFilesDir
        val packagesRoot = File(noBackupDir, "youtubedl-android/packages")
        val ffmpegDir = File(packagesRoot, "ffmpeg")
        val pythonDir = File(packagesRoot, "python")
        val ffmpegZip = File(nativeDir, FFMPEG_ZIP_NAME)
        val pythonZip = File(nativeDir, PYTHON_ZIP_NAME)

        synchronized(installLock) {
            ensurePackageExtracted(
                zipFile = ffmpegZip,
                destDir = ffmpegDir,
                requiredLibs = FFMPEG_REQUIRED_LIBS
            )
            ensurePackageExtracted(
                zipFile = pythonZip,
                destDir = pythonDir,
                requiredLibs = PYTHON_REQUIRED_LIBS
            )
        }

        val healthy = hasValidSharedLibs(ffmpegDir, FFMPEG_REQUIRED_LIBS) &&
            hasValidSharedLibs(pythonDir, PYTHON_REQUIRED_LIBS)

        return InstallResult(
            ffmpegBin = ffmpegBin,
            ffprobeBin = ffprobeBin,
            ffmpegPackageDir = ffmpegDir,
            pythonPackageDir = pythonDir,
            ldLibraryPath = VideoToMp4Engine.buildFfmpegLdLibraryPath(noBackupDir, nativeDir),
            isHealthy = healthy
        )
    }

    internal fun ensurePackageExtracted(
        zipFile: File,
        destDir: File,
        requiredLibs: List<String>
    ): Boolean {
        if (!zipFile.exists() || !zipFile.isFile || zipFile.length() <= 0L) {
            return hasValidSharedLibs(destDir, requiredLibs)
        }

        val expectedSeal = "${zipFile.length()}:${zipFile.lastModified()}"
        val sealFile = File(destDir, SEAL_FILE_NAME)
        val existingSeal = runCatching {
            if (sealFile.isFile) sealFile.readText().trim() else ""
        }.getOrDefault("")

        if (existingSeal == expectedSeal && hasValidSharedLibs(destDir, requiredLibs)) {
            return true
        }

        val extracted = runCatching {
            extractZipArchive(zipFile, destDir)
            if (hasValidSharedLibs(destDir, requiredLibs)) {
                sealFile.writeText(expectedSeal)
                true
            } else {
                false
            }
        }.getOrDefault(false)

        return extracted
    }

    internal fun hasValidSharedLibs(packageDir: File, requiredRelativePaths: List<String>): Boolean {
        if (!packageDir.exists() || !packageDir.isDirectory) return false
        return requiredRelativePaths.all { rel ->
            isValidSharedLibFile(File(packageDir, rel))
        }
    }

    internal fun isValidSharedLibFile(file: File): Boolean {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return false
        if (!canonical.exists() || !canonical.isFile || canonical.length() < 1024L) {
            return false
        }
        return runCatching {
            FileInputStream(canonical).use { input ->
                val magic = ByteArray(4)
                val read = input.read(magic)
                read == 4 &&
                    magic[0] == 0x7f.toByte() &&
                    magic[1] == 'E'.code.toByte() &&
                    magic[2] == 'L'.code.toByte() &&
                    magic[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    internal fun extractZipArchive(zipFile: File, destDir: File) {
        if (destDir.exists()) {
            runCatching { destDir.deleteRecursively() }
        }
        destDir.mkdirs()
        val destCanonical = destDir.canonicalFile
        val destPrefix = destCanonical.path.let { path ->
            if (path.endsWith(File.separator)) path else path + File.separator
        }

        val symlinkEntries = readUnixSymlinkEntryNames(zipFile)

        ZipFile(zipFile).use { zip ->
            val entries = mutableListOf<ZipEntry>()
            val enum = zip.entries()
            while (enum.hasMoreElements()) {
                entries.add(enum.nextElement())
            }

            // Pass 1: Create directories and extract regular files
            val symlinks = mutableListOf<ZipEntry>()
            for (entry in entries) {
                val outFile = File(destCanonical, entry.name)
                val outCanonical = outFile.canonicalFile
                if (!outCanonical.path.startsWith(destPrefix) && outCanonical.path != destCanonical.path) {
                    throw SecurityException("Blocked unsafe zip entry path: ${entry.name}")
                }
                when {
                    entry.isDirectory -> outCanonical.mkdirs()
                    entry.name in symlinkEntries -> symlinks.add(entry)
                    else -> {
                        outCanonical.parentFile?.mkdirs()
                        if (outCanonical.exists()) {
                            outCanonical.delete()
                        }
                        zip.getInputStream(entry).use { input ->
                            FileOutputStream(outCanonical).use { output ->
                                input.copyTo(output, bufferSize = 64 * 1024)
                            }
                        }
                        markExecutableAndReadable(outCanonical)
                    }
                }
            }

            // Pass 2: Materialize Unix symlinks (with regular-file copy fallback if symlink unsupported)
            val unresolved = symlinks.toMutableList()
            repeat(3) {
                if (unresolved.isEmpty()) return@repeat
                val iterator = unresolved.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    val linkFile = File(destCanonical, entry.name)
                    val linkCanonicalParent = linkFile.parentFile?.canonicalFile ?: destCanonical
                    if (!linkCanonicalParent.path.startsWith(destPrefix) &&
                        linkCanonicalParent.path != destCanonical.path
                    ) {
                        throw SecurityException("Blocked unsafe zip symlink location: ${entry.name}")
                    }
                    linkCanonicalParent.mkdirs()

                    val targetRaw = zip.getInputStream(entry).use { input ->
                        input.readBytes().toString(Charsets.UTF_8).trim()
                    }
                    if (targetRaw.isBlank()) {
                        iterator.remove()
                        continue
                    }

                    val resolvedTarget = File(linkCanonicalParent, targetRaw).canonicalFile
                    if (!resolvedTarget.path.startsWith(destPrefix) &&
                        resolvedTarget.path != destCanonical.path
                    ) {
                        throw SecurityException("Blocked zip symlink escaping destination: ${entry.name} -> $targetRaw")
                    }

                    runCatching { linkFile.delete() }
                    val linked = runCatching {
                        Os.symlink(targetRaw, linkFile.absolutePath)
                        Files.isSymbolicLink(linkFile.toPath())
                    }.getOrDefault(false) || runCatching {
                        Files.createSymbolicLink(linkFile.toPath(), Paths.get(targetRaw))
                        Files.isSymbolicLink(linkFile.toPath())
                    }.getOrDefault(false)

                    if (linked) {
                        iterator.remove()
                    } else if (resolvedTarget.exists() && resolvedTarget.isFile) {
                        resolvedTarget.copyTo(linkFile, overwrite = true)
                        markExecutableAndReadable(linkFile)
                        iterator.remove()
                    }
                }
            }
        }
    }

    /**
     * Reads ZIP Central Directory external file attributes directly so Unix symlinks
     * (mode 0120000 / 0xA000) are identified without requiring commons-compress at compile time.
     */
    internal fun readUnixSymlinkEntryNames(zipFile: File): Set<String> {
        if (!zipFile.isFile || zipFile.length() < 22L) return emptySet()
        return runCatching {
            RandomAccessFile(zipFile, "r").use { raf ->
                val fileLen = raf.length()
                val searchStart = maxOf(0L, fileLen - 65557L)
                val tailLen = (fileLen - searchStart).toInt()
                val tail = ByteArray(tailLen)
                raf.seek(searchStart)
                raf.readFully(tail)

                var eocdOffsetInTail = -1
                for (i in tailLen - 22 downTo 0) {
                    if (readIntLe(tail, i) == EOCD_SIGNATURE) {
                        val commentLen = readUShortLe(tail, i + 20)
                        if (i + 22 + commentLen == tailLen) {
                            eocdOffsetInTail = i
                            break
                        }
                    }
                }
                if (eocdOffsetInTail < 0) return@use emptySet()

                val cdSize = readUIntLe(tail, eocdOffsetInTail + 12)
                val cdOffset = readUIntLe(tail, eocdOffsetInTail + 16)
                if (cdOffset < 0 || cdSize <= 0 || cdOffset + cdSize > fileLen || cdSize > Int.MAX_VALUE) {
                    return@use emptySet()
                }

                val cdBytes = ByteArray(cdSize.toInt())
                raf.seek(cdOffset)
                raf.readFully(cdBytes)

                val symlinks = HashSet<String>()
                var pos = 0
                while (pos + 46 <= cdBytes.size) {
                    if (readIntLe(cdBytes, pos) != CD_HEADER_SIGNATURE) break
                    val versionMadeBy = readUShortLe(cdBytes, pos + 4)
                    val hostOs = (versionMadeBy ushr 8) and 0xFF
                    val nameLen = readUShortLe(cdBytes, pos + 28)
                    val extraLen = readUShortLe(cdBytes, pos + 30)
                    val commentLen = readUShortLe(cdBytes, pos + 32)
                    val externalAttr = readIntLe(cdBytes, pos + 38)
                    val unixMode = (externalAttr ushr 16) and 0xFFFF

                    val nameStart = pos + 46
                    val nameEnd = nameStart + nameLen
                    if (nameEnd > cdBytes.size) break

                    if ((hostOs == UNIX_HOST_OS || hostOs == OSX_HOST_OS) &&
                        (unixMode and UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK_TYPE
                    ) {
                        val name = String(cdBytes, nameStart, nameLen, Charsets.UTF_8)
                        symlinks.add(name)
                    }
                    pos = nameEnd + extraLen + commentLen
                }
                symlinks
            }
        }.getOrDefault(emptySet())
    }

    private fun readUShortLe(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readIntLe(buf: ByteArray, offset: Int): Int {
        return ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun readUIntLe(buf: ByteArray, offset: Int): Long {
        return readIntLe(buf, offset).toLong() and 0xFFFFFFFFL
    }

    private fun markExecutableAndReadable(file: File) {
        runCatching {
            file.setReadable(true, false)
            file.setExecutable(true, false)
        }
    }
}
