package exh.util

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Session-scoped blacklist of image hosts whose requests were rejected through a DataSaver proxy
 * (HTTP 403/404/429/5xx or non-image `Content-Type`). Transient offline `IOException`s are never
 * recorded here.
 */
object DataSaverFallbackRegistry {
    private val blockedHosts = ConcurrentHashMap.newKeySet<String>()

    fun hostOf(url: String): String? {
        return url.toHttpUrlOrNull()?.host?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    }

    fun isBlocked(url: String): Boolean {
        val host = hostOf(url) ?: return false
        return host in blockedHosts
    }

    fun block(url: String) {
        val host = hostOf(url) ?: return
        blockedHosts.add(host)
    }

    fun count(): Int = blockedHosts.size

    fun clear() {
        blockedHosts.clear()
    }

    fun isProxyRejection(statusCode: Int, contentType: String?): Boolean {
        if (statusCode == 403 || statusCode == 404 || statusCode == 429 || statusCode in 500..599) {
            return true
        }
        if (statusCode in 200..299 && contentType != null) {
            val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
            if (mime.startsWith("text/") ||
                mime == "application/json" ||
                mime == "application/xml" ||
                mime == "application/xhtml+xml"
            ) {
                return true
            }
        }
        return false
    }
}
