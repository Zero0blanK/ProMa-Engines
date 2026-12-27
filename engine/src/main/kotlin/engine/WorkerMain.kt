package engine

import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.AnimeSourceFactory
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import suwayomi.tachidesk.manga.impl.util.ChildFirstURLClassLoader
import suwayomi.tachidesk.manga.impl.util.PackageTools
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists

private val workerJson =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        classDiscriminator = "type"
    }

private val ANIME_SUPPORTED_LIBS = setOf(14.0, 16.0, 17.0)
private const val MANGA_MIN_LIB = 1.2
private const val MANGA_MAX_LIB = 2.0
private const val MAX_LOADED_PACKAGES = 2
private const val PLAYBACK_LEASE_NS = 120_000_000_000L

@Serializable
private data class WorkerRequest(
    val id: Long,
    val op: String,
    val params: JsonObject = JsonObject(emptyMap()),
)

@Serializable
private data class WorkerResponse(
    val id: Long,
    val ok: Boolean,
    val status: Int = 200,
    val data: JsonElement? = null,
    val error: String? = null,
)

private sealed interface LoadedBundle {
    val pkg: String
    val jarPath: Path

    data class Anime(
        override val pkg: String,
        override val jarPath: Path,
        val sources: List<AnimeCatalogueSource>,
    ) : LoadedBundle

    data class Manga(
        override val pkg: String,
        override val jarPath: Path,
        val sources: List<CatalogueSource>,
    ) : LoadedBundle
}

