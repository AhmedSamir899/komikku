package eu.kanade.tachiyomi.network.interceptor

import android.content.Context
// KMK -->
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
// KMK <--
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.network.AndroidCookieJar
// KMK -->
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.network.WebViewProxy
import eu.kanade.tachiyomi.network.cloudflare.BypassCloudflareCooldown
import eu.kanade.tachiyomi.network.cloudflare.CF_STATE_JS
import eu.kanade.tachiyomi.network.cloudflare.CLEARANCE_SOLVE_TIMEOUT_MS
import eu.kanade.tachiyomi.network.cloudflare.ClearanceSolveTracker
import eu.kanade.tachiyomi.network.cloudflare.ClearanceStep
import eu.kanade.tachiyomi.network.cloudflare.CloudFlarePageState
import eu.kanade.tachiyomi.network.cloudflare.CloudflareChallengeException
import eu.kanade.tachiyomi.network.cloudflare.CloudflareHostCooldown
import eu.kanade.tachiyomi.network.cloudflare.CloudflareSolveCoordinator
import eu.kanade.tachiyomi.network.cloudflare.CloudflareStrategy
import eu.kanade.tachiyomi.network.cloudflare.INTERACTIVE_GRACE_MS
import eu.kanade.tachiyomi.network.cloudflare.parseCloudFlarePageState
// KMK <--
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toWebViewHeaders
import eu.kanade.tachiyomi.util.system.toast
import exh.log.xLogE
// KMK -->
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
// KMK <--
import logcat.LogPriority
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.IOException
// KMK -->
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
// KMK <--

