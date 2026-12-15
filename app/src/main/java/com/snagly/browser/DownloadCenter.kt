package com.snagly.browser

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

enum class St { RESOLVING, QUEUED, DOWNLOADING, MERGING, DONE, FAILED, CANCELED }

data class DlJob(
    val id: String,
    val title: String,
    val pageUrl: String,
    val quality: Quality?,
    val ctx: ReqCtx,
    val state: St = St.QUEUED,
    val progress: Float = 0f,
    val message: String = "",
    val resultUri: String? = null
) {
    val label: String get() = quality?.label ?: ""
    val active: Boolean get() = state == St.RESOLVING || state == St.QUEUED || state == St.DOWNLOADING || state == St.MERGING
}

/** Queue + scheduler. Single downloads and bulk downloads both go through here, with no limits. */
object DownloadCenter {
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _jobs = MutableStateFlow<List<DlJob>>(emptyList())
    val jobs: StateFlow<List<DlJob>> = _jobs
    private val running = ConcurrentHashMap<String, Job>()
    private var dlSem = Semaphore(3)
    private val resolveSem = Semaphore(2)

    fun init(c: Context) {
        app = c.applicationContext
        dlSem = Semaphore(Prefs.parallel.coerceIn(1, 10))
        loadHistory()
    }

    fun setParallel(n: Int) { Prefs.parallel = n; dlSem = Semaphore(n.coerceIn(1, 10)) }

    private fun upd(id: String, f: (DlJob) -> DlJob) {
        _jobs.update { l -> l.map { if (it.id == id) f(it) else it } }
    }

    private fun newId() = "j" + System.nanoTime()

    private fun startService() {
        ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
    }

    /** Single download: the quality was already chosen from the picker. */
    fun enqueue(info: PageInfo, q: Quality, title: String) {
        val job = DlJob(newId(), title.ifBlank { info.title }, info.pageUrl, q, info.ctx)
        _jobs.update { it + job }
        startService()
        launch(job.id)
    }

    /** Bulk download: only the page URL is known; the resolution is detected and chosen automatically. */
    fun enqueuePage(pageUrl: String, title: String): Boolean {
        if (_jobs.value.any { it.pageUrl == pageUrl && it.active }) return false
        val job = DlJob(newId(), title, pageUrl, null, ReqCtx(pageUrl, ""), St.RESOLVING)
        _jobs.update { it + job }
        startService()
        launch(job.id)
        return true
    }

    private fun launch(id: String) {
        running[id] = scope.launch {
            val tmp = File(app.cacheDir, "dl/$id")
            try {
                var job = _jobs.value.first { it.id == id }
                var q = job.quality
                if (q == null) {
                    upd(id) { it.copy(state = St.RESOLVING, message = "Detecting resolutions…") }
                    val ua = Browser.userAgent(app)
                    val info = resolveSem.withPermit { PageResolver.resolve(job.pageUrl, job.title.takeIf { it.isNotBlank() }, ua) }
                    if (info.qualities.isEmpty()) throw java.io.IOException(info.error ?: "No video found")
                    q = Pick.choose(info.qualities, Prefs.preferredHeight, Prefs.higherFirst)
                    upd(id) { it.copy(quality = q, ctx = info.ctx, title = it.title.ifBlank { info.title }) }
                }
                val qq: Quality = q!!
                upd(id) { it.copy(state = St.QUEUED, message = "Waiting…") }
                dlSem.withPermit {
                    job = _jobs.value.first { it.id == id }
                    upd(id) { it.copy(state = St.DOWNLOADING, message = "") }
                    val out = Downloader.download(tmp, qq, job.ctx,
                        status = { m -> upd(id) { it.copy(state = if (m.isNotEmpty()) St.MERGING else St.DOWNLOADING, message = m) } },
                        progress = { p -> upd(id) { it.copy(progress = p) } })
                    val name = safeName(job.title) + " [" + qq.label + "]." + out.ext
                    val uri = Storage.publish(app, out.file, name, out.mime) ?: throw java.io.IOException("Could not save file")
                    upd(id) { it.copy(state = St.DONE, progress = 1f, message = "Saved to Movies/Snagly", resultUri = uri) }
                    saveHistory()
                }
            } catch (e: CancellationException) {
                upd(id) { it.copy(state = St.CANCELED, message = "Canceled") }
            } catch (e: Throwable) {
                upd(id) { it.copy(state = St.FAILED, message = e.message ?: "Failed") }
            } finally {
                tmp.deleteRecursively()
                running.remove(id)
            }
        }
    }

    fun cancel(id: String) { running[id]?.cancel() }

    fun retry(id: String) {
        val j = _jobs.value.firstOrNull { it.id == id } ?: return
        upd(id) { it.copy(state = if (it.quality == null) St.RESOLVING else St.QUEUED, progress = 0f, message = "") }
        startService()
        launch(id)
    }

    fun remove(id: String) {
        running[id]?.cancel()
        _jobs.update { l -> l.filterNot { it.id == id } }
        saveHistory()
    }

    fun clearFinished() {
        _jobs.update { l -> l.filter { it.active } }
        saveHistory()
    }

    fun activeCount() = _jobs.value.count { it.active }

    private fun saveHistory() {
        val arr = JSONArray()
        _jobs.value.filter { it.state == St.DONE && it.resultUri != null }.takeLast(100).forEach {
            arr.put(JSONObject().put("t", it.title).put("l", it.label).put("u", it.resultUri).put("p", it.pageUrl))
        }
        Prefs.history = arr.toString()
    }

    private fun loadHistory() {
        try {
            val arr = JSONArray(Prefs.history)
            val list = (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                DlJob(newId() + it, o.optString("t"), o.optString("p"),
                    Quality(o.optString("l"), 0, 0, Kind.FILE, ""), ReqCtx("", ""),
                    St.DONE, 1f, "Saved to Movies/Snagly", o.optString("u"))
            }
            _jobs.value = list
        } catch (_: Exception) {}
    }
}
