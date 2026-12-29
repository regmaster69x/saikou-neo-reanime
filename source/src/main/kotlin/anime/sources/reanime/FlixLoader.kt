package anime.sources.reanime

import ani.saikou.neo.extension.api.MediaLoader
import ani.saikou.neo.extension.api.MediaRequest
import ani.saikou.neo.extension.api.MediaResponse
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Plays flixcloud streams for Re:ANIME.
 *
 * Master playlists come wrapped in enc-dec.app's parse-flixcloud endpoint. Playlists are fetched,
 * their relative links (the AES key, variant playlists, segments) are resolved against the real
 * flixcloud URL and given the stream's token, and master playlists are wrapped again. Segments are
 * images whose payload is XOR-encrypted behind a fake PNG/WebP header; segments without that header
 * (plain AES-128 HLS) are passed through untouched.
 */
internal class FlixLoader(
    private val mask: ByteArray,
    private val wPayload: String,
) : MediaLoader {
    private val client =
        OkHttpClient
            .Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

    private val headerSizes = ConcurrentHashMap<String, Int>()

    override fun open(request: MediaRequest): MediaResponse {
        val url = request.url
        val path = url.substringBefore('?').lowercase()
        if (path.endsWith(".vtt") || path.endsWith(".srt") || path.endsWith(".ass")) return MediaResponse.PASS_ON
        return if (isPlaylist(url)) playlist(url) else segment(request)
    }

    private fun isPlaylist(url: String): Boolean =
        url.contains(".m3u8", ignoreCase = true) || url.contains("parse-flixcloud", ignoreCase = true)

    private fun playlist(url: String): MediaResponse {
        var code = 0
        var body = ""
        var lastError: String? = null
        for (attempt in 1..PLAYLIST_ATTEMPTS) {
            try {
                val (c, b) = fetchText(url, headersFor(url))
                code = c
                body = b
                if (code in 200..299) break
                lastError = "HTTP $code"
            } catch (e: IOException) {
                lastError = e.message
            }
            if (attempt < PLAYLIST_ATTEMPTS) Thread.sleep(900)
        }
        if (code !in 200..299) throw IOException("Playlist failed: $lastError")
        val parent = if (url.contains(FlixUrls.ENC_DEC_HOST, ignoreCase = true)) queryParam(url, "url") ?: url else url
        val out =
            body.split("\n").joinToString("\n") { line ->
                val trimmed = line.trim()
                when {
                    trimmed.isEmpty() -> ""
                    trimmed.startsWith("#") -> {
                        val cleaned = if (trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) fixBandwidth(trimmed) else trimmed
                        val uri = URI_ATTR.find(cleaned)?.groupValues?.get(1).orEmpty()
                        if (uri.isNotEmpty()) {
                            cleaned.replace(URI_ATTR) { "URI=\"${FlixUrls.resolve(parent, uri, url, wPayload)}\"" }
                        } else {
                            cleaned
                        }
                    }
                    else -> FlixUrls.resolve(parent, trimmed, url, wPayload)
                }
            }
        return BytesResponse(out.toByteArray(Charsets.UTF_8))
    }

    private fun fixBandwidth(line: String): String {
        val peak = BANDWIDTH.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: return line
        if (peak >= 100_000L) return line
        val average = AVERAGE_BANDWIDTH.find(line)?.groupValues?.get(1)?.toLongOrNull()
        val fixed = if (average != null && average > 100_000L) average else peak * 1000L
        return line.replace(BANDWIDTH, "BANDWIDTH=$fixed")
    }

    private fun segment(request: MediaRequest): MediaResponse {
        val url = request.url
        val position = request.position
        if (position > 0 && !headerSizes.containsKey(url)) {
            val probe = fetchBytes(url, headersFor(url) + ("Range" to "bytes=0-15"))
            if (probe.first in 200..299) headerSizes[url] = detectHeader(probe.second)
        }
        val headerSize = headerSizes[url] ?: 0
        val start = if (position == 0L) 0L else position + headerSize
        val wanted = request.length
        val range = if (wanted != null) "bytes=$start-${start + wanted - 1}" else "bytes=$start-"
        val (code, bytes) = fetchBytes(url, headersFor(url) + ("Range" to range))
        if (code !in 200..299) throw IOException("Segment HTTP $code")
        var data = bytes
        if (code == 200 && start > 0) {
            data = if (start >= data.size) ByteArray(0) else data.copyOfRange(start.toInt(), data.size)
        }
        if (position == 0L) {
            val detected = detectHeader(data)
            headerSizes[url] = detected
            if (detected > 0) data = data.copyOfRange(detected, data.size)
        }
        if ((headerSizes[url] ?: 0) > 0) xorInPlace(data, position.toInt())
        return BytesResponse(data)
    }

    private fun xorInPlace(
        data: ByteArray,
        offset: Int,
    ) {
        if (mask.size != MASK_SIZE) return
        for (i in data.indices) {
            data[i] = (data[i].toInt() xor mask[(offset + i) and 15].toInt()).toByte()
        }
    }

    private fun detectHeader(data: ByteArray): Int {
        val webp =
            data.size >= 12 && data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte() &&
                data[3] == 'F'.code.toByte() && data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() &&
                data[10] == 'B'.code.toByte() && data[11] == 'P'.code.toByte()
        if (webp) return 12
        val png =
            data.size >= 8 && data[0] == 0x89.toByte() && data[1] == 0x50.toByte() && data[2] == 0x4E.toByte() &&
                data[3] == 0x47.toByte() && data[4] == 0x0D.toByte() && data[5] == 0x0A.toByte() &&
                data[6] == 0x1A.toByte() && data[7] == 0x0A.toByte()
        if (png) return 8
        return 0
    }

    private fun headersFor(url: String): Map<String, String> =
        if (url.contains(FlixUrls.ENC_DEC_HOST, ignoreCase = true)) {
            mapOf("Accept" to "*/*", "Origin" to FlixUrls.ENC_DEC_ORIGIN, "Referer" to "${FlixUrls.ENC_DEC_ORIGIN}/")
        } else {
            mapOf(
                "Accept" to "*/*",
                "Origin" to FlixUrls.FLIX_CLOUD,
                "Referer" to "${FlixUrls.FLIX_CLOUD}/",
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-site",
            )
        }

    private fun fetchText(
        url: String,
        headers: Map<String, String>,
    ): Pair<Int, String> {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        for ((name, value) in headers) request.header(name, value)
        client.newCall(request.build()).execute().use { response ->
            return response.code to (response.body?.string() ?: "")
        }
    }

    private fun fetchBytes(
        url: String,
        headers: Map<String, String>,
    ): Pair<Int, ByteArray> {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        for ((name, value) in headers) request.header(name, value)
        client.newCall(request.build()).execute().use { response ->
            return response.code to (response.body?.bytes() ?: ByteArray(0))
        }
    }

    private fun queryParam(
        url: String,
        name: String,
    ): String? = url.toHttpUrlOrNull()?.queryParameter(name)

    private class BytesResponse(private val data: ByteArray) : MediaResponse {
        private var pos = 0

        override val length: Long = data.size.toLong()

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (pos >= data.size) return MediaResponse.END
            val n = minOf(length, data.size - pos)
            System.arraycopy(data, pos, buffer, offset, n)
            pos += n
            return n
        }

        override fun close() = Unit

        override fun toString(): String = "BytesResponse(${data.size} bytes)"
    }

    private companion object {
        const val MASK_SIZE = 16
        const val PLAYLIST_ATTEMPTS = 4
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

        val URI_ATTR = Regex("URI=\"(.*?)\"")
        val BANDWIDTH = Regex("BANDWIDTH=(\\d+)")
        val AVERAGE_BANDWIDTH = Regex("AVERAGE-BANDWIDTH=(\\d+)")
    }
}
