package engine

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.animesource.online.ResolvableAnimeSource
import eu.kanade.tachiyomi.animesource.online.UriType
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.Headers
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

@Serializable
data class SourceDto(
    val id: String,
    val name: String,
    val lang: String,
    val baseUrl: String,
    val supportsLatest: Boolean,
    val pkg: String,
    val isConfigurable: Boolean = false,
    val supportsRelated: Boolean = false,
    val supportsUrlResolve: Boolean = false,
    val hasIcon: Boolean = false,
)

@Serializable
data class ExtensionDto(
    val pkg: String,
    val name: String,
    val version: String,
    val lib: String?,
    val nsfw: Boolean,
    val sources: List<SourceDto>,
    val hasIcon: Boolean = false,
)

@Serializable
data class AnimeDto(
    val url: String,
    val title: String,
    val thumbnailUrl: String? = null,
    val description: String? = null,
    val genre: String? = null,
    val status: Int = 0,
    val author: String? = null,
    val artist: String? = null,
    val backgroundUrl: String? = null,
    val fetchType: String = "episodes",
    val seasonNumber: Double = -1.0,
)

@Serializable
data class PageDto(
    val animes: List<AnimeDto>,
    val hasNextPage: Boolean,
)

@Serializable
data class EpisodeDto(
    val url: String,
    val name: String,
    val episodeNumber: Float,
    val dateUpload: Long,
    val scanlator: String? = null,
    val filler: Boolean = false,
    val summary: String? = null,
    val previewUrl: String? = null,
)

@Serializable
data class TrackDto(
    val url: String,
    val lang: String,
)

@Serializable
data class TimestampDto(
    val start: Double,
    val end: Double,
    val name: String,
    val type: String,
)

@Serializable
data class VideoDto(
    val url: String,
    val quality: String,
    val headers: Map<String, String>,
    val subtitles: List<TrackDto>,
    val audioTracks: List<TrackDto> = emptyList(),
    val preferred: Boolean = false,
    val resolution: Int? = null,
    val bitrate: Int? = null,
    val timestamps: List<TimestampDto> = emptyList(),
    val hoster: String? = null,
)

@Serializable
data class RelatedAnimeDto(
    val name: String,
    val animes: List<AnimeDto>,
)

@Serializable
data class ResolveUrlBody(val url: String)

@Serializable
data class ResolvedUrlDto(
    val type: String,
    val anime: AnimeDto? = null,
    val episode: EpisodeDto? = null,
)

@Serializable
data class MangaExtensionDto(
    val pkg: String,
    val name: String,
    val version: String,
    val lib: String?,
    val nsfw: Boolean,
    val sources: List<MangaSourceDto>,
    val hasIcon: Boolean = false,
)

@Serializable
data class MangaImageBody(
    val url: String = "",
    val imageUrl: String? = null,
)

@Serializable
data class HealthDto(
    val ok: Boolean,
    val version: String,
    val uptimeMs: Long,
    val extensions: Int,
    val sources: Int,
    val mangaExtensions: Int = 0,
    val mangaSources: Int = 0,
    val failedExtensions: Map<String, String> = emptyMap(),
    val capabilities: List<String> = ENGINE_CAPABILITIES,
)

@Serializable
data class InstallBody(
    val apkUrl: String,
    val pkg: String,
)

@Serializable
data class ItemBody(
    val url: String,
    val title: String = "",
    val name: String = "",
    val thumbnailUrl: String? = null,
)

@Serializable
data class ErrorDto(val error: String)

private val ENGINE_CAPABILITIES =
    listOf(
        "filters",
        "audioTracks",
        "timestamps",
        "preferences",
        "icons",
        "seasons",
        "related",
        "resolveUrl",
        "localHttpServer",
        "videosFirst",
        "responseCache",
        "manga",
    )

private val json =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        classDiscriminator = "type"
    }

private const val OK = "{\"ok\":true}"
private const val MAX_BODY_BYTES = 128 * 1024
private val REQUEST_TIMEOUT_MS: Long =
    System.getenv("ANIME_ENGINE_REQUEST_TIMEOUT_MS")?.toLongOrNull()?.coerceIn(5_000L, 180_000L) ?: 45_000L
