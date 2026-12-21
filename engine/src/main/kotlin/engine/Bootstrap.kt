package engine

import android.os.Looper
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.createAppModule
import eu.kanade.tachiyomi.network.NetworkHelper
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.koin.core.context.startKoin
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.ServerConfig
import suwayomi.tachidesk.server.androidCompat
import suwayomi.tachidesk.server.serverModule
import suwayomi.tachidesk.server.settings.SettingsRegistry
import suwayomi.tachidesk.server.util.ConfigTypeRegistration
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import xyz.nulldev.androidcompat.AndroidCompatInitializer
import xyz.nulldev.androidcompat.androidCompatModule
import xyz.nulldev.ts.config.CONFIG_PREFIX
import xyz.nulldev.ts.config.GlobalConfigManager
import xyz.nulldev.ts.config.configManagerModule
import java.nio.file.Path
import java.security.Security
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories
import kotlin.io.path.div

private val mainLooperLock = Any()

/**
 * Starts Android's main [Looper] on a dedicated daemon thread and waits until
 * `Looper.getMainLooper()` is initialized so extensions creating `Handler(Looper.getMainLooper())`,
 * using `Dispatchers.Main`, or invoking `WebView` never hit a null looper.
 */
@Suppress("DEPRECATION")
fun ensureMainLooper() {
    if (Looper.getMainLooper() != null) return
    synchronized(mainLooperLock) {
        if (Looper.getMainLooper() != null) return
        val ready = CountDownLatch(1)
        val thread =
            Thread(
                {
                    Looper.prepareMainLooper()
                    ready.countDown()
                    Looper.loop()
                },
                "android-main-looper",
            )
        thread.isDaemon = true
        thread.start()
        ready.await(5, TimeUnit.SECONDS)
    }
}

/** Ensures BouncyCastle is registered for extensions using `AES/CBC/PKCS7Padding`. */
fun ensureCryptoProvider() {
    if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
        Security.addProvider(BouncyCastleProvider())
    }
}

private fun normalizeSolverUrl(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
        return null
    }
    var base = trimmed.trimEnd('/')
    if (base.endsWith("/v1", ignoreCase = true)) {
        base = base.dropLast(3).trimEnd('/')
    }
    return base.ifEmpty { null }
}

private fun configureSolverProperties() {
    val url = normalizeSolverUrl(System.getenv("PROMA_ENGINES_SOLVER_URL"))
    if (url != null) {
        val timeoutSecs =
            System.getenv("PROMA_ENGINES_SOLVER_TIMEOUT_SECS")
                ?.trim()
                ?.toIntOrNull()
                ?.coerceIn(15, 300)
                ?: 120
        val asFallback =
            System.getenv("PROMA_ENGINES_SOLVER_AS_FALLBACK")
                ?.trim()
                ?.lowercase()
                ?.let { it != "false" && it != "0" }
                ?: true
        val sessionName =
            System.getenv("PROMA_ENGINES_SOLVER_SESSION_NAME")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "proma-engines"
        System.setProperty("$CONFIG_PREFIX.server.flareSolverrEnabled", "true")
        System.setProperty("$CONFIG_PREFIX.server.flareSolverrUrl", url)
        System.setProperty("$CONFIG_PREFIX.server.flareSolverrTimeout", timeoutSecs.toString())
        System.setProperty("$CONFIG_PREFIX.server.flareSolverrSessionName", sessionName)
        System.setProperty("$CONFIG_PREFIX.server.flareSolverrAsResponseFallback", asFallback.toString())
    } else {
        System.setProperty("$CONFIG_PREFIX.server.flareSolverrEnabled", "false")
    }
}

/**
 * Suwayomi's own start-up (as in its ApplicationTest), minus its database and web server:
 * Android's main Looper, BouncyCastle crypto provider, Android compatibility layer, config,
 * and the network helper extensions use. Extension preferences and caches live under [dataDir].
 */
fun bootstrapSuwayomi(dataDir: Path) {
    Locale.setDefault(Locale.ENGLISH)
    ensureMainLooper()
    ensureCryptoProvider()
    System.setProperty("$CONFIG_PREFIX.server.rootDir", (dataDir / "suwayomi").absolutePathString())
    configureSolverProperties()
    SettingsRegistry.clear()
    ConfigTypeRegistration.registerCustomTypes()
    GlobalConfigManager.registerModule(ServerConfig.register { GlobalConfigManager.config })
    val dirs = ApplicationDirs()
    listOf(dirs.dataRoot, dirs.extensionsRoot, dirs.tempThumbnailCacheRoot).forEach { Path.of(it).createDirectories() }
    val app = App()
    startKoin { modules(createAppModule(app), androidCompatModule(), configManagerModule(), serverModule(dirs)) }
    AndroidCompatInitializer().init()
    androidCompat.startApp(app)
    val network = Injekt.get<NetworkHelper>()
    System.setProperty("http.agent", network.defaultUserAgentProvider())
}
