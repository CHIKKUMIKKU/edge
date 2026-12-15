package com.snagly.browser

/** HLS playlist parsing (master + media), ported from the extension's logic. */
object Hls {
    data class Variant(
        val url: String, val bandwidth: Long, val width: Int, val height: Int,
        val audioGroup: String?, val fps: Double
    )
    data class AudioMedia(val url: String, val name: String, val def: Boolean)
    data class Master(val variants: List<Variant>, val audio: Map<String, List<AudioMedia>>, val drm: Boolean)

    data class Key(val uri: String, val iv: String?)
    data class MapInit(val url: String, val range: LongRange?)
    data class Seg(
        val url: String, val dur: Double, val seq: Long,
        val key: Key?, val map: MapInit?, val range: LongRange?
    )
    data class Media(val segs: List<Seg>, val endlist: Boolean, val drm: Boolean, val total: Double)

    private val attrRe = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")

    private fun attrs(s: String): Map<String, String> {
        val m = HashMap<String, String>()
        for (x in attrRe.findAll(s)) m[x.groupValues[1]] = x.groupValues[2].trim('"')
        return m
    }

    private fun lines(t: String) = t.replace("\r", "").split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun keyKind(a: Map<String, String>): String {
        val method = (a["METHOD"] ?: "NONE").uppercase()
        val fmt = (a["KEYFORMAT"] ?: "identity").lowercase()
        return when {
            method == "NONE" -> "none"
            method == "AES-128" && fmt == "identity" && !a["URI"].isNullOrEmpty() -> "aes"
            else -> "drm"   // SAMPLE-AES / Widevine / FairPlay: not downloadable
        }
    }

    fun isMaster(t: String) = t.contains("#EXT-X-STREAM-INF")

    fun parseMaster(text: String, base: String): Master? {
        if (!isMaster(text)) return null
        val ls = lines(text)
        val variants = ArrayList<Variant>()
        val audio = HashMap<String, MutableList<AudioMedia>>()
        var drm = false
        var i = 0
        while (i < ls.size) {
            val l = ls[i]
            when {
                l.startsWith("#EXT-X-MEDIA:") -> {
                    val a = attrs(l.removePrefix("#EXT-X-MEDIA:"))
                    if (a["TYPE"] == "AUDIO" && !a["URI"].isNullOrEmpty()) {
                        audio.getOrPut(a["GROUP-ID"] ?: "") { mutableListOf() }.add(
                            AudioMedia(Net.resolve(base, a["URI"]!!), a["NAME"] ?: a["LANGUAGE"] ?: "Audio", a["DEFAULT"] == "YES")
                        )
                    }
                }
                l.startsWith("#EXT-X-SESSION-KEY:") -> {
                    if (keyKind(attrs(l.removePrefix("#EXT-X-SESSION-KEY:"))) == "drm") drm = true
                }
                l.startsWith("#EXT-X-STREAM-INF:") -> {
                    val a = attrs(l.removePrefix("#EXT-X-STREAM-INF:"))
                    var j = i + 1
                    while (j < ls.size && ls[j].startsWith("#")) j++
                    if (j >= ls.size) break
                    val res = a["RESOLUTION"]?.split("x")?.mapNotNull { it.toIntOrNull() }
                    variants += Variant(
                        url = Net.resolve(base, ls[j]),
                        bandwidth = (a["AVERAGE-BANDWIDTH"] ?: a["BANDWIDTH"])?.toLongOrNull() ?: 0,
                        width = res?.getOrNull(0) ?: 0,
                        height = res?.getOrNull(1) ?: 0,
                        audioGroup = a["AUDIO"],
                        fps = a["FRAME-RATE"]?.toDoubleOrNull() ?: 0.0
                    )
                    i = j
                }
            }
            i++
        }
        variants.sortWith(compareByDescending<Variant> { it.height }.thenByDescending { it.bandwidth })
        return Master(variants, audio, drm)
    }

    private fun byteRange(s: String): Pair<Long, Long?> {
        val p = s.split("@")
        return Pair(p[0].toLongOrNull() ?: 0L, p.getOrNull(1)?.toLongOrNull())
    }

    fun parseMedia(text: String, base: String): Media {
        var seq = 0L
        var dur = 0.0
        var key: Key? = null
        var map: MapInit? = null
        var pendingRange: Pair<Long, Long?>? = null
        val nextOffset = HashMap<String, Long>()
        var endlist = false
        var drm = false
        var total = 0.0
        val segs = ArrayList<Seg>()
        for (l in lines(text)) {
            if (!l.startsWith("#")) {
                val url = Net.resolve(base, l)
                var range: LongRange? = null
                pendingRange?.let { (len, off) ->
                    val start = off ?: nextOffset[url] ?: 0L
                    range = start until (start + len)
                    nextOffset[url] = start + len
                }
                pendingRange = null
                segs += Seg(url, dur, seq++, key, map, range)
                total += dur
                dur = 0.0
                continue
            }
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0L
                l.startsWith("#EXTINF:") -> dur = l.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                l == "#EXT-X-ENDLIST" -> endlist = true
                l.startsWith("#EXT-X-KEY:") -> {
                    val a = attrs(l.removePrefix("#EXT-X-KEY:"))
                    when (keyKind(a)) {
                        "none" -> key = null
                        "aes" -> key = Key(Net.resolve(base, a["URI"]!!), a["IV"])
                        else -> drm = true
                    }
                }
                l.startsWith("#EXT-X-MAP:") -> {
                    val a = attrs(l.removePrefix("#EXT-X-MAP:"))
                    val r = a["BYTERANGE"]?.let { byteRange(it) }
                    map = MapInit(
                        Net.resolve(base, a["URI"] ?: ""),
                        r?.let { (len, off) -> (off ?: 0L) until ((off ?: 0L) + len) }
                    )
                }
                l.startsWith("#EXT-X-BYTERANGE:") -> pendingRange = byteRange(l.substringAfter(':'))
            }
        }
        return Media(segs, endlist, drm, total)
    }
}
