package anime.sources.reanime

import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.HostMethod
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.Quality
import ani.saikou.neo.extension.api.Server
import ani.saikou.neo.extension.api.SourceException
import ani.saikou.neo.extension.api.SourceExtension
import ani.saikou.neo.extension.api.Stream
import ani.saikou.neo.extension.api.StreamFormat
import ani.saikou.neo.extension.api.SubtitleFormat
import ani.saikou.neo.extension.api.SubtitleTrack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URLEncoder

/**
 * Re:ANIME (reanime.bz / .cz / .wtf) for Saikou Neo.
 *
 * Search, details and the flix server list are JSON APIs. A server's data link opens a flixcloud
 * embed page whose script holds the player data; a token service (enc-dec.app) turns that data into
 * a flixcloud token, the token into an encrypted playlist, and the encrypted playlist into the real
 * stream URL. The master playlist comes back through the token service and its links are resolved
 * and decrypted by [FlixLoader].
 */
class ReAnimeSource : SourceExtension {
    override val siteUrl: String = "${MIRRORS.first()}/"

    private lateinit var host: HostServices
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override fun attach(host: HostServices) {
        this.host = host
    }

    override suspend fun servers(episode: Episode): List<Server> {
        val titles = episode.anime.titles
        val targets = TitleMatcher.targets(titles.romaji, titles.english, titles.native, titles.synonyms)
        val base = pickBase() ?: return emptyList()
        for (animeId in findAnimeIds(base, episode, targets)) {
            val detail = fetchDetail(base, animeId) ?: continue
            val list = fetchFlixServers(base, detail, episode.number)
            if (list.isEmpty()) continue
            val sorted = list.sortedWith(compareBy({ if (it.edition == Edition.Sub) 0 else 1 }, { serverRank(it.name) }))
            return sorted.map { s ->
                Server(
                    id = s.dataLink,
                    name = s.name,
                    edition = s.edition,
                    runtime = null,
                    qualities = emptyList(),
                )
            }
        }
        return emptyList()
    }

    override suspend fun stream(server: Server): Stream {
        val dataLink = server.id
        val embed = get(dataLink, flixHeaders())
        failOnError(embed)
        val mask = fetchMask(embed.body) ?: FALLBACK_MASK
        val raw = EMBED_DATA.find(embed.body)?.groupValues?.get(1) ?: throw SourceException.NotFound("No player data")
        val root = parseJson(Json5.toJson(raw)) as? JsonObject ?: throw SourceException.SourceDown("Unreadable player data")
        val subtitles = parseSubtitles(root["subtitles"])
        val stripped = JsonObject(root - setOf("subtitles", "intro_chapter", "outro_chapter"))
        val tokenPayload = "{\"data\":$stripped}"
        val tokenRoot = postJson("${FlixUrls.DEC_API}/dec-flixcloud?type=token", tokenPayload) ?: throw SourceException.SourceDown("Token service unavailable")
        val tokenResult = tokenRoot["result"] as? JsonObject ?: throw SourceException.SourceDown("Token refused")
        val token = tokenResult.string("token") ?: throw SourceException.SourceDown("No token")
        val context = tokenResult["context"] ?: throw SourceException.SourceDown("No token context")
        val m3 = get("$FLIX_CLOUD/api/m3u8/$token", flixHeaders())
        failOnError(m3)
        val m3Json = parseJson(m3.body) ?: throw SourceException.SourceDown("Bad playlist response")
        val streamPayload =
            buildJsonObject {
                putJsonObject("data") {
                    put("context", context)
                    put("stream_response", m3Json)
                }
            }.toString()
        val streamRoot = postJson("${FlixUrls.DEC_API}/dec-flixcloud?type=stream", streamPayload) ?: throw SourceException.SourceDown("Stream service unavailable")
        val streamResult = streamRoot["result"] as? JsonObject ?: throw SourceException.SourceDown("Stream refused")
        val streamUrl = streamResult.string("stream") ?: throw SourceException.SourceDown("No stream URL")
        val payload = (streamResult["context"] as? JsonObject)?.string("w_payload") ?: throw SourceException.SourceDown("No stream payload")
        val playable = if (FlixUrls.isMasterPlaylist(streamUrl)) FlixUrls.wrapInDecApi(streamUrl, payload) else streamUrl
        val height = masterHeight(playable)
        return Stream(
            qualities = listOf(Quality(height = height, url = playable, format = StreamFormat.Hls)),
            subtitles = subtitles,
            headers = flixHeaders(),
            mediaLoader = FlixLoader(mask, payload),
        )
    }

    // ============================== Search ==============================

    private suspend fun pickBase(): String? {
        for (base in MIRRORS) {
            val res = runCatching { get("$base/api/v1/search?q=a&limit=1&offset=0", apiHeaders(base, "$base/search")) }.getOrNull() ?: continue
            if (res.status in 200..299) return base
        }
        return null
    }

