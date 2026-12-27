package engine

import eu.kanade.tachiyomi.source.CatalogueSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.manga.impl.util.ChildFirstURLClassLoader
import suwayomi.tachidesk.manga.impl.util.PackageTools
import java.net.http.HttpClient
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

/** Contract consumed by [Api] for Tachiyomi/Mihon manga extensions when running the JVM host. */
interface MangaExtensionStore {
    fun list(): List<Pair<InstalledExtension, List<CatalogueSource>>>
    fun source(id: Long): CatalogueSource?
    fun packageOf(sourceId: Long): String?
    fun install(apkUrl: String, expectedPkg: String): InstalledExtension
    fun remove(pkg: String)
    fun reload(pkg: String): List<CatalogueSource>
    fun icon(pkg: String): ExtensionIcon?
    fun hasIcon(pkg: String): Boolean
}

private const val MANGA_JVM_MIN_LIB = 1.2
private const val MANGA_JVM_MAX_LIB = 2.0
private val mangaJson = Json { ignoreUnknownKeys = true }

/**
 * Installed Tachiyomi/Mihon manga extensions for the standalone JVM host fallback (`engine.MainKt`).
 * Keeps parity with the native Rust host's manga endpoints on platforms without a native binary.
 */
class MangaExtensions(
    private val dir: Path,
) : MangaExtensionStore {
    private val installed = ConcurrentHashMap<String, Pair<InstalledExtension, List<CatalogueSource>>>()
    private val sourcesById = ConcurrentHashMap<Long, Pair<String, CatalogueSource>>()
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    private val http =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(20))
            .build()

    init {
        dir.createDirectories()
    }

    override fun list(): List<Pair<InstalledExtension, List<CatalogueSource>>> =
        installed.values.sortedBy { it.first.name.lowercase() }

    override fun source(id: Long): CatalogueSource? = sourcesById[id]?.second

    override fun packageOf(sourceId: Long): String? = sourcesById[sourceId]?.first

    override fun hasIcon(pkg: String): Boolean =
        runCatching { validatePackageName(pkg) }.isSuccess && iconPathOf(pkg).exists()

    override fun icon(pkg: String): ExtensionIcon? {
        if (runCatching { validatePackageName(pkg) }.isFailure) return null
        val path = iconPathOf(pkg)
        if (!path.exists()) return null
        val bytes = runCatching { path.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        return ExtensionIcon(bytes, detectImageContentType(bytes))
    }

    fun loadAll() {
        cleanupTempFiles()
        for (recordFile in dir.listDirectoryEntries("*.json")) {
            runCatching {
                val record = mangaJson.decodeFromString<InstalledExtension>(recordFile.readText())
                load(record)
            }.onFailure { err ->
                System.err.println("Could not load manga extension ${recordFile.fileName}: $err")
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
            val apk = Files.createTempFile(dir, "mihon-", ".apk.tmp")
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
                if (libNum != null && (libNum < MANGA_JVM_MIN_LIB || libNum > MANGA_JVM_MAX_LIB)) {
                    throw ExtensionError(
                        "$expectedPkg needs manga extension lib $libStr; supported: $MANGA_JVM_MIN_LIB..$MANGA_JVM_MAX_LIB",
                    )
                }
                val declared =
                    meta.getString("tachiyomi.extension.class")?.trim()
                        ?: throw ExtensionError("$expectedPkg names no manga extension class")
                val extName =
                    meta.getString("tachiyomix.name")?.trim()?.takeIf { it.isNotBlank() }
                        ?: info.applicationInfo.nonLocalizedLabel?.toString()?.removePrefix("Tachiyomi: ")?.trim()
                            ?.takeIf { it.isNotBlank() }
                        ?: info.packageName
                val isNsfw =
                    meta.getString("tachiyomix.contentWarning")?.toIntOrNull()?.let { it > 0 } == true ||
                        meta.getString("tachiyomi.extension.nsfw") == "1"

                val record =
                    InstalledExtension(
                        pkg = info.packageName,
                        name = extName,
                        version = info.versionName,
                        lib = libStr,
                        className = if (declared.startsWith(".")) info.packageName + declared else declared,
                        nsfw = isNsfw,
                    )

                val iconBytes = extractApkIcon(apk)
                stagedJar.deleteIfExists()
                PackageTools.dex2jar(apk, stagedJar)
                fixConvertedJarBytecode(stagedJar)
                validateStagedJar(stagedJar, record.className)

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
                        mangaJson.encodeToString(InstalledExtension.serializer(), record).toByteArray(Charsets.UTF_8),
                    )
                    backupJar.deleteIfExists()
                    record
                } catch (swapError: Throwable) {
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
        }
    }

    override fun reload(pkg: String): List<CatalogueSource> {
        validatePackageName(pkg)
        return lockFor(pkg).withLock {
            val current = installed[pkg]?.first ?: throw ExtensionError("Extension $pkg is not installed")
            unloadMemory(pkg)
            load(current)
            installed[pkg]?.second.orEmpty()
        }
    }

    fun closeAll() {
        for (pkg in installed.keys.toList()) {
            runCatching { unloadMemory(pkg) }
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
            }
        }
        val jar = jarOf(pkg)
        PackageTools.jarLoaderMap.remove(jar.absolutePathString())?.close()
    }

    private fun load(record: InstalledExtension) {
        val jar = jarOf(record.pkg)
        if (!jar.exists()) throw ExtensionError("${record.pkg} has no converted jar")
        val instance =
            try {
                runBlocking { PackageTools.loadExtensionSources(jar, record.className) }
            } catch (_: VerifyError) {
                PackageTools.jarLoaderMap.remove(jar.absolutePathString())?.close()
                fixConvertedJarBytecode(jar)
                runBlocking { PackageTools.loadExtensionSources(jar, record.className) }
            }
        val sources = extractMangaCatalogueSources(instance, record.className)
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
            extractMangaCatalogueSources(instance, className)
        }
    }

    private fun cleanupTempFiles() {
        runCatching {
            for (tmp in dir.listDirectoryEntries("*.tmp")) tmp.deleteIfExists()
            for (bak in dir.listDirectoryEntries("*.bak")) bak.deleteIfExists()
        }
    }
}
