package engine

import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.AnimeSourceFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import net.dongliu.apk.parser.ApkFile
import suwayomi.tachidesk.manga.impl.util.ChildFirstURLClassLoader
import suwayomi.tachidesk.manga.impl.util.PackageTools
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.readText

/** What is stored beside each installed extension's jar, so it loads again on start. */
@Serializable
data class InstalledExtension(
    val pkg: String,
    val name: String,
    val version: String,
    val lib: String?,
    val className: String,
    val nsfw: Boolean,
)

data class ExtensionIcon(
    val bytes: ByteArray,
    val contentType: String,
)

class ExtensionError(message: String) : Exception(message)

/** Contract consumed by [Api], keeping the HTTP layer cleanly testable without full Koin boot. */
interface ExtensionStore {
    val localServers: LocalHttpServers
    fun list(): List<Pair<InstalledExtension, List<AnimeCatalogueSource>>>
    fun source(id: Long): AnimeCatalogueSource?
    fun packageOf(sourceId: Long): String?
    fun install(apkUrl: String, expectedPkg: String): InstalledExtension
    fun remove(pkg: String)
    fun reload(pkg: String): List<AnimeCatalogueSource>
    fun icon(pkg: String): ExtensionIcon?
    fun hasIcon(pkg: String): Boolean
    fun loadErrors(): Map<String, String>
}

/** Aniyomi's own accepted extension-lib versions (AnimeExtensionLoader.SUPPORTED_LIB_VERSIONS). */
private val SUPPORTED_LIBS = setOf(14.0, 16.0, 17.0)
private const val MAX_APK_BYTES = 50L * 1024 * 1024
private const val MAX_REDIRECTS = 5
private const val DOWNLOAD_BUFFER_SIZE = 64 * 1024
private val PACKAGE_NAME = Regex("""^[A-Za-z][A-Za-z0-9_]*([.][A-Za-z0-9_]+)+$""")
private val json = Json { ignoreUnknownKeys = true }

/**
 * The installed Aniyomi extensions: each APK converted to a jar once, at install, and its
 * sources loaded into memory. Installs are locked per-package and staged atomically so a
 * broken upgrade never wipes a previously working extension.
 */
