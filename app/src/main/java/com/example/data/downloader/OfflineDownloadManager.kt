package com.example.data.downloader

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import com.example.data.local.YMusicDatabase
import com.example.data.local.entities.DownloadEntity
import com.example.ui.components.DownloadFormatOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.DecimalFormat

class OfflineDownloadManager(private val context: Context) {

    private val db = YMusicDatabase.getInstance(context)
    private val downloadDao = db.downloadDao()

    private val downloadDir: File by lazy {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            ?: File(context.filesDir, "ymusic_downloads")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        dir
    }

    /**
     * Marks any stale "DOWNLOADING" rows left over from a killed process as "FAILED"
     * and cleans up orphaned temporary files.
     */
    suspend fun cleanupStaleDownloads() = withContext(Dispatchers.IO) {
        try {
            downloadDao.markStaleDownloadsFailed()
            downloadDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("temp_v_") || f.name.startsWith("temp_a_") || f.name.startsWith("temp_mux_")) {
                    f.delete()
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("YMusicDownloader", "Stale cleanup note: ${e.message}")
        }
    }

    suspend fun downloadTrack(
        title: String,
        artist: String,
        duration: String,
        sourceUrl: String,
        thumbnailUrl: String,
        directStreamUrl: String = "",
        formatOption: DownloadFormatOption = DownloadFormatOption.AUDIO_M4A,
        isVideo: Boolean = formatOption.isVideo,
        onProgress: (Int) -> Unit = {}
    ): Result<DownloadEntity> = withContext(Dispatchers.IO) {
        val tag = "YMusicDownloader"
        android.util.Log.i(tag, "========== DOWNLOAD INITIATED ==========")
        android.util.Log.i(tag, "Track Title: '$title', Artist: '$artist', Option: ${formatOption.name}")
        android.util.Log.i(tag, "Source URL: '$sourceUrl'")

        var initialDownload: DownloadEntity? = null
        var downloadId = 0L
        var activeTargetFile: File? = null

        try {
            val isGenericTitle = title.isBlank() ||
                title.equals("Downloaded Track", ignoreCase = true) ||
                title.equals("Downloaded Video", ignoreCase = true) ||
                title.equals("MeTube Stream", ignoreCase = true)

            val initialSanitizedTitle = title.replace(Regex("[^a-zA-Z0-9.-]"), "_").take(35).ifEmpty { "Track" }
            val qualityClean = formatOption.qualityBadge.replace(Regex("[^a-zA-Z0-9]"), "")
            val initialExt = if (formatOption.isVideo) "mp4" else "m4a"
            val initialFile = File(downloadDir, "${initialSanitizedTitle}_${qualityClean}_${System.currentTimeMillis()}.$initialExt")
            activeTargetFile = initialFile

            val pendingRecord = DownloadEntity(
                title = formatEntityTitle(title.ifEmpty { "Offline Track" }, formatOption),
                artist = artist.ifEmpty { "MeTube Download" },
                duration = duration.ifEmpty { "0:00" },
                sourceUrl = sourceUrl,
                localFilePath = initialFile.absolutePath,
                thumbnailUrl = thumbnailUrl,
                fileSizeBytes = 0L,
                status = "DOWNLOADING",
                progressPercent = 5
            )
            initialDownload = pendingRecord
            downloadId = downloadDao.insertDownload(pendingRecord)
            onProgress(5)

            // 1. Resolve ordered candidate streams
            val candidates = StreamUrlResolver.resolveMediaStreams(
                videoPageUrl = sourceUrl,
                formatOption = formatOption,
                directStreamUrl = directStreamUrl
            )

            if (candidates.isEmpty()) {
                throw IOException("Could not resolve stream URL for '${title.ifEmpty { sourceUrl }}'. Play the video/song briefly and retry.")
            }

            onProgress(10)

            // Enrich metadata if manual URL download used generic placeholders
            val firstMeta = candidates.firstOrNull { !it.title.isNullOrBlank() }
            val resolvedTitle = if (isGenericTitle && !firstMeta?.title.isNullOrBlank()) {
                firstMeta!!.title!!
            } else {
                title.ifEmpty { "Offline Track" }
            }
            val resolvedArtist = if ((artist.isBlank() || artist.equals("MeTube Offline", ignoreCase = true)) && !firstMeta?.author.isNullOrBlank()) {
                firstMeta!!.author!!
            } else {
                artist.ifEmpty { "MeTube Download" }
            }
            val resolvedDuration = if ((duration.isBlank() || duration == "0:00" || duration == "3:30") && (firstMeta?.durationSec ?: 0) > 0) {
                val secs = firstMeta!!.durationSec
                String.format("%d:%02d", secs / 60, secs % 60)
            } else {
                duration.ifEmpty { "0:00" }
            }
            val resolvedThumb = if (thumbnailUrl.isBlank() && !firstMeta?.thumbnailUrl.isNullOrBlank()) {
                firstMeta!!.thumbnailUrl!!
            } else {
                thumbnailUrl
            }

            val safeBaseName = resolvedTitle.replace(Regex("[^a-zA-Z0-9.-]"), "_").take(35).ifEmpty { "Track" }
            val timestamp = System.currentTimeMillis()
            val entityTitle = formatEntityTitle(resolvedTitle, formatOption)

            var succeededFile: File? = null
            var succeededFormat = initialExt
            var lastError = "Stream download failed"

            // 2. Try each resolved candidate stream until one succeeds cleanly
            for ((index, candidate) in candidates.withIndex()) {
                android.util.Log.i(
                    tag,
                    "Trying candidate ${index + 1}/${candidates.size}: itag=${candidate.itag}, format=${candidate.format}, isMuxed=${candidate.isMuxed}, hasAudio=${candidate.companionAudioUrl != null}"
                )

                val candidateExt = candidate.format.lowercase().ifEmpty { initialExt }
                val candidateFile = File(downloadDir, "${safeBaseName}_${qualityClean}_${timestamp}.$candidateExt")
                activeTargetFile = candidateFile

                if (candidateFile.exists()) candidateFile.delete()

                var candidateOk = false

                if (formatOption.isVideo && !candidate.isMuxed && !candidate.companionAudioUrl.isNullOrEmpty()) {
                    val tempVideo = File(downloadDir, "temp_v_${timestamp}.$candidateExt")
                    val tempAudioExt = if (candidateExt == "webm") "webm" else "m4a"
                    val tempAudio = File(downloadDir, "temp_a_${timestamp}.$tempAudioExt")

                    try {
                        android.util.Log.i(tag, "Step 1/3: Downloading video track (itag=${candidate.itag})...")
                        val videoOk = downloadUrlToFile(
                            streamUrl = candidate.url,
                            destinationFile = tempVideo,
                            userAgent = candidate.userAgent,
                            requiresCookies = candidate.requiresCookies,
                            startPercent = 10,
                            endPercent = 55,
                            onProgress = onProgress
                        )
                        if (!videoOk) {
                            lastError = "Video stream download failed (HTTP error or interrupted)"
                            continue
                        }

                        android.util.Log.i(tag, "Step 2/3: Downloading companion audio track...")
                        val audioOk = downloadUrlToFile(
                            streamUrl = candidate.companionAudioUrl,
                            destinationFile = tempAudio,
                            userAgent = candidate.userAgent,
                            requiresCookies = candidate.requiresCookies,
                            startPercent = 55,
                            endPercent = 85,
                            onProgress = onProgress
                        )
                        if (!audioOk) {
                            lastError = "Audio track download failed for video"
                            continue
                        }

                        onProgress(88)
                        android.util.Log.i(tag, "Step 3/3: Muxing video and audio tracks...")
                        val muxOk = AndroidMediaMuxer.mux(tempVideo, tempAudio, candidateFile)

                        if (muxOk && candidateFile.exists() && candidateFile.length() > 4 * 1024L) {
                            android.util.Log.i(tag, "Muxed video with audio successfully: ${candidateFile.length()} bytes")
                            candidateOk = true
                        } else {
                            lastError = "Media muxing failed for candidate itag=${candidate.itag}"
                            if (candidateFile.exists()) candidateFile.delete()
                        }
                    } finally {
                        if (tempVideo.exists()) tempVideo.delete()
                        if (tempAudio.exists()) tempAudio.delete()
                    }
                } else {
                    // Direct single-file download (M4A/WebM audio or muxed MP4 video)
                    candidateOk = downloadUrlToFile(
                        streamUrl = candidate.url,
                        destinationFile = candidateFile,
                        userAgent = candidate.userAgent,
                        requiresCookies = candidate.requiresCookies,
                        startPercent = 12,
                        endPercent = 94,
                        onProgress = onProgress
                    )
                    if (!candidateOk) {
                        lastError = "Direct stream download failed (itag=${candidate.itag})"
                        if (candidateFile.exists()) candidateFile.delete()
                    }
                }

                if (candidateOk && candidateFile.exists() && candidateFile.length() > 4 * 1024L) {
                    succeededFile = candidateFile
                    succeededFormat = candidateExt
                    break
                }
            }

            val finalFile = succeededFile
                ?: throw IOException("$lastError. All ${candidates.size} stream source(s) failed.")

            // Clean up initial placeholder file if extension changed
            if (initialFile.absolutePath != finalFile.absolutePath && initialFile.exists()) {
                initialFile.delete()
            }

            // 3. Export to public phone storage and MediaStore
            exportToPhoneStorageAndGallery(
                sourceFile = finalFile,
                title = resolvedTitle,
                artist = resolvedArtist,
                format = succeededFormat,
                isVideo = isVideo
            )

            onProgress(100)

            val finalEntity = pendingRecord.copy(
                id = downloadId,
                title = entityTitle,
                artist = resolvedArtist,
                duration = resolvedDuration,
                thumbnailUrl = resolvedThumb,
                localFilePath = finalFile.absolutePath,
                fileSizeBytes = finalFile.length(),
                status = "COMPLETED",
                progressPercent = 100
            )
            downloadDao.updateDownload(finalEntity)
            android.util.Log.i(tag, "Download COMPLETE: '${finalEntity.title}', Path: '${finalFile.absolutePath}', Size: ${formatFileSize(finalEntity.fileSizeBytes)}")
            android.util.Log.i(tag, "========== DOWNLOAD FINISHED ==========")

            Result.success(finalEntity)
        } catch (e: Exception) {
            android.util.Log.e(tag, "Download failed with exception: ${e.message}", e)
            try {
                if (activeTargetFile?.exists() == true) {
                    activeTargetFile?.delete()
                }
                initialDownload?.let { record ->
                    val failedEntity = record.copy(
                        id = downloadId,
                        status = "FAILED",
                        progressPercent = 0
                    )
                    downloadDao.updateDownload(failedEntity)
                }
            } catch (_: Exception) {}
            Result.failure(e)
        }
    }