private val VIDEOS_TIMEOUT_MS: Long =
    System.getenv("ANIME_ENGINE_VIDEOS_TIMEOUT_MS")?.toLongOrNull()?.coerceIn(10_000L, 240_000L) ?: 90_000L

/** How long popular/latest pages and details are reused before asking the site again. */
private val CACHE_TTL_MS: Long =
    System.getenv("ANIME_ENGINE_CACHE_TTL_MS")?.toLongOrNull()?.coerceIn(0L, 3_600_000L) ?: 300_000L

/** Answers by key for [ttlMs]; keys start with the source id so a source's entries can be dropped together. */
class ResponseCache(
    private val ttlMs: Long,
    private val maxEntries: Int = 512,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val entries = ConcurrentHashMap<String, Pair<Long, String>>()

    fun get(key: String): String? {
        val (at, body) = entries[key] ?: return null
        if (now() - at >= ttlMs) {
            entries.remove(key)
            return null
        }
        return body
    }

    fun put(
        key: String,
        body: String,
    ) {
        if (ttlMs <= 0) return
        // shortcut: drops everything when full instead of LRU eviction; fine for a single local user.
        if (entries.size >= maxEntries) entries.clear()
        entries[key] = now() to body
    }

    fun dropSource(sourceId: Long) = entries.keys.removeIf { it.startsWith("$sourceId|") }

    fun clear() = entries.clear()
}

private fun SAnime.safeUrl(): String = runCatching { url }.getOrDefault("")

private fun SAnime.safeTitle(): String = runCatching { title }.getOrDefault("")

private fun SEpisode.safeUrl(): String = runCatching { url }.getOrDefault("")

private fun SEpisode.safeName(): String = runCatching { name }.getOrDefault("")

private fun SAnime.dto() =
    AnimeDto(
        url = safeUrl(),
        title = safeTitle(),
        thumbnailUrl = thumbnail_url,
        description = description,
        genre = genre,
        status = status,
        author = author,
        artist = artist,
        backgroundUrl = background_url,
        fetchType = if (fetch_type == FetchType.Seasons) "seasons" else "episodes",
        seasonNumber = season_number,
    )

private fun SEpisode.dto() =
    EpisodeDto(
        url = safeUrl(),
        name = safeName(),
        episodeNumber = episode_number,
        dateUpload = date_upload,
        scanlator = scanlator,
        filler = fillermark,
        summary = summary,
        previewUrl = preview_url,
    )

private fun AnimesPage.dto() = PageDto(animes.map { it.dto() }, hasNextPage)

private fun Headers?.toHeaderMap(): Map<String, String> =
    this?.toMultimap()?.mapValues { it.value.joinToString(", ") }.orEmpty()

private fun TimeStamp.dto() = TimestampDto(start = start, end = end, name = name, type = type.name)

private class HttpError(
    val status: Int,
    message: String,
) : Exception(message)

private sealed interface ResponsePayload {
    data class JsonText(val body: String) : ResponsePayload
    data class Binary(val bytes: ByteArray, val contentType: String, val cacheControl: String? = null) : ResponsePayload
}

/**
 * The engine's API: JSON over HTTP on the loopback interface only, every request carrying
 * the bearer token the app generated. Uses JDK 21 virtual threads so concurrent slow upstream
 * requests never exhaust the server executor.
 */
