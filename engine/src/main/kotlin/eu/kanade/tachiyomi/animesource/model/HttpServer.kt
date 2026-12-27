// Ported from aniyomiorg/aniyomi source-api (Apache-2.0), commit 97414446b8a9. See NOTICE.
package eu.kanade.tachiyomi.animesource.model

import fi.iki.elonen.NanoHTTPD

open class HttpServer : NanoHTTPD(LOOPBACK_HOST, 0) {
    val url: String
        get() {
            check(isRunning()) { "Local playback server is not running" }
            return "http://$LOOPBACK_HOST:$listeningPort"
        }

    fun isRunning(): Boolean = isAlive() && listeningPort > 0

    companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"

        // This sentinel is inlined into compiled extensions and must stay compatible.
        const val PLACEHOLDER_URL = "http://localhost:1"
    }
}
