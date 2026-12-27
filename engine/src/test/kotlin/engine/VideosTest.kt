package engine

import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeRelation
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SAnimeSeasonUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import rx.Observable
import java.io.IOException
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideosTest {
    private open class StubSource : AnimeCatalogueSource {
        override val id: Long = 1001L
        override val name: String = "Stub"
        override val lang: String = "en"
        override val supportsLatest: Boolean = true

        @Deprecated("Deprecated in interface")
        override fun fetchPopularAnime(page: Int): Observable<AnimesPage> = throw UnsupportedOperationException()

        @Deprecated("Deprecated in interface")
        override fun fetchSearchAnime(page: Int, query: String, filters: AnimeFilterList): Observable<AnimesPage> =
            throw UnsupportedOperationException()

        @Deprecated("Deprecated in interface")
        override fun fetchLatestUpdates(page: Int): Observable<AnimesPage> = throw UnsupportedOperationException()

        override suspend fun getPopularAnime(page: Int) = AnimesPage(emptyList(), false)
        override suspend fun getLatestUpdates(page: Int) = AnimesPage(emptyList(), false)
        override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList) = AnimesPage(emptyList(), false)
        override suspend fun getAnimeEpisodeUpdate(
            anime: SAnime,
            episodes: List<SEpisode>,
            fetchDetails: Boolean,
            fetchEpisodes: Boolean,
        ) = SAnimeEpisodeUpdate(anime, episodes)
        override suspend fun getAnimeSeasonUpdate(
            anime: SAnime,
            seasons: List<SAnime>,
            fetchDetails: Boolean,
            fetchSeasons: Boolean,
        ) = SAnimeSeasonUpdate(anime, seasons)
        override suspend fun getRelatedAnimeList(anime: SAnime): List<AnimeRelation> = emptyList()
    }

    private fun sampleEpisode() =
        SEpisode.create().apply {
            url = "/ep/1"
            name = "Episode 1"
        }

    private class LocalSource(private val server: () -> HttpServer) : AnimeHttpSource() {
        override val baseUrl = "https://source.example"
        override val name = "Local playback fixture"
        override val lang = "en"
        override val supportsLatest = false

        override fun headersBuilder() = Headers.Builder()

        override fun createHttpServer() = server()

        override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
            listOf(
                Hoster(
                    hosterName = "Local",
                    videoList = listOf(
                        Video(
                            videoUrl = "${HttpServer.PLACEHOLDER_URL}/episode.m3u8",
                            videoTitle = "Fixture",
                            audioTracks = listOf(Track("${HttpServer.PLACEHOLDER_URL}/audio.m3u8", "Japanese")),
                            subtitleTracks = listOf(Track("${HttpServer.PLACEHOLDER_URL}/captions.vtt", "English")),
                            initialized = true,
                        ),
                    ),
                ),
            )
    }

    @Test
    fun `local playback binds to IPv4 loopback and advertises one reachable origin`() = runBlocking {
        ServerSocket().use { listener ->
            val server = object : HttpServer() {
                init {
                    serverSocketFactory = NanoHTTPD.ServerSocketFactory { listener }
                }

                override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response =
                    newFixedLengthResponse("local fixture playback")
            }
            val servers = LocalHttpServers()
            val source = LocalSource { server }
            try {
                val video = resolveEpisodeVideos(source, sampleEpisode(), servers).single().video
                assertEquals("127.0.0.1", listener.inetAddress.hostAddress)
                assertEquals(listener.localPort, server.listeningPort)
                assertEquals("${server.url}/episode.m3u8", video.videoUrl)
                assertEquals("${server.url}/audio.m3u8", video.audioTracks.single().url)
                assertEquals("${server.url}/captions.vtt", video.subtitleTracks.single().url)
                assertEquals(server.url, servers.ensureStarted(source))
                val connection = URI(video.videoUrl).toURL().openConnection(Proxy.NO_PROXY)
                connection.connectTimeout = 2_000
                connection.readTimeout = 2_000
                assertEquals("local fixture playback", connection.getInputStream().bufferedReader().use { it.readText() })
            } finally {
                servers.stopAll()
            }
            assertFalse(server.isRunning())
        }
    }

    @Test
    fun `startup failure reaches the caller and a retry opens a new listener`() = runBlocking {
        val failed = object : HttpServer() {
            init {
                serverSocketFactory = NanoHTTPD.ServerSocketFactory { throw IOException("Fixture startup failure") }
            }
        }
        val healthy = HttpServer()
        var attempts = 0
        val source = LocalSource { if (attempts++ == 0) failed else healthy }
        val servers = LocalHttpServers()
        try {
            val error = assertFailsWith<IOException> { resolveEpisodeVideos(source, sampleEpisode(), servers) }
            assertEquals("Fixture startup failure", error.message)
            assertFalse(failed.isRunning())
            val retry = resolveEpisodeVideos(source, sampleEpisode(), servers).single().video
            assertEquals("${healthy.url}/episode.m3u8", retry.videoUrl)
            assertEquals(2, attempts)
        } finally {
            servers.stopAll()
        }
    }

    @Test
    fun `falls back to getVideoList on UnsupportedOperationException and filters unusable urls`() = runBlocking {
        val source =
            object : StubSource() {
                override suspend fun getHosterList(episode: SEpisode): List<Hoster> = throw UnsupportedOperationException()

                override suspend fun getVideoList(episode: SEpisode): List<Video> =
                    listOf(
                        Video(videoUrl = "null", videoTitle = "Bad"),
                        Video(videoUrl = "   ", videoTitle = "Blank"),
                        Video(videoUrl = "https://cdn.example/720.m3u8", videoTitle = "720p", preferred = false),
                        Video(
                            videoUrl = "https://cdn.example/1080.m3u8",
                            videoTitle = "1080p",
                            preferred = true,
                            audioTracks = listOf(Track("https://cdn.example/jpn.m3u8", "Japanese")),
                        ),
                    )
            }

        val resolved = resolveEpisodeVideos(source, sampleEpisode())
        assertEquals(2, resolved.size)
        // Preferred video must be prioritized first.
        assertEquals("https://cdn.example/1080.m3u8", resolved[0].video.videoUrl)
        assertEquals(1, resolved[0].video.audioTracks.size)
        assertEquals("https://cdn.example/720.m3u8", resolved[1].video.videoUrl)
    }

    @Test
    fun `resolves hosters concurrently and isolates hung hosters via timeout`() = runBlocking {
        val source =
            object : StubSource() {
                override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
                    listOf(
                        Hoster("https://h1", "FastA"),
                        Hoster("https://h2", "FastB"),
                        Hoster("https://h3", "HungServer"),
                        Hoster("https://h4", "FastC"),
                    )

                override suspend fun getVideoList(hoster: Hoster): List<Video> {
                    if (hoster.hosterName == "HungServer") {
                        delay(5_000)
                    } else {
                        delay(150)
                    }
                    return listOf(
                        Video(videoUrl = "https://cdn.example/${hoster.hosterName}.m3u8", videoTitle = "", initialized = true),
                    )
                }
            }

        val start = System.nanoTime()
        val resolved = resolveEpisodeVideos(source, sampleEpisode(), hosterTimeoutMs = 400, videoTimeoutMs = 400)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertEquals(3, resolved.size)
        assertEquals(listOf("FastA", "FastB", "FastC"), resolved.map { it.video.videoTitle })
        assertEquals(listOf("FastA", "FastB", "FastC"), resolved.map { it.hosterName })
        // Parallel execution + 400ms timeout should complete well under 1.5s (vs 5.4s sequential).
        assertTrue(elapsedMs < 1_500, "Expected concurrent resolution under 1500ms, took ${elapsedMs}ms")
    }

    @Test
    fun `first mode answers with the first playable hoster without waiting for slow ones`() = runBlocking {
        val source =
            object : StubSource() {
                override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
                    listOf(Hoster("https://h1", "Slow"), Hoster("https://h2", "Empty"), Hoster("https://h3", "Fast"))

                override suspend fun getVideoList(hoster: Hoster): List<Video> =
                    when (hoster.hosterName) {
                        "Slow" -> {
                            delay(3_000)
                            listOf(Video(videoUrl = "https://cdn.example/slow.m3u8", videoTitle = "Slow", initialized = true))
                        }
                        "Empty" -> emptyList()
                        else -> {
                            delay(100)
                            listOf(Video(videoUrl = "https://cdn.example/fast.m3u8", videoTitle = "Fast", initialized = true))
                        }
                    }
            }

        val start = System.nanoTime()
        val resolved = resolveEpisodeVideos(source, sampleEpisode(), firstOnly = true)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertEquals(listOf("https://cdn.example/fast.m3u8"), resolved.map { it.video.videoUrl })
        assertTrue(elapsedMs < 1_500, "Expected first-mode answer under 1500ms, took ${elapsedMs}ms")
    }

    @Test
    fun `deduplicates identical url and quality keeping richer tracks`() = runBlocking {
        val source =
            object : StubSource() {
                override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
                    listOf(
                        Hoster(
                            hosterName = "Server1",
                            videoList =
                                listOf(
                                    Video(videoUrl = "https://cdn.example/vid.m3u8", videoTitle = "1080p", initialized = true),
                                    Video(
                                        videoUrl = "https://cdn.example/vid.m3u8",
                                        videoTitle = "1080p",
                                        audioTracks = listOf(Track("https://cdn.example/audio.m3u8", "JPN")),
                                        subtitleTracks = listOf(Track("https://cdn.example/en.vtt", "English")),
                                        initialized = true,
                                    ),
                                ),
                        ),
                    )
            }

        val resolved = resolveEpisodeVideos(source, sampleEpisode())
        assertEquals(1, resolved.size)
        assertEquals(1, resolved[0].video.audioTracks.size)
        assertEquals(1, resolved[0].video.subtitleTracks.size)
    }

    @Test
    fun `default AnimeCatalogueSource getHosterList falls back to getVideoList without recursing`() = runBlocking {
        val source =
            object : StubSource() {
                override suspend fun getVideoList(episode: SEpisode): List<Video> =
                    listOf(Video(videoUrl = "https://cdn.example/direct.m3u8", videoTitle = "Direct", initialized = true))
            }

        val resolved = resolveEpisodeVideos(source, sampleEpisode())
        assertEquals(1, resolved.size)
        assertEquals("https://cdn.example/direct.m3u8", resolved[0].video.videoUrl)
    }
}
