package eu.kanade.tachiyomi.network.cloudflare

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

/**
 * Coalesces concurrent interactive challenge resolution requests per host so only one
 * [eu.kanade.tachiyomi.ui.webview.WebViewActivity] is launched at a time.
 */
class CloudFlareSingleFlight {
    private val mutex = Mutex()
    private val inFlight = HashMap<String, CompletableDeferred<Boolean>>()

    suspend fun run(host: String, block: suspend () -> Boolean): Boolean {
        val key = host.trim().lowercase(Locale.ROOT)
        val (deferred, isLeader) = mutex.withLock {
            val existing = inFlight[key]
            if (existing != null && !existing.isCompleted) {
                existing to false
            } else {
                val created = CompletableDeferred<Boolean>()
                inFlight[key] = created
                created to true
            }
        }
        if (!isLeader) {
            return deferred.await()
        }
        return try {
            val result = block()
            deferred.complete(result)
            result
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            mutex.withLock {
                if (inFlight[key] === deferred) {
                    inFlight.remove(key)
                }
            }
        }
    }
}