class Extensions(
    private val dir: Path,
    override val localServers: LocalHttpServers = LocalHttpServers(),
) : ExtensionStore {
    private val installed = ConcurrentHashMap<String, Pair<InstalledExtension, List<AnimeCatalogueSource>>>()
    private val sourcesById = ConcurrentHashMap<Long, Pair<String, AnimeCatalogueSource>>()
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    private val startupErrors = ConcurrentHashMap<String, String>()
    private val http =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(20))
            .build()

    init {
        dir.createDirectories()
    }

    override fun list(): List<Pair<InstalledExtension, List<AnimeCatalogueSource>>> =
        installed.values.sortedBy { it.first.name.lowercase() }

    override fun source(id: Long): AnimeCatalogueSource? = sourcesById[id]?.second

    override fun packageOf(sourceId: Long): String? = sourcesById[sourceId]?.first

    override fun loadErrors(): Map<String, String> = startupErrors.toMap()

    override fun hasIcon(pkg: String): Boolean =
        PACKAGE_NAME.matches(pkg) && iconPathOf(pkg).exists()

    override fun icon(pkg: String): ExtensionIcon? {
        if (!PACKAGE_NAME.matches(pkg)) return null
        val path = iconPathOf(pkg)
        if (!path.exists()) return null
        val bytes = runCatching { path.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        return ExtensionIcon(bytes, detectImageContentType(bytes))
    }

    /** Loads every extension installed before; one that fails is recorded and skipped. */
    fun loadAll() {
        cleanupTempFiles()
        for (recordFile in dir.listDirectoryEntries("*.json")) {
            val fileKey = recordFile.fileName.toString().removeSuffix(".json")
            runCatching {
                val record = json.decodeFromString<InstalledExtension>(recordFile.readText())
                load(record)
                startupErrors.remove(record.pkg)
            }.onFailure { err ->
                startupErrors[fileKey] = "${err::class.simpleName}: ${err.message}"
                System.err.println("Could not load ${recordFile.fileName}: $err")
            }
        }
    }

    override fun install(
        apkUrl: String,
        expectedPkg: String,
    ): InstalledExtension {
        validatePackageName(expectedPkg)
        val initialUri = validateApkUri(apkUrl)

        return lockFor(expectedPkg).withLock {
            val apk = Files.createTempFile(dir, "aniyomi-", ".apk.tmp")
            val stagedJar = dir / "$expectedPkg.jar.tmp"
            val backupJar = dir / "$expectedPkg.jar.bak"
            val previous = installed[expectedPkg]
            try {
                downloadApk(http, initialUri, apk)
                val info = PackageTools.getPackageInfo(apk)
                val meta = info.applicationInfo.metaData
                if (info.packageName != expectedPkg) {
                    throw ExtensionError("The APK is ${info.packageName}, not $expectedPkg")
                }
                if (info.reqFeatures.orEmpty().none { it.name == "tachiyomi.animeextension" }) {
                    throw ExtensionError("$expectedPkg is not an Aniyomi anime extension")
                }
                val lib = meta.getString("aniyomix.extensionLib")
                if (lib?.toDoubleOrNull() !in SUPPORTED_LIBS) {
                    throw ExtensionError("$expectedPkg needs extension lib $lib; supported: ${SUPPORTED_LIBS.joinToString()}")
                }
                val declared =
                    meta.getString("tachiyomi.animeextension.class")?.trim()
                        ?: throw ExtensionError("$expectedPkg names no extension class")
                val record =
                    InstalledExtension(
                        pkg = info.packageName,
                        name = meta.getString("aniyomix.name") ?: info.applicationInfo.nonLocalizedLabel?.toString() ?: info.packageName,
                        version = info.versionName,
                        lib = lib,
                        className = if (declared.startsWith(".")) info.packageName + declared else declared,
                        nsfw = meta.getString("aniyomix.contentWarning")?.toIntOrNull()?.let { it > 0 } == true ||
                            meta.getString("tachiyomi.animeextension.nsfw") == "1",
                    )

                // Extract launcher icon best-effort before discarding the APK.
                val iconBytes = extractApkIcon(apk)

                // Convert and verify in a staged jar BEFORE touching the active extension.
                stagedJar.deleteIfExists()
                PackageTools.dex2jar(apk, stagedJar)
                fixConvertedJarBytecode(stagedJar)
                validateStagedJar(stagedJar, record.className)

                // Swap into place under lock, keeping a backup jar so rollback works if load fails.
                val finalJar = jarOf(record.pkg)
                unloadMemory(record.pkg)
                backupJar.deleteIfExists()
                val hadExistingJar = finalJar.exists()
                if (hadExistingJar) {
                    Files.move(finalJar, backupJar, StandardCopyOption.REPLACE_EXISTING)
                }

                try {
                    Files.move(stagedJar, finalJar, StandardCopyOption.REPLACE_EXISTING)
                    load(record)
                    if (iconBytes != null) {
                        writeAtomically(iconPathOf(record.pkg), iconBytes)
                    } else {
                        iconPathOf(record.pkg).deleteIfExists()
                    }
                    writeAtomically(
                        dir / "${record.pkg}.json",
                        json.encodeToString(InstalledExtension.serializer(), record).toByteArray(Charsets.UTF_8),
                    )
                    startupErrors.remove(record.pkg)
                    backupJar.deleteIfExists()
                    record
                } catch (swapError: Throwable) {
                    // Roll back to the previously working extension if the final load failed.
                    unloadMemory(record.pkg)
                    finalJar.deleteIfExists()
                    if (hadExistingJar && backupJar.exists()) {
                        runCatching {
                            Files.move(backupJar, finalJar, StandardCopyOption.REPLACE_EXISTING)
                            if (previous != null) load(previous.first)
                        }
                    }
                    throw swapError
                }
            } finally {
                apk.deleteIfExists()
                stagedJar.deleteIfExists()
                backupJar.deleteIfExists()
            }
        }
    }

    override fun remove(pkg: String) {
        validatePackageName(pkg)
        lockFor(pkg).withLock {
            unloadMemory(pkg)
            jarOf(pkg).deleteIfExists()
            (dir / "$pkg.json").deleteIfExists()
            iconPathOf(pkg).deleteIfExists()
            startupErrors.remove(pkg)
        }
    }

    /** Re-instantiates a package's sources so updated SharedPreferences take effect immediately. */
    override fun reload(pkg: String): List<AnimeCatalogueSource> {
        validatePackageName(pkg)
        return lockFor(pkg).withLock {
            val current = installed[pkg]?.first ?: throw ExtensionError("Extension $pkg is not installed")
            unloadMemory(pkg)
            load(current)
            installed[pkg]?.second.orEmpty()
        }
    }

    /** Closes all extension class loaders and stops any local NanoHTTPD servers. */
    fun closeAll() {
        localServers.stopAll()
        val pkgs = installed.keys.toList()
        for (pkg in pkgs) {
            runCatching { unloadMemory(pkg) }
        }
        val loaders = PackageTools.jarLoaderMap.keys.toList()
        for (key in loaders) {
            runCatching { PackageTools.jarLoaderMap.remove(key)?.close() }
        }
    }

    private fun lockFor(pkg: String): ReentrantLock = locks.computeIfAbsent(pkg) { ReentrantLock() }

    private fun jarOf(pkg: String) = dir / "$pkg.jar"

    private fun iconPathOf(pkg: String) = dir / "$pkg.icon"

    private fun unloadMemory(pkg: String) {
        val removed = installed.remove(pkg)
        if (removed != null) {
            for (source in removed.second) {
                sourcesById.remove(source.id)
                localServers.stopFor(source.id)
            }
        }
        val jar = jarOf(pkg)
        // The class loader holds the jar open; Windows can't delete or replace it otherwise.
        PackageTools.jarLoaderMap.remove(jar.absolutePathString())?.close()
    }

    private fun load(record: InstalledExtension) {
        val jar = jarOf(record.pkg)
        if (!jar.exists()) throw ExtensionError("${record.pkg} has no converted jar")
        val instance =
            try {
                runBlocking { PackageTools.loadExtensionSources(jar, record.className) }
            } catch (_: VerifyError) {
                // Self-heal jars converted before StackMapTable repair existed.
                PackageTools.jarLoaderMap.remove(jar.absolutePathString())?.close()
                fixConvertedJarBytecode(jar)
                runBlocking { PackageTools.loadExtensionSources(jar, record.className) }
            }
        val sources = extractCatalogueSources(instance, record.className)
        installed[record.pkg] = record to sources
        for (source in sources) {
            sourcesById[source.id] = record.pkg to source
        }
    }

    private fun validateStagedJar(
        stagedJar: Path,
        className: String,
    ) {
        ChildFirstURLClassLoader(arrayOf(stagedJar.toUri().toURL())).use { loader ->
            val clazz = Class.forName(className, false, loader)
            val instance = clazz.getDeclaredConstructor().newInstance()
            extractCatalogueSources(instance, className)
        }
    }

    private fun extractCatalogueSources(
        instance: Any,
        className: String,
    ): List<AnimeCatalogueSource> =
        when (instance) {
            is AnimeSource -> listOf(instance)
            is AnimeSourceFactory -> instance.createSources()
            else -> throw ExtensionError("$className is not an anime source")
        }.filterIsInstance<AnimeCatalogueSource>()

    private fun cleanupTempFiles() {
        runCatching {
            for (tmp in dir.listDirectoryEntries("*.tmp")) tmp.deleteIfExists()
            for (bak in dir.listDirectoryEntries("*.bak")) bak.deleteIfExists()
        }
    }
}