class Api(
    private val extensions: ExtensionStore,
    private val token: String,
    private val startedAtMs: Long = System.currentTimeMillis(),
    private val cache: ResponseCache = ResponseCache(CACHE_TTL_MS),
    private val mangaExtensions: MangaExtensionStore? = null,
) {
    fun start(port: Int): HttpServer {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0)
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext("/") { exchange -> exchange.use { handle(it) } }
        server.start()
        return server
    }

    internal fun authorised(exchange: HttpExchange): Boolean {
        val header = exchange.requestHeaders.getFirst("Authorization") ?: return false
        if (!header.startsWith("Bearer ")) return false
        val given = header.substring("Bearer ".length)
        return MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))
    }

    private fun handle(exchange: HttpExchange) {
        val (status, payload) =
            try {
                if (!authorised(exchange)) throw HttpError(401, "Unauthorised")
                val rawPath = exchange.requestURI.rawPath.trim('/')
                val segments =
                    if (rawPath.isEmpty()) {
                        emptyList()
                    } else {
                        rawPath.split('/').map { decodeSegment(it) }
                    }
                200 to route(exchange.requestMethod, segments, exchange)
            } catch (error: HttpError) {
                error.status to ResponsePayload.JsonText(errorJson(error.message))
            } catch (error: ExtensionError) {
                400 to ResponsePayload.JsonText(errorJson(error.message))
            } catch (error: IllegalArgumentException) {
                400 to ResponsePayload.JsonText(errorJson(error.message))
            } catch (error: TimeoutCancellationException) {
                504 to ResponsePayload.JsonText(errorJson("Upstream source timed out"))
            } catch (_: StackOverflowError) {
                // Extensions written for Android's ICU regex engine can overflow the JVM's recursive
                // java.util.regex backtracking stack on large HTML pages; report 502 instead of dropping the socket.
                System.err.println(
                    "Extension stack overflow on ${exchange.requestMethod} ${exchange.requestURI.rawPath}",
                )
                502 to
                    ResponsePayload.JsonText(
                        errorJson("StackOverflowError: extension exceeded JVM stack limit while parsing source response"),
                    )
            } catch (error: VirtualMachineError) {
                throw error
            } catch (error: Throwable) {
                // Extension failure: site down, layout changed, or missing Android class/method (LinkageError).
                System.err.println(
                    "Extension error on ${exchange.requestMethod} ${exchange.requestURI.rawPath}: " +
                        "${error::class.simpleName}: ${error.message}",
                )
                502 to ResponsePayload.JsonText(errorJson("${error::class.simpleName}: ${error.message}"))
            }

        when (payload) {
            is ResponsePayload.JsonText -> {
                val bytes = payload.body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.responseHeaders.add("Cache-Control", "no-store")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
            is ResponsePayload.Binary -> {
                exchange.responseHeaders.add("Content-Type", payload.contentType)
                if (payload.cacheControl != null) {
                    exchange.responseHeaders.add("Cache-Control", payload.cacheControl)
                }
                exchange.sendResponseHeaders(status, payload.bytes.size.toLong())
                exchange.responseBody.write(payload.bytes)
            }
        }
    }

    private fun errorJson(message: String?) = json.encodeToString(ErrorDto.serializer(), ErrorDto(message.orEmpty()))

    private fun decodeSegment(raw: String): String =
        runCatching { URLDecoder.decode(raw, Charsets.UTF_8) }
            .getOrElse { throw HttpError(400, "Malformed URL encoding") }

    private fun query(exchange: HttpExchange): Map<String, String> {
        val raw = exchange.requestURI.rawQuery.orEmpty()
        if (raw.isEmpty()) return emptyMap()
        return raw
            .split('&')
            .filter { '=' in it }
            .associate { pair ->
                val (key, value) = pair.split('=', limit = 2)
                decodeSegment(key) to decodeSegment(value)
            }
    }

    private fun <T> body(
        exchange: HttpExchange,
        serializer: KSerializer<T>,
    ): T {
        val bytes = exchange.requestBody.readNBytes(MAX_BODY_BYTES + 1)
        if (bytes.size > MAX_BODY_BYTES) {
            throw HttpError(413, "Request body exceeds ${MAX_BODY_BYTES / 1024} KB limit")
        }
        return runCatching { json.decodeFromString(serializer, bytes.decodeToString()) }
            .getOrElse { throw HttpError(400, "Invalid request body") }
    }

    private fun sourceOf(id: String): AnimeCatalogueSource =
        id.toLongOrNull()?.let { extensions.source(it) } ?: throw HttpError(404, "No installed source $id")

    private fun mangaStore(): MangaExtensionStore =
        mangaExtensions ?: throw HttpError(404, "Manga extensions are not enabled")

    private fun mangaSourceOf(id: String): CatalogueSource =
        id.toLongOrNull()?.let { mangaStore().source(it) } ?: throw HttpError(404, "No installed source $id")

    private fun mangaExtensionDto(
        ext: InstalledExtension,
        sources: List<CatalogueSource>,
    ): MangaExtensionDto {
        val iconPresent = mangaStore().hasIcon(ext.pkg)
        return MangaExtensionDto(
            pkg = ext.pkg,
            name = ext.name,
            version = ext.version,
            lib = ext.lib,
            nsfw = ext.nsfw,
            sources = sources.map { it.toMangaSourceDto(ext.pkg, iconPresent) },
            hasIcon = iconPresent,
        )
    }

    private fun mangaExtensionJson(pkg: String): MangaExtensionDto {
        val (ext, sources) =
            mangaStore().list().firstOrNull { it.first.pkg == pkg }
                ?: throw HttpError(404, "Extension $pkg is not installed")
        return mangaExtensionDto(ext, sources)
    }

    private fun page(exchange: HttpExchange) = query(exchange)["page"]?.toIntOrNull()?.coerceIn(1, 10_000) ?: 1

    private fun extensionDto(
        ext: InstalledExtension,
        sources: List<AnimeCatalogueSource>,
    ): ExtensionDto {
        val iconPresent = extensions.hasIcon(ext.pkg)
        return ExtensionDto(
            pkg = ext.pkg,
            name = ext.name,
            version = ext.version,
            lib = ext.lib,
            nsfw = ext.nsfw,
            sources = sources.map { it.dto(ext.pkg, iconPresent) },
            hasIcon = iconPresent,
        )
    }

    private fun extensionJson(pkg: String): ExtensionDto {
        val (ext, sources) =
            extensions.list().firstOrNull { it.first.pkg == pkg }
                ?: throw HttpError(404, "Extension $pkg is not installed")
        return extensionDto(ext, sources)
    }

    private fun route(
        method: String,
        path: List<String>,
        exchange: HttpExchange,
    ): ResponsePayload =
        when {
            method == "GET" && path == listOf("health") -> {
                val all = extensions.list()
                val allManga = mangaExtensions?.list().orEmpty()
                val health =
                    HealthDto(
                        ok = true,
                        version = ENGINE_VERSION,
                        uptimeMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
                        extensions = all.size,
                        sources = all.sumOf { it.second.size },
                        mangaExtensions = allManga.size,
                        mangaSources = allManga.sumOf { it.second.size },
                        failedExtensions = extensions.loadErrors(),
                    )
                ResponsePayload.JsonText(json.encodeToString(HealthDto.serializer(), health))
            }
            method == "GET" && path == listOf("extensions") ->
                ResponsePayload.JsonText(
                    json.encodeToString(
                        ListSerializer(ExtensionDto.serializer()),
                        extensions.list().map { (ext, sources) -> extensionDto(ext, sources) },
                    ),
                )
            method == "POST" && path == listOf("extensions") -> {
                val install = body(exchange, InstallBody.serializer())
                val installed = extensions.install(install.apkUrl, install.pkg)
                cache.clear()
                ResponsePayload.JsonText(json.encodeToString(ExtensionDto.serializer(), extensionJson(installed.pkg)))
            }
            method == "DELETE" && path.size == 2 && path[0] == "extensions" -> {
                extensions.remove(path[1])
                cache.clear()
                ResponsePayload.JsonText(OK)
            }
            method == "GET" && path.size == 3 && path[0] == "extensions" && path[2] == "icon" -> {
                val icon = extensions.icon(path[1]) ?: throw HttpError(404, "No icon for ${path[1]}")
                ResponsePayload.Binary(icon.bytes, icon.contentType, cacheControl = "public, max-age=86400")
            }
            path.size == 3 && path[0] == "sources" ->
                ResponsePayload.JsonText(sourceRoute(method, sourceOf(path[1]), path[2], exchange))
            // Unified Manga (Tachiyomi/Mihon) endpoints for JVM host fallback parity.
            method == "GET" && path == listOf("manga", "extensions") -> {
                val list = mangaExtensions?.list().orEmpty()
                ResponsePayload.JsonText(
                    json.encodeToString(
                        ListSerializer(MangaExtensionDto.serializer()),
                        list.map { (ext, sources) -> mangaExtensionDto(ext, sources) },
                    ),
                )
            }
            method == "POST" && path == listOf("manga", "extensions") -> {
                val install = body(exchange, InstallBody.serializer())
                val installed = mangaStore().install(install.apkUrl, install.pkg)
                cache.clear()
                ResponsePayload.JsonText(
                    json.encodeToString(MangaExtensionDto.serializer(), mangaExtensionJson(installed.pkg)),
                )
            }
            method == "DELETE" && path.size == 3 && path[0] == "manga" && path[1] == "extensions" -> {
                mangaStore().remove(path[2])
                cache.clear()
                ResponsePayload.JsonText(OK)
            }
            method == "GET" && path.size == 4 && path[0] == "manga" && path[1] == "extensions" && path[3] == "icon" -> {
                val icon = mangaStore().icon(path[2]) ?: throw HttpError(404, "No icon for ${path[2]}")
                ResponsePayload.Binary(icon.bytes, icon.contentType, cacheControl = "public, max-age=86400")
            }
            method == "GET" && path == listOf("manga", "sources") -> {
                val list = mangaExtensions?.list().orEmpty()
                val sources =
                    list.flatMap { (ext, srcs) ->
                        val iconPresent = mangaExtensions?.hasIcon(ext.pkg) == true
                        srcs.map { it.toMangaSourceDto(ext.pkg, iconPresent) }
                    }
                ResponsePayload.JsonText(json.encodeToString(ListSerializer(MangaSourceDto.serializer()), sources))
            }
            path.size == 4 && path[0] == "manga" && path[1] == "sources" ->
                mangaSourceRoute(method, mangaSourceOf(path[2]), path[3], exchange)
            else -> throw HttpError(404, "Not found")
        }

    private fun AnimeCatalogueSource.dto(
        pkg: String,
        hasIcon: Boolean,
    ) = SourceDto(
        id = id.toString(),
        name = name,
        lang = lang,
        baseUrl = runCatching { (this as? AnimeHttpSource)?.baseUrl }.getOrNull().orEmpty(),
        supportsLatest = supportsLatest,
        pkg = pkg,
        isConfigurable = this is ConfigurableAnimeSource,
        supportsRelated = supportsRelatedAnime,
        supportsUrlResolve = this is ResolvableAnimeSource,
        hasIcon = hasIcon,
    )

    private fun sourceRoute(
        method: String,
        source: AnimeCatalogueSource,
        action: String,
        exchange: HttpExchange,
    ): String {
        val timeoutMs = if (action == "videos") VIDEOS_TIMEOUT_MS else REQUEST_TIMEOUT_MS
        val fresh = query(exchange)["fresh"] == "1"

        suspend fun cached(
            key: String,
            load: suspend () -> String,
        ): String {
            val fullKey = "${source.id}|$key"
            if (!fresh) cache.get(fullKey)?.let { return it }
            return load().also { cache.put(fullKey, it) }
        }

        return runBlocking {
            withTimeout(timeoutMs) {
                when {
                    method == "GET" && action == "popular" ->
                        cached("popular|${page(exchange)}") {
                            json.encodeToString(PageDto.serializer(), source.getPopularAnime(page(exchange)).dto())
                        }

                    method == "GET" && action == "latest" -> {
                        if (!source.supportsLatest) throw HttpError(400, "Source ${source.id} does not support latest updates")
                        cached("latest|${page(exchange)}") {
                            json.encodeToString(PageDto.serializer(), source.getLatestUpdates(page(exchange)).dto())
                        }
                    }

                    method == "GET" && action == "filters" ->
                        json.encodeToString(ListSerializer(FilterDto.serializer()), serializeFilters(source))

                    method == "GET" && action == "search" -> {
                        val result = source.getSearchAnime(page(exchange), query(exchange)["q"].orEmpty(), AnimeFilterList())
                        json.encodeToString(PageDto.serializer(), result.dto())
                    }

                    method == "POST" && action == "search" -> {
                        val req = body(exchange, SearchBody.serializer())
                        val filters = applyFilterChanges(source, req.filters)
                        val result = source.getSearchAnime(page(exchange), req.query, filters)
                        json.encodeToString(PageDto.serializer(), result.dto())
                    }

                    method == "GET" && action == "preferences" ->
                        json.encodeToString(ListSerializer(PreferenceDto.serializer()), listSourcePreferences(source))

                    method == "POST" && action == "preferences" -> {
                        val update = body(exchange, PreferenceUpdateBody.serializer())
                        val changed = updateSourcePreference(source, update)
                        if (changed) cache.dropSource(source.id)
                        val refreshed =
                            if (changed) {
                                val pkg = extensions.packageOf(source.id)
                                if (pkg != null) {
                                    extensions.reload(pkg).firstOrNull { it.id == source.id } ?: source
                                } else {
                                    source
                                }
                            } else {
                                source
                            }
                        json.encodeToString(ListSerializer(PreferenceDto.serializer()), listSourcePreferences(refreshed))
                    }

                    method == "POST" && action == "details" -> {
                        val item = body(exchange, ItemBody.serializer())
                        cached("details|${item.url}|${item.title}|${item.thumbnailUrl}") {
                            val anime =
                                SAnime.create().apply {
                                    url = item.url
                                    title = item.title
                                    thumbnail_url = item.thumbnailUrl
                                }
                            val details = fetchAnimeDetailsCompat(source, anime)
                            if (details.safeUrl().isBlank()) details.url = item.url
                            if (details.safeTitle().isBlank()) details.title = item.title
                            if (details.thumbnail_url.isNullOrBlank() && !item.thumbnailUrl.isNullOrBlank()) {
                                details.thumbnail_url = item.thumbnailUrl
                            }
                            json.encodeToString(AnimeDto.serializer(), details.dto())
                        }
                    }

                    method == "POST" && action == "episodes" -> {
                        val item = body(exchange, ItemBody.serializer())
                        val anime =
                            SAnime.create().apply {
                                url = item.url
                                title = item.title
                            }
                        val episodes = fetchEpisodesCompat(source, anime).map { it.dto() }
                        json.encodeToString(ListSerializer(EpisodeDto.serializer()), episodes)
                    }

                    method == "POST" && action == "seasons" -> {
                        val item = body(exchange, ItemBody.serializer())
                        val anime =
                            SAnime.create().apply {
                                url = item.url
                                title = item.title
                            }
                        val seasons = fetchSeasonsCompat(source, anime).map { it.dto() }
                        json.encodeToString(ListSerializer(AnimeDto.serializer()), seasons)
                    }

                    method == "POST" && action == "related" -> {
                        if (!source.supportsRelatedAnime) {
                            return@withTimeout json.encodeToString(ListSerializer(RelatedAnimeDto.serializer()), emptyList())
                        }
                        val item = body(exchange, ItemBody.serializer())
                        val anime =
                            SAnime.create().apply {
                                url = item.url
                                title = item.title
                            }
                        val related =
                            source.getRelatedAnimeList(anime).map { relation ->
                                RelatedAnimeDto(name = relation.name, animes = relation.animes.map { it.dto() })
                            }
                        json.encodeToString(ListSerializer(RelatedAnimeDto.serializer()), related)
                    }

                    method == "POST" && action == "resolve-url" -> {
                        if (source !is ResolvableAnimeSource) {
                            throw HttpError(400, "Source ${source.id} does not support URL resolution")
                        }
                        val req = body(exchange, ResolveUrlBody.serializer())
                        val resolved =
                            when (source.getUriType(req.url)) {
                                UriType.Anime -> ResolvedUrlDto("anime", anime = source.getAnime(req.url)?.dto())
                                UriType.Episode -> ResolvedUrlDto("episode", episode = source.getEpisode(req.url)?.dto())
                                UriType.Unknown -> ResolvedUrlDto("unknown")
                            }
                        json.encodeToString(ResolvedUrlDto.serializer(), resolved)
                    }

                    method == "POST" && action == "videos" -> {
                        val item = body(exchange, ItemBody.serializer())
                        val episode =
                            SEpisode.create().apply {
                                url = item.url
                                name = item.name
                            }
                        val videos =
                            resolveEpisodeVideos(
                                source,
                                episode,
                                extensions.localServers,
                                firstOnly = query(exchange)["first"] == "1",
                            ).map { resolved ->
                                val video = resolved.video
                                VideoDto(
                                    url = video.videoUrl,
                                    quality = video.videoTitle,
                                    headers = resolved.effectiveHeaders.toHeaderMap(),
                                    subtitles = video.subtitleTracks.filter { hasUsableVideoUrl(it.url) }.map { TrackDto(it.url, it.lang) },
                                    audioTracks = video.audioTracks.filter { hasUsableVideoUrl(it.url) }.map { TrackDto(it.url, it.lang) },
                                    preferred = video.preferred,
                                    resolution = video.resolution,
                                    bitrate = video.bitrate,
                                    timestamps = video.timestamps.map { it.dto() },
                                    hoster = resolved.hosterName,
                                )
                            }
                        json.encodeToString(ListSerializer(VideoDto.serializer()), videos)
                    }

                    else -> throw HttpError(404, "Not found")
                }
            }
        }
    }

    private fun mangaSourceRoute(
        method: String,
        source: CatalogueSource,
        action: String,
        exchange: HttpExchange,
    ): ResponsePayload {
        val fresh = query(exchange)["fresh"] == "1"

        suspend fun cached(
            key: String,
            load: suspend () -> String,
        ): String {
            val fullKey = "manga|${source.id}|$key"
            if (!fresh) cache.get(fullKey)?.let { return it }
            return load().also { cache.put(fullKey, it) }
        }

        return runBlocking {
            withTimeout(REQUEST_TIMEOUT_MS) {
                when {
                    method == "GET" && action == "popular" ->
                        ResponsePayload.JsonText(
                            cached("popular|${page(exchange)}") {
                                json.encodeToString(
                                    MangaPageDto.serializer(),
                                    source.getPopularManga(page(exchange)).toMangaPageDto(),
                                )
                            },
                        )

                    method == "GET" && action == "latest" -> {
                        if (!source.supportsLatest) {
                            throw HttpError(400, "Source ${source.id} does not support latest updates")
                        }
                        ResponsePayload.JsonText(
                            cached("latest|${page(exchange)}") {
                                json.encodeToString(
                                    MangaPageDto.serializer(),
                                    source.getLatestUpdates(page(exchange)).toMangaPageDto(),
                                )
                            },
                        )
                    }

                    method == "GET" && action == "filters" ->
                        ResponsePayload.JsonText(
                            json.encodeToString(
                                ListSerializer(FilterDto.serializer()),
                                serializeMangaFilters(source),
                            ),
                        )

                    method == "GET" && action == "search" -> {
                        val result = source.getSearchManga(page(exchange), query(exchange)["q"].orEmpty(), FilterList())
                        ResponsePayload.JsonText(
                            json.encodeToString(MangaPageDto.serializer(), result.toMangaPageDto()),
                        )
                    }

                    method == "POST" && action == "search" -> {
                        val req = body(exchange, SearchBody.serializer())
                        val filters = applyMangaFilterChanges(source, req.filters)
                        val result = source.getSearchManga(page(exchange), req.query, filters)
                        ResponsePayload.JsonText(
                            json.encodeToString(MangaPageDto.serializer(), result.toMangaPageDto()),
                        )
                    }

                    method == "GET" && action == "preferences" ->
                        ResponsePayload.JsonText(
                            json.encodeToString(
                                ListSerializer(PreferenceDto.serializer()),
                                listMangaSourcePreferences(source),
                            ),
                        )

                    method == "POST" && action == "preferences" -> {
                        val update = body(exchange, PreferenceUpdateBody.serializer())
                        val changed = updateMangaSourcePreference(source, update)
                        if (changed) cache.clear()
                        val refreshed =
                            if (changed) {
                                val pkg = mangaStore().packageOf(source.id)
                                if (pkg != null) {
                                    mangaStore().reload(pkg).firstOrNull { it.id == source.id } ?: source
                                } else {
                                    source
                                }
                            } else {
                                source
                            }
                        ResponsePayload.JsonText(
                            json.encodeToString(
                                ListSerializer(PreferenceDto.serializer()),
                                listMangaSourcePreferences(refreshed),
                            ),
                        )
                    }

                    method == "POST" && action == "details" -> {
                        val item = body(exchange, ItemBody.serializer())
                        ResponsePayload.JsonText(
                            cached("details|${item.url}|${item.title}|${item.thumbnailUrl}") {
                                val manga =
                                    SManga.create().apply {
                                        url = item.url
                                        title = item.title
                                        thumbnail_url = item.thumbnailUrl
                                    }
                                val updated =
                                    source.getMangaUpdate(
                                        manga,
                                        emptyList(),
                                        fetchDetails = true,
                                        fetchChapters = false,
                                    ).manga
                                if (runCatching { updated.url }.getOrDefault("").isBlank()) updated.url = item.url
                                if (runCatching { updated.title }.getOrDefault("").isBlank()) updated.title = item.title
                                if (updated.thumbnail_url.isNullOrBlank() && !item.thumbnailUrl.isNullOrBlank()) {
                                    updated.thumbnail_url = item.thumbnailUrl
                                }
                                json.encodeToString(MangaDto.serializer(), updated.toMangaDto())
                            },
                        )
                    }

                    method == "POST" && action == "chapters" -> {
                        val item = body(exchange, ItemBody.serializer())
                        val manga =
                            SManga.create().apply {
                                url = item.url
                                title = item.title
                            }
                        val chapters =
                            source.getMangaUpdate(
                                manga,
                                emptyList(),
                                fetchDetails = false,
                                fetchChapters = true,
                            ).chapters.map { it.toChapterDto() }
                        ResponsePayload.JsonText(
                            json.encodeToString(ListSerializer(ChapterDto.serializer()), chapters),
                        )
                    }

                    method == "POST" && action == "pages" -> {
                        val item = body(exchange, ItemBody.serializer())
                        val chapter =
                            SChapter.create().apply {
                                url = item.url
                                name = item.name.ifBlank { item.title }
                            }
                        val pages = fetchMangaPagesResolved(source, chapter)
                        ResponsePayload.JsonText(
                            json.encodeToString(ListSerializer(MangaChapterPageDto.serializer()), pages),
                        )
                    }

                    method == "POST" && action == "image" -> {
                        val req = body(exchange, MangaImageBody.serializer())
                        val img = fetchMangaImageBytes(source, req.url, req.imageUrl)
                        val bytes = java.util.Base64.getDecoder().decode(img.bodyBase64)
                        ResponsePayload.Binary(bytes, img.contentType, cacheControl = "public, max-age=3600")
                    }

                    else -> throw HttpError(404, "Not found")
                }
            }
        }
    }
}

