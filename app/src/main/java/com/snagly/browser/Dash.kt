package com.snagly.browser

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil

/** Minimal MPEG-DASH support: SegmentTemplate (Number/Time/Timeline) and single-file BaseURL representations. */
object Dash {
    data class Rep(
        val id: String, val bandwidth: Long, val width: Int, val height: Int,
        val isAudio: Boolean, val lang: String,
        val baseUrl: String,                 // resolved BaseURL chain
        val template: Template?, val protectedContent: Boolean
    )
    data class Template(
        val init: String?, val media: String?, val start: Long, val timescale: Long,
        val duration: Long, val timeline: List<Triple<Long, Long, Int>>?  // (t, d, r)
    )
    data class Mpd(val reps: List<Rep>, val durationSec: Double, val dynamic: Boolean, val drm: Boolean)

    private fun children(e: Element, name: String): List<Element> {
        val out = ArrayList<Element>()
        var n: Node? = e.firstChild
        while (n != null) {
            if (n is Element && (n.localName ?: n.nodeName).substringAfter(':') == name) out += n
            n = n.nextSibling
        }
        return out
    }

    private fun parseDuration(s: String?): Double {
        if (s.isNullOrEmpty()) return 0.0
        val m = Regex("P(?:(\\d+)D)?T?(?:(\\d+(?:\\.\\d+)?)H)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?").matchEntire(s) ?: return 0.0
        val g = m.groupValues
        return (g[1].toDoubleOrNull() ?: 0.0) * 86400 + (g[2].toDoubleOrNull() ?: 0.0) * 3600 +
            (g[3].toDoubleOrNull() ?: 0.0) * 60 + (g[4].toDoubleOrNull() ?: 0.0)
    }

    private fun template(e: Element?): Template? {
        e ?: return null
        val tl = children(e, "SegmentTimeline").firstOrNull()?.let { t ->
            children(t, "S").map {
                Triple(it.getAttribute("t").toLongOrNull() ?: -1L, it.getAttribute("d").toLongOrNull() ?: 0L, it.getAttribute("r").toIntOrNull() ?: 0)
            }
        }
        return Template(
            init = e.getAttribute("initialization").ifEmpty { null },
            media = e.getAttribute("media").ifEmpty { null },
            start = e.getAttribute("startNumber").toLongOrNull() ?: 1L,
            timescale = e.getAttribute("timescale").toLongOrNull() ?: 1L,
            duration = e.getAttribute("duration").toLongOrNull() ?: 0L,
            timeline = tl
        )
    }

    private fun baseOf(e: Element, parent: String): String {
        val b = children(e, "BaseURL").firstOrNull()?.textContent?.trim()
        return if (b.isNullOrEmpty()) parent else Net.resolve(parent, b)
    }

    fun parse(xml: String, mpdUrl: String): Mpd {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        val root = f.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray())).documentElement
        val dynamic = root.getAttribute("type") == "dynamic"
        var total = parseDuration(root.getAttribute("mediaPresentationDuration"))
        val mpdBase = baseOf(root, mpdUrl)
        val reps = ArrayList<Rep>()
        var drm = false
        val period = children(root, "Period").firstOrNull() ?: return Mpd(emptyList(), total, dynamic, false)
        if (total <= 0) total = parseDuration(period.getAttribute("duration"))
        val periodBase = baseOf(period, mpdBase)
        for (aset in children(period, "AdaptationSet")) {
            val asBase = baseOf(aset, periodBase)
            val asProt = children(aset, "ContentProtection").any {
                !it.getAttribute("schemeIdUri").lowercase().contains("mp4protection") &&
                    !it.getAttribute("schemeIdUri").lowercase().contains("mpeg:dash:mp4protection")
            }
            val mime = (aset.getAttribute("mimeType") + aset.getAttribute("contentType")).lowercase()
            val asTpl = template(children(aset, "SegmentTemplate").firstOrNull())
            for (r in children(aset, "Representation")) {
                val rMime = (r.getAttribute("mimeType") + " " + mime).lowercase()
                val isAudio = rMime.contains("audio")
                val isVideo = rMime.contains("video")
                if (!isAudio && !isVideo) continue
                val prot = asProt || children(r, "ContentProtection").any {
                    !it.getAttribute("schemeIdUri").lowercase().contains("mp4protection")
                }
                if (prot) drm = true
                reps += Rep(
                    id = r.getAttribute("id"),
                    bandwidth = r.getAttribute("bandwidth").toLongOrNull() ?: 0L,
                    width = (r.getAttribute("width").ifEmpty { aset.getAttribute("width") }).toIntOrNull() ?: 0,
                    height = (r.getAttribute("height").ifEmpty { aset.getAttribute("height") }).toIntOrNull() ?: 0,
                    isAudio = isAudio,
                    lang = aset.getAttribute("lang"),
                    baseUrl = baseOf(r, asBase),
                    template = template(children(r, "SegmentTemplate").firstOrNull()) ?: asTpl,
                    protectedContent = prot
                )
            }
        }
        return Mpd(reps, total, dynamic, drm)
    }

    private fun fill(tpl: String, rep: Rep, number: Long, time: Long): String {
        return Regex("\\$(RepresentationID|Number|Bandwidth|Time)(%0(\\d+)d)?\\$|\\$\\$").replace(tpl) { m ->
            if (m.value == "$$") return@replace "$"
            val v: String = when (m.groupValues[1]) {
                "RepresentationID" -> rep.id
                "Bandwidth" -> rep.bandwidth.toString()
                "Number" -> number.toString()
                else -> time.toString()
            }
            val w = m.groupValues[3].toIntOrNull()
            if (w != null && m.groupValues[1] != "RepresentationID") v.padStart(w, '0') else v
        }
    }

    /** Returns (initUrl?, segmentUrls) or null when the rep is a plain single file. */
    fun segments(rep: Rep, totalSec: Double): Pair<String?, List<String>>? {
        val t = rep.template ?: return null
        val media = t.media ?: return null
        val init = t.init?.let { Net.resolve(rep.baseUrl, fill(it, rep, t.start, 0)) }
        val out = ArrayList<String>()
        if (t.timeline != null) {
            var num = t.start
            var time = 0L
            for ((st, d, r) in t.timeline) {
                if (st >= 0) time = st
                repeat(r + 1) {
                    out += Net.resolve(rep.baseUrl, fill(media, rep, num, time))
                    num++; time += d
                }
            }
        } else {
            if (t.duration <= 0 || totalSec <= 0) return Pair(init, emptyList())
            val count = ceil(totalSec * t.timescale / t.duration).toInt()
            for (i in 0 until count) {
                val num = t.start + i
                out += Net.resolve(rep.baseUrl, fill(media, rep, num, i.toLong() * t.duration))
            }
        }
        return Pair(init, out)
    }
}
