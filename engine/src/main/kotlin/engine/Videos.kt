package engine

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReferenceArray

/** How many servers ("hosters") of one episode are queried for videos. */
private val MAX_HOSTERS: Int =
    System.getenv("ANIME_ENGINE_MAX_HOSTERS")?.toIntOrNull()?.coerceIn(1, 24) ?: 10

/** Bounded parallelism when resolving hosters and lazy videos for a single episode. */
private const val HOSTER_CONCURRENCY = 4
private const val VIDEO_CONCURRENCY = 4
private const val HOSTER_TIMEOUT_MS = 25_000L
private const val VIDEO_TIMEOUT_MS = 15_000L
private val LOCAL_PLAYBACK_PLACEHOLDER = Regex("${Regex.escape(HttpServer.PLACEHOLDER_URL)}(?!\\d)")

/** A resolved video paired with the hoster name it came from (if any) and effective headers. */
data class ResolvedVideo(
    val video: Video,
    val hosterName: String? = null,
    val effectiveHeaders: Headers? = null,
)

/**
 * Tracks optional local NanoHTTPD [HttpServer] instances created by lib 17 extensions
 * (`Video.usesHttpServer()` + `AnimeHttpSource.createHttpServer()`).
 */
class LocalHttpServers {
    private val servers = ConcurrentHashMap<Long, HttpServer>()

    fun ensureStarted(source: AnimeHttpSource): String {
        val server =
            servers.compute(source.id) { _, current ->
                if (current != null && current.isRunning()) return@compute current
                current?.stop()

                val next = checkNotNull(source.createHttpServer()) {
                    "Source ${source.name} did not provide its local playback server"
                }
                try {
                    next.start()
                    check(next.isRunning()) { "Local playback server for ${source.name} did not start" }
                    next
                } catch (error: Exception) {
                    runCatching { next.stop() }.exceptionOrNull()?.let(error::addSuppressed)
                    throw error
                }
            }
        return checkNotNull(server).url
    }

    fun activePort(sourceId: Long): Int? =
        servers[sourceId]?.takeIf { it.isRunning() }?.listeningPort

    fun stopFor(sourceId: Long) {
        servers.remove(sourceId)?.let { runCatching { it.stop() } }
    }

    fun stopAll() {
        val ids = servers.keys.toList()
        for (id in ids) stopFor(id)
    }
}

/**
 * Resolves an episode's playable videos the way Aniyomi asks for them:
 * - Lib 16/17 extensions expose hosters via [AnimeSource.getHosterList]; hosters are sorted
 *   with [AnimeHttpSource.sortHosters] before capping at [MAX_HOSTERS], then resolved
 *   concurrently with per-hoster and per-video timeouts so one slow/dead hoster never stalls
 *   the episode.
 * - Older lib 14/15 extensions throw [IllegalStateException], [UnsupportedOperationException],
 *   or [NotImplementedError] from [AnimeSource.getHosterList] and fall back directly to
 *   [AnimeSource.getVideoList].
 * - Videos that require [AnimeHttpSource.resolveVideo] or legacy [AnimeHttpSource.getVideoUrl]
 *   are resolved concurrently; local [HttpServer] URLs (`http://localhost:1/...`) are rewritten
 *   when [localServers] is provided; source default [AnimeHttpSource.headers] are applied when
 *   a video carries no headers of its own; results are sorted via [AnimeHttpSource.sortVideos]
 *   with `preferred` videos prioritized and duplicate streams removed.
 */
suspend fun resolveEpisodeVideos(
    source: AnimeSource,
    episode: SEpisode,
    localServers: LocalHttpServers? = null,
    hosterTimeoutMs: Long = HOSTER_TIMEOUT_MS,
    videoTimeoutMs: Long = VIDEO_TIMEOUT_MS,
    /** Answer as soon as one hoster yields a playable video instead of waiting for all of them. */
    firstOnly: Boolean = false,
): List<ResolvedVideo> {
    val hosters =
        try {
            source.getHosterList(episode)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (isUnsupportedHosterFallback(error)) {
                @Suppress("DEPRECATION")
                val direct = source.getVideoList(episode)
                return finalizeVideos(
                    source = source,
                    entries = resolveVideosConcurrently(source, direct, hosterName = null, videoTimeoutMs = videoTimeoutMs),
                    localServers = localServers,
                )
            }
            throw error
        }

    val sortedHosters =
        if (source is AnimeHttpSource) {
            runCatching { with(source) { hosters.sortHosters() } }.getOrDefault(hosters)
        } else {
            hosters
        }

    val hosterGate = Semaphore(HOSTER_CONCURRENCY)
    val picked = sortedHosters.take(MAX_HOSTERS)
    // Kept in hoster order whichever hoster answers first.
    val results = AtomicReferenceArray<List<Pair<Video, String?>>>(picked.size)
    val firstPlayable = CompletableDeferred<Unit>()
    // Detached so "first" mode can answer without waiting for slow hosters to notice cancellation.
    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val jobs =
        picked.mapIndexed { index, hoster ->
            scope.launch {
                hosterGate.withPermit {
                    val label = hoster.hosterName.takeIf { it.isNotBlank() && it != Hoster.NO_HOSTER_LIST }
                    val listed =
                        withTimeoutOrNull(hosterTimeoutMs) {
                            runCatching {
                                hoster.videoList ?: source.getVideoList(hoster)
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                            }.getOrDefault(emptyList())
                        }.orEmpty()
                    val resolved = resolveVideosConcurrently(source, listed, hosterName = label, videoTimeoutMs = videoTimeoutMs)
                    results.set(index, resolved)
                    if (firstOnly && resolved.isNotEmpty()) firstPlayable.complete(Unit)
                }
            }
        }
    try {
        val all = scope.launch { jobs.joinAll() }
        if (firstOnly) {
            select {
                firstPlayable.onAwait {}
                all.onJoin {}
            }
        } else {
            all.join()
        }
    } finally {
        scope.cancel()
    }

    // Snapshot: in "first" mode cancelled hosters may still write late results.
    return finalizeVideos(source, (0 until results.length()).mapNotNull { results.get(it) }.flatten(), localServers)
}