/** Supports both classic `getAnimeDetails` and lib 17 `getAnimeEpisodeUpdate`. */
@Suppress("DEPRECATION")
private suspend fun fetchAnimeDetailsCompat(
    source: AnimeCatalogueSource,
    anime: SAnime,
): SAnime =
    try {
        source.getAnimeDetails(anime)
    } catch (_: UnsupportedOperationException) {
        source.getAnimeEpisodeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime
    }

/** Supports both classic `getEpisodeList` and lib 17 `getAnimeEpisodeUpdate`. */
@Suppress("DEPRECATION")
private suspend fun fetchEpisodesCompat(
    source: AnimeCatalogueSource,
    anime: SAnime,
): List<SEpisode> =
    try {
        source.getEpisodeList(anime)
    } catch (_: UnsupportedOperationException) {
        source.getAnimeEpisodeUpdate(anime, emptyList(), fetchDetails = false, fetchEpisodes = true).episodes
    }

/** Supports both classic `getSeasonList` and lib 17 `getAnimeSeasonUpdate`. */
@Suppress("DEPRECATION")
private suspend fun fetchSeasonsCompat(
    source: AnimeCatalogueSource,
    anime: SAnime,
): List<SAnime> =
    try {
        source.getSeasonList(anime)
    } catch (_: UnsupportedOperationException) {
        source.getAnimeSeasonUpdate(anime, emptyList(), fetchDetails = false, fetchSeasons = true).seasons
    }