    private fun formatEntityTitle(baseTitle: String, formatOption: DownloadFormatOption): String {
        val clean = baseTitle.ifEmpty { "Offline Track" }
        return if (formatOption.isVideo) {
            if (clean.contains(formatOption.qualityBadge, ignoreCase = true)) clean
            else "$clean [${formatOption.qualityBadge}]"
        } else if (formatOption == DownloadFormatOption.AUDIO_MP3) {
            if (clean.contains("MP3", ignoreCase = true) || clean.contains("Standard", ignoreCase = true)) clean
            else "$clean [Audio]"
        } else {
            clean
        }
    }

    /**
     * Downloads [streamUrl] to [destinationFile] using chunked Range requests for googlevideo URLs
     * (with automatic per-chunk retry and full-length verification), falling back to single-shot
     * streaming when Range is unsupported.
     */
    private fun downloadUrlToFile(
        streamUrl: String,
        destinationFile: File,
        userAgent: String,
        requiresCookies: Boolean,
        startPercent: Int,
        endPercent: Int,
        onProgress: (Int) -> Unit
    ): Boolean {
        val isGoogleVideo = streamUrl.contains("googlevideo.com", ignoreCase = true)
        if (isGoogleVideo) {
            val chunkedResult = downloadChunkedRange(
                streamUrl = streamUrl,
                destinationFile = destinationFile,
                userAgent = userAgent,
                requiresCookies = requiresCookies,
                startPercent = startPercent,
                endPercent = endPercent,
                onProgress = onProgress
            )
            if (chunkedResult == true) return true
            if (destinationFile.exists()) destinationFile.delete()
        }

        // Fallback: direct single-request download
        return downloadSingleRequest(
            streamUrl = streamUrl,
            destinationFile = destinationFile,
            userAgent = userAgent,
            requiresCookies = requiresCookies,
            startPercent = startPercent,
            endPercent = endPercent,
            onProgress = onProgress
        )
    }

