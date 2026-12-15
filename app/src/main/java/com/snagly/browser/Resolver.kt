package com.snagly.browser

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaMetadataRetriever
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONTokener
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.min
import kotlin.math.roundToInt

/** Collects media URLs seen by a WebView (the same idea as the extension's webRequest listener). */
class Sniffer(private val ua: () -> String) {
    val items = CopyOnWriteArrayList<Sniffed>()
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var onChange: (() -> Unit)? = null

    fun reset() { items.clear(); seen.clear(); onChange?.invoke() }

    fun confirmed(): List<Sniffed> = items.filter { it.confirmed }

    /** [force] = URL came from a <video> tag (no extension needed, but must pass the size/type probe). */
    fun report(url: String, referer: String, force: Boolean = false) {
        val kind = Detect.classify(url) ?: if (force && url.startsWith("http", true)) Kind.FILE else return
        if (Detect.isNoise(url, kind)) return
        val key = if (kind == Kind.FILE) url.substringBefore('?') else url.substringBefore('#')
        if (!seen.add(key)) return
        val s = Sniffed(url, kind, referer)
        items += s
        if (kind == Kind.FILE) probe(s) else onChange?.invoke()
    }

    private fun probe(s: Sniffed) {
        scope.launch {
            val ok = try {
                Net.call(s.url, ReqCtx(s.referer, ua()), "bytes=0-0").use { r ->
                    if (!r.isSuccessful) false else {
                        val ct = (r.header("Content-Type") ?: "").lowercase()
                        val total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                            ?: r.body?.contentLength()?.takeIf { it > 0 } ?: 0L
                        s.size = total
                        val typeOk = ct.startsWith("video/") || ct.contains("mp4") || ct.contains("octet-stream") || ct.contains("matroska")
                        typeOk && (total == 0L || total >= Detect.MIN_FILE_BYTES)
                    }
                }
            } catch (_: Exception) { false }
            if (ok) s.confirmed = true else items.remove(s)
            onChange?.invoke()
        }
    }
}

object QualityBuilder {
    private suspend fun probeHeight(url: String, ctx: ReqCtx): Int = withTimeoutOrNull(6000) {
        withContext(Dispatchers.IO) {
            val r = MediaMetadataRetriever()
            try {
                val h = hashMapOf("User-Agent" to ctx.ua, "Referer" to ctx.referer)
                CookieManager.getInstance().getCookie(url)?.let { h["Cookie"] = it }
                r.setDataSource(url, h)
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val ht = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                if (w > 0 && ht > 0) min(w, ht) else 0
            } catch (_: Throwable) { 0 } finally { runCatching { r.release() } }
        }
    } ?: 0

    private suspend fun qualitiesFor(c: Sniffed, pageUrl: String, ua: String): List<Quality> {
        val ref = c.referer.ifEmpty { pageUrl }
        val ctx = ReqCtx(ref, ua)
        return when (c.kind) {
            Kind.HLS -> {
                val text = Net.text(c.url, ctx)
                val master = Hls.parseMaster(text, c.url)
                if (master == null) {
                    val media = Hls.parseMedia(text, c.url)
                    if (media.drm) throw DrmException()
                    if (!media.endlist) throw IOException("Live streams are not supported")
                    listOf(Quality("Auto", 0, 0, Kind.HLS, c.url, ref = ref))
                } else {
                    if (master.drm) throw DrmException()
                    master.variants.map { v ->
                        val audio = v.audioGroup?.let { master.audio[it] }?.let { l -> (l.firstOrNull { it.def } ?: l.first()).url }
                        val label = when {
                            v.height > 0 -> "${v.height}p" + if (v.fps >= 49.0) v.fps.roundToInt().toString() else ""
                            v.bandwidth > 0 -> String.format("%.1f Mbps", v.bandwidth / 1_000_000.0)
                            else -> "Auto"
                        }
                        Quality(label, v.height, v.bandwidth, Kind.HLS, v.url, audioUrl = audio, ref = ref)
                    }
                }
            }
            Kind.DASH -> {
                val mpd = Dash.parse(Net.text(c.url, ctx), c.url)
                if (mpd.dynamic) throw IOException("Live streams are not supported")
                if (mpd.drm) throw DrmException()
                val audio = mpd.reps.filter { it.isAudio }.maxByOrNull { it.bandwidth }
                mpd.reps.filter { !it.isAudio && it.height > 0 }.map { r ->
                    val size = ((r.bandwidth + (audio?.bandwidth ?: 0L)) * mpd.durationSec / 8).toLong()
                    Quality("${r.height}p", r.height, r.bandwidth, Kind.DASH, c.url,
                        videoRep = r.id, audioRep = audio?.id, sizeBytes = size, ref = ref)
                }
            }
            Kind.FILE -> {
                val h = Detect.heightFromUrl(c.url).takeIf { it > 0 } ?: probeHeight(c.url, ctx)
                listOf(Quality(if (h > 0) "${h}p" else "Original", h, 0, Kind.FILE, c.url, sizeBytes = c.size, ref = ref))
            }
        }
    }

