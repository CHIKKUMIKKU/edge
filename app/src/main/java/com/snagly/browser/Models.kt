package com.snagly.browser

enum class Kind { HLS, DASH, FILE }

/** Headers needed to fetch a stream the same way the page did. */
data class ReqCtx(val referer: String, val ua: String)

/** A media URL spotted on the network while a page was loading. */
class Sniffed(val url: String, val kind: Kind, val referer: String) {
    @Volatile var size: Long = 0
    @Volatile var confirmed: Boolean = kind != Kind.FILE
    val ts: Long = System.currentTimeMillis()
}

/** One downloadable option (a resolution) for a video. */
data class Quality(
    val label: String,
    val height: Int,
    val bandwidth: Long,
    val kind: Kind,
    val url: String,                 // media playlist (HLS), MPD (DASH) or file URL
    val audioUrl: String? = null,    // HLS alternate audio playlist
    val videoRep: String? = null,    // DASH representation ids
    val audioRep: String? = null,
    val sizeBytes: Long = 0,
    val ref: String? = null         // Referer to use when fetching (player iframe, etc.)
) {
    fun describe(): String {
        val parts = mutableListOf(label)
        parts += when (kind) { Kind.HLS -> "HLS"; Kind.DASH -> "DASH"; Kind.FILE -> "MP4" }
        if (bandwidth > 0) parts += String.format("%.1f Mbps", bandwidth / 1_000_000.0)
        if (sizeBytes > 0) parts += "~" + humanSize(sizeBytes)
        return parts.joinToString(" · ")
    }
}

data class PageInfo(
    val pageUrl: String,
    val title: String,
    val ctx: ReqCtx,
    val qualities: List<Quality>,
    val error: String? = null
)

fun humanSize(b: Long): String = when {
    b >= 1L shl 30 -> String.format("%.2f GB", b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> String.format("%.1f MB", b / (1L shl 20).toDouble())
    b >= 1L shl 10 -> String.format("%.0f KB", b / 1024.0)
    else -> "$b B"
}

fun safeName(s: String): String {
    val n = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().trim('.')
    return (if (n.isEmpty()) "video" else n).take(100)
}