class CloudflareInterceptor(
    private val context: Context,
    private val cookieManager: AndroidCookieJar,
    defaultUserAgentProvider: () -> String,
    // KMK -->
    private val androidUserAgentProvider: () -> String = defaultUserAgentProvider,
    private val networkPreferences: NetworkPreferences? = null,
    private val solveCoordinator: CloudflareSolveCoordinator = CloudflareSolveCoordinator.Default,
    private val hostCooldown: CloudflareHostCooldown = CloudflareHostCooldown.Default,
    // KMK <--
) : WebViewInterceptor(context, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)
    // KMK -->
    private val mainHandler = Handler(Looper.getMainLooper())

    // Hosts whose challenge refused the source's user agent but passed with an Android one, which their next challenge is
    // solved with right away
    private val androidUserAgentHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // KMK <--

    private val listenerScript = """
        addEventListener("message", ({data}) => {
            if (data?.source === "cloudflare-challenge") {
                mihon?.postMessage(data.event);
            }
        })
    """.trimIndent()

    override fun shouldIntercept(response: Response): Boolean {
        // Check if Cloudflare anti-bot is on
        // Checking the cf-mitigated header is the official way to detect a Cloudflare challenge:
        // https://developers.cloudflare.com/cloudflare-challenges/challenge-types/challenge-pages/detect-response/
        return response.header("cf-mitigated") == "challenge" && response.header("Server") in SERVER_CHECK
    }

    // KMK -->
    override fun intercept(chain: Interceptor.Chain): Response = intercept(chain, isRetry = false)

    private fun intercept(chain: Interceptor.Chain, isRetry: Boolean): Response {
        val request = chain.request()
        val clearanceBefore = clearance(request.url)
        val response = chain.send(request)
        if (!shouldIntercept(response)) return response

        // The site may have redirected the request and challenged it there. That is where it has to be solved, and where
        // the clearance is stored: one for https isn't even visible from http.
        val challenged = response.request
        val originalClearance = if (challenged.url.origin() == request.url.origin()) {
            clearanceBefore
        } else {
            response.sentClearance()
        }
        val challengedHost = challenged.url.host
        val challengedUrl = challenged.url.toString()
        val failureMessage = context.stringResource(MR.strings.information_cloudflare_bypass_failure)

        if (networkPreferences?.cloudflareStrategy?.get() == CloudflareStrategy.MANUAL) {
            response.close()
            throw CloudflareChallengeException(challengedUrl, failureMessage)
        }

        val bypassCooldown = request.tag(BypassCloudflareCooldown::class.java) != null
        if (!bypassCooldown && hostCooldown.isInCooldown(challengedHost)) {
            response.close()
            throw CloudflareChallengeException(challengedUrl, failureMessage)
        }

        if (!prepareWebView()) return response

        val solved = try {
            solveWithCoordinator(
                chain = chain,
                challenged = challenged,
                sourceRequest = request,
                response = response,
                originalClearance = originalClearance,
                bypassCooldown = bypassCooldown,
            )
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            throw IOException(e)
        }

        if (!solved) {
            throw CloudflareChallengeException(challengedUrl, failureMessage)
        }

        val retried = chain.send(request)
        if (shouldIntercept(retried) && !isRetry) {
            retried.close()
            return intercept(chain, isRetry = true)
        }
        return retried
    }

    override fun intercept(chain: Interceptor.Chain, request: Request, response: Response): Response {
        val challenged = response.request
        val challengedHost = challenged.url.host
        val challengedUrl = challenged.url.toString()
        val failureMessage = context.stringResource(MR.strings.information_cloudflare_bypass_failure)

        if (networkPreferences?.cloudflareStrategy?.get() == CloudflareStrategy.MANUAL) {
            response.close()
            throw CloudflareChallengeException(challengedUrl, failureMessage)
        }

        val bypassCooldown = request.tag(BypassCloudflareCooldown::class.java) != null
        if (!bypassCooldown && hostCooldown.isInCooldown(challengedHost)) {
            response.close()
            throw CloudflareChallengeException(challengedUrl, failureMessage)
        }

        val originalClearance = clearance(challenged.url)
        val solved = solveWithCoordinator(
            chain = chain,
            challenged = challenged,
            sourceRequest = request,
            response = response,
            originalClearance = originalClearance,
            bypassCooldown = bypassCooldown,
        )
        if (!solved) {
            throw CloudflareChallengeException(challengedUrl, failureMessage)
        }
        return chain.send(request)
    }

    private fun solveWithCoordinator(
        chain: Interceptor.Chain,
        challenged: Request,
        sourceRequest: Request,
        response: Response,
        originalClearance: String?,
        bypassCooldown: Boolean,
    ): Boolean {
        response.close()
        return solveCoordinator.solveBlocking(
            host = challenged.url.host,
            bypassCooldown = bypassCooldown,
            isCancelled = { chain.call().isCanceled() },
            block = {
                if (isCleared(challenged.url, originalClearance)) {
                    return@solveBlocking true
                }
                cookieManager.remove(challenged.url, COOKIE_NAMES, 0)
                // The clearance only works from the address it was earned from, so the WebView has to use OkHttp's.
                // Released after the WebView is destroyed on the main thread.
                val sourceHost = sourceRequest.url.host
                val userAgents = if (MangaDexUserAgentInterceptor.isMangaDexHost(challenged.url.host)) {
                    listOf(challenged.header("User-Agent"))
                } else {
                    challengeUserAgents(
                        source = sourceRequest.header("User-Agent"),
                        sent = challenged.header("User-Agent"),
                        android = androidUserAgentProvider(),
                        isSourceRefused = sourceHost in androidUserAgentHosts,
                    )
                }
                val hasFallback = userAgents.size > 1
                WebViewProxy.acquireBlocking().use {
                    val first = resolveWithWebView(
                        originalRequest = challenged.withUserAgent(userAgents.first()),
                        originalClearance = originalClearance,
                        hasFallback = hasFallback,
                        isCancelled = { chain.call().isCanceled() },
                    )
                    if (first.solved) {
                        return@solveBlocking true
                    }
                    androidUserAgentHosts.remove(sourceHost)
                    if (!first.isRejected || !hasFallback || chain.call().isCanceled()) {
                        return@solveBlocking false
                    }
                    val second = resolveWithWebView(
                        originalRequest = challenged.withUserAgent(userAgents.last()),
                        originalClearance = originalClearance,
                        hasFallback = false,
                        isCancelled = { chain.call().isCanceled() },
                    )
                    if (second.solved) {
                        androidUserAgentHosts.add(sourceHost)
                    }
                    second.solved
                }
            },
        )
    }

    /** Sends the [request], and again with an Android user agent if the clearance may only work with that one. */
    private fun Interceptor.Chain.send(request: Request): Response = proceed(request) { response ->
        val mayNeedAndroid = shouldIntercept(response) &&
            // MangaDex sends a browser user agent to its own bot challenge, see MangaDexUserAgentInterceptor
            !MangaDexUserAgentInterceptor.isMangaDexHost(response.request.url.host) &&
            mayNeedAndroidUserAgent(request.header("User-Agent"), clearance(response.request.url))
        if (mayNeedAndroid) androidUserAgentProvider() else null
    }
    // KMK <--

    private fun clearance(url: HttpUrl): String? {
        return cookieManager.get(url).firstOrNull { it.name == "cf_clearance" }?.value
    }

    // KMK -->
    /** The clearance this response's request was sent with, which only the request OkHttp sent over the network has. */
    private fun Response.sentClearance(): String? {
        return networkResponse?.request?.header("Cookie").orEmpty()
            .split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("cf_clearance=") }
            ?.substringAfter("=")
    }
    // KMK <--

    private fun isCleared(url: HttpUrl, previousClearance: String?): Boolean {
        val clearance = clearance(url)
        return !clearance.isNullOrBlank() && clearance != previousClearance
    }

    // KMK -->
    private data class ResolveOutcome(
        val solved: Boolean,
        val isRejected: Boolean,
    )

    private suspend fun resolveWithWebView(
        originalRequest: Request,
        originalClearance: String?,
        hasFallback: Boolean,
        isCancelled: () -> Boolean,
    ): ResolveOutcome {
        val cleanupComplete = CompletableDeferred<Unit>()
        val outcome = suspendCancellableCoroutine<ResolveOutcome> { continuation ->
            val origRequestUrl = originalRequest.url.toString()
            // A WebView can only load a page with GET, and loading the url of another method usually reaches an
            // endpoint that answers GET without a challenge to solve. The clearance covers the whole site, so it's
            // earned on the site's root page instead.
            val challengeUrl = if (originalRequest.method == "GET") {
                origRequestUrl
            } else {
                originalRequest.url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
            }
            val headers = originalRequest.headers.toWebViewHeaders()
            val useIsolatedWorld = WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)

            val timeoutMs = (networkPreferences?.cloudflareSolveTimeoutSeconds?.get()?.coerceIn(10, 120)?.times(1000L))
                ?: CLEARANCE_SOLVE_TIMEOUT_MS
            val interactiveGraceMs = (networkPreferences?.cloudflareInteractiveGraceSeconds?.get()?.coerceIn(0, 30)?.times(1000L))
                ?: INTERACTIVE_GRACE_MS
            val tracker = ClearanceSolveTracker(challengeUrl, interactiveGraceMs)

            val finished = AtomicBoolean(false)
            var webview: WebView? = null
            var listenerScriptHandler: ScriptHandler? = null
            var isRenderProcessGone = false
            var hasWebViewFailed = false
            var timeoutRunnable: Runnable? = null
            var pollRunnable: Runnable? = null

            // Anything the WebView throws on the main thread, like while it is being updated, would kill the app
            fun executeCatching(onError: () -> Unit = {}, block: () -> Unit) = executor.execute {
                try {
                    block()
                } catch (e: Throwable) {
                    // Only the host, as this also goes to the log file and Crashlytics
                    xLogE("WebView failed during Cloudflare bypass: host=${originalRequest.url.host}", e)
                    hasWebViewFailed = true
                    onError()
                }
            }

            fun cleanupAndFinish(solved: Boolean, isRejected: Boolean = false, challengeFailed: Boolean = false) {
                if (!finished.compareAndSet(false, true)) return
                timeoutRunnable?.let(mainHandler::removeCallbacks)
                pollRunnable?.let(mainHandler::removeCallbacks)

                val finalSolved = if (!solved && !challengeFailed && isCleared(originalRequest.url, originalClearance)) {
                    // The WebView screen may have earned a clearance meanwhile: retry with it rather than remove it
                    true
                } else {
                    solved
                }

                executor.execute {
                    try {
                        val isRetried = hasFallback && isRejected
                        try {
                            if (
                                !finalSolved && !isRenderProcessGone && !hasWebViewFailed && !isRetried &&
                                webview?.isOutdated() == true
                            ) {
                                context.toast(MR.strings.information_webview_outdated, Toast.LENGTH_LONG)
                            }

                            webview?.run {
                                if (!isRenderProcessGone && !hasWebViewFailed) {
                                    if (useIsolatedWorld) {
                                        WebViewCompat.removeWebMessageListener(
                                            this,
                                            WebViewCompat.getExecutionWorld(this, "mihon"),
                                            "mihon",
                                        )
                                    } else {
                                        removeJavascriptInterface("mihon")
                                    }
                                    listenerScriptHandler?.remove()
                                    stopLoading()
                                }
                            }
                        } catch (e: Throwable) {
                            xLogE("WebView cleanup failed during Cloudflare bypass: host=${originalRequest.url.host}", e)
                        }
                        // Apart from the block above, so destroy() runs even if that one throws
                        try {
                            webview?.destroy()
                        } catch (e: Throwable) {
                            xLogE("WebView destroy failed during Cloudflare bypass: host=${originalRequest.url.host}", e)
                        }
                        webview = null

                        if (!finalSolved) {
                            // A clearance from a failed challenge would only be rejected again
                            cookieManager.remove(originalRequest.url, COOKIE_NAMES, 0)
                        }
                    } finally {
                        cleanupComplete.complete(Unit)
                        if (continuation.isActive) {
                            continuation.resume(ResolveOutcome(solved = finalSolved, isRejected = isRejected))
                        }
                    }
                }
            }

            continuation.invokeOnCancellation {
                cleanupAndFinish(solved = false)
            }

            executeCatching(onError = { cleanupAndFinish(solved = false) }) {
                if (finished.get() || isCancelled()) {
                    cleanupAndFinish(solved = false)
                    return@executeCatching
                }

                val created = createWebView(originalRequest)
                webview = created

                fun onChallengeEvent(event: String) {
                    if (finished.get()) return
                    when (event) {
                        "interactiveBegin" -> {
                            val step = tracker.onPageState(
                                CloudFlarePageState.INTERACTIVE_CHALLENGE,
                                isCleared(originalRequest.url, originalClearance),
                                SystemClock.elapsedRealtime(),
                            )
                            if (step == ClearanceStep.FAILED) {
                                cleanupAndFinish(solved = false, isRejected = true)
                            }
                        }
                        "fail" -> cleanupAndFinish(solved = false, isRejected = true, challengeFailed = true)
                    }
                }

                if (useIsolatedWorld) {
                    // An isolated world keeps the bridge out of the page's reach
                    val world = WebViewCompat.getExecutionWorld(created, "mihon")
                    val origins = setOf(originalRequest.url.origin())
                    WebViewCompat.addWebMessageListener(created, "mihon", origins, world) { _, message, _, isMainFrame, _ ->
                        if (isMainFrame) message.data?.let(::onChallengeEvent)
                    }
                    listenerScriptHandler = WebViewCompat.addJavaScriptOnEvent(
                        created,
                        listenerScript,
                        WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
                        origins,
                        world,
                    )
                } else {
                    created.addJavascriptInterface(
                        object {
                            @Suppress("unused")
                            @JavascriptInterface
                            fun postMessage(event: String) {
                                executor.execute { onChallengeEvent(event) }
                            }
                        },
                        "mihon",
                    )
                }

                created.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        if (finished.get()) return
                        val step = tracker.onPageFinished(
                            finishedUrl = url,
                            hasNewClearance = isCleared(originalRequest.url, originalClearance),
                        )
                        when (step) {
                            ClearanceStep.SOLVED -> cleanupAndFinish(solved = true)
                            ClearanceStep.FAILED -> cleanupAndFinish(solved = false)
                            ClearanceStep.WAIT -> {
                                if (url == challengeUrl && !useIsolatedWorld) {
                                    view.evaluateJavascript(listenerScript, null)
                                }
                            }
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        if (finished.get() || request?.isForMainFrame != true) return
                        val status = errorResponse?.statusCode ?: 0
                        val isCf = errorResponse?.responseHeaders["cf-mitigated"] == "challenge"
                        if (tracker.onMainFrameHttpError(status, isCf) == ClearanceStep.FAILED) {
                            cleanupAndFinish(solved = false)
                        }
                    }

                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        // Not handling it kills the app, failing the bypass is enough
                        logcat(LogPriority.ERROR) {
                            "WebView renderer gone during Cloudflare bypass: crashed=${detail.didCrash()}, " +
                                "priority=${detail.rendererPriorityAtExit()}, url=$origRequestUrl"
                        }
                        isRenderProcessGone = true
                        cleanupAndFinish(solved = false)
                        return true
                    }
                }

                timeoutRunnable = Runnable { cleanupAndFinish(solved = false) }.also {
                    mainHandler.postDelayed(it, timeoutMs)
                }

                pollRunnable = object : Runnable {
                    override fun run() {
                        if (finished.get()) return
                        if (isCancelled()) {
                            cleanupAndFinish(solved = false)
                            return
                        }
                        if (isCleared(originalRequest.url, originalClearance)) {
                            cleanupAndFinish(solved = true)
                            return
                        }
                        webview?.takeIf { !isRenderProcessGone && !hasWebViewFailed }?.evaluateJavascript(CF_STATE_JS) { raw ->
                            if (finished.get()) return@evaluateJavascript
                            val state = parseCloudFlarePageState(raw)
                            val step = tracker.onPageState(
                                state = state,
                                hasNewClearance = isCleared(originalRequest.url, originalClearance),
                                nowMs = SystemClock.elapsedRealtime(),
                            )
                            when (step) {
                                ClearanceStep.SOLVED -> cleanupAndFinish(solved = true)
                                ClearanceStep.FAILED -> cleanupAndFinish(
                                    solved = false,
                                    isRejected = state == CloudFlarePageState.INTERACTIVE_CHALLENGE ||
                                        state == CloudFlarePageState.HARD_BLOCK,
                                )
                                ClearanceStep.WAIT -> Unit
                            }
                        }
                        if (!finished.get()) {
                            mainHandler.postDelayed(this, STATE_POLL_INTERVAL_MS)
                        }
                    }
                }.also {
                    mainHandler.postDelayed(it, STATE_POLL_INTERVAL_MS)
                }

                created.loadUrl(challengeUrl, headers)
            }
        }
        cleanupComplete.await()
        return outcome
    }
    // KMK <--
}

