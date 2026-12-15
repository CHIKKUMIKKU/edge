package com.snagly.browser

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class DrmException : IOException("This video is DRM-protected and can't be downloaded")

object Downloader {
    const val SEG_CONNECTIONS = 8
    const val FILE_CONNECTIONS = 6
    const val MAX_RETRIES = 6
    private const val CHUNK = 4L * 1024 * 1024

    data class Output(val file: File, val ext: String, val mime: String)

    private class Item(val url: String, val range: LongRange?, val key: Hls.Key?, val seq: Long)

    suspend fun download(
        dir: File, q: Quality, rc0: ReqCtx,
        status: (String) -> Unit, progress: (Float) -> Unit
    ): Output {
        dir.mkdirs()
        val rc = if (!q.ref.isNullOrEmpty()) rc0.copy(referer = q.ref) else rc0
        return when (q.kind) {
            Kind.FILE -> {
                val f = File(dir, "video.mp4")
                downloadFile(q.url, rc, f, progress)
                Output(f, "mp4", "video/mp4")
            }
            Kind.HLS -> hls(dir, q, rc, status, progress)
            Kind.DASH -> dash(dir, q, rc, status, progress)
        }
    }

    // ---------------------------------------------------------------- HLS
    private suspend fun hls(dir: File, q: Quality, rc: ReqCtx, status: (String) -> Unit, progress: (Float) -> Unit): Output {
        var mediaUrl = q.url
        var text = Net.text(mediaUrl, rc)
        if (Hls.isMaster(text)) {
            val m = Hls.parseMaster(text, mediaUrl)!!
            if (m.drm) throw DrmException()
            mediaUrl = m.variants.first().url
            text = Net.text(mediaUrl, rc)
        }
        val media = Hls.parseMedia(text, mediaUrl)
        if (media.drm) throw DrmException()
        if (media.segs.isEmpty()) throw IOException("Playlist has no segments")
        if (!media.endlist) throw IOException("Live streams are not supported")

        val hasAudio = q.audioUrl != null
        val vShare = if (hasAudio) 0.85f else 1f
        val vFile = File(dir, "video.bin")
        fetchAll(hlsItems(media), rc, File(dir, "vparts"), vFile) { progress(it * vShare) }

        var aFile: File? = null
        if (hasAudio) {
            val at = Net.text(q.audioUrl!!, rc)
            val am = Hls.parseMedia(at, q.audioUrl)
            if (am.drm) throw DrmException()
            aFile = File(dir, "audio.bin")
            fetchAll(hlsItems(am), rc, File(dir, "aparts"), aFile) { progress(vShare + it * (1f - vShare)) }
        }

        status("Converting to MP4…")
        val out = File(dir, "out.mp4")
        if (Remux.toMp4(vFile, aFile, out)) return Output(out, "mp4", "video/mp4")
        // Could not remux: keep the raw stream. TS segments play fine as .ts, fMP4 as .mp4.
        val fmp4 = media.segs.any { it.map != null }
        return if (fmp4) Output(vFile, "mp4", "video/mp4") else Output(vFile, "ts", "video/mp2t")
    }

    private fun hlsItems(media: Hls.Media): List<Item> {
        val items = ArrayList<Item>()
        var lastMap: String? = null
        for (s in media.segs) {
            val m = s.map
            if (m != null && m.url != lastMap) {
                items += Item(m.url, m.range, null, 0)
                lastMap = m.url
            }
            items += Item(s.url, s.range, s.key, s.seq)
        }
        return items
    }

    // ---------------------------------------------------------------- DASH
    private suspend fun dash(dir: File, q: Quality, rc: ReqCtx, status: (String) -> Unit, progress: (Float) -> Unit): Output {
        val mpd = Dash.parse(Net.text(q.url, rc), q.url)
        if (mpd.dynamic) throw IOException("Live streams are not supported")
        if (mpd.drm) throw DrmException()
        val v = mpd.reps.firstOrNull { !it.isAudio && it.id == q.videoRep } ?: throw IOException("Video track not found")
        val a = q.audioRep?.let { id -> mpd.reps.firstOrNull { it.isAudio && it.id == id } }
        val share = if (a != null) 0.8f else 1f
        val vFile = File(dir, "video.bin")
        dashRep(v, mpd.durationSec, rc, File(dir, "vparts"), vFile) { progress(it * share) }
        var aFile: File? = null
        if (a != null) {
            aFile = File(dir, "audio.bin")
            dashRep(a, mpd.durationSec, rc, File(dir, "aparts"), aFile) { progress(share + it * (1f - share)) }
        }
        status("Merging audio + video…")
        val out = File(dir, "out.mp4")
        if (Remux.toMp4(vFile, aFile, out)) return Output(out, "mp4", "video/mp4")
        return Output(vFile, "mp4", "video/mp4")   // fragmented MP4 (video only if merge failed)
    }