    suspend fun build(cands: List<Sniffed>, pageUrl: String, title: String, ua: String): PageInfo {
        val ctx = ReqCtx(pageUrl, ua)
        val out = ArrayList<Quality>()
        var err: String? = null
        // streaming manifests first, they carry the full resolution ladder
        val ordered = cands.sortedBy { when (it.kind) { Kind.HLS -> 0; Kind.DASH -> 1; Kind.FILE -> 2 } }.take(5)
        for (c in ordered) {
            try { out += qualitiesFor(c, pageUrl, ua) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (err == null) err = e.message }
        }
        val list = out
            .distinctBy { if (it.height > 0) "${it.kind}-${it.height}" else it.url }
            .sortedWith(compareByDescending<Quality> { it.height }.thenByDescending { it.bandwidth })
        return PageInfo(pageUrl, title, ctx, list, if (list.isEmpty()) (err ?: "No video found on this page") else null)
    }
}

/** Opens a page in an invisible WebView, waits for the player to request its stream, then reads resolutions. */
object PageResolver {
    private lateinit var app: Context
    private val cache = object : LinkedHashMap<String, Pair<Long, PageInfo>>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Long, PageInfo>>?) = size > 60
    }
    private const val TTL_MS = 10 * 60 * 1000L
    private const val TIMEOUT_MS = 20_000L

    fun init(c: Context) { app = c.applicationContext }

    @Synchronized fun cached(url: String): PageInfo? {
        val e = cache[url] ?: return null
        return if (System.currentTimeMillis() - e.first < TTL_MS) e.second else null
    }

    private const val KICK_JS = """(function(){try{
var out=[];var v=document.querySelectorAll('video');
v.forEach(function(x){try{x.muted=true;var p=x.play&&x.play();if(p&&p.catch)p.catch(function(){});}catch(e){}
var s=x.currentSrc||x.src;if(s&&s.indexOf('http')===0)out.push(s);
x.querySelectorAll('source').forEach(function(t){if(t.src&&t.src.indexOf('http')===0)out.push(t.src);});});
if(!v.length||v[0].paused){var sel=['.vjs-big-play-button','.jw-icon-display','.plyr__control--overlaid','[class*="play-button"]','[class*="play_btn"]','[class*="playbtn"]','button[aria-label*="Play"]','.ytp-large-play-button'];
for(var i=0;i<sel.length;i++){var e=document.querySelector(sel[i]);if(e){e.click();break;}}}
return JSON.stringify(out);}catch(e){return '[]';}})()"""

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun resolve(pageUrl: String, titleHint: String?, ua: String): PageInfo {
        cached(pageUrl)?.let { return it }
        val sniffer = Sniffer { ua }
        var title = titleHint ?: ""
        withContext(Dispatchers.Main) {
            val wv = WebView(app)
            try {
                val st = wv.settings
                st.javaScriptEnabled = true
                st.domStorageEnabled = true
                st.mediaPlaybackRequiresUserGesture = false
                st.userAgentString = ua
                st.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                var loaded = false
                wv.webChromeClient = WebChromeClient()
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                        sniffer.report(req.url.toString(), req.requestHeaders["Referer"] ?: pageUrl)
                        return null
                    }
                    override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean =
                        !req.url.scheme.orEmpty().startsWith("http")
                    override fun onPageFinished(view: WebView, url: String) { loaded = true }
                }
                wv.loadUrl(pageUrl)
                val start = System.currentTimeMillis()
                var firstHit = 0L
                var lastKick = 0L
                while (System.currentTimeMillis() - start < TIMEOUT_MS) {
                    delay(350)
                    val now = System.currentTimeMillis()
                    if (loaded && now - lastKick > 2000) {
                        lastKick = now
                        wv.evaluateJavascript(KICK_JS) { raw ->
                            try {
                                val s = JSONTokener(raw).nextValue() as? String ?: return@evaluateJavascript
                                val arr = JSONArray(s)
                                for (i in 0 until arr.length()) sniffer.report(arr.getString(i), pageUrl, force = true)
                            } catch (_: Exception) {}
                        }
                    }
                    if (sniffer.confirmed().isNotEmpty()) {
                        if (firstHit == 0L) firstHit = now
                        if (now - firstHit > 1800) break   // let the master playlist + alternates arrive
                    }
                }
                wv.title?.takeIf { it.isNotBlank() }?.let { if (title.isBlank()) title = it }
            } finally {
                runCatching { wv.stopLoading(); wv.destroy() }
            }
        }
        val info = QualityBuilder.build(sniffer.confirmed(), pageUrl, title.ifBlank { pageUrl }, ua)
        if (info.error == null) synchronized(this) { cache[pageUrl] = System.currentTimeMillis() to info }
        return info
    }
}
