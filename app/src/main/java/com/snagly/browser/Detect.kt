package com.snagly.browser

import java.net.URI

/** Same rules as the desktop extension: extension based classification + ad/preview filtering. */
object Detect {
    private val adRe = Regex(
        "(^|[/._-])(ads?|adserver|adserve|advert|vast|vmap|preroll|midroll|postroll|promo|sponsor|doubleclick|googlesyndication|exoclick|juicyads|trafficjunky|popads)([/._-]|$)",
        RegexOption.IGNORE_CASE
    )
    private val previewRe = Regex(
        "(^|[/._-])(preview|thumb|thumbnail|hover|teaser|trailer|promo|intro|outro|sample|mediabook|storyboard|sprite|mosaic|gif)([/._-]|$)",
        RegexOption.IGNORE_CASE
    )
    private val segmentRe = Regex("(^|[/._-])(seg|segment|chunk|frag|fragment|init)[-_]?\\d*([/._-]|$)", RegexOption.IGNORE_CASE)
    private val fileExt = Regex("\\.(mp4|m4v|webm|mov|mkv)$", RegexOption.IGNORE_CASE)
    private val digitsFile = Regex("/\\d+\\.(mp4|m4v)$", RegexOption.IGNORE_CASE)

    const val MIN_FILE_BYTES = 307_200L

    fun classify(url: String): Kind? {
        if (!url.startsWith("http", true)) return null
        val path = try { URI(url).path?.lowercase() ?: "" } catch (_: Exception) { url.substringBefore('?').lowercase() }
        return when {
            path.endsWith(".m3u8") -> Kind.HLS
            path.endsWith(".mpd") -> Kind.DASH
            fileExt.containsMatchIn(path) -> Kind.FILE
            else -> null
        }
    }

    fun isNoise(url: String, kind: Kind): Boolean {
        val u = try { URI(url) } catch (_: Exception) { return false }
        val hp = (u.host ?: "") + (u.path ?: "")
        if (adRe.containsMatchIn(hp)) return true
        if (kind == Kind.FILE) {
            val path = u.path ?: ""
            if (previewRe.containsMatchIn(path) || segmentRe.containsMatchIn(path) || digitsFile.containsMatchIn(path)) return true
        }
        return false
    }

    /** Height hint from a URL/filename such as ".../video_1080p.mp4". */
    fun heightFromUrl(url: String): Int {
        val m = Regex("(?<![0-9])(2160|1440|1080|720|576|480|360|240|144)p?(?![0-9a-z])", RegexOption.IGNORE_CASE)
            .find(url.substringAfterLast('/'))
        return m?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }
}
