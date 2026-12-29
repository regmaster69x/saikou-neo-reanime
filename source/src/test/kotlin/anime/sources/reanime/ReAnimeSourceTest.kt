package anime.sources.reanime

import ani.saikou.neo.extension.api.Anime
import ani.saikou.neo.extension.api.AnimeIds
import ani.saikou.neo.extension.api.AnimeTitles
import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.ExtractionRequest
import ani.saikou.neo.extension.api.ExtractionResult
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.StreamFormat
import ani.saikou.neo.extension.api.SubtitleFormat
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReAnimeSourceTest {
    private class FakeHost(private val handler: (HostRequest) -> HostResponse) : HostServices {
        override suspend fun http(request: HostRequest): HostResponse = handler(request)

        override suspend fun extract(request: ExtractionRequest): ExtractionResult = error("Not used")
    }

    private val episode =
        Episode(
            anime =
                Anime(
                    ids = AnimeIds(anilist = 999, mal = null, anidb = null, kitsu = null),
                    titles = AnimeTitles(romaji = "Test Show", english = "Test Show", native = null, synonyms = emptyList()),
                    season = null,
                    year = 2020,
                ),
            number = 1,
        )

    private val embedHtml =
        """
        <html><head><link rel="preload" href="/artplayer-new/hls.js?v=105" as="script"></head>
        <body><script>
        const x = {type: "data", data: {autoplay:false,subtitles:[{url:"https://sub.test/en.ass",language:"English",format:"ass"}],video_id:"abc"}, uses: "player"};
        </script></body></html>
        """.trimIndent()

    private val masterPlaylist =
        """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=5184,RESOLUTION=1920x1080,AUDIO="audio"
        https://enc-dec.app/api/parse-flixcloud?url=https%3A%2F%2Ffetch9.flixcloud.cc%2F_v7%2Fabc%2Fvideo.m3u8&w_payload=PAY
        """.trimIndent()

    private fun host(): FakeHost =
        FakeHost { request ->
            val url = request.url
            when {
                url.contains("/api/v1/search") ->
                    HostResponse(
                        200,
                        body =
                            """{"limit":36,"offset":0,"results":[{"anime_id":"test-show-1","anilist_id":999,"title":{"romaji":"Test Show","english":"Test Show"}}],"total":1}""",
                    )
                url.endsWith("/api/v1/anime/test-show-1") ->
                    HostResponse(
                        200,
                        body =
                            """{"anime_id":"test-show-1","anilist_id":999,"mal_id":5,"themoviedb_id":0,"format":"TV","external_seasons":{"tmdb":1}}""",
                    )
                url.contains("/api/flix/999/1") ->
                    HostResponse(
                        200,
                        body =
                            """{"success":true,"servers":[{"serverName":"HD-1","dataLink":"https://flixcloud.cc/e/abc?v=1","dataType":"sub","hardsub":false,"softsub":false}]}""",
                    )
                url == "https://flixcloud.cc/e/abc?v=1" -> HostResponse(200, body = embedHtml)
                url == "https://flixcloud.cc/artplayer-new/hls.js?v=105" ->
                    HostResponse(200, body = "for(var f=[157,42,241,71,179,142,92,112,166,25,228,59,216,98,15,197]){}")
                url.endsWith("type=token") ->
                    HostResponse(200, body = """{"status":200,"result":{"token":"tok123","context":{"token":"tok123"}}}""")
                url == "https://flixcloud.cc/api/m3u8/tok123" -> HostResponse(200, body = """{"x":"y"}""")
                url.endsWith("type=stream") ->
                    HostResponse(
                        200,
                        body =
                            """{"status":200,"result":{"stream":"https://fetch9.flixcloud.cc/_v7/abc/master.m3u8?token=tok","context":{"w_payload":"PAY"}}}""",
                    )
                url.startsWith("https://enc-dec.app/api/parse-flixcloud?") -> HostResponse(200, body = masterPlaylist)
                else -> HostResponse(404)
            }
        }

    @Test
    fun findsServersAndBuildsStream() =
        runTest {
            val source = ReAnimeSource()
            source.attach(host())
            val servers = source.servers(episode)
            assertEquals(1, servers.size)
            assertEquals("[Sub] HD-1", servers.first().name)
            assertEquals(Edition.Sub, servers.first().edition)

            val stream = source.stream(servers.first())
            assertEquals(1, stream.qualities.size)
            assertEquals(1080, stream.qualities.first().height)
            assertEquals(StreamFormat.Hls, stream.qualities.first().format)
            assertTrue(stream.qualities.first().url.startsWith("https://enc-dec.app/api/parse-flixcloud?url="))
            assertNotNull(stream.mediaLoader)
            assertEquals(1, stream.subtitles.size)
            assertEquals(SubtitleFormat.Ass, stream.subtitles.first().format)
            assertEquals("https://sub.test/en.ass", stream.subtitles.first().url)
        }

    @Test
    fun json5BecomesJson() {
        val out = Json5.toJson("""{autoplay:false,subtitles:[{url:"https://sub.test/en.ass",language:"English"}],video_id:"abc",}""")
        assertEquals(
            """{"autoplay":false,"subtitles":[{"url":"https://sub.test/en.ass","language":"English"}],"video_id":"abc"}""",
            out,
        )
    }

    @Test
    fun flixUrlRules() {
        val master = "https://fetch9.flixcloud.cc/_v7/abc/master.m3u8?token=tok"
        assertTrue(FlixUrls.isMasterPlaylist(master))
        assertTrue(!FlixUrls.isMasterPlaylist("https://fetch9.flixcloud.cc/_v7/abc/video.m3u8?token=tok"))
        val wrapped = FlixUrls.wrapInDecApi(master, "PAY")
        assertTrue(wrapped.startsWith("https://enc-dec.app/api/parse-flixcloud?url="))
        val key = FlixUrls.ensureToken("https://fetch9.flixcloud.cc/_v7/abc/key.bin", wrapped)
        assertEquals("https://fetch9.flixcloud.cc/_v7/abc/key.bin?token=tok", key)
        val resolved = FlixUrls.resolve("https://fetch9.flixcloud.cc/_v7/abc/video.m3u8?token=tok", "key.bin", wrapped, "PAY")
        assertEquals("https://fetch9.flixcloud.cc/_v7/abc/key.bin?token=tok", resolved)
    }
}