    private suspend fun findAnimeIds(
        base: String,
        episode: Episode,
        targets: List<String>,
    ): List<String> {
        val titles = episode.anime.titles
        val queries = TitleMatcher.queries(titles.romaji, titles.english, titles.synonyms)
        val wantedAnilist = episode.anime.ids.anilist
        val exact = mutableListOf<String>()
        val scored = LinkedHashMap<String, Int>()
        for (query in queries) {
            val results = search(base, query)
            for (r in results) {
                val animeId = r.string("anime_id") ?: continue
                val anilist = r.string("anilist_id")?.toIntOrNull()
                if (anilist != null && anilist == wantedAnilist) {
                    if (animeId !in exact) exact.add(animeId)
                    continue
                }
                val names = titleNames(r["title"])
                val score = TitleMatcher.best(names, targets)
                val previous = scored[animeId] ?: 0
                if (score > previous) scored[animeId] = score
            }
            if (exact.isNotEmpty()) break
        }
        val ordered = scored.entries
            .filter { it.value >= MIN_SCORE }
            .sortedByDescending { it.value }
            .map { it.key }
        return (exact + ordered).distinct().take(MAX_CANDIDATES)
    }

    private fun titleNames(element: JsonElement?): List<String> {
        val obj = element as? JsonObject ?: return emptyList()
        return listOfNotNull(obj.string("english"), obj.string("romaji"), obj.string("native"))
    }

    private suspend fun search(
        base: String,
        query: String,
    ): List<JsonObject> {
        val res = get("$base/api/v1/search?q=${encode(query)}&limit=36&offset=0", apiHeaders(base, "$base/search"))
        if (res.status !in 200..299) return emptyList()
        val root = parseJson(res.body) as? JsonObject ?: return emptyList()
        return (root["results"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    }

    private suspend fun fetchDetail(
        base: String,
        animeId: String,
    ): AnimeDetail? {
        val res = get("$base/api/v1/anime/$animeId", apiHeaders(base, "$base/anime/$animeId"))
        if (res.status !in 200..299) return null
        val root = parseJson(res.body) as? JsonObject ?: return null
        val external = root["external_seasons"] as? JsonObject
        val tmdb = external?.string("tmdb")?.toIntOrNull()?.takeIf { it > 0 }
        val format = root.string("format").orEmpty()
        return AnimeDetail(
            anilistId = root.string("anilist_id")?.toIntOrNull() ?: 0,
            malId = root.string("mal_id")?.toIntOrNull() ?: 0,
            tmdbId = root.string("themoviedb_id")?.toIntOrNull() ?: 0,
            seasonNumber = if (format.equals("MOVIE", ignoreCase = true)) 0 else (tmdb ?: 1),
        )
    }

    private suspend fun fetchFlixServers(
        base: String,
        detail: AnimeDetail,
        episodeNumber: Int,
    ): List<FlixServer> {
        val pathId = if (detail.anilistId > 0) detail.anilistId else 0
        val query = buildString {
            if (detail.malId > 0) append("&mal=${detail.malId}")
            if (detail.anilistId <= 0 && detail.tmdbId > 0) append("&tmdb=${detail.tmdbId}&season=${detail.seasonNumber}")
        }
        val url = "$base/api/flix/$pathId/$episodeNumber?${query.trimStart('&')}"
        val res = get(url, apiHeaders(base, "$base/watch/x?ep=$episodeNumber"))
        if (res.status !in 200..299) return emptyList()
        val root = parseJson(res.body) as? JsonObject ?: return emptyList()
        val success = (root["success"] as? JsonPrimitive)?.contentOrNull == "true"
        if (!success) return emptyList()
        val servers = root["servers"] as? JsonArray ?: return emptyList()
        return servers.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val dataLink = o.string("dataLink") ?: return@mapNotNull null
            val hardSub = (o["hardsub"] as? JsonPrimitive)?.contentOrNull == "true"
            val softSub = (o["softsub"] as? JsonPrimitive)?.contentOrNull == "true"
            val dataType = o.string("dataType").orEmpty()
            val serverName = o.string("serverName").orEmpty()
            val audioTag =
                when {
                    hardSub -> "[Hard Sub]"
                    dataType.equals("sub", ignoreCase = true) -> "[Sub]"
                    dataType.equals("dub", ignoreCase = true) -> "[Dub]"
                    dataType.isNotBlank() -> "[$dataType]"
                    else -> ""
                }
            val label = buildString {
                if (audioTag.isNotEmpty()) append(audioTag).append(' ')
                append(if (hardSub) "H-SUB" else serverName)
                if (softSub) append(" [Softsub]")
            }.trim()
            val edition =
                when {
                    hardSub -> Edition.HardSub
                    dataType.equals("dub", ignoreCase = true) -> Edition.Dub
                    else -> Edition.Sub
                }
            FlixServer(label, dataLink, edition)
        }
    }

    private fun serverRank(name: String): Int =
        when {
            name.contains("HD-1") -> 0
            name.contains("HD-2") -> 1
            name.contains("H-SUB") -> 2
            else -> 3
        }

    // ============================== Player ==============================

    private suspend fun fetchMask(html: String): ByteArray? {
        val script = HLS_SCRIPT.find(html)?.groupValues?.get(1) ?: return null
        val url = if (script.startsWith("http")) script else "$FLIX_CLOUD$script"
        val res = runCatching { get(url, flixHeaders()) }.getOrNull() ?: return null
        if (res.status !in 200..299) return null
        val numbers = XOR_MASK.find(res.body)?.groupValues?.get(1)?.split(",")?.mapNotNull { it.trim().toIntOrNull() } ?: return null
        if (numbers.size != 16) return null
        return numbers.map { it.toByte() }.toByteArray()
    }

    private fun parseSubtitles(element: JsonElement?): List<SubtitleTrack> {
        val array = element as? JsonArray ?: return emptyList()
        return array
            .mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val url = o.string("url") ?: return@mapNotNull null
                if (!url.startsWith("https://")) return@mapNotNull null
                val label = o.string("language") ?: o.string("label") ?: "Subtitle"
                val fmt =
                    when ((o.string("format") ?: url.substringAfterLast('.', "")).lowercase()) {
                        "ass" -> SubtitleFormat.Ass
                        "srt" -> SubtitleFormat.Srt
                        else -> SubtitleFormat.Vtt
                    }
                SubtitleTrack(url = url, language = null, label = label, format = fmt)
            }.distinctBy { it.url }
    }

