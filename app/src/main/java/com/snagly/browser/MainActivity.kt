package com.snagly.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var fab: FloatingActionButton
    private lateinit var bulkBar: View
    private lateinit var bulkCount: TextView
    private lateinit var bulkGo: Button
    private lateinit var dlBadge: TextView

    private val sniffer = Sniffer { Browser.userAgent(this) }
    private val sel: MutableMap<String, String> = Collections.synchronizedMap(LinkedHashMap())
    private var bulkMode = false
    private var overlayJs = ""
    @Volatile private var currentUrl = ""
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private val detectSem = Semaphore(2)
    private val detectPending = AtomicInteger(0)

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    private fun ua() = Browser.userAgent(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        web = findViewById(R.id.web)
        urlBar = findViewById(R.id.urlBar)
        progress = findViewById(R.id.progress)
        fab = findViewById(R.id.fabDetected)
        bulkBar = findViewById(R.id.bulkBar)
        bulkCount = findViewById(R.id.bulkCount)
        bulkGo = findViewById(R.id.bulkGo)
        dlBadge = findViewById(R.id.dlBadge)
        overlayJs = assets.open("overlay.js").bufferedReader().use { it.readText() }

        setupWebView()
        setupUi()
        requestPerms()

        sniffer.onChange = { runOnUiThread { updateFab() } }
        lifecycleScope.launch {
            DownloadCenter.jobs.collect { l ->
                val n = l.count { it.active }
                dlBadge.visibility = if (n > 0) View.VISIBLE else View.GONE
                dlBadge.text = if (n > 9) "9+" else n.toString()
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> hideCustomView()
                    urlBar.hasFocus() -> urlBar.clearFocus()
                    web.canGoBack() -> web.goBack()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })
        web.loadUrl(intent?.data?.toString() ?: Prefs.home)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let { web.loadUrl(it.toString()) }
    }

    override fun onResume() { super.onResume(); web.onResume() }
    override fun onPause() { web.onPause(); super.onPause() }
    override fun onDestroy() { sniffer.onChange = null; web.destroy(); super.onDestroy() }

    // ------------------------------------------------------------------ UI
    private fun setupUi() {
        findViewById<View>(R.id.btnBack).setOnClickListener { if (web.canGoBack()) web.goBack() }
        findViewById<View>(R.id.btnReload).setOnClickListener { web.reload() }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showMenu(it) }
        urlBar.setOnEditorActionListener { v, actionId, ev ->
            if (actionId == EditorInfo.IME_ACTION_GO || (ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN)) {
                load(v.text.toString()); urlBar.clearFocus(); true
            } else false
        }
        fab.setOnClickListener { openPickerForCurrent() }

        findViewById<View>(R.id.bulkPage).setOnClickListener {
            if (currentUrl.startsWith("http")) { sel[currentUrl] = web.title ?: currentUrl; onSelChanged() }
        }
        findViewById<View>(R.id.bulkAll).setOnClickListener {
            web.evaluateJavascript("window.__snagly?window.__snagly.cards():'[]'") { raw ->
                try {
                    val arr = JSONArray(JSONTokener(raw).nextValue() as? String ?: "[]")
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        sel[o.getString("url")] = o.optString("title")
                    }
                    onSelChanged()
                } catch (_: Exception) {}
            }
        }
        findViewById<View>(R.id.bulkClear).setOnClickListener { sel.clear(); onSelChanged() }
        bulkGo.setOnClickListener {
            val items = synchronized(sel) { sel.toList() }
            if (items.isEmpty()) { toast("Select videos first, or tap + Page"); return@setOnClickListener }
            var n = 0
            items.forEach { (u, t) -> if (DownloadCenter.enqueuePage(u, t)) n++ }
            sel.clear(); onSelChanged()
            toast("$n queued · resolution is detected automatically")
        }
    }

    private fun load(input: String) {
        val t = input.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.contains(" ") || !t.contains(".") -> "https://duckduckgo.com/?q=" + URLEncoder.encode(t, "UTF-8")
            else -> "https://$t"
        }
        web.loadUrl(url)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun js(code: String) { web.evaluateJavascript(code, null) }

    private fun updateFab() {
        fab.visibility = if (!bulkMode && sniffer.confirmed().isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun setBulk(on: Boolean) {
        bulkMode = on
        bulkBar.visibility = if (on) View.VISIBLE else View.GONE
        updateFab()
        js("window.__snagly&&window.__snagly.setBulk($on)")
        onSelChanged()
    }

    private fun onSelChanged() {
        val keys = synchronized(sel) { sel.keys.toList() }
        bulkCount.text = "${keys.size} selected"
        bulkGo.text = if (keys.isNotEmpty()) "Download (${keys.size})" else "Download"
        js("window.__snagly&&window.__snagly.sel(${JSONObject.quote(JSONArray(keys).toString())})")
    }

    private fun showMenu(anchor: View) {
        val m = PopupMenu(this, anchor)
        m.menu.add(0, 1, 0, "Downloads")
        m.menu.add(0, 2, 0, "Bulk select mode").apply { isCheckable = true; isChecked = bulkMode }
        m.menu.add(0, 3, 0, "Desktop site").apply { isCheckable = true; isChecked = Prefs.desktop }
        m.menu.add(0, 4, 0, "Auto-detect resolution on cards").apply { isCheckable = true; isChecked = Prefs.autoDetect }
        m.menu.add(0, 5, 0, "Bulk quality: " + qualityName(Prefs.preferredHeight))
        m.menu.add(0, 6, 0, "Fallback: higher quality first").apply { isCheckable = true; isChecked = Prefs.higherFirst }
        m.menu.add(0, 7, 0, "Parallel downloads: ${Prefs.parallel}")
        m.menu.add(0, 8, 0, "Home")
        m.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> startActivity(Intent(this, DownloadsActivity::class.java))
                2 -> setBulk(!bulkMode)
                3 -> {
                    Prefs.desktop = !Prefs.desktop
                    web.settings.userAgentString = ua()
                    web.reload()
                }
                4 -> {
                    Prefs.autoDetect = !Prefs.autoDetect
                    js("window.__snagly&&window.__snagly.setAuto(${Prefs.autoDetect})")
                }
                5 -> pickQuality()
                6 -> Prefs.higherFirst = !Prefs.higherFirst
                7 -> pickParallel()
                8 -> web.loadUrl(Prefs.home)
            }
            true
        }
        m.show()
    }

    private val heights = intArrayOf(0, 2160, 1440, 1080, 720, 480, 360)
    private fun qualityName(h: Int) = if (h == 0) "Best available" else "${h}p"

    private fun pickQuality() {
        AlertDialog.Builder(this)
            .setTitle("Bulk download quality")
            .setSingleChoiceItems(heights.map { qualityName(it) }.toTypedArray(), heights.indexOf(Prefs.preferredHeight).coerceAtLeast(0)) { d, which ->
                Prefs.preferredHeight = heights[which]; d.dismiss()
            }.show()
    }

    private fun pickParallel() {
        val opts = arrayOf("1", "2", "3", "4", "5", "6")
        AlertDialog.Builder(this)
            .setTitle("Parallel downloads")
            .setSingleChoiceItems(opts, (Prefs.parallel - 1).coerceIn(0, 5)) { d, which ->
                DownloadCenter.setParallel(which + 1); d.dismiss()
            }.show()
    }

    private fun requestPerms() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) need += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (need.isNotEmpty()) permLauncher.launch(need.toTypedArray())
    }

    // ------------------------------------------------------------------ WebView
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.userAgentString = ua()
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.addJavascriptInterface(Bridge(), "SnaglyNative")

        web.setDownloadListener { url, _, cd, mime, _ -> directDownload(url, cd, mime) }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                if (req.isForMainFrame) sniffer.reset()
                else sniffer.report(req.url.toString(), req.requestHeaders["Referer"] ?: currentUrl)
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val sc = req.url.scheme.orEmpty()
                if (sc == "http" || sc == "https") return false
                if (req.hasGesture()) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, req.url)) } catch (_: Exception) {}
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                currentUrl = url
                if (!urlBar.hasFocus()) urlBar.setText(url)
                progress.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView, url: String) {
                currentUrl = url
                progress.visibility = View.INVISIBLE
                view.evaluateJavascript(overlayJs, null)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                currentUrl = url
                if (!urlBar.hasFocus()) urlBar.setText(url)
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                if (p >= 100) progress.visibility = View.INVISIBLE
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!isUserGesture) return false          // blocks scripted pop-ups
                val tmp = WebView(this@MainActivity)
                tmp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        web.loadUrl(r.url.toString()); return true
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = tmp
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View, cb: CustomViewCallback) {
                if (customView != null) { cb.onCustomViewHidden(); return }
                customView = view; customCb = cb
                (window.decorView as ViewGroup).addView(view, ViewGroup.LayoutParams(-1, -1))
                WindowInsetsControllerCompat(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
            }

            override fun onHideCustomView() { hideCustomView() }
        }
    }

    private fun hideCustomView() {
        customView?.let { (window.decorView as ViewGroup).removeView(it) }
        customView = null
        customCb?.onCustomViewHidden(); customCb = null
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun directDownload(url: String, cd: String?, mime: String?) {
        if ((mime?.startsWith("video") == true) || Detect.classify(url) == Kind.FILE) {
            val name = URLUtil.guessFileName(url, cd, mime).substringBeforeLast('.')
            val q = Quality("Original", 0, 0, Kind.FILE, url, ref = currentUrl)
            val info = PageInfo(currentUrl, name, ReqCtx(currentUrl, ua()), listOf(q))
            DownloadCenter.enqueue(info, q, name)
            toast("Download started")
        } else toast("Only video downloads are supported")
    }

    // ------------------------------------------------------------------ pickers
    private fun badge(url: String, info: PageInfo) {
        val best = info.qualities.firstOrNull()
        if (best != null) js("window.__snagly&&window.__snagly.badge(${JSONObject.quote(url)},${JSONObject.quote(best.label)})")
        else js("window.__snagly&&window.__snagly.fail(${JSONObject.quote(url)})")
    }

    /** Download button on a video card: resolve the card's page in the background, show resolutions. */
    private fun openPicker(url: String, title: String) {
        lifecycleScope.launch {
            val cached = PageResolver.cached(url)
            if (cached == null) toast("Detecting resolutions…")
            val info = cached ?: PageResolver.resolve(url, title.takeIf { it.isNotBlank() }, ua())
            badge(url, info)
            showSheet(info, title)
        }
    }

    /** Download button over the playing video / floating button: use the streams sniffed on this page. */
    private fun openPickerForCurrent() {
        lifecycleScope.launch {
            val cands = sniffer.confirmed()
            val title = web.title ?: ""
            val info = if (cands.isNotEmpty()) {
                toast("Reading resolutions…")
                QualityBuilder.build(cands, currentUrl, title, ua())
            } else {
                toast("Looking for the video…")
                PageResolver.resolve(currentUrl, title, ua())
            }
            showSheet(info, title)
        }
    }

    private fun autoDetect(url: String, title: String) {
        detectPending.incrementAndGet()
        lifecycleScope.launch {
            try {
                detectSem.withPermit {
                    val info = PageResolver.cached(url) ?: PageResolver.resolve(url, title.takeIf { it.isNotBlank() }, ua())
                    badge(url, info)
                }
            } finally { detectPending.decrementAndGet() }
        }
    }

    private fun showSheet(info: PageInfo, title: String) {
        if (info.qualities.isEmpty()) { toast(info.error ?: "No video found"); return }
        val dlg = BottomSheetDialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 36)
        }
        val name = title.ifBlank { info.title }
        box.addView(TextView(this).apply { text = name; textSize = 16f; maxLines = 2; setPadding(0, 0, 0, 8) })
        box.addView(TextView(this).apply { text = "Choose resolution"; textSize = 12f; alpha = 0.7f; setPadding(0, 0, 0, 16) })
        info.qualities.forEachIndexed { i, q ->
            box.addView(Button(this).apply {
                text = q.describe() + if (i == 0) "  ★ best" else ""
                isAllCaps = false
                setOnClickListener {
                    DownloadCenter.enqueue(info, q, name)
                    dlg.dismiss()
                    toast("Download started · ${q.label}")
                }
            })
        }
        dlg.setContentView(ScrollView(this).apply { addView(box) })
        dlg.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dlg.show()
    }

    // ------------------------------------------------------------------ JS bridge
    private fun okUrl(u: String) = u.length < 4096 && (u.startsWith("https://") || u.startsWith("http://"))

    inner class Bridge {
        @JavascriptInterface fun isBulk(): Boolean = bulkMode
        @JavascriptInterface fun isAuto(): Boolean = Prefs.autoDetect
        @JavascriptInterface fun selected(): String = synchronized(sel) { JSONArray(sel.keys.toList()).toString() }

        @JavascriptInterface fun toggle(url: String, title: String) {
            if (!okUrl(url)) return
            runOnUiThread {
                if (sel.remove(url) == null) sel[url] = title.ifBlank { url }
                onSelChanged()
            }
        }

        @JavascriptInterface fun reportMedia(url: String) {
            if (okUrl(url)) sniffer.report(url, currentUrl, force = true)
        }

        @JavascriptInterface fun cardDownload(url: String, title: String) {
            if (okUrl(url)) runOnUiThread { openPicker(url, title) }
        }

        @JavascriptInterface fun cardDetect(url: String, title: String): Boolean {
            if (!okUrl(url) || !Prefs.autoDetect || detectPending.get() >= 12) return false
            runOnUiThread { autoDetect(url, title) }
            return true
        }

        @JavascriptInterface fun videoDownload() { runOnUiThread { openPickerForCurrent() } }
    }
}