// An origin rule without a port only matches the scheme's default one
private fun HttpUrl.origin(): String {
    return if (port == HttpUrl.defaultPort(scheme)) "$scheme://$host" else "$scheme://$host:$port"
}

private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")
private val COOKIE_NAMES = listOf("cf_clearance")
// KMK -->
private const val STATE_POLL_INTERVAL_MS = 1_000L

/** Whether [userAgent] is of the browser that the WebView really is. */
internal fun isAndroidChrome(userAgent: String?): Boolean {
    return userAgent != null && "Android" in userAgent && "Chrome/" in userAgent
}

/**
 * Whether a request that was challenged with the [source]'s user agent may pass with an Android one: there is a
 * [clearance], which only works with the user agent that earned it. Whether there is one says more than what the
 * interceptor remembers, as a clearance covers the site's other subdomains too and outlives the app.
 */
internal fun mayNeedAndroidUserAgent(source: String?, clearance: String?): Boolean {
    return !isAndroidChrome(source) && !clearance.isNullOrBlank()
}

/**
 * Returns the user agents to solve a challenge with, in order.
 *
 * Cloudflare sees that the WebView isn't the browser that a desktop, iPhone or Firefox user agent claims, and asks the
 * user to prove they are human. The challenge is then solved as the Android Chrome the WebView is instead. The
 * source's own still goes first unless it [isSourceRefused], as the site may answer an Android one with another page.
 *
 * @param source the user agent of the source's request.
 * @param sent the one the challenged request was sent with. If it's neither of the others, an interceptor the source
 * added set it after this one ran, and would do so again: a clearance earned with another one wouldn't work.
 */