/** Convenience helper preserving the original `List<Video>` signature (e.g. for `spike.MainKt`). */
suspend fun videosOf(
    source: AnimeSource,
    episode: SEpisode,
    localServers: LocalHttpServers? = null,
): List<Video> = resolveEpisodeVideos(source, episode, localServers).map { it.video }

private fun isUnsupportedHosterFallback(error: Throwable): Boolean =
    error is IllegalStateException ||
        error is UnsupportedOperationException ||
        error is NotImplementedError

private suspend fun resolveVideosConcurrently(
    source: AnimeSource,
    videos: List<Video>,
    hosterName: String?,
    videoTimeoutMs: Long,
): List<Pair<Video, String?>> {
    if (videos.isEmpty()) return emptyList()
    val gate = Semaphore(VIDEO_CONCURRENCY)
    return coroutineScope {
        videos
            .map { video ->
                async {
                    gate.withPermit {
                        val resolved =
                            withTimeoutOrNull(videoTimeoutMs) {
                                resolveSingleVideo(source, video)
                            }
                        resolved?.let { it to hosterName }
                    }
                }
            }.awaitAll()
            .filterNotNull()
    }
}

private suspend fun resolveSingleVideo(
    source: AnimeSource,
    video: Video,
): Video? {
    var current = video
    if (!current.initialized && source is AnimeHttpSource) {
        current =
            runCatching { source.resolveVideo(current) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: return null
    }
    if (!hasUsableVideoUrl(current.videoUrl) && source is AnimeHttpSource && current.url.isNotBlank()) {
        val fetchedUrl =
            runCatching { source.getVideoUrl(current) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
        if (hasUsableVideoUrl(fetchedUrl)) {
            current = current.copy(videoUrl = fetchedUrl!!.trim(), initialized = true)
        }
    }
    return current.takeIf { hasUsableVideoUrl(it.videoUrl) }
}

private fun finalizeVideos(
    source: AnimeSource,
    entries: List<Pair<Video, String?>>,
    localServers: LocalHttpServers?,
): List<ResolvedVideo> {
    if (entries.isEmpty()) return emptyList()
    val httpSource = source as? AnimeHttpSource
    val defaultHeaders = runCatching { httpSource?.headers }.getOrNull()

    // Let the extension sort videos using its own preferences when supported.
    val hosterByIdentity = java.util.IdentityHashMap<Video, String?>()
    val rewritten =
        entries.map { (raw, hosterName) ->
            var video = raw
            if (video.videoTitle.isBlank() && !hosterName.isNullOrBlank()) {
                video = video.copy(videoTitle = hosterName)
            }
            if (video.usesHttpServer()) {
                val server = checkNotNull(localServers) { "Local playback is unavailable" }
                val playbackSource = checkNotNull(httpSource) { "Source does not support local playback" }
                val origin = server.ensureStarted(playbackSource)
                video = video.copy(
                    videoUrl = LOCAL_PLAYBACK_PLACEHOLDER.replace(video.videoUrl, origin),
                    audioTracks = video.audioTracks.map { it.copy(url = LOCAL_PLAYBACK_PLACEHOLDER.replace(it.url, origin)) },
                    subtitleTracks = video.subtitleTracks.map { it.copy(url = LOCAL_PLAYBACK_PLACEHOLDER.replace(it.url, origin)) },
                )
            }
            hosterByIdentity[video] = hosterName
            video
        }

    val sortedBySource =
        if (httpSource != null) {
            runCatching { with(httpSource) { rewritten.sortVideos() } }.getOrDefault(rewritten)
        } else {
            rewritten
        }

    // Prioritize extension-marked `preferred` streams while keeping relative order intact.
    val prioritized = sortedBySource.sortedByDescending { it.preferred }

    // Deduplicate by (url, quality), keeping the richest entry if duplicates exist.
    val deduped = LinkedHashMap<Pair<String, String>, ResolvedVideo>()
    for (video in prioritized) {
        val url = video.videoUrl.trim()
        if (!hasUsableVideoUrl(url)) continue
        val quality = video.videoTitle.trim()
        val key = url to quality
        val effectiveHeaders = video.headers?.takeIf { it.size > 0 } ?: defaultHeaders
        val candidate =
            ResolvedVideo(
                video = if (url == video.videoUrl) video else video.copy(videoUrl = url),
                hosterName = hosterByIdentity[video],
                effectiveHeaders = effectiveHeaders,
            )
        val existing = deduped[key]
        if (existing == null || richnessScore(candidate.video) > richnessScore(existing.video)) {
            deduped[key] = candidate
        }
    }
    return deduped.values.toList()
}

private fun richnessScore(video: Video): Int =
    (if (video.preferred) 8 else 0) +
        video.audioTracks.size * 4 +
        video.subtitleTracks.size * 2 +
        video.timestamps.size +
        (if (video.headers != null && video.headers.size > 0) 1 else 0)

internal fun hasUsableVideoUrl(url: String?): Boolean {
    val trimmed = url?.trim().orEmpty()
    return trimmed.isNotEmpty() && !trimmed.equals("null", ignoreCase = true)
}
