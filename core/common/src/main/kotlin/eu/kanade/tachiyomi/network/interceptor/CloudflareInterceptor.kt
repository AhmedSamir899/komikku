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
import eu.kanade.tachiyomi.network.cloudflare.BypassCloudflareCooldown
import eu.kanade.tachiyomi.network.cloudflare.CF_STATE_JS
import eu.kanade.tachiyomi.network.cloudflare.CLEARANCE_SOLVE_TIMEOUT_MS
import eu.kanade.tachiyomi.network.cloudflare.ClearanceSolveTracker
import eu.kanade.tachiyomi.network.cloudflare.ClearanceStep
import eu.kanade.tachiyomi.network.cloudflare.CloudflareChallengeException
import eu.kanade.tachiyomi.network.cloudflare.CloudflareHostCooldown
import eu.kanade.tachiyomi.network.cloudflare.CloudflareSolveCoordinator
import eu.kanade.tachiyomi.network.cloudflare.CloudflareStrategy
import eu.kanade.tachiyomi.network.cloudflare.INTERACTIVE_GRACE_MS
import eu.kanade.tachiyomi.network.cloudflare.parseCloudFlarePageState
import eu.kanade.tachiyomi.network.cloudflare.solveClearanceAndRetry
// KMK <--
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toWebViewHeaders
import eu.kanade.tachiyomi.util.system.toast
// KMK -->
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
// KMK <--

class CloudflareInterceptor(
    private val context: Context,
    private val cookieManager: AndroidCookieJar,
    defaultUserAgentProvider: () -> String,
    // KMK -->
    private val networkPreferences: NetworkPreferences? = null,
    private val solveCoordinator: CloudflareSolveCoordinator = CloudflareSolveCoordinator.Default,
    private val hostCooldown: CloudflareHostCooldown = CloudflareHostCooldown.Default,
    // KMK <--
) : WebViewInterceptor(context, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)
    // KMK -->
    private val mainHandler = Handler(Looper.getMainLooper())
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

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!shouldIntercept(response)) return response

        // KMK -->
        val host = request.url.host
        val requestUrl = request.url.toString()
        val failureMessage = context.stringResource(MR.strings.information_cloudflare_bypass_failure)

        if (networkPreferences?.cloudflareStrategy?.get() == CloudflareStrategy.MANUAL) {
            response.close()
            throw CloudflareChallengeException(requestUrl, failureMessage)
        }

        val bypassCooldown = request.tag(BypassCloudflareCooldown::class.java) != null
        if (!bypassCooldown && hostCooldown.isInCooldown(host)) {
            response.close()
            throw CloudflareChallengeException(requestUrl, failureMessage)
        }

        if (!prepareWebView()) return response

        val originalClearance = clearance(request.url)
        return chain.solveClearanceAndRetry(
            request = request,
            response = response,
            coordinator = solveCoordinator,
            bypassCooldown = bypassCooldown,
            solver = { isCancelled ->
                cookieManager.remove(request.url, COOKIE_NAMES, 0)
                resolveWithWebView(request, originalClearance, isCancelled)
            },
            onFailed = {
                throw CloudflareChallengeException(requestUrl, failureMessage)
            },
        )
        // KMK <--
    }

    override fun intercept(chain: Interceptor.Chain, request: Request, response: Response): Response {
        // KMK -->
        val host = request.url.host
        val requestUrl = request.url.toString()
        val failureMessage = context.stringResource(MR.strings.information_cloudflare_bypass_failure)

        if (networkPreferences?.cloudflareStrategy?.get() == CloudflareStrategy.MANUAL) {
            response.close()
            throw CloudflareChallengeException(requestUrl, failureMessage)
        }

        val bypassCooldown = request.tag(BypassCloudflareCooldown::class.java) != null
        if (!bypassCooldown && hostCooldown.isInCooldown(host)) {
            response.close()
            throw CloudflareChallengeException(requestUrl, failureMessage)
        }

        val originalClearance = clearance(request.url)
        return chain.solveClearanceAndRetry(
            request = request,
            response = response,
            coordinator = solveCoordinator,
            bypassCooldown = bypassCooldown,
            solver = { isCancelled ->
                cookieManager.remove(request.url, COOKIE_NAMES, 0)
                resolveWithWebView(request, originalClearance, isCancelled)
            },
            onFailed = {
                throw CloudflareChallengeException(requestUrl, failureMessage)
            },
        )
        // KMK <--
    }

    private fun clearance(url: HttpUrl): String? {
        return cookieManager.get(url).firstOrNull { it.name == "cf_clearance" }?.value
    }

    private fun isCleared(url: HttpUrl, previousClearance: String?): Boolean {
        val clearance = clearance(url)
        return !clearance.isNullOrBlank() && clearance != previousClearance
    }

    // KMK -->
    private suspend fun resolveWithWebView(
        originalRequest: Request,
        originalClearance: String?,
        isCancelled: () -> Boolean,
    ): Boolean = suspendCancellableCoroutine { continuation ->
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
        var isWebViewOutdated = false
        var isRenderProcessGone = false
        var timeoutRunnable: Runnable? = null
        var pollRunnable: Runnable? = null

        fun cleanupAndFinish(solved: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            timeoutRunnable?.let(mainHandler::removeCallbacks)
            pollRunnable?.let(mainHandler::removeCallbacks)

            executor.execute {
                // Only destroy can be called on a WebView whose renderer is gone
                if (!solved && !isRenderProcessGone) {
                    isWebViewOutdated = webview?.isOutdated() == true
                }

                webview?.run {
                    if (!isRenderProcessGone) {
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
                    destroy()
                }
                webview = null

                if (!solved) {
                    // A clearance from a failed challenge would only be rejected again
                    cookieManager.remove(originalRequest.url, COOKIE_NAMES, 0)
                    if (isWebViewOutdated) {
                        context.toast(MR.strings.information_webview_outdated, Toast.LENGTH_LONG)
                    }
                }
            }

            if (continuation.isActive) {
                continuation.resume(solved)
            }
        }

        continuation.invokeOnCancellation {
            cleanupAndFinish(solved = false)
        }

        executor.execute {
            if (finished.get() || isCancelled()) {
                cleanupAndFinish(solved = false)
                return@execute
            }

            val created = try {
                createWebView(originalRequest)
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Failed to create WebView for Cloudflare solve" }
                cleanupAndFinish(solved = false)
                return@execute
            }
            webview = created

            fun onChallengeEvent(event: String) {
                if (finished.get()) return
                when (event) {
                    "interactiveBegin" -> {
                        val step = tracker.onPageState(
                            eu.kanade.tachiyomi.network.cloudflare.CloudFlarePageState.INTERACTIVE_CHALLENGE,
                            isCleared(originalRequest.url, originalClearance),
                            SystemClock.elapsedRealtime(),
                        )
                        if (step == ClearanceStep.FAILED) {
                            cleanupAndFinish(solved = false)
                        }
                    }
                    "fail" -> cleanupAndFinish(solved = false)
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
                    webview?.takeIf { !isRenderProcessGone }?.evaluateJavascript(CF_STATE_JS) { raw ->
                        if (finished.get()) return@evaluateJavascript
                        val state = parseCloudFlarePageState(raw)
                        val step = tracker.onPageState(
                            state = state,
                            hasNewClearance = isCleared(originalRequest.url, originalClearance),
                            nowMs = SystemClock.elapsedRealtime(),
                        )
                        when (step) {
                            ClearanceStep.SOLVED -> cleanupAndFinish(solved = true)
                            ClearanceStep.FAILED -> cleanupAndFinish(solved = false)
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
// KMK <--
