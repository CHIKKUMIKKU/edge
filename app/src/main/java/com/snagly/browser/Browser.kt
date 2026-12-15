package com.snagly.browser

import android.content.Context
import android.webkit.WebSettings

object Browser {
    private const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private const val FALLBACK_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    @Volatile private var mobile: String = FALLBACK_UA

    fun init(c: Context) {
        mobile = try { WebSettings.getDefaultUserAgent(c).replace("; wv", "") } catch (_: Throwable) { FALLBACK_UA }
    }

    /** Current user agent (desktop mode mirrors the PC extension environment). */
    fun userAgent(@Suppress("UNUSED_PARAMETER") c: Context): String = if (Prefs.desktop) DESKTOP_UA else mobile
}