    /**
     * Downloads in 2MB HTTP Range chunks to bypass per-request throttling and recover from
     * transient connection drops. Returns `true` on complete download, `false` on HTTP/stream failure,
     * or `null` if the server does not support Range requests.
     */
    private fun downloadChunkedRange(
        streamUrl: String,
        destinationFile: File,
        userAgent: String,
        requiresCookies: Boolean,
        startPercent: Int,
        endPercent: Int,
        onProgress: (Int) -> Unit
    ): Boolean? {
        val chunkSize = 2L * 1024L * 1024L // 2 MB chunks
        var offset = 0L
        var totalSize = -1L
        var lastReported = startPercent

        FileOutputStream(destinationFile).use { output ->
            while (totalSize < 0L || offset < totalSize) {
                val rangeEnd = if (totalSize > 0L) {
                    minOf(offset + chunkSize - 1L, totalSize - 1L)
                } else {
                    offset + chunkSize - 1L
                }

                var chunkOk = false
                var attempts = 0
                while (!chunkOk && attempts < 3) {
                    attempts++
                    var conn: HttpURLConnection? = null
                    try {
                        conn = openConfiguredConnection(
                            rawUrl = streamUrl,
                            userAgent = userAgent,
                            requiresCookies = requiresCookies,
                            rangeHeader = "bytes=$offset-$rangeEnd"
                        ) ?: return false

                        val code = conn.responseCode
                        if (code == 200) {
                            // Server ignored Range and sent full stream
                            if (offset > 0L) {
                                return null
                            }
                            val contentType = conn.contentType?.lowercase() ?: ""
                            if (isInvalidContentType(contentType)) return false
                            val expectedLen = conn.contentLengthLong
                            var written = 0L
                            conn.inputStream.use { input ->
                                val buf = ByteArray(65536)
                                var read: Int
                                while (input.read(buf).also { read = it } != -1) {
                                    output.write(buf, 0, read)
                                    written += read
                                    if (expectedLen > 0L) {
                                        val pct = startPercent + ((written * (endPercent - startPercent)) / expectedLen).toInt()
                                        if (pct >= lastReported + 3) {
                                            lastReported = pct
                                            onProgress(pct.coerceIn(startPercent, endPercent))
                                        }
                                    }
                                }
                            }
                            return (expectedLen <= 0L || written == expectedLen) && written > 4 * 1024L
                        }

                        if (code == 416 && offset > 0L && totalSize > 0L && offset >= totalSize) {
                            return true
                        }
                        if (code !in 200..299) {
                            android.util.Log.w("YMusicDownloader", "Range HTTP $code at offset=$offset (attempt $attempts)")
                            if (code == 403 || code == 404 || code == 410) return false
                            continue
                        }

                        val contentType = conn.contentType?.lowercase() ?: ""
                        if (isInvalidContentType(contentType)) return false

                        val contentRange = conn.getHeaderField("Content-Range")
                        val parsedTotal = parseTotalFromContentRange(contentRange)
                        if (parsedTotal > 0L) {
                            totalSize = parsedTotal
                        } else if (totalSize < 0L) {
                            val clen = conn.contentLengthLong
                            if (clen > 0L && clen < chunkSize) {
                                totalSize = offset + clen
                            }
                        }

                        var chunkBytes = 0L
                        conn.inputStream.use { input ->
                            val buf = ByteArray(65536)
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                output.write(buf, 0, read)
                                chunkBytes += read
                            }
                        }

                        if (chunkBytes == 0L) {
                            if (totalSize in 1..offset) return true
                            return false
                        }

                        offset += chunkBytes
                        chunkOk = true

                        if (totalSize > 0L) {
                            val pct = startPercent + ((offset * (endPercent - startPercent)) / totalSize).toInt()
                            if (pct >= lastReported + 2 || offset >= totalSize) {
                                lastReported = pct
                                onProgress(pct.coerceIn(startPercent, endPercent))
                            }
                        }
                        if (totalSize < 0L && chunkBytes < chunkSize) {
                            // Reached EOF without Content-Range total
                            totalSize = offset
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("YMusicDownloader", "Chunk download error (attempt $attempts): ${e.message}")
                    } finally {
                        try { conn?.disconnect() } catch (_: Throwable) {}
                    }
                }

                if (!chunkOk) {
                    return false
                }
            }
        }

        val finalSize = destinationFile.length()
        val complete = finalSize > 4 * 1024L && (totalSize <= 0L || finalSize >= totalSize)
        android.util.Log.i("YMusicDownloader", "Chunked download finished: ${destinationFile.name} ($finalSize / $totalSize bytes, complete=$complete)")
        return complete
    }

