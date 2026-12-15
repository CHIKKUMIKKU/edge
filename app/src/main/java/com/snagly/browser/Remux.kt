package com.snagly.browser

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** Re-wraps downloaded TS / fragmented-MP4 data (and merges separate audio) into a normal .mp4 without re-encoding. */
object Remux {
    private class Src(val ex: MediaExtractor, val trackOut: Int)

    /** @return true on success. Caller keeps the original file when this returns false. */
    fun toMp4(video: File, audio: File?, out: File): Boolean {
        val extractors = ArrayList<MediaExtractor>()
        var muxerRef: MediaMuxer? = null
        var started = false
        try {
            val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxerRef = muxer
            val srcs = ArrayList<Src>()
            var haveVideo = false
            var haveAudio = false

            fun addFrom(file: File, wantVideo: Boolean, wantAudio: Boolean) {
                val ex = MediaExtractor()
                ex.setDataSource(file.absolutePath)
                extractors += ex
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    val take = when {
                        mime.startsWith("video/") && wantVideo && !haveVideo -> { haveVideo = true; true }
                        mime.startsWith("audio/") && wantAudio && !haveAudio -> { haveAudio = true; true }
                        else -> false
                    }
                    if (take) {
                        ex.selectTrack(i)
                        srcs += Src(ex, muxer.addTrack(f))
                    }
                }
            }
            addFrom(video, wantVideo = true, wantAudio = audio == null)
            if (audio != null) addFrom(audio, wantVideo = false, wantAudio = true)
            if (srcs.isEmpty()) return false

            muxer.start(); started = true
            val buf = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            // Interleave by timestamp so players can seek smoothly.
            val done = BooleanArray(srcs.size)
            while (true) {
                var pick = -1
                var best = Long.MAX_VALUE
                for (i in srcs.indices) {
                    if (done[i]) continue
                    val t = srcs[i].ex.sampleTime
                    if (t < 0) { done[i] = true; continue }
                    if (t < best) { best = t; pick = i }
                }
                if (pick < 0) break
                val s = srcs[pick]
                buf.clear()
                val size = s.ex.readSampleData(buf, 0)
                if (size < 0) { done[pick] = true; continue }
                info.set(0, size, s.ex.sampleTime, if (s.ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(s.trackOut, buf, info)
                s.ex.advance()
            }
            return out.length() > 0
        } catch (_: Throwable) {
            return false
        } finally {
            extractors.forEach { runCatching { it.release() } }
            muxerRef?.let { m ->
                if (started) runCatching { m.stop() }
                runCatching { m.release() }
            }
        }
    }
}
