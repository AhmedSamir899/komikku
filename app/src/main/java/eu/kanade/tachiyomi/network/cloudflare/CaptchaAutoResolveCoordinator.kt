package eu.kanade.tachiyomi.network.cloudflare

import android.app.Activity
import android.app.Application
import android.os.Bundle
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class CloudFlareResolverState(
    private val cooldownMs: Long = RESOLVER_COOLDOWN_MS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val cooldownUntilByHost = ConcurrentHashMap<String, Long>()

    fun isInCooldown(host: String): Boolean {
        val key = host.trim().lowercase(Locale.ROOT)
        val until = cooldownUntilByHost[key] ?: return false
        if (until <= nowMillis()) {
            cooldownUntilByHost.remove(key, until)
            return false
        }
        return true
    }

    fun recordFailure(host: String) {
        val key = host.trim().lowercase(Locale.ROOT)
        if (key.isNotEmpty()) {
            cooldownUntilByHost[key] = nowMillis() + cooldownMs
        }
    }

    fun clearHost(host: String) {
        cooldownUntilByHost.remove(host.trim().lowercase(Locale.ROOT))
    }

    fun clear() {
        cooldownUntilByHost.clear()
    }

    companion object {
        const val RESOLVER_COOLDOWN_MS = 2L * 60L * 1000L
    }
}

/**
 * Coordinates interactive human-solved Cloudflare verification via [WebViewActivity] when the app
 * is in the foreground. Single-flights per host and applies a 2-minute cooldown after failures.
 */
class CaptchaAutoResolveCoordinator(
    private val cookieJar: AndroidCookieJar,
    private val networkPreferences: NetworkPreferences,
    private val hostCooldown: CloudflareHostCooldown = CloudflareHostCooldown.Default,
    private val resolverState: CloudFlareResolverState = CloudFlareResolverState(),
) {
    private val singleFlight = CloudFlareSingleFlight()
    private val pendingResolves = ConcurrentHashMap<String, PendingResolve>()
    private var currentActivityRef: WeakReference<Activity>? = null
    private var startedCount = 0

    private data class PendingResolve(
        val url: String,
        val previousClearance: String?,
        val deferred: CompletableDeferred<Boolean>,
    )

    val lifecycleCallbacks: Application.ActivityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) {
            startedCount++
        }
        override fun onActivityResumed(activity: Activity) {
            if (activity !is WebViewActivity) {
                currentActivityRef = WeakReference(activity)
            }
        }
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) {
            startedCount = (startedCount - 1).coerceAtLeast(0)
        }
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            if (currentActivityRef?.get() === activity) {
                currentActivityRef = null
            }
        }
    }

    val isForeground: Boolean
        get() = startedCount > 0 && currentActivityRef?.get()?.let { !it.isFinishing && !it.isDestroyed } == true

    suspend fun resolve(
        url: String,
        sourceId: Long? = null,
        allowInteractiveFallback: Boolean = networkPreferences.cloudflareAutoOpenWebView.get(),
    ): Boolean {
        val httpUrl = url.toHttpUrlOrNull() ?: return false
        val host = httpUrl.host
        if (!allowInteractiveFallback || !isForeground || resolverState.isInCooldown(host)) {
            return false
        }
        return singleFlight.run(host) {
            if (!isForeground || resolverState.isInCooldown(host)) {
                return@run false
            }
            val activity = currentActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
                ?: return@run false
            val resolveKey = UUID.randomUUID().toString()
            val prevClearance = clearanceOf(url)
            val deferred = CompletableDeferred<Boolean>()
            pendingResolves[resolveKey] = PendingResolve(url, prevClearance, deferred)

            withContext(Dispatchers.Main) {
                val intent = WebViewActivity.newIntent(
                    context = activity,
                    url = url,
                    sourceId = sourceId,
                    resolveKey = resolveKey,
                )
                activity.startActivity(intent)
            }

            val solved = try {
                deferred.await()
            } finally {
                pendingResolves.remove(resolveKey)
            }
            if (solved) {
                resolverState.clearHost(host)
                hostCooldown.clearHost(host)
            } else {
                resolverState.recordFailure(host)
            }
            solved
        }
    }

    fun notifyResolveClosed(resolveKey: String, finalUrl: String?) {
        val pending = pendingResolves.remove(resolveKey) ?: return
        val newClearance = clearanceOf(finalUrl ?: pending.url) ?: clearanceOf(pending.url)
        val solved = !newClearance.isNullOrBlank() && newClearance != pending.previousClearance
        pending.deferred.complete(solved)
    }

    fun clearCooldowns() {
        resolverState.clear()
        hostCooldown.clear()
    }

    private fun clearanceOf(url: String): String? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        return cookieJar.get(httpUrl).firstOrNull { it.name == CF_CLEARANCE_COOKIE }?.value
    }
}