    private fun downloadSingleRequest(
        streamUrl: String,
        destinationFile: File,
        userAgent: String,
        requiresCookies: Boolean,
        startPercent: Int,
        endPercent: Int,
        onProgress: (Int) -> Unit
    ): Boolean {
        var conn: HttpURLConnection? = null
        try {
            conn = openConfiguredConnection(
                rawUrl = streamUrl,
                userAgent = userAgent,
                requiresCookies = requiresCookies,
                rangeHeader = null
            ) ?: return false

            var code = conn.responseCode
            if (code == 403 || code == 416) {
                conn.disconnect()
                conn = openConfiguredConnection(
                    rawUrl = streamUrl,
                    userAgent = userAgent,
                    requiresCookies = requiresCookies,
                    rangeHeader = "bytes=0-"
                ) ?: return false
                code = conn.responseCode
            }

            if (code !in 200..299) {
                android.util.Log.w("YMusicDownloader", "Single-request HTTP $code from ${streamUrl.take(80)}")
                return false
            }

            val contentType = conn.contentType?.lowercase() ?: ""
            if (isInvalidContentType(contentType)) {
                android.util.Log.w("YMusicDownloader", "Invalid content-type: '$contentType'")
                return false
            }

            val totalLength = conn.contentLengthLong
            var downloadedBytes = 0L

            conn.inputStream.use { input ->
                FileOutputStream(destinationFile).use { output ->
                    val buffer = ByteArray(65536)
                    var read: Int
                    var lastReported = startPercent

                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        downloadedBytes += read

                        if (totalLength > 0L) {
                            val pct = startPercent + ((downloadedBytes * (endPercent - startPercent)) / totalLength).toInt()
                            if (pct >= lastReported + 3) {
                                lastReported = pct
                                onProgress(pct.coerceIn(startPercent, endPercent))
                            }
                        }
                    }
                }
            }

            val finalSize = destinationFile.length()
            val isComplete = (totalLength <= 0L || finalSize == totalLength) && finalSize > 4 * 1024L
            android.util.Log.i("YMusicDownloader", "Single download finished: ${destinationFile.name} ($finalSize / $totalLength bytes, complete=$isComplete)")
            return isComplete
        } catch (e: Exception) {
            android.util.Log.w("YMusicDownloader", "Single download exception: ${e.message}")
            return false
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun openConfiguredConnection(
        rawUrl: String,
        userAgent: String,
        requiresCookies: Boolean,
        rangeHeader: String?
    ): HttpURLConnection? {
        var currentUrl = rawUrl
        var redirectCount = 0

        while (redirectCount < 5) {
            val urlObj = URL(currentUrl)
            val sessionCookie = if (requiresCookies) {
                try {
                    android.webkit.CookieManager.getInstance().getCookie(currentUrl)
                        ?: android.webkit.CookieManager.getInstance().getCookie("https://www.youtube.com")
                } catch (_: Exception) { null }
            } else null

            val conn = (urlObj.openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", userAgent.ifEmpty { ResolvedMediaStream.DEFAULT_WEB_UA })
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Connection", "keep-alive")
                if (requiresCookies) {
                    setRequestProperty("Origin", "https://www.youtube.com")
                    setRequestProperty("Referer", "https://www.youtube.com/")
                }
                if (!sessionCookie.isNullOrEmpty()) {
                    setRequestProperty("Cookie", sessionCookie)
                }
                if (!rangeHeader.isNullOrEmpty()) {
                    setRequestProperty("Range", rangeHeader)
                }
                connectTimeout = 20000
                readTimeout = 30000
                instanceFollowRedirects = false
                connect()
            }

            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (!loc.isNullOrEmpty()) {
                    currentUrl = URL(urlObj, loc).toString()
                    redirectCount++
                    continue
                }
                return null
            }
            return conn
        }
        return null
    }

