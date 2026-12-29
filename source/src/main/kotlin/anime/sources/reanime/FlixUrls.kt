package anime.sources.reanime

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLEncoder

/** URL rules for flixcloud streams that go through enc-dec.app. */
internal object FlixUrls {
    const val FLIX_CLOUD = "https://flixcloud.cc"
    const val ENC_DEC_ORIGIN = "https://enc-dec.app"
    const val ENC_DEC_HOST = "enc-dec.app"
    const val DEC_API = "$ENC_DEC_ORIGIN/api"

    fun isMasterPlaylist(url: String): Boolean =
        !url.contains(ENC_DEC_HOST, ignoreCase = true) &&
            url.contains(".m3u8", ignoreCase = true) &&
            (
                url.contains("master.m3u8", ignoreCase = true) ||
                    (
                        url.contains("flixcloud.cc", ignoreCase = true) &&
                            !url.contains("audio.m3u8", ignoreCase = true) &&
                            !url.contains("video.m3u8", ignoreCase = true)
                    )
            )

    fun wrapInDecApi(
        originalUrl: String,
        payload: String,
    ): String {
        if (originalUrl.contains(ENC_DEC_HOST, ignoreCase = true)) return originalUrl
        val encodedUrl = URLEncoder.encode(originalUrl, "UTF-8").replace("+", "%20")
        val encodedPayload = URLEncoder.encode(payload, "UTF-8").replace("+", "%20")
        return "$DEC_API/parse-flixcloud?url=$encodedUrl&w_payload=$encodedPayload"
    }

    /** Adds the stream's token to [segmentUrl] when it has none, taking it from [parentUrl] or a wrapped url. */
    fun ensureToken(
        segmentUrl: String,
        parentUrl: String,
    ): String {
        val seg = segmentUrl.toHttpUrlOrNull() ?: return segmentUrl
        if (seg.queryParameter("token") != null) return segmentUrl
        var token: String? = null
        var current = parentUrl.toHttpUrlOrNull()
        repeat(3) {
            val cur = current ?: return@repeat
            if (token == null) token = cur.queryParameter("token")
            if (token == null) current = cur.queryParameter("url")?.toHttpUrlOrNull()
        }
        val found = token ?: return segmentUrl
        return seg.newBuilder().addQueryParameter("token", found).build().toString()
    }

    /** Resolves a playlist entry against the real flixcloud URL, adds the token and wraps masters. */
    fun resolve(
        parent: String,
        uri: String,
        currentUrl: String,
        payload: String,
    ): String {
        val base = parent.toHttpUrlOrNull() ?: return uri
        val resolved = base.resolve(uri.trim())?.toString() ?: return uri
        val withToken = ensureToken(resolved, currentUrl)
        return if (isMasterPlaylist(withToken)) wrapInDecApi(withToken, payload) else withToken
    }
}
