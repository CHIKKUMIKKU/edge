package com.snagly.browser

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

object Net {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    fun build(url: String, ctx: ReqCtx, range: String? = null): Request {
        val b = Request.Builder().url(url)
            .header("User-Agent", ctx.ua)
            .header("Accept", "*/*")
        if (ctx.referer.isNotEmpty()) {
            b.header("Referer", ctx.referer)
            try {
                val u = java.net.URI(ctx.referer)
                b.header("Origin", "${u.scheme}://${u.authority}")
            } catch (_: Exception) {}
        }
        try {
            CookieManager.getInstance().getCookie(url)?.let { if (it.isNotEmpty()) b.header("Cookie", it) }
        } catch (_: Exception) {}
        if (range != null) b.header("Range", range)
        return b.build()
    }

    fun call(url: String, ctx: ReqCtx, range: String? = null): Response =
        client.newCall(build(url, ctx, range)).execute()

    suspend fun text(url: String, ctx: ReqCtx): String = withContext(Dispatchers.IO) {
        call(url, ctx).use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body?.string() ?: ""
        }
    }

    suspend fun bytes(url: String, ctx: ReqCtx, range: String? = null): ByteArray = withContext(Dispatchers.IO) {
        call(url, ctx, range).use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body?.bytes() ?: ByteArray(0)
        }
    }

    fun resolve(base: String, ref: String): String = try {
        java.net.URL(java.net.URL(base), ref).toString()
    } catch (_: Exception) { ref }
}
