package com.example.data.downloader

import android.net.Uri
import android.util.Log

data class CapturedStream(
    val url: String,
    val itag: Int,
    val mimeType: String,
    val isAudio: Boolean,
    val isVideo: Boolean,
    val isMuxed: Boolean,
    val isAac: Boolean,
    val isAvc: Boolean,
    val isOpus: Boolean,
    val isVp9: Boolean,
    val videoId: String = "",
    val userAgent: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Global registry that intercepts and stores live, authenticated media stream URLs
 * flowing directly through the Android WebView from *.googlevideo.com/videoplayback.
 * Correctly correlates streams with the active YouTube video ID and sanitizes range/sq chunking.
 */
object StreamCaptureRegistry {

    private const val TAG = "StreamCaptureRegistry"
    private val lock = Any()
    private val streamsByVideoId = mutableMapOf<String, MutableList<CapturedStream>>()
    private val recentStreams = mutableListOf<CapturedStream>()

    @Volatile
    var activeVideoId: String = ""
        private set

    @Volatile
    var activeTitle: String = ""
        private set

    fun setActiveVideo(videoId: String, title: String = "") {
        if (videoId.isNotBlank()) {
            val changed: Boolean
            synchronized(lock) {
                changed = activeVideoId != videoId
                activeVideoId = videoId
                if (title.isNotBlank()) activeTitle = title
            }
            if (changed) {
                Log.d(TAG, "Active video set: '$videoId' (title='$title')")
            }
        }
    }

    /**
     * Sanitizes a googlevideo stream URL:
     * - Strips chunk range (`range=...`), chunk sequence index (`sq=...`), range number (`rn=...`, `rbuf=...`)
     * - Ensures `ratebypass=yes` so YouTube doesn't throttle download bandwidth
     * Returns a URL that streams the entire audio or video file from byte 0 to completion.
     */
    fun sanitizeStreamUrl(rawUrl: String): String {
        try {
            val uri = Uri.parse(rawUrl)
            val builder = uri.buildUpon().clearQuery()
            val names = uri.queryParameterNames
            for (name in names) {
                if (name.equals("range", ignoreCase = true) ||
                    name.equals("sq", ignoreCase = true) ||
                    name.equals("rn", ignoreCase = true) ||
                    name.equals("rbuf", ignoreCase = true) ||
                    name.equals("fallback_count", ignoreCase = true) ||
                    name.equals("live", ignoreCase = true)) {
                    continue
                }
                for (v in uri.getQueryParameters(name)) {
                    builder.appendQueryParameter(name, v)
                }
            }
            if (uri.getQueryParameter("ratebypass") == null) {
                builder.appendQueryParameter("ratebypass", "yes")
            }
            return builder.build().toString()
        } catch (_: Exception) {
            return rawUrl
                .replace(Regex("[?&]range=[^&]+"), "")
                .replace(Regex("[?&]sq=[^&]+"), "")
                .replace(Regex("[?&]rn=[^&]+"), "")
                .replace(Regex("[?&]rbuf=[^&]+"), "")
        }
    }

    fun registerStream(rawUrl: String, videoIdOverride: String? = null, userAgent: String = "") {
        try {
            if (!rawUrl.contains("googlevideo.com/videoplayback")) return
            val uri = Uri.parse(rawUrl)

            // Ignore ad/tracking playback streams
            val source = uri.getQueryParameter("source")?.lowercase() ?: ""
            if (source.contains("yt_ad") || uri.getQueryParameter("adformat") != null) {
                return
            }

            val itag = uri.getQueryParameter("itag")?.toIntOrNull() ?: 0
            if (itag == 0) return
            val mime = uri.getQueryParameter("mime")?.lowercase() ?: ""

            // Determine actual YouTube video ID
            val videoId = when {
                !videoIdOverride.isNullOrBlank() -> videoIdOverride
                activeVideoId.isNotBlank() -> activeVideoId
                else -> ""
            }

            val cleanUrl = sanitizeStreamUrl(rawUrl)

            val isMuxed = itag == 18 || itag == 22
            val isAac = itag in listOf(139, 140, 141) || mime.contains("mp4a")
            val isOpus = itag in listOf(249, 250, 251) || mime.contains("opus")
            val isAvc = itag in listOf(18, 22, 133, 134, 135, 136, 137) || mime.contains("avc")
            val isVp9 = itag in listOf(242, 243, 244, 247, 248, 271, 313) || mime.contains("vp9")

            val isAudio = isAac || isOpus || mime.startsWith("audio/") || isMuxed
            val isVideo = isAvc || isVp9 || mime.startsWith("video/") || isMuxed

            val entry = CapturedStream(
                url = cleanUrl,
                itag = itag,
                mimeType = mime,
                isAudio = isAudio,
                isVideo = isVideo,
                isMuxed = isMuxed,
                isAac = isAac,
                isAvc = isAvc,
                isOpus = isOpus,
                isVp9 = isVp9,
                videoId = videoId,
                userAgent = userAgent
            )

            var isNewItag = false
            synchronized(lock) {
                recentStreams.removeAll { it.itag == itag && it.videoId == videoId }
                recentStreams.add(0, entry)
                if (recentStreams.size > 40) {
                    recentStreams.removeAt(recentStreams.size - 1)
                }

                if (videoId.isNotEmpty()) {
                    val list = streamsByVideoId.getOrPut(videoId) { mutableListOf() }
                    isNewItag = list.none { it.itag == itag }
                    list.removeAll { it.itag == itag }
                    list.add(0, entry)
                    if (list.size > 25) {
                        list.removeAt(list.size - 1)
                    }
                    // Keep map bounded
                    if (streamsByVideoId.size > 30) {
                        val oldestKey = streamsByVideoId.keys.firstOrNull { it != activeVideoId && it != videoId }
                        if (oldestKey != null) streamsByVideoId.remove(oldestKey)
                    }
                }
            }

            if (isNewItag) {
                Log.i(TAG, "Captured stream: itag=$itag, audio=$isAudio (aac=$isAac, opus=$isOpus), video=$isVideo (avc=$isAvc, vp9=$isVp9), muxed=$isMuxed, videoId='$videoId'")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error registering stream: ${e.message}")
        }
    }

    private fun candidatesFor(videoId: String?): List<CapturedStream>? {
        return if (!videoId.isNullOrBlank()) {
            // Strictly scope to the requested videoId so streams from other songs never leak!
            streamsByVideoId[videoId]?.toList()
        } else {
            recentStreams.toList()
        }
    }

    fun getBestAudioStreamEntry(videoId: String? = null): CapturedStream? {
        synchronized(lock) {
            val list = candidatesFor(videoId) ?: return null
            return list.firstOrNull { it.isAac && !it.isVideo }
                ?: list.firstOrNull { it.isOpus && !it.isVideo }
                ?: list.firstOrNull { it.isAudio && !it.isVideo }
        }
    }

    fun getBestAudioStream(videoId: String? = null): String? {
        return getBestAudioStreamEntry(videoId)?.url
    }

    fun getAacAudioStreamEntry(videoId: String? = null): CapturedStream? {
        synchronized(lock) {
            val list = candidatesFor(videoId) ?: return null
            return list.firstOrNull { it.isAac && !it.isVideo }
        }
    }

    fun getAacAudioStream(videoId: String? = null): String? {
        return getAacAudioStreamEntry(videoId)?.url
    }

    fun getOpusAudioStreamEntry(videoId: String? = null): CapturedStream? {
        synchronized(lock) {
            val list = candidatesFor(videoId) ?: return null
            return list.firstOrNull { it.isOpus && !it.isVideo }
        }
    }

    fun getBest360pVideoStream(videoId: String? = null): CapturedStream? {
        synchronized(lock) {
            val list = candidatesFor(videoId) ?: return null
            return list.firstOrNull { it.itag == 18 }
                ?: list.firstOrNull { it.itag == 134 }
                ?: list.firstOrNull { it.itag == 243 }
        }
    }

    fun getBestHdVideoStream(videoId: String? = null): CapturedStream? {
        synchronized(lock) {
            val list = candidatesFor(videoId) ?: return null
            return list.firstOrNull { it.itag == 22 }
                ?: list.firstOrNull { it.itag == 136 || it.itag == 137 }
                ?: list.firstOrNull { it.itag == 247 || it.itag == 248 }
        }
    }

    fun getBest720pHdVideoStream(videoId: String? = null): CapturedStream? = getBestHdVideoStream(videoId)

    fun getAnyVideoStream(videoId: String? = null): CapturedStream? {
        synchronized(lock) {
            val list = candidatesFor(videoId) ?: return null
            return list.firstOrNull { it.itag == 22 }
                ?: list.firstOrNull { it.itag == 136 || it.itag == 137 }
                ?: list.firstOrNull { it.itag == 18 }
                ?: list.firstOrNull { it.itag == 135 || it.itag == 134 }
                ?: list.firstOrNull { it.isVideo && !it.isAudio }
                ?: list.firstOrNull { it.isVideo }
        }
    }

    fun getBestMuxedVideoStream(videoId: String? = null): String? {
        synchronized(lock) {
            val list = candidatesFor(videoId) ?: return null
            return (list.firstOrNull { it.itag == 22 } ?: list.firstOrNull { it.itag == 18 } ?: list.firstOrNull { it.isMuxed })?.url
        }
    }
}