    private fun isInvalidContentType(contentType: String): Boolean {
        return contentType.startsWith("text/") ||
            contentType.contains("html") ||
            contentType.contains("json") ||
            contentType.contains("xml")
    }

    private fun parseTotalFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val slashIdx = header.lastIndexOf('/')
        if (slashIdx == -1 || slashIdx >= header.length - 1) return -1L
        val totalPart = header.substring(slashIdx + 1).trim()
        return if (totalPart == "*") -1L else (totalPart.toLongOrNull() ?: -1L)
    }

    private fun exportToPhoneStorageAndGallery(
        sourceFile: File,
        title: String,
        artist: String,
        format: String,
        isVideo: Boolean
    ): String {
        var finalExportedPath = sourceFile.absolutePath
        val tag = "YMusicDownloader"
        val publicPathsToScan = mutableListOf<String>()

        try {
            val mimeType = if (isVideo) {
                if (format.equals("webm", ignoreCase = true)) "video/webm" else "video/mp4"
            } else {
                when (format.lowercase()) {
                    "m4a" -> "audio/mp4"
                    "ogg" -> "audio/ogg"
                    "wav" -> "audio/wav"
                    "webm" -> "audio/webm"
                    else -> "audio/mpeg"
                }
            }

            val displayName = sourceFile.name

            // On Android 10+ (Q+), MediaStore is the canonical public export mechanism.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val collection = if (isVideo) {
                        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    } else {
                        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    }

                    val relativePath = if (isVideo) {
                        "${Environment.DIRECTORY_MOVIES}/MeTube"
                    } else {
                        "${Environment.DIRECTORY_MUSIC}/MeTube"
                    }

                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                        put(MediaStore.MediaColumns.TITLE, title)
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                        if (!isVideo) {
                            put(MediaStore.Audio.Media.ARTIST, artist)
                        }
                    }

                    val uri = context.contentResolver.insert(collection, values)
                    if (uri != null) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            sourceFile.inputStream().use { inp ->
                                inp.copyTo(out)
                            }
                        }
                        values.clear()
                        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                        context.contentResolver.update(uri, values, null, null)
                        android.util.Log.i(tag, "Exported to MediaStore: $uri ($displayName)")
                    }
                } catch (e: Exception) {
                    android.util.Log.e(tag, "MediaStore insert error: ${e.message}")
                }
            } else {
                // Legacy Android (< 10): copy directly to public Movies/MeTube or Music/MeTube
                try {
                    val primaryDirType = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
                    @Suppress("DEPRECATION")
                    val primaryBase = Environment.getExternalStoragePublicDirectory(primaryDirType)
                    val primaryAppDir = File(primaryBase, "MeTube")
                    if (!primaryAppDir.exists()) primaryAppDir.mkdirs()
                    val primaryFile = File(primaryAppDir, displayName)
                    sourceFile.copyTo(primaryFile, overwrite = true)
                    finalExportedPath = primaryFile.absolutePath
                    publicPathsToScan.add(primaryFile.absolutePath)
                } catch (e: Exception) {
                    android.util.Log.w(tag, "Legacy primary storage export note: ${e.message}")
                }

                if (publicPathsToScan.isNotEmpty()) {
                    MediaScannerConnection.scanFile(
                        context,
                        publicPathsToScan.toTypedArray(),
                        Array(publicPathsToScan.size) { mimeType }
                    ) { path, scannedUri ->
                        android.util.Log.i(tag, "MediaScanner registered file: $path -> $scannedUri")
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e(tag, "Failed exportToPhoneStorageAndGallery: ${e.message}", e)
        }
        return finalExportedPath
    }

    suspend fun deleteDownload(download: DownloadEntity) = withContext(Dispatchers.IO) {
        try {
            val file = File(download.localFilePath)
            if (file.exists()) {
                file.delete()
            }
            val baseName = file.name
            val sandboxFile = File(downloadDir, baseName)
            if (sandboxFile.exists()) {
                sandboxFile.delete()
            }
            downloadDao.deleteDownload(download.id)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    suspend fun clearAllDownloads() = withContext(Dispatchers.IO) {
        try {
            downloadDir.listFiles()?.forEach { f ->
                if (f.exists()) f.delete()
            }
            downloadDao.deleteAllDownloads()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getFreeStorageSpaceBytes(): Long {
        return try {
            val stat = StatFs(downloadDir.path)
            stat.availableBlocksLong * stat.blockSizeLong
        } catch (e: Exception) {
            0L
        }
    }

    companion object {
        fun formatFileSize(bytes: Long): String {
            if (bytes <= 0) return "0 B"
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
            val formattedNumber = DecimalFormat("#,##0.#").format(bytes / Math.pow(1024.0, digitGroups.toDouble()))
            return "$formattedNumber ${units[digitGroups]}"
        }
    }
}