    private suspend fun masterHeight(url: String): Int {
        val res = runCatching { get(url, encDecHeaders()) }.getOrNull() ?: return DEFAULT_HEIGHT
        if (res.status !in 200..299) return DEFAULT_HEIGHT
        val heights = RESOLUTION.findAll(res.body).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        return heights.maxOrNull() ?: DEFAULT_HEIGHT
    }




    // ============================== Plumbing ==============================

    private suspend fun postJson(
        url: String,
        body: String,
    ): JsonObject? {
        repeat(DEC_ATTEMPTS) { attempt ->
            val res =
                runCatching {
                    host.http(
                        HostRequest(
                            url = url,
                            method = HostMethod.Post,
                            headers = mapOf("Accept" to "*/*", "Content-Type" to "application/json"),
                            body = body,
                            contentType = "application/json",
                        ),
                    )
                }.getOrNull()
            if (res != null && res.status == 200) {
                val root = parseJson(res.body) as? JsonObject
                if (root != null && root["result"] is JsonObject) return root
            }
            if (attempt < DEC_ATTEMPTS - 1) Thread.sleep(RETRY_DELAY_MS)
        }
        return null
    }

    private suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): HostResponse = host.http(HostRequest(url = url, headers = headers))

    private fun failOnError(response: HostResponse) {
        when {
            response.status == 404 -> throw SourceException.NotFound()
            response.status == 403 -> throw SourceException.Blocked()
            response.status == 429 -> throw SourceException.RateLimited()
            response.status >= 500 -> throw SourceException.SourceDown("HTTP ${response.status}")
            response.status !in 200..299 -> throw SourceException.SourceDown("HTTP ${response.status}")
        }
    }

    private fun parseJson(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun apiHeaders(
        origin: String,
        referer: String,
    ): Map<String, String> =
        mapOf(
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to referer,
            "Origin" to origin,
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin",
        )

    private fun flixHeaders(): Map<String, String> =
        mapOf("Accept" to "*/*", "Origin" to FLIX_CLOUD, "Referer" to "$FLIX_CLOUD/")

    private fun encDecHeaders(): Map<String, String> =
        mapOf("Accept" to "*/*", "Origin" to FlixUrls.ENC_DEC_ORIGIN, "Referer" to "${FlixUrls.ENC_DEC_ORIGIN}/")

    private data class AnimeDetail(
        val anilistId: Int,
        val malId: Int,
        val tmdbId: Int,
        val seasonNumber: Int,
    )

    private data class FlixServer(
        val name: String,
        val dataLink: String,
        val edition: Edition,
    )

    private companion object {
        val MIRRORS = listOf("https://reanime.bz", "https://reanime.cz", "https://reanime.wtf")
        const val FLIX_CLOUD = FlixUrls.FLIX_CLOUD
        const val DEFAULT_HEIGHT = 1080
        const val MIN_SCORE = 50
        const val MAX_CANDIDATES = 5
        const val DEC_ATTEMPTS = 6
        const val RETRY_DELAY_MS = 2500L

        val FALLBACK_MASK =
            listOf(157, 42, 241, 71, 179, 142, 92, 112, 166, 25, 228, 59, 216, 98, 15, 197)
                .map { it.toByte() }
                .toByteArray()

        val HLS_SCRIPT = Regex("href=\"([^\"]*hls\\.js[^\"]*)\"")
        val XOR_MASK = Regex("for\\(var f=\\[(\\d{1,3}(?:,\\d{1,3}){15})]")
        val EMBED_DATA = Regex("type:\\s*\"data\",\\s*data:\\s*(\\{.*?\\})\\s*,\\s*uses:", RegexOption.DOT_MATCHES_ALL)
        val RESOLUTION = Regex("RESOLUTION=\\d+x(\\d+)")
    }
}
