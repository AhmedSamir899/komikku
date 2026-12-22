package eu.kanade.tachiyomi.network.cloudflare

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Request tag marker allowing an explicit user pull-to-refresh to bypass an active cooldown. */
object BypassCloudflareCooldown

class CloudflareHostCooldown(
    @Volatile var cooldownMsProvider: () -> Long = { DEFAULT_COOLDOWN_MS },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val expiresAtByHost = ConcurrentHashMap<String, Long>()

    fun coolDown(host: String) {
        val duration = cooldownMsProvider().coerceAtLeast(0L)
        if (duration <= 0L) return
        val key = normalizeHost(host)
        if (key.isEmpty()) return
        expiresAtByHost[key] = nowMillis() + duration
    }

    fun clearHost(host: String) {
        val key = normalizeHost(host)
        if (key.isNotEmpty()) {
            expiresAtByHost.remove(key)
        }
    }

    fun isInCooldown(host: String): Boolean = remainingMillis(host) > 0L

    fun remainingMillis(host: String): Long {
        val key = normalizeHost(host)
        if (key.isEmpty()) return 0L
        val expiresAt = expiresAtByHost[key] ?: return 0L
        val remaining = expiresAt - nowMillis()
        if (remaining <= 0L) {
            expiresAtByHost.remove(key, expiresAt)
            return 0L
        }
        return remaining
    }

    fun activeCooldownCount(): Int {
        val now = nowMillis()
        var count = 0
        val iterator = expiresAtByHost.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value <= now) {
                iterator.remove()
            } else {
                count++
            }
        }
        return count
    }

    fun clear() {
        expiresAtByHost.clear()
    }

    private fun normalizeHost(host: String): String = host.trim().lowercase(Locale.ROOT)

    companion object {
        const val DEFAULT_COOLDOWN_MS: Long = 30_000L

        /** Process-wide default shared by [NetworkHelper], `MangaCoverFetcher`, and Settings UI. */
        val Default = CloudflareHostCooldown()
    }
}