    private suspend fun dashRep(rep: Dash.Rep, total: Double, rc: ReqCtx, parts: File, out: File, progress: (Float) -> Unit) {
        val segs = Dash.segments(rep, total)
        if (segs == null) {
            downloadFile(rep.baseUrl, rc, out, progress)
            return
        }
        val items = ArrayList<Item>()
        segs.first?.let { items += Item(it, null, null, 0) }
        segs.second.forEachIndexed { i, u -> items += Item(u, null, null, i.toLong()) }
        if (items.isEmpty()) throw IOException("No segments found")
        fetchAll(items, rc, parts, out, progress)
    }

    // ---------------------------------------------------------------- segments
    private suspend fun fetchAll(items: List<Item>, rc: ReqCtx, parts: File, out: File, progress: (Float) -> Unit) = coroutineScope {
        parts.mkdirs()
        val sem = Semaphore(SEG_CONNECTIONS)
        val done = AtomicInteger(0)
        val keys = ConcurrentHashMap<String, ByteArray>()
        items.mapIndexed { i, it ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    var lastErr: Exception? = null
                    var ok = false
                    for (attempt in 0 until MAX_RETRIES) {
                        ensureActive()
                        try {
                            var data = Net.bytes(it.url, rc, it.range?.let { r -> "bytes=${r.first}-${r.last}" })
                            val k = it.key
                            if (k != null) {
                                val keyBytes = keys[k.uri] ?: Net.bytes(k.uri, rc).also { b -> keys[k.uri] = b }
                                data = decrypt(data, keyBytes, k.iv, it.seq)
                            }
                            File(parts, "$i").writeBytes(data)
                            ok = true
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            lastErr = e
                            delay(400L * (attempt + 1))
                        }
                    }
                    if (!ok) throw IOException("Segment ${i + 1}/${items.size} failed: ${lastErr?.message}")
                    progress(done.incrementAndGet().toFloat() / items.size)
                }
            }
        }.awaitAll()
        out.outputStream().buffered(256 * 1024).use { o ->
            for (i in items.indices) {
                val p = File(parts, "$i")
                p.inputStream().use { it.copyTo(o, 256 * 1024) }
                p.delete()
            }
        }
        parts.delete()
    }

    private fun decrypt(data: ByteArray, key: ByteArray, ivHex: String?, seq: Long): ByteArray {
        val iv = ByteArray(16)
        if (ivHex != null) {
            val h = ivHex.removePrefix("0x").removePrefix("0X").padStart(32, '0')
            for (i in 0 until 16) iv[i] = h.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        } else {
            ByteBuffer.wrap(iv).putLong(8, seq)
        }
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }

    // ---------------------------------------------------------------- plain files
    private suspend fun downloadFile(url: String, rc: ReqCtx, out: File, progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        var total = 0L
        var ranged = false
        Net.call(url, rc, "bytes=0-0").use { r ->
            if (r.code == 206) {
                total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: 0L
                ranged = total > 0
            } else if (r.isSuccessful) {
                total = r.body?.contentLength() ?: 0L
            } else throw IOException("HTTP ${r.code}")
        }
        if (ranged && total > CHUNK) parallelFile(url, rc, out, total, progress) else singleFile(url, rc, out, total, progress)
    }

    private suspend fun singleFile(url: String, rc: ReqCtx, out: File, total: Long, progress: (Float) -> Unit) {
        Net.call(url, rc).use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val len = if (total > 0) total else r.body?.contentLength() ?: 0L
            var read = 0L
            r.body!!.byteStream().use { input ->
                out.outputStream().buffered(256 * 1024).use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        read += n
                        if (len > 0) progress(read.toFloat() / len)
                    }
                }
            }
        }
    }

    private suspend fun parallelFile(url: String, rc: ReqCtx, out: File, total: Long, progress: (Float) -> Unit) = coroutineScope {
        val raf = RandomAccessFile(out, "rw")
        try {
            raf.setLength(total)
            val ch = raf.channel
            val chunks = ((total + CHUNK - 1) / CHUNK).toInt()
            val next = AtomicInteger(0)
            val got = AtomicLong(0)
            (0 until FILE_CONNECTIONS).map {
                async(Dispatchers.IO) {
                    while (true) {
                        ensureActive()
                        val i = next.getAndIncrement()
                        if (i >= chunks) break
                        val start = i * CHUNK
                        val end = minOf(total - 1, start + CHUNK - 1)
                        var ok = false
                        var err: Exception? = null
                        for (attempt in 0 until MAX_RETRIES) {
                            try {
                                val data = Net.bytes(url, rc, "bytes=$start-$end")
                                if (data.size.toLong() != end - start + 1) throw IOException("Short read")
                                val bb = ByteBuffer.wrap(data)
                                var pos = start
                                while (bb.hasRemaining()) pos += ch.write(bb, pos)
                                got.addAndGet(data.size.toLong())
                                progress(got.get().toFloat() / total)
                                ok = true
                                break
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                err = e; delay(400L * (attempt + 1))
                            }
                        }
                        if (!ok) throw IOException("Chunk $i failed: ${err?.message}")
                    }
                }
            }.awaitAll()
        } finally {
            raf.close()
        }
    }
}