private class WorkerRuntime(
    private val dataDir: Path,
) {
    private val localServers = LocalHttpServers()
    private val playbackUntil = mutableMapOf<String, Long>()
    // LinkedHashMap in access-order gives O(1) LRU eviction so only MAX_LOADED_PACKAGES stay in Metaspace.
    private val loaded = LinkedHashMap<String, LoadedBundle>(4, 0.75f, true)

    fun handle(req: WorkerRequest): WorkerResponse =
        try {
            val result: JsonElement =
                when (req.op) {
                    "ping" ->
                        buildJsonObject {
                            put("ok", true)
                            put("version", ENGINE_VERSION)
                            put("loadedPackages", loaded.size)
                        }
                    "convert_apk" -> handleConvertApk(req.params)
                    "anime_call" -> handleAnimeCall(req.params)
                    "manga_call" -> handleMangaCall(req.params)
                    "lease_playback" -> {
                        val key = req.params["cacheKey"]?.jsonPrimitive?.contentOrNull
                        val sourceId = req.params["sourceId"]?.jsonPrimitive?.longOrNull
                        val port = req.params["port"]?.jsonPrimitive?.intOrNull
                        val bundle = loaded[key] as? LoadedBundle.Anime
                        if (key == null || sourceId == null || port == null ||
                            bundle?.sources?.any { it.id == sourceId } != true ||
                            localServers.activePort(sourceId) != port
                        ) {
                            return WorkerResponse(req.id, ok = false, status = 410, error = "Playback lease expired")
                        }
                        playbackUntil[key] = System.nanoTime() + PLAYBACK_LEASE_NS
                        buildJsonObject { put("ok", true) }
                    }
                    "unload" -> {
                        val key = req.params["cacheKey"]?.jsonPrimitive?.contentOrNull
                            ?: req.params["pkg"]?.jsonPrimitive?.contentOrNull
                        if (key != null) unloadKey(key)
                        buildJsonObject { put("ok", true) }
                    }
                    else -> return WorkerResponse(req.id, ok = false, status = 400, error = "Unknown worker op: ${req.op}")
                }
            WorkerResponse(req.id, ok = true, status = 200, data = result)
        } catch (err: ExtensionError) {
            WorkerResponse(req.id, ok = false, status = 400, error = err.message ?: "Extension error")
        } catch (err: IllegalArgumentException) {
            WorkerResponse(req.id, ok = false, status = 400, error = err.message ?: "Invalid argument")
        } catch (_: TimeoutCancellationException) {
            WorkerResponse(req.id, ok = false, status = 504, error = "Upstream source timed out")
        } catch (_: StackOverflowError) {
            WorkerResponse(
                req.id,
                ok = false,
                status = 502,
                error = "StackOverflowError: extension exceeded JVM stack limit while parsing source response",
            )
        } catch (err: Throwable) {
            WorkerResponse(
                req.id,
                ok = false,
                status = 502,
                error = "${err::class.simpleName}: ${err.message}",
            )
        }

    fun closeAll() {
        localServers.stopAll()
        for (key in loaded.keys.toList()) {
            runCatching { unloadKey(key) }
        }
        for (key in PackageTools.jarLoaderMap.keys.toList()) {
            runCatching { PackageTools.jarLoaderMap.remove(key)?.close() }
        }
    }

    private fun unloadKey(key: String) {
        playbackUntil.remove(key)
        val removed = loaded.remove(key) ?: return
        if (removed is LoadedBundle.Anime) {
            for (s in removed.sources) localServers.stopFor(s.id)
        }
        PackageTools.jarLoaderMap.remove(removed.jarPath.absolutePathString())?.close()
    }

    private fun evictIfNeeded(exceptKey: String) {
        while (loaded.size >= MAX_LOADED_PACKAGES) {
            val now = System.nanoTime()
            val oldest = loaded.keys.firstOrNull { key ->
                key != exceptKey && playbackUntil[key]?.let { it - now > 0 } != true
            } ?: throw ExtensionError("The worker's package slots are in use by active playback")
            unloadKey(oldest)
        }
    }

    private fun handleConvertApk(params: JsonObject): JsonElement {
        val kind = params["kind"]?.jsonPrimitive?.contentOrNull ?: "anime"
        val apkPath = Path.of(params["apkPath"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("apkPath required"))
        val expectedPkg = params["expectedPkg"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("expectedPkg required")
        val outJarPath = Path.of(params["outJarPath"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("outJarPath required"))
        val hasIcon = params["hasIcon"]?.jsonPrimitive?.contentOrNull == "true"

        validatePackageName(expectedPkg)
        if (!apkPath.exists()) throw ExtensionError("APK file not found")

        val info = PackageTools.getPackageInfo(apkPath)
        val meta = info.applicationInfo.metaData
        if (info.packageName != expectedPkg) {
            throw ExtensionError("The APK is ${info.packageName}, not $expectedPkg")
        }

        val (name, lib, className, nsfw) =
            if (kind == "manga") {
                if (info.reqFeatures.orEmpty().none { it.name == "tachiyomi.extension" }) {
                    throw ExtensionError("$expectedPkg is not a Tachiyomi/Mihon manga extension")
                }
                val libStr =
                    meta.getString("tachiyomix.extensionLib")
                        ?.trim()
                        ?.takeIf { it.toDoubleOrNull()?.let { n -> n > 0.0 } == true }
                        ?: meta.getString("tachiyomi.extension.lib")
                            ?.trim()
                            ?.takeIf { it.toDoubleOrNull()?.let { n -> n > 0.0 } == true }
                        ?: info.versionName.substringBeforeLast('.', "").takeIf { it.isNotBlank() }
                val libNum = libStr?.toDoubleOrNull()
                if (libNum != null && (libNum < MANGA_MIN_LIB || libNum > MANGA_MAX_LIB)) {
                    throw ExtensionError("$expectedPkg needs manga extension lib $libStr; supported: $MANGA_MIN_LIB..$MANGA_MAX_LIB")
                }
                val declared =
                    meta.getString("tachiyomi.extension.class")?.trim()
                        ?: throw ExtensionError("$expectedPkg names no manga extension class")
                val resolvedClass = if (declared.startsWith(".")) info.packageName + declared else declared
                val extName =
                    meta.getString("tachiyomix.name")?.trim()?.takeIf { it.isNotBlank() }
                        ?: info.applicationInfo.nonLocalizedLabel?.toString()?.removePrefix("Tachiyomi: ")?.trim()
                            ?.takeIf { it.isNotBlank() }
                        ?: info.packageName
                val isNsfw =
                    meta.getString("tachiyomix.contentWarning")?.toIntOrNull()?.let { it > 0 } == true ||
                        meta.getString("tachiyomi.extension.nsfw") == "1"
                Tuple4(extName, libStr, resolvedClass, isNsfw)
            } else {
                if (info.reqFeatures.orEmpty().none { it.name == "tachiyomi.animeextension" }) {
                    throw ExtensionError("$expectedPkg is not an Aniyomi anime extension")
                }
                val libStr = meta.getString("aniyomix.extensionLib")
                if (libStr?.toDoubleOrNull() !in ANIME_SUPPORTED_LIBS) {
                    throw ExtensionError("$expectedPkg needs extension lib $libStr; supported: ${ANIME_SUPPORTED_LIBS.joinToString()}")
                }
                val declared =
                    meta.getString("tachiyomi.animeextension.class")?.trim()
                        ?: throw ExtensionError("$expectedPkg names no extension class")
                val resolvedClass = if (declared.startsWith(".")) info.packageName + declared else declared
                val extName =
                    meta.getString("aniyomix.name")
                        ?: info.applicationInfo.nonLocalizedLabel?.toString()
                        ?: info.packageName
                val isNsfw =
                    meta.getString("aniyomix.contentWarning")?.toIntOrNull()?.let { it > 0 } == true ||
                        meta.getString("tachiyomi.animeextension.nsfw") == "1"
                Tuple4(extName, libStr, resolvedClass, isNsfw)
            }

        val cacheKey = "$kind:$expectedPkg"
        unloadKey(cacheKey)
        outJarPath.parent?.let { Files.createDirectories(it) }
        outJarPath.deleteIfExists()

        PackageTools.dex2jar(apkPath, outJarPath)
        fixConvertedJarBytecode(outJarPath)

        // Validate staged jar in an isolated loader and extract source descriptors.
        val sourcesJson: JsonElement =
            ChildFirstURLClassLoader(arrayOf(outJarPath.toUri().toURL())).use { loader ->
                val clazz = Class.forName(className, false, loader)
                val instance = clazz.getDeclaredConstructor().newInstance()
                if (kind == "manga") {
                    val sources = extractMangaCatalogueSources(instance, className)
                    workerJson.encodeToJsonElement(
                        ListSerializer(MangaSourceDto.serializer()),
                        sources.map { it.toMangaSourceDto(expectedPkg, hasIcon) },
                    )
                } else {
                    val sources = extractAnimeSources(instance, className)
                    workerJson.encodeToJsonElement(
                        ListSerializer(SourceDto.serializer()),
                        sources.map { it.toAnimeSourceDto(expectedPkg, hasIcon) },
                    )
                }
            }

        return buildJsonObject {
            put("pkg", info.packageName)
            put("kind", kind)
            put("name", name)
            put("version", info.versionName)
            if (lib != null) put("lib", lib) else put("lib", JsonNull)
            put("className", className)
            put("nsfw", nsfw)
            put("sources", sourcesJson)
        }
    }

    private fun loadAnimeBundle(
        pkg: String,
        className: String,
        jarPath: Path,
        forceReload: Boolean = false,
    ): LoadedBundle.Anime {
        val key = "anime:$pkg"
        if (forceReload) unloadKey(key)
        (loaded[key] as? LoadedBundle.Anime)?.let { return it }
        evictIfNeeded(key)
        if (!jarPath.exists()) throw ExtensionError("$pkg has no converted jar at $jarPath")
        val instance = loadJarInstance(jarPath, className)
        val sources = extractAnimeSources(instance, className)
        val bundle = LoadedBundle.Anime(pkg, jarPath, sources)
        loaded[key] = bundle
        return bundle
    }

    private fun loadMangaBundle(
        pkg: String,
        className: String,
        jarPath: Path,
        forceReload: Boolean = false,
    ): LoadedBundle.Manga {
        val key = "manga:$pkg"
        if (forceReload) unloadKey(key)
        (loaded[key] as? LoadedBundle.Manga)?.let { return it }
        evictIfNeeded(key)
        if (!jarPath.exists()) throw ExtensionError("$pkg has no converted jar at $jarPath")
        val instance = loadJarInstance(jarPath, className)
        val sources = extractMangaCatalogueSources(instance, className)
        val bundle = LoadedBundle.Manga(pkg, jarPath, sources)
        loaded[key] = bundle
        return bundle
    }

    private fun loadJarInstance(
        jarPath: Path,
        className: String,
    ): Any =
        try {
            runBlocking { PackageTools.loadExtensionSources(jarPath, className) }
        } catch (_: VerifyError) {
            PackageTools.jarLoaderMap.remove(jarPath.absolutePathString())?.close()
            fixConvertedJarBytecode(jarPath)
            runBlocking { PackageTools.loadExtensionSources(jarPath, className) }
        }

    private fun handleAnimeCall(params: JsonObject): JsonElement {
        val pkg = params["pkg"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("pkg required")
        val className = params["className"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("className required")
        val jarPath = Path.of(params["jarPath"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("jarPath required"))
        val sourceId = params["sourceId"]?.jsonPrimitive?.longOrNull ?: throw ExtensionError("sourceId required")
        val action = params["action"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("action required")
        val timeoutMs = params["timeoutMs"]?.jsonPrimitive?.longOrNull?.coerceIn(5_000L, 240_000L) ?: 45_000L

        val bundle = loadAnimeBundle(pkg, className, jarPath)
        val source = bundle.sources.firstOrNull { it.id == sourceId }
            ?: throw ExtensionError("Source $sourceId not found in $pkg")

        return runBlocking {
            withTimeout(timeoutMs) {
                when (action) {
                    "popular" -> {
                        val page = params["page"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 10_000) ?: 1
                        workerJson.encodeToJsonElement(PageDto.serializer(), source.getPopularAnime(page).toAnimePageDto())
                    }
                    "latest" -> {
                        if (!source.supportsLatest) throw IllegalArgumentException("Source ${source.id} does not support latest updates")
                        val page = params["page"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 10_000) ?: 1
                        workerJson.encodeToJsonElement(PageDto.serializer(), source.getLatestUpdates(page).toAnimePageDto())
                    }
                    "filters" ->
                        workerJson.encodeToJsonElement(ListSerializer(FilterDto.serializer()), serializeFilters(source))
                    "search" -> {
                        val page = params["page"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 10_000) ?: 1
                        val query = params["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val changes =
                            params["filters"]?.let {
                                workerJson.decodeFromJsonElement(ListSerializer(FilterChangeDto.serializer()), it)
                            }.orEmpty()
                        val filters = if (changes.isEmpty()) AnimeFilterList() else applyFilterChanges(source, changes)
                        workerJson.encodeToJsonElement(PageDto.serializer(), source.getSearchAnime(page, query, filters).toAnimePageDto())
                    }
                    "preferences_get" ->
                        workerJson.encodeToJsonElement(ListSerializer(PreferenceDto.serializer()), listSourcePreferences(source))
                    "preferences_set" -> {
                        val bodyElem = params["body"] ?: throw IllegalArgumentException("body required")
                        val update = workerJson.decodeFromJsonElement(PreferenceUpdateBody.serializer(), bodyElem)
                        val changed = updateSourcePreference(source, update)
                        val refreshed =
                            if (changed) {
                                loadAnimeBundle(pkg, className, jarPath, forceReload = true)
                                    .sources.firstOrNull { it.id == sourceId } ?: source
                            } else {
                                source
                            }
                        workerJson.encodeToJsonElement(ListSerializer(PreferenceDto.serializer()), listSourcePreferences(refreshed))
                    }
                    "details" -> {
                        val item = decodeItemBody(params)
                        val anime =
                            SAnime.create().apply {
                                url = item.url
                                title = item.title
                                thumbnail_url = item.thumbnailUrl
                            }
                        val details = fetchAnimeDetailsWorkerCompat(source, anime)
                        if (runCatching { details.url }.getOrDefault("").isBlank()) details.url = item.url
                        if (runCatching { details.title }.getOrDefault("").isBlank()) details.title = item.title
                        if (details.thumbnail_url.isNullOrBlank() && !item.thumbnailUrl.isNullOrBlank()) {
                            details.thumbnail_url = item.thumbnailUrl
                        }
                        workerJson.encodeToJsonElement(AnimeDto.serializer(), details.toAnimeDto())
                    }
                    "episodes" -> {
                        val item = decodeItemBody(params)
                        val anime =
                            SAnime.create().apply {
                                url = item.url
                                title = item.title
                            }
                        val episodes = fetchEpisodesWorkerCompat(source, anime).map { it.toEpisodeDto() }
                        workerJson.encodeToJsonElement(ListSerializer(EpisodeDto.serializer()), episodes)
                    }
                    "seasons" -> {
                        val item = decodeItemBody(params)
                        val anime =
                            SAnime.create().apply {
                                url = item.url
                                title = item.title
                            }
                        val seasons = fetchSeasonsWorkerCompat(source, anime).map { it.toAnimeDto() }
                        workerJson.encodeToJsonElement(ListSerializer(AnimeDto.serializer()), seasons)
                    }
                    "related" -> {
                        if (!source.supportsRelatedAnime) {
                            return@withTimeout workerJson.encodeToJsonElement(
                                ListSerializer(RelatedAnimeDto.serializer()),
                                emptyList(),
                            )
                        }
                        val item = decodeItemBody(params)
                        val anime =
                            SAnime.create().apply {
                                url = item.url
                                title = item.title
                            }
                        val related =
                            source.getRelatedAnimeList(anime).map { relation ->
                                RelatedAnimeDto(name = relation.name, animes = relation.animes.map { it.toAnimeDto() })
                            }
                        workerJson.encodeToJsonElement(ListSerializer(RelatedAnimeDto.serializer()), related)
                    }
                    "resolve_url" -> {
                        if (source !is ResolvableAnimeSource) {
                            throw IllegalArgumentException("Source ${source.id} does not support URL resolution")
                        }
                        val url = params["url"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("url required")
                        val resolved =
                            when (source.getUriType(url)) {
                                UriType.Anime -> ResolvedUrlDto("anime", anime = source.getAnime(url)?.toAnimeDto())
                                UriType.Episode -> ResolvedUrlDto("episode", episode = source.getEpisode(url)?.toEpisodeDto())
                                UriType.Unknown -> ResolvedUrlDto("unknown")
                            }
                        workerJson.encodeToJsonElement(ResolvedUrlDto.serializer(), resolved)
                    }
                    "videos" -> {
                        val item = decodeItemBody(params)
                        val firstOnly = params["first"]?.jsonPrimitive?.contentOrNull == "true"
                        val episode =
                            SEpisode.create().apply {
                                url = item.url
                                name = item.name
                            }
                        val videos =
                            resolveEpisodeVideos(source, episode, localServers, firstOnly = firstOnly).map { resolved ->
                                val video = resolved.video
                                VideoDto(
                                    url = video.videoUrl,
                                    quality = video.videoTitle,
                                    headers = resolved.effectiveHeaders?.toMultimap()?.mapValues { it.value.joinToString(", ") }.orEmpty(),
                                    subtitles = video.subtitleTracks.filter { hasUsableVideoUrl(it.url) }.map { TrackDto(it.url, it.lang) },
                                    audioTracks = video.audioTracks.filter { hasUsableVideoUrl(it.url) }.map { TrackDto(it.url, it.lang) },
                                    preferred = video.preferred,
                                    resolution = video.resolution,
                                    bitrate = video.bitrate,
                                    timestamps = video.timestamps.map { TimestampDto(it.start, it.end, it.name, it.type.name) },
                                    hoster = resolved.hosterName,
                                )
                            }
                        val payload = workerJson.encodeToJsonElement(ListSerializer(VideoDto.serializer()), videos)
                        val port = localServers.activePort(sourceId)
                        if (port == null) {
                            payload
                        } else {
                            // Rust verifies each returned URL against this actual bound port.
                            playbackUntil["anime:$pkg"] = System.nanoTime() + PLAYBACK_LEASE_NS
                            buildJsonObject {
                                put("videos", payload)
                                put("localPlaybackPort", port)
                            }
                        }
                    }
                    else -> throw IllegalArgumentException("Unknown anime action: $action")
                }
            }
        }
    }

    private fun handleMangaCall(params: JsonObject): JsonElement {
        val pkg = params["pkg"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("pkg required")
        val className = params["className"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("className required")
        val jarPath = Path.of(params["jarPath"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("jarPath required"))
        val sourceId = params["sourceId"]?.jsonPrimitive?.longOrNull ?: throw ExtensionError("sourceId required")
        val action = params["action"]?.jsonPrimitive?.contentOrNull ?: throw ExtensionError("action required")
        val timeoutMs = params["timeoutMs"]?.jsonPrimitive?.longOrNull?.coerceIn(5_000L, 180_000L) ?: 45_000L

        val bundle = loadMangaBundle(pkg, className, jarPath)
        val source = bundle.sources.firstOrNull { it.id == sourceId }
            ?: throw ExtensionError("Manga source $sourceId not found in $pkg")

        return runBlocking {
            withTimeout(timeoutMs) {
                when (action) {
                    "popular" -> {
                        val page = params["page"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 10_000) ?: 1
                        workerJson.encodeToJsonElement(MangaPageDto.serializer(), source.getPopularManga(page).toMangaPageDto())
                    }
                    "latest" -> {
                        if (!source.supportsLatest) throw IllegalArgumentException("Source ${source.id} does not support latest updates")
                        val page = params["page"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 10_000) ?: 1
                        workerJson.encodeToJsonElement(MangaPageDto.serializer(), source.getLatestUpdates(page).toMangaPageDto())
                    }
                    "filters" ->
                        workerJson.encodeToJsonElement(ListSerializer(FilterDto.serializer()), serializeMangaFilters(source))
                    "search" -> {
                        val page = params["page"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 10_000) ?: 1
                        val query = params["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val changes =
                            params["filters"]?.let {
                                workerJson.decodeFromJsonElement(ListSerializer(FilterChangeDto.serializer()), it)
                            }.orEmpty()
                        val filters = if (changes.isEmpty()) FilterList() else applyMangaFilterChanges(source, changes)
                        workerJson.encodeToJsonElement(MangaPageDto.serializer(), source.getSearchManga(page, query, filters).toMangaPageDto())
                    }
                    "preferences_get" ->
                        workerJson.encodeToJsonElement(ListSerializer(PreferenceDto.serializer()), listMangaSourcePreferences(source))
                    "preferences_set" -> {
                        val bodyElem = params["body"] ?: throw IllegalArgumentException("body required")
                        val update = workerJson.decodeFromJsonElement(PreferenceUpdateBody.serializer(), bodyElem)
                        val changed = updateMangaSourcePreference(source, update)
                        val refreshed =
                            if (changed) {
                                loadMangaBundle(pkg, className, jarPath, forceReload = true)
                                    .sources.firstOrNull { it.id == sourceId } ?: source
                            } else {
                                source
                            }
                        workerJson.encodeToJsonElement(ListSerializer(PreferenceDto.serializer()), listMangaSourcePreferences(refreshed))
                    }
                    "details" -> {
                        val item = decodeItemBody(params)
                        val manga =
                            SManga.create().apply {
                                url = item.url
                                title = item.title
                                thumbnail_url = item.thumbnailUrl
                            }
                        val updated = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
                        if (runCatching { updated.url }.getOrDefault("").isBlank()) updated.url = item.url
                        if (runCatching { updated.title }.getOrDefault("").isBlank()) updated.title = item.title
                        if (updated.thumbnail_url.isNullOrBlank() && !item.thumbnailUrl.isNullOrBlank()) {
                            updated.thumbnail_url = item.thumbnailUrl
                        }
                        workerJson.encodeToJsonElement(MangaDto.serializer(), updated.toMangaDto())
                    }
                    "chapters" -> {
                        val item = decodeItemBody(params)
                        val manga =
                            SManga.create().apply {
                                url = item.url
                                title = item.title
                            }
                        val chapters =
                            source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true)
                                .chapters.map { it.toChapterDto() }
                        workerJson.encodeToJsonElement(ListSerializer(ChapterDto.serializer()), chapters)
                    }
                    "pages" -> {
                        val item = decodeItemBody(params)
                        val chapter =
                            SChapter.create().apply {
                                url = item.url
                                name = item.name.ifBlank { item.title }
                            }
                        val pages = fetchMangaPagesResolved(source, chapter)
                        workerJson.encodeToJsonElement(ListSerializer(MangaChapterPageDto.serializer()), pages)
                    }
                    "image_bytes" -> {
                        val pageUrl = params["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val imageUrl = params["imageUrl"]?.jsonPrimitive?.contentOrNull
                        val img = fetchMangaImageBytes(source, pageUrl, imageUrl)
                        workerJson.encodeToJsonElement(MangaImageBytesDto.serializer(), img)
                    }
                    else -> throw IllegalArgumentException("Unknown manga action: $action")
                }
            }
        }
    }

    private fun decodeItemBody(params: JsonObject): ItemBody {
        val bodyObj = params["body"]?.jsonObject ?: params
        return workerJson.decodeFromJsonElement(ItemBody.serializer(), bodyObj)
    }
}

private data class Tuple4<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

private fun extractAnimeSources(
    instance: Any,
    className: String,
): List<AnimeCatalogueSource> =
    when (instance) {
        is AnimeSource -> listOf(instance)
        is AnimeSourceFactory -> instance.createSources()
        else -> throw ExtensionError("$className is not an anime source")
    }.filterIsInstance<AnimeCatalogueSource>()

private fun AnimeCatalogueSource.toAnimeSourceDto(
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

private fun SAnime.toAnimeDto() =
    AnimeDto(
        url = runCatching { url }.getOrDefault(""),
        title = runCatching { title }.getOrDefault(""),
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

private fun SEpisode.toEpisodeDto() =
    EpisodeDto(
        url = runCatching { url }.getOrDefault(""),
        name = runCatching { name }.getOrDefault(""),
        episodeNumber = episode_number,
        dateUpload = date_upload,
        scanlator = scanlator,
        filler = fillermark,
        summary = summary,
        previewUrl = preview_url,
    )

private fun eu.kanade.tachiyomi.animesource.model.AnimesPage.toAnimePageDto() =
    PageDto(animes.map { it.toAnimeDto() }, hasNextPage)

@Suppress("DEPRECATION")
private suspend fun fetchAnimeDetailsWorkerCompat(
    source: AnimeCatalogueSource,
    anime: SAnime,
): SAnime =
    try {
        source.getAnimeDetails(anime)
    } catch (_: UnsupportedOperationException) {
        source.getAnimeEpisodeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime
    }

@Suppress("DEPRECATION")
private suspend fun fetchEpisodesWorkerCompat(
    source: AnimeCatalogueSource,
    anime: SAnime,
): List<SEpisode> =
    try {
        source.getEpisodeList(anime)
    } catch (_: UnsupportedOperationException) {
        source.getAnimeEpisodeUpdate(anime, emptyList(), fetchDetails = false, fetchEpisodes = true).episodes
    }

@Suppress("DEPRECATION")
private suspend fun fetchSeasonsWorkerCompat(
    source: AnimeCatalogueSource,
    anime: SAnime,
): List<SAnime> =
    try {
        source.getSeasonList(anime)
    } catch (_: UnsupportedOperationException) {
        source.getAnimeSeasonUpdate(anime, emptyList(), fetchDetails = false, fetchSeasons = true).seasons
    }

/**
 * Headless stdin/stdout JSON-RPC DEX worker launched lazily by the Rust engine host.
 * Never opens an HTTP server or eagerly loads all installed extensions — loads only
 * the single requested extension jar (LRU cap 2) and exits cleanly when stdin closes.
 */
fun main() {
    // Reserve original stdout strictly for UTF-8 framed JSON-RPC replies; redirect noisy extension logs to stderr.
    val rpcOut = PrintStream(System.out, true, Charsets.UTF_8)
    System.setOut(System.err)

    val data = Path.of(System.getenv("ANIME_ENGINE_DATA") ?: "anime-engine-data").toAbsolutePath()
    bootstrapSuwayomi(data)

    val runtime = WorkerRuntime(data)
    Runtime.getRuntime().addShutdownHook(Thread({ runtime.closeAll() }, "dex-worker-shutdown"))

    // Signal readiness to the Rust host.
    rpcOut.println("""{"ready":true,"version":"$ENGINE_VERSION"}""")
    rpcOut.flush()

    val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
    while (true) {
        val line = reader.readLine() ?: break
        if (line.isBlank()) continue
        val req =
            runCatching { workerJson.decodeFromString(WorkerRequest.serializer(), line) }.getOrNull()
                ?: continue
        if (req.op == "shutdown") {
            rpcOut.println(workerJson.encodeToString(WorkerResponse.serializer(), WorkerResponse(req.id, ok = true)))
            rpcOut.flush()
            break
        }
        val resp = runtime.handle(req)
        rpcOut.println(workerJson.encodeToString(WorkerResponse.serializer(), resp))
        rpcOut.flush()
    }
    runtime.closeAll()
}
