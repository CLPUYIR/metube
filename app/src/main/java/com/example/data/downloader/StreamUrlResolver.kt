package com.example.data.downloader

import android.webkit.CookieManager
import com.example.ui.components.DownloadFormatOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ResolvedMediaStream(
    val url: String,
    val format: String,
    val isVideo: Boolean = false,
    val isMuxed: Boolean = false,
    val itag: Int = 0,
    val bitrate: Int = 0,
    val contentLength: Long = 0L,
    val companionAudioUrl: String? = null, // Separate audio URL for video muxing
    val userAgent: String = DEFAULT_WEB_UA,
    val requiresCookies: Boolean = false,
    val title: String? = null,
    val author: String? = null,
    val durationSec: Int = 0,
    val thumbnailUrl: String? = null
) {
    companion object {
        const val DEFAULT_WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}

typealias ResolvedAudioStream = ResolvedMediaStream

/**
 * Multi-tier stream resolver for MeTube:
 * 1. Direct HTTP/HTTPS media links
 * 2. Multi-client YouTube InnerTube API (ANDROID_VR -> IOS -> ANDROID -> TVHTML5_SIMPLY_EMBEDDED_PLAYER)
 *    with matching User-Agent and X-YouTube-Client headers
 * 3. Exact-videoId live streams captured in StreamCaptureRegistry from the WebView
 * 4. Balanced-brace YouTube Watch Page scraper using WebView session cookies
 */
object StreamUrlResolver {

    private const val TAG = "StreamUrlResolver"

    private const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private const val ANDROID_VR_UA =
        "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val IOS_UA =
        "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)"
    private const val ANDROID_UA =
        "com.google.android.youtube/19.45.38 (Linux; U; Android 14) gzip"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun logInfo(msg: String) {
        try { android.util.Log.i(TAG, msg) } catch (_: Throwable) { println("[$TAG][I] $msg") }
    }

    private fun logWarn(msg: String) {
        try { android.util.Log.w(TAG, msg) } catch (_: Throwable) { println("[$TAG][W] $msg") }
    }

    private fun logError(msg: String, tr: Throwable? = null) {
        try { android.util.Log.e(TAG, msg, tr) } catch (_: Throwable) { println("[$TAG][E] $msg") }
    }

    /**
     * Extracts an 11-character YouTube video ID from various URL formats.
     */
    fun extractVideoId(rawUrl: String): String? {
        if (rawUrl.isEmpty()) return null

        val vParam = Regex("[?&]v=([a-zA-Z0-9_-]{11})").find(rawUrl)?.groupValues?.get(1)
        if (!vParam.isNullOrEmpty()) return vParam

        val shortParam = Regex("youtu\\.be/([a-zA-Z0-9_-]{11})").find(rawUrl)?.groupValues?.get(1)
        if (!shortParam.isNullOrEmpty()) return shortParam

        val pathParam = Regex("(?:embed|live|shorts|v)/([a-zA-Z0-9_-]{11})").find(rawUrl)?.groupValues?.get(1)
        if (!pathParam.isNullOrEmpty()) return pathParam

        if (rawUrl.length == 11 && rawUrl.matches(Regex("[a-zA-Z0-9_-]{11}"))) {
            return rawUrl
        }

        return null
    }

    /**
     * Resolves an ordered list of candidate media streams so the downloader can
     * automatically fall back if one source returns HTTP 403 or fails muxing.
     */
    suspend fun resolveMediaStreams(
        videoPageUrl: String,
        formatOption: DownloadFormatOption,
        directStreamUrl: String = ""
    ): List<ResolvedMediaStream> = withContext(Dispatchers.IO) {
        logInfo("========== STREAM RESOLUTION: format=${formatOption.name}, url='$videoPageUrl' ==========")

        val candidates = mutableListOf<ResolvedMediaStream>()
        val seenUrls = HashSet<String>()

        fun addCandidate(stream: ResolvedMediaStream?) {
            if (stream != null && stream.url.isNotBlank() && seenUrls.add(stream.url)) {
                candidates.add(stream)
            }
        }

        val videoId = extractVideoId(videoPageUrl)
            ?: extractVideoId(directStreamUrl)
            ?: if (videoPageUrl.isBlank()) StreamCaptureRegistry.activeVideoId.ifEmpty { null } else null

        // 1. Direct non-YouTube media URL (e.g. direct .mp4 / .m4a / .mp3 link)
        if (videoId == null && (videoPageUrl.startsWith("http://") || videoPageUrl.startsWith("https://")) &&
            !videoPageUrl.contains("youtube.com", ignoreCase = true) &&
            !videoPageUrl.contains("youtu.be", ignoreCase = true)
        ) {
            addCandidate(
                ResolvedMediaStream(
                    url = videoPageUrl,
                    format = formatOption.format,
                    isVideo = formatOption.isVideo,
                    isMuxed = formatOption.isVideo,
                    userAgent = WEB_UA
                )
            )
        }

        // 2. Direct stream URL passed from WebView if it is already an audio/media URL
        if (directStreamUrl.isNotBlank() &&
            (directStreamUrl.startsWith("http://") || directStreamUrl.startsWith("https://")) &&
            !directStreamUrl.startsWith("blob:")
        ) {
            val cleanDirect = StreamCaptureRegistry.sanitizeStreamUrl(directStreamUrl)
            if (!formatOption.isVideo && (directStreamUrl.contains("mime=audio") || directStreamUrl.contains(".m4a") || directStreamUrl.contains(".mp3"))) {
                addCandidate(
                    ResolvedMediaStream(
                        url = cleanDirect,
                        format = if (directStreamUrl.contains("audio/webm")) "webm" else formatOption.format,
                        isVideo = false,
                        isMuxed = false,
                        bitrate = 192000,
                        userAgent = WEB_UA,
                        requiresCookies = true
                    )
                )
            }
        }

        // 3. Multi-client InnerTube API (direct unthrottled URLs with matched headers)
        if (videoId != null) {
            val innerTubeClients = listOf(
                InnerTubeClientSpec(
                    clientName = "ANDROID_VR",
                    clientVersion = "1.60.19",
                    clientId = "28",
                    userAgent = ANDROID_VR_UA,
                    deviceMake = "Oculus",
                    deviceModel = "Quest 3",
                    osName = "Android",
                    osVersion = "12",
                    androidSdkVersion = 32
                ),
                InnerTubeClientSpec(
                    clientName = "IOS",
                    clientVersion = "19.45.4",
                    clientId = "5",
                    userAgent = IOS_UA,
                    deviceMake = "Apple",
                    deviceModel = "iPhone16,2",
                    osName = "iPhone",
                    osVersion = "18.1.0.22B83"
                ),
                InnerTubeClientSpec(
                    clientName = "ANDROID",
                    clientVersion = "19.45.38",
                    clientId = "3",
                    userAgent = ANDROID_UA,
                    deviceMake = "Google",
                    deviceModel = "Pixel 8",
                    osName = "Android",
                    osVersion = "14",
                    androidSdkVersion = 34
                ),
                InnerTubeClientSpec(
                    clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                    clientVersion = "2.0",
                    clientId = "85",
                    userAgent = WEB_UA,
                    embedUrl = "https://www.youtube.com/watch?v=$videoId"
                )
            )

            for (spec in innerTubeClients) {
                val res = queryInnerTubeApi(videoId, formatOption, spec)
                if (res != null) {
                    logInfo("Added InnerTube (${spec.clientName}) candidate for $videoId: itag=${res.itag}, muxed=${res.isMuxed}")
                    addCandidate(res)
                }
            }
        }

        // 4. Exact-videoId captured streams from active WebView (great for signed-in / private videos)
        if (videoId != null) {
            addCandidate(resolveFromCapturedRegistry(videoId, formatOption))
        }

        // 5. YouTube Watch Page scraper with WebView session cookies
        if (videoId != null) {
            addCandidate(scrapeWatchPageStreams(videoId, formatOption))
        }

        // 6. Session-level captured fallback ONLY when videoId was not determinable
        if (videoId == null && candidates.isEmpty()) {
            addCandidate(resolveFromCapturedRegistry(null, formatOption))
        }

        logInfo("Resolved ${candidates.size} candidate stream(s) for url='$videoPageUrl' (videoId=$videoId)")
        candidates
    }

    suspend fun resolveMediaStream(
        videoPageUrl: String,
        formatOption: DownloadFormatOption,
        directStreamUrl: String = ""
    ): ResolvedMediaStream? {
        return resolveMediaStreams(videoPageUrl, formatOption, directStreamUrl).firstOrNull()
    }

    suspend fun resolveAudioStream(videoPageUrl: String): ResolvedMediaStream? {
        return resolveMediaStream(videoPageUrl, DownloadFormatOption.AUDIO_M4A)
    }

    suspend fun resolveVideoStream(videoPageUrl: String): ResolvedMediaStream? {
        return resolveMediaStream(videoPageUrl, DownloadFormatOption.VIDEO_720P)
    }

    private fun resolveFromCapturedRegistry(
        videoId: String?,
        formatOption: DownloadFormatOption
    ): ResolvedMediaStream? {
        if (!formatOption.isVideo) {
            val capturedAudio = StreamCaptureRegistry.getBestAudioStreamEntry(videoId) ?: return null
            val outFormat = if (capturedAudio.isOpus && !capturedAudio.isAac) "webm" else formatOption.format
            return ResolvedMediaStream(
                url = capturedAudio.url,
                format = outFormat,
                isVideo = false,
                isMuxed = false,
                itag = capturedAudio.itag,
                bitrate = 160000,
                userAgent = capturedAudio.userAgent.ifEmpty { WEB_UA },
                requiresCookies = true
            )
        }

        val capturedVideo = when (formatOption) {
            DownloadFormatOption.VIDEO_360P ->
                StreamCaptureRegistry.getBest360pVideoStream(videoId)
                    ?: StreamCaptureRegistry.getAnyVideoStream(videoId)
            DownloadFormatOption.VIDEO_720P ->
                StreamCaptureRegistry.getBest720pHdVideoStream(videoId)
                    ?: StreamCaptureRegistry.getAnyVideoStream(videoId)
            else -> StreamCaptureRegistry.getAnyVideoStream(videoId)
        } ?: return null

        if (capturedVideo.isMuxed) {
            return ResolvedMediaStream(
                url = capturedVideo.url,
                format = "mp4",
                isVideo = true,
                isMuxed = true,
                itag = capturedVideo.itag,
                bitrate = if (capturedVideo.itag == 22) 1800000 else 800000,
                userAgent = capturedVideo.userAgent.ifEmpty { WEB_UA },
                requiresCookies = true
            )
        }

        // Pair codecs properly: AVC video + AAC audio -> mp4; VP9 video + Opus audio -> webm
        if (capturedVideo.isVp9) {
            val opusAudio = StreamCaptureRegistry.getOpusAudioStreamEntry(videoId)
            if (opusAudio != null) {
                return ResolvedMediaStream(
                    url = capturedVideo.url,
                    format = "webm",
                    isVideo = true,
                    isMuxed = false,
                    itag = capturedVideo.itag,
                    bitrate = 1400000,
                    companionAudioUrl = opusAudio.url,
                    userAgent = capturedVideo.userAgent.ifEmpty { WEB_UA },
                    requiresCookies = true
                )
            }
        } else {
            val aacAudio = StreamCaptureRegistry.getAacAudioStreamEntry(videoId)
            if (aacAudio != null) {
                return ResolvedMediaStream(
                    url = capturedVideo.url,
                    format = "mp4",
                    isVideo = true,
                    isMuxed = false,
                    itag = capturedVideo.itag,
                    bitrate = 1500000,
                    companionAudioUrl = aacAudio.url,
                    userAgent = capturedVideo.userAgent.ifEmpty { WEB_UA },
                    requiresCookies = true
                )
            }
        }

        // If no compatible companion audio for adaptive stream, check for a muxed stream
        val muxedFallback = StreamCaptureRegistry.getBestMuxedVideoStream(videoId)
        if (!muxedFallback.isNullOrEmpty()) {
            return ResolvedMediaStream(
                url = muxedFallback,
                format = "mp4",
                isVideo = true,
                isMuxed = true,
                itag = 18,
                bitrate = 800000,
                userAgent = capturedVideo.userAgent.ifEmpty { WEB_UA },
                requiresCookies = true
            )
        }

        return null
    }

    private data class InnerTubeClientSpec(
        val clientName: String,
        val clientVersion: String,
        val clientId: String,
        val userAgent: String,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val osName: String? = null,
        val osVersion: String? = null,
        val androidSdkVersion: Int? = null,
        val embedUrl: String? = null
    )

    private fun queryInnerTubeApi(
        videoId: String,
        formatOption: DownloadFormatOption,
        spec: InnerTubeClientSpec
    ): ResolvedMediaStream? {
        try {
            val clientJson = JSONObject().apply {
                put("clientName", spec.clientName)
                put("clientVersion", spec.clientVersion)
                put("hl", "en")
                put("gl", "US")
                spec.deviceMake?.let { put("deviceMake", it) }
                spec.deviceModel?.let { put("deviceModel", it) }
                spec.osName?.let { put("osName", it) }
                spec.osVersion?.let { put("osVersion", it) }
                spec.androidSdkVersion?.let { put("androidSdkVersion", it) }
            }

            val contextJson = JSONObject().apply {
                put("client", clientJson)
                if (spec.embedUrl != null) {
                    put("thirdParty", JSONObject().apply {
                        put("embedUrl", spec.embedUrl)
                    })
                }
            }

            val payloadJson = JSONObject().apply {
                put("context", contextJson)
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }

            val requestBody = payloadJson.toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())

            val cookies = try {
                CookieManager.getInstance().getCookie("https://www.youtube.com") ?: ""
            } catch (_: Exception) { "" }

            val request = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .post(requestBody)
                .header("User-Agent", spec.userAgent)
                .header("X-YouTube-Client-Name", spec.clientId)
                .header("X-YouTube-Client-Version", spec.clientVersion)
                .header("Origin", "https://www.youtube.com")
                .apply {
                    if (cookies.isNotBlank() && spec.clientName.startsWith("TVHTML5")) {
                        header("Cookie", cookies)
                    }
                }
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    logWarn("InnerTube (${spec.clientName}) HTTP ${response.code}")
                    return null
                }

                val body = response.body?.string() ?: return null
                val json = JSONObject(body)
                val status = json.optJSONObject("playabilityStatus")?.optString("status")
                if (status != "OK") {
                    logWarn("InnerTube (${spec.clientName}) playabilityStatus=$status for $videoId")
                    return null
                }

                val streamingData = json.optJSONObject("streamingData") ?: return null
                val videoDetails = json.optJSONObject("videoDetails")
                val metaTitle = videoDetails?.optString("title")?.takeIf { it.isNotBlank() }
                val metaAuthor = videoDetails?.optString("author")?.takeIf { it.isNotBlank() }
                val metaDurationSec = videoDetails?.optString("lengthSeconds")?.toIntOrNull() ?: 0
                val metaThumb = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

                val formats = streamingData.optJSONArray("formats")
                val adaptiveFormats = streamingData.optJSONArray("adaptiveFormats")

                val selected = selectBestStreamFromArrays(
                    formats = formats,
                    adaptiveFormats = adaptiveFormats,
                    formatOption = formatOption,
                    userAgent = spec.userAgent,
                    requiresCookies = false
                ) ?: return null

                return selected.copy(
                    title = metaTitle,
                    author = metaAuthor,
                    durationSec = metaDurationSec,
                    thumbnailUrl = metaThumb
                )
            }
        } catch (e: Exception) {
            logError("Error in queryInnerTubeApi(${spec.clientName}): ${e.message}", e)
        }
        return null
    }

    private fun selectBestStreamFromArrays(
        formats: JSONArray?,
        adaptiveFormats: JSONArray?,
        formatOption: DownloadFormatOption,
        userAgent: String,
        requiresCookies: Boolean
    ): ResolvedMediaStream? {
        if (!formatOption.isVideo) {
            if (adaptiveFormats != null) {
                var aacUrl = ""
                var aacItag = 0
                var aacBitrate = 0
                var aacClen = 0L

                var webmUrl = ""
                var webmItag = 0
                var webmBitrate = 0
                var webmClen = 0L

                for (i in 0 until adaptiveFormats.length()) {
                    val f = adaptiveFormats.getJSONObject(i)
                    val itag = f.optInt("itag")
                    val mime = f.optString("mimeType", "").lowercase()
                    val url = f.optString("url", "")
                    val bitrate = f.optInt("bitrate", 0)
                    val clen = f.optLong("contentLength", 0L)

                    if (url.isEmpty() || !mime.startsWith("audio/")) continue

                    if (itag == 140 || mime.contains("audio/mp4")) {
                        if (itag == 140 || aacUrl.isEmpty() || bitrate > aacBitrate) {
                            aacUrl = url
                            aacItag = itag
                            aacBitrate = bitrate
                            aacClen = clen
                            if (itag == 140) break
                        }
                    } else if (mime.contains("audio/webm")) {
                        if (webmUrl.isEmpty() || bitrate > webmBitrate) {
                            webmUrl = url
                            webmItag = itag
                            webmBitrate = bitrate
                            webmClen = clen
                        }
                    }
                }

                if (aacUrl.isNotEmpty()) {
                    return ResolvedMediaStream(
                        url = StreamCaptureRegistry.sanitizeStreamUrl(aacUrl),
                        format = "m4a",
                        isVideo = false,
                        isMuxed = false,
                        itag = aacItag,
                        bitrate = aacBitrate,
                        contentLength = aacClen,
                        userAgent = userAgent,
                        requiresCookies = requiresCookies
                    )
                }
                if (webmUrl.isNotEmpty()) {
                    return ResolvedMediaStream(
                        url = StreamCaptureRegistry.sanitizeStreamUrl(webmUrl),
                        format = "webm",
                        isVideo = false,
                        isMuxed = false,
                        itag = webmItag,
                        bitrate = webmBitrate,
                        contentLength = webmClen,
                        userAgent = userAgent,
                        requiresCookies = requiresCookies
                    )
                }
            }
            // Fallback to muxed format if adaptive audio unavailable
            if (formats != null && formats.length() > 0) {
                for (i in 0 until formats.length()) {
                    val f = formats.getJSONObject(i)
                    val url = f.optString("url", "")
                    if (url.isNotEmpty()) {
                        return ResolvedMediaStream(
                            url = StreamCaptureRegistry.sanitizeStreamUrl(url),
                            format = "mp4",
                            isVideo = false,
                            isMuxed = true,
                            itag = f.optInt("itag"),
                            bitrate = f.optInt("bitrate", 128000),
                            userAgent = userAgent,
                            requiresCookies = requiresCookies
                        )
                    }
                }
            }
            return null
        }

        if (formatOption == DownloadFormatOption.VIDEO_360P) {
            // Prioritize muxed itag 18 (360p MP4 with audio)
            if (formats != null) {
                for (i in 0 until formats.length()) {
                    val f = formats.getJSONObject(i)
                    val itag = f.optInt("itag")
                    val url = f.optString("url", "")
                    if (url.isNotEmpty() && itag == 18) {
                        return ResolvedMediaStream(
                            url = StreamCaptureRegistry.sanitizeStreamUrl(url),
                            format = "mp4",
                            isVideo = true,
                            isMuxed = true,
                            itag = 18,
                            bitrate = f.optInt("bitrate", 800000),
                            contentLength = f.optLong("contentLength", 0L),
                            userAgent = userAgent,
                            requiresCookies = requiresCookies
                        )
                    }
                }
            }
        }

        if (formatOption == DownloadFormatOption.VIDEO_720P) {
            // 1. Direct muxed 720p MP4 (itag 22) if present
            if (formats != null) {
                for (i in 0 until formats.length()) {
                    val f = formats.getJSONObject(i)
                    val itag = f.optInt("itag")
                    val url = f.optString("url", "")
                    if (url.isNotEmpty() && itag == 22) {
                        return ResolvedMediaStream(
                            url = StreamCaptureRegistry.sanitizeStreamUrl(url),
                            format = "mp4",
                            isVideo = true,
                            isMuxed = true,
                            itag = 22,
                            bitrate = f.optInt("bitrate", 1800000),
                            contentLength = f.optLong("contentLength", 0L),
                            userAgent = userAgent,
                            requiresCookies = requiresCookies
                        )
                    }
                }
            }

            // 2. Adaptive AVC video (720p itag 136, fallback 480p itag 135, fallback 360p itag 134) + AAC audio (itag 140)
            if (adaptiveFormats != null) {
                var avc720Url = ""
                var avc480Url = ""
                var avc360Url = ""
                var aacUrl = ""

                var vp9720Url = ""
                var opusUrl = ""

                for (i in 0 until adaptiveFormats.length()) {
                    val f = adaptiveFormats.getJSONObject(i)
                    val itag = f.optInt("itag")
                    val mime = f.optString("mimeType", "").lowercase()
                    val quality = f.optString("qualityLabel", "")
                    val url = f.optString("url", "")
                    if (url.isEmpty()) continue

                    when {
                        itag == 136 || (mime.startsWith("video/mp4") && quality.startsWith("720p")) ->
                            avc720Url = url
                        itag == 135 || (mime.startsWith("video/mp4") && quality.startsWith("480p")) ->
                            avc480Url = url
                        itag == 134 || (mime.startsWith("video/mp4") && quality.startsWith("360p")) ->
                            avc360Url = url
                        itag == 140 || (mime.startsWith("audio/mp4") && aacUrl.isEmpty()) ->
                            aacUrl = url
                        itag == 247 || (mime.startsWith("video/webm") && quality.startsWith("720p")) ->
                            vp9720Url = url
                        itag == 251 || (mime.startsWith("audio/webm") && opusUrl.isEmpty()) ->
                            opusUrl = url
                    }
                }

                val bestAvcUrl = avc720Url.ifEmpty { avc480Url }.ifEmpty { avc360Url }
                val bestAvcItag = when {
                    avc720Url.isNotEmpty() -> 136
                    avc480Url.isNotEmpty() -> 135
                    else -> 134
                }
                if (bestAvcUrl.isNotEmpty() && aacUrl.isNotEmpty()) {
                    return ResolvedMediaStream(
                        url = StreamCaptureRegistry.sanitizeStreamUrl(bestAvcUrl),
                        format = "mp4",
                        isVideo = true,
                        isMuxed = false,
                        itag = bestAvcItag,
                        bitrate = 1500000,
                        companionAudioUrl = StreamCaptureRegistry.sanitizeStreamUrl(aacUrl),
                        userAgent = userAgent,
                        requiresCookies = requiresCookies
                    )
                }

                if (vp9720Url.isNotEmpty() && opusUrl.isNotEmpty()) {
                    return ResolvedMediaStream(
                        url = StreamCaptureRegistry.sanitizeStreamUrl(vp9720Url),
                        format = "webm",
                        isVideo = true,
                        isMuxed = false,
                        itag = 247,
                        bitrate = 1400000,
                        companionAudioUrl = StreamCaptureRegistry.sanitizeStreamUrl(opusUrl),
                        userAgent = userAgent,
                        requiresCookies = requiresCookies
                    )
                }
            }
        }

        // 3. Fallback to any muxed MP4 in formats (itag 18 or any valid muxed stream)
        if (formats != null) {
            for (i in 0 until formats.length()) {
                val f = formats.getJSONObject(i)
                val itag = f.optInt("itag")
                val url = f.optString("url", "")
                if (url.isNotEmpty() && (itag == 18 || itag == 22 || f.optString("mimeType").contains("mp4"))) {
                    return ResolvedMediaStream(
                        url = StreamCaptureRegistry.sanitizeStreamUrl(url),
                        format = "mp4",
                        isVideo = true,
                        isMuxed = true,
                        itag = itag,
                        bitrate = f.optInt("bitrate", 800000),
                        contentLength = f.optLong("contentLength", 0L),
                        userAgent = userAgent,
                        requiresCookies = requiresCookies
                    )
                }
            }
        }

        return null
    }

    /**
     * Scrapes YouTube Watch Page HTML with WebView session cookies using balanced-brace JSON extraction.
     */
    private fun scrapeWatchPageStreams(videoId: String, formatOption: DownloadFormatOption): ResolvedMediaStream? {
        try {
            val cookies = try {
                CookieManager.getInstance().getCookie("https://www.youtube.com") ?: ""
            } catch (_: Exception) { "" }

            val request = Request.Builder()
                .url("https://www.youtube.com/watch?v=$videoId")
                .header("User-Agent", WEB_UA)
                .header("Accept-Language", "en-US,en;q=0.9")
                .apply {
                    if (cookies.isNotBlank()) header("Cookie", cookies)
                }
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val html = response.body?.string() ?: return null
                val jsonStr = extractJsonObjectAfter(html, "ytInitialPlayerResponse") ?: return null
                val json = JSONObject(jsonStr)
                val sd = json.optJSONObject("streamingData") ?: return null

                val formats = sd.optJSONArray("formats")
                val adaptive = sd.optJSONArray("adaptiveFormats")
                val selected = selectBestStreamFromArrays(
                    formats = formats,
                    adaptiveFormats = adaptive,
                    formatOption = formatOption,
                    userAgent = WEB_UA,
                    requiresCookies = true
                ) ?: return null

                val vd = json.optJSONObject("videoDetails")
                return selected.copy(
                    title = vd?.optString("title")?.takeIf { it.isNotBlank() },
                    author = vd?.optString("author")?.takeIf { it.isNotBlank() },
                    durationSec = vd?.optString("lengthSeconds")?.toIntOrNull() ?: 0,
                    thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                )
            }
        } catch (e: Exception) {
            logWarn("Watch page scrape failed: ${e.message}")
        }
        return null
    }

    /**
     * Safely extracts a complete JSON object assigned to [marker] (e.g. "ytInitialPlayerResponse")
     * using string-aware balanced-brace scanning instead of fragile regex.
     */
    internal fun extractJsonObjectAfter(html: String, marker: String): String? {
        val markerIdx = html.indexOf(marker)
        if (markerIdx == -1) return null
        val startIdx = html.indexOf('{', markerIdx)
        if (startIdx == -1) return null

        var depth = 0
        var inString = false
        var escaped = false

        for (i in startIdx until html.length) {
            val ch = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inString) {
                if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return html.substring(startIdx, i + 1)
                    }
                }
            }
        }
        return null
    }
}
