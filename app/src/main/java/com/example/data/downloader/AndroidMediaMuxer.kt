package com.example.data.downloader

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * Robust Android media muxer using android.media.MediaMuxer and MediaExtractor.
 * Combines separate video-only (H.264/AVC or VP9) and audio-only (AAC or Opus) streams
 * into a single playable video file with synchronized audio, without re-encoding.
 *
 * Employs chronological sample interleaving to prevent libstagefright buffer overflows
 * and timestamp inversion errors common across Android OEMs.
 */
object AndroidMediaMuxer {

    private const val TAG = "AndroidMediaMuxer"

    fun mux(videoFile: File, audioFile: File, outputFile: File): Boolean {
        if (!videoFile.exists() || videoFile.length() < 4 * 1024L) {
            Log.e(TAG, "Video file missing or too small (${videoFile.length()} bytes)")
            return false
        }
        if (!audioFile.exists() || audioFile.length() < 4 * 1024L) {
            Log.e(TAG, "Audio file missing or too small (${audioFile.length()} bytes)")
            return false
        }

        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null

        try {
            Log.i(TAG, "Starting muxing: video=${videoFile.name} (${videoFile.length()} bytes), audio=${audioFile.name} (${audioFile.length()} bytes)")

            videoExtractor = MediaExtractor().apply {
                setDataSource(videoFile.absolutePath)
            }
            audioExtractor = MediaExtractor().apply {
                setDataSource(audioFile.absolutePath)
            }

            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val format = videoExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = format
                    Log.i(TAG, "Found video track $i: mime=$mime")
                    break
                }
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until audioExtractor.trackCount) {
                val format = audioExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    Log.i(TAG, "Found audio track $i: mime=$mime")
                    break
                }
            }

            if (videoTrackIndex == -1 || videoFormat == null) {
                Log.e(TAG, "No valid video track found in ${videoFile.name}")
                return false
            }
            if (audioTrackIndex == -1 || audioFormat == null) {
                Log.e(TAG, "No valid audio track found in ${audioFile.name}")
                return false
            }

            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME)?.lowercase() ?: ""
            val audioMime = audioFormat.getString(MediaFormat.KEY_MIME)?.lowercase() ?: ""

            Log.i(TAG, "Muxing formats: video=$videoMime, audio=$audioMime")

            val isWebmPair = (videoMime.contains("vp9") || videoMime.contains("vp8")) &&
                (audioMime.contains("opus") || audioMime.contains("vorbis"))
            val isMp4Pair = (videoMime.contains("avc") || videoMime.contains("hevc") || videoMime.contains("mp4v")) &&
                (audioMime.contains("mp4a") || audioMime.contains("aac"))

            val outputFormat = when {
                isWebmPair -> {
                    Log.i(TAG, "Using MUXER_OUTPUT_WEBM format for VP8/VP9 + Opus/Vorbis tracks")
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                }
                isMp4Pair -> {
                    Log.i(TAG, "Using MUXER_OUTPUT_MPEG_4 format for AVC/HEVC + AAC tracks")
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                }
                else -> {
                    Log.e(TAG, "Incompatible codec pair for MediaMuxer: video=$videoMime, audio=$audioMime")
                    return false
                }
            }

            if (outputFile.exists()) {
                outputFile.delete()
            }

            muxer = MediaMuxer(outputFile.absolutePath, outputFormat)
            val muxerVideoTrack = muxer.addTrack(videoFormat)
            val muxerAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val videoMaxInput = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else 0
            val audioMaxInput = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else 0
            val initialBufferSize = maxOf(2 * 1024 * 1024, videoMaxInput, audioMaxInput)
            var buffer = ByteBuffer.allocate(initialBufferSize)
            val bufferInfo = MediaCodec.BufferInfo()

            videoExtractor.selectTrack(videoTrackIndex)
            audioExtractor.selectTrack(audioTrackIndex)

            var videoSamplesWritten = 0
            var audioSamplesWritten = 0

            var hasMoreVideo = videoExtractor.sampleTime >= 0L
            var hasMoreAudio = audioExtractor.sampleTime >= 0L

            // Interleaved reading: write samples in chronological order of presentation time
            while (hasMoreVideo || hasMoreAudio) {
                val videoTime = if (hasMoreVideo) videoExtractor.sampleTime else Long.MAX_VALUE
                val audioTime = if (hasMoreAudio) audioExtractor.sampleTime else Long.MAX_VALUE

                if (hasMoreVideo && videoTime < 0L) {
                    hasMoreVideo = false
                    continue
                }
                if (hasMoreAudio && audioTime < 0L) {
                    hasMoreAudio = false
                    continue
                }

                val pickVideo = hasMoreVideo && (!hasMoreAudio || videoTime <= audioTime)
                val activeExtractor = if (pickVideo) videoExtractor else audioExtractor
                val targetTrack = if (pickVideo) muxerVideoTrack else muxerAudioTrack

                val expectedSize = activeExtractor.sampleSize
                if (expectedSize > buffer.capacity()) {
                    buffer = ByteBuffer.allocate(expectedSize.toInt() + 65536)
                }
                buffer.clear()

                val sampleSize = activeExtractor.readSampleData(buffer, 0)
                if (sampleSize < 0) {
                    if (pickVideo) hasMoreVideo = false else hasMoreAudio = false
                } else {
                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = activeExtractor.sampleTime.coerceAtLeast(0L)
                    @Suppress("DEPRECATION")
                    val rawFlags = activeExtractor.sampleFlags
                    bufferInfo.flags = if ((rawFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(targetTrack, buffer, bufferInfo)
                    if (pickVideo) videoSamplesWritten++ else audioSamplesWritten++
                    val advanced = activeExtractor.advance()
                    if (!advanced) {
                        if (pickVideo) hasMoreVideo = false else hasMoreAudio = false
                    }
                }
            }

            Log.i(TAG, "Muxed $videoSamplesWritten video frames and $audioSamplesWritten audio frames successfully")

            muxer.stop()
            muxer.release()
            muxer = null

            val outputSize = outputFile.length()
            Log.i(TAG, "Muxing complete! Output file created: ${outputFile.name} ($outputSize bytes)")
            return videoSamplesWritten > 0 && audioSamplesWritten > 0 && outputSize > 4 * 1024L
        } catch (e: Exception) {
            Log.e(TAG, "Error during media muxing: ${e.message}", e)
            if (outputFile.exists()) outputFile.delete()
            return false
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            try { videoExtractor?.release() } catch (_: Throwable) {}
            try { audioExtractor?.release() } catch (_: Throwable) {}
        }
    }
}