internal fun challengeUserAgents(
    source: String?,
    sent: String?,
    android: String,
    isSourceRefused: Boolean,
): List<String?> = when {
    isAndroidChrome(source) || (sent != source && sent != android) -> listOf(sent)
    isSourceRefused -> listOf(android)
    else -> listOf(source, android)
}

/**
 * Sends the [request], and again with the user agent that [fallbackUserAgent] returns for its response, if any. The
 * request's own user agent goes first because the site may not challenge every page, and may answer another user agent
 * with a page the source can't read. It is also the one a clearance earned in the WebView screen works with.
 */
internal fun Interceptor.Chain.proceed(
    request: Request,
    fallbackUserAgent: (Response) -> String?,
): Response {
    val response = proceed(request)
    val userAgent = fallbackUserAgent(response) ?: return response
    // An interceptor the source added runs after this one and replaced the user agent. It would do so again.
    if (response.request.header("User-Agent") != request.header("User-Agent")) return response
    response.close()
    return proceed(request.withUserAgent(userAgent))
}

/** Replaces the user agent, along with the client hints a source set to match its own. */
internal fun Request.withUserAgent(userAgent: String?): Request {
    if (userAgent == null || userAgent == header("User-Agent")) return this
    val builder = newBuilder().header("User-Agent", userAgent)
    headers.names()
        .filter { it.startsWith("Sec-CH-UA", ignoreCase = true) }
        .forEach(builder::removeHeader)
    return builder.build()
}
// KMK <--