internal fun downloadApk(
    http: HttpClient,
    initialUri: URI,
    target: Path,
) {
    var currentUri = initialUri
    for (hop in 0..MAX_REDIRECTS) {
        requirePublicHost(currentUri)
        val request =
            HttpRequest
                .newBuilder(currentUri)
                .timeout(Duration.ofMinutes(2))
                .header("User-Agent", "projektmanga-anime-engine/$ENGINE_VERSION")
                .GET()
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val code = response.statusCode()
        if (code in setOf(301, 302, 303, 307, 308)) {
            response.body().close()
            val location =
                response.headers().firstValue("Location").orElse(null)
                    ?: throw ExtensionError("Redirect response $code missing Location header")
            val nextUri = runCatching { currentUri.resolve(location) }.getOrNull()
                ?: throw ExtensionError("Invalid redirect URI")
            currentUri = validateApkUri(nextUri.toString())
            continue
        }
        if (code != 200) {
            response.body().close()
            throw ExtensionError("The APK download answered $code")
        }
        val declaredLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L)
        if (declaredLength > MAX_APK_BYTES) {
            response.body().close()
            throw ExtensionError("The APK is larger than 50 MB")
        }
        response.body().use { input ->
            streamWithLimit(input, target, MAX_APK_BYTES)
        }
        return
    }
    throw ExtensionError("Too many redirects while downloading APK")
}

internal fun validatePackageName(pkg: String) {
    if (!PACKAGE_NAME.matches(pkg)) throw ExtensionError("Invalid package name")
}

internal fun validateApkUri(rawUrl: String): URI {
    val uri = runCatching { URI(rawUrl) }.getOrNull()
        ?: throw ExtensionError("The APK must come from an https URL")
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
        throw ExtensionError("The APK must come from an https URL")
    }
    if (!uri.userInfo.isNullOrEmpty()) {
        throw ExtensionError("The APK URL must not contain credentials")
    }
    val host = uri.host.lowercase()
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) {
        throw ExtensionError("The APK URL host is not allowed")
    }
    // Reject explicit IP literals pointing to loopback/link-local/unspecified/private addresses.
    val bareHost = host.removePrefix("[").removeSuffix("]")
    val isIpLiteral = bareHost.all { it.isDigit() || it == '.' } || ':' in bareHost
    if (isIpLiteral) {
        val address = runCatching { InetAddress.getByName(bareHost) }.getOrNull()
        if (address != null && isBlockedAddress(address)) {
            throw ExtensionError("The APK URL host is not allowed")
        }
    }
    return uri
}

internal fun isBlockedAddress(address: InetAddress): Boolean =
    address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress ||
        // IPv6 unique-local fc00::/7
        (address is java.net.Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC)

/** Refuses a host name that resolves to a local or private address (DNS-based SSRF). */
internal fun requirePublicHost(
    uri: URI,
    resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) {
    val host = uri.host.removePrefix("[").removeSuffix("]")
    val addresses =
        runCatching { resolve(host) }.getOrNull()
            ?: throw ExtensionError("Could not resolve ${uri.host}")
    if (addresses.any(::isBlockedAddress)) throw ExtensionError("The APK URL host is not allowed")
}

internal fun streamWithLimit(
    input: InputStream,
    target: Path,
    maxBytes: Long,
) {
    val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
    var total = 0L
    Files.newOutputStream(target).use { output ->
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw ExtensionError("The APK is larger than ${maxBytes / (1024 * 1024)} MB")
            }
            output.write(buffer, 0, read)
        }
    }
    if (total == 0L) throw ExtensionError("The downloaded APK was empty")
}

internal fun writeAtomically(
    target: Path,
    bytes: ByteArray,
) {
    val tmp = target.resolveSibling("${target.fileName}.tmp")
    try {
        Files.write(tmp, bytes)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        tmp.deleteIfExists()
    }
}

internal fun extractApkIcon(apk: Path): ByteArray? =
    runCatching {
        ApkFile(apk.toFile()).use { parsed ->
            parsed.allIcons
                .asSequence()
                .filter { it.isFile }
                .filter { !it.path.orEmpty().endsWith(".xml", ignoreCase = true) }
                .mapNotNull { it.data?.takeIf { bytes -> bytes.isNotEmpty() && isRasterImage(bytes) } }
                .maxByOrNull { it.size }
        }
    }.getOrNull()

internal fun isRasterImage(bytes: ByteArray): Boolean = detectImageContentType(bytes) != "application/octet-stream"

internal fun detectImageContentType(bytes: ByteArray): String {
    if (bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte()
    ) {
        return "image/png"
    }
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()
    ) {
        return "image/webp"
    }
    if (bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte()
    ) {
        return "image/jpeg"
    }
    return "application/octet-stream"
}
