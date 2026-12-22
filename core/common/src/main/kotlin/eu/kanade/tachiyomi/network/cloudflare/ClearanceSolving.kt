package eu.kanade.tachiyomi.network.cloudflare

import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

const val CLEARANCE_SOLVE_TIMEOUT_MS = 30_000L
const val INTERACTIVE_GRACE_MS = 8_000L
const val CANCELLATION_POLL_MS = 100L
val CLEARANCE_CHALLENGE_STATUS_CODES: Set<Int> = setOf(403, 503)

private val CLOUDFLARE_SERVERS = setOf("cloudflare-nginx", "cloudflare")

fun isMihonCloudflareChallenge(code: Int, server: String?, cfMitigated: String?): Boolean {
    return code in CLEARANCE_CHALLENGE_STATUS_CODES &&
        cfMitigated == "challenge" &&
        server in CLOUDFLARE_SERVERS
}

fun Headers.safeForBrowser(): Map<String, String> {
    val result = linkedMapOf<String, String>()
    for (i in 0 until size) {
        val name = name(i)
        val lower = name.lowercase()
        if (lower in DISALLOWED_WEBVIEW_HEADERS) continue
        result[name] = value(i)
    }
    return result
}

private val DISALLOWED_WEBVIEW_HEADERS = setOf(
    "host",
    "content-length",
    "content-type",
    "connection",
    "accept-encoding",
    "cookie",
    "upgrade-insecure-requests",
)

enum class ClearanceStep {
    WAIT,
    SOLVED,
    FAILED,
}

class ClearanceSolveTracker(
    private val requestUrl: String,
    private val interactiveGraceMs: Long = INTERACTIVE_GRACE_MS,
) {
    private var challengeSeen = false
    private var interactiveSinceMs: Long? = null

    fun onMainFrameHttpError(status: Int, isCloudflareChallenge: Boolean = true): ClearanceStep {
        return if (status in CLEARANCE_CHALLENGE_STATUS_CODES && isCloudflareChallenge) {
            challengeSeen = true
            ClearanceStep.WAIT
        } else {
            ClearanceStep.FAILED
        }
    }

    fun onPageFinished(finishedUrl: String?, hasNewClearance: Boolean): ClearanceStep {
        if (hasNewClearance) return ClearanceStep.SOLVED
        if (finishedUrl != null && finishedUrl == requestUrl && !challengeSeen) {
            return ClearanceStep.FAILED
        }
        return ClearanceStep.WAIT
    }

    fun onPageState(state: CloudFlarePageState, hasNewClearance: Boolean, nowMs: Long): ClearanceStep {
        if (hasNewClearance) return ClearanceStep.SOLVED
        return when (state) {
            CloudFlarePageState.HARD_BLOCK -> ClearanceStep.FAILED
            CloudFlarePageState.INTERACTIVE_CHALLENGE -> {
                challengeSeen = true
                if (interactiveGraceMs <= 0L) {
                    ClearanceStep.FAILED
                } else {
                    val since = interactiveSinceMs ?: run {
                        interactiveSinceMs = nowMs
                        return ClearanceStep.WAIT
                    }
                    if (nowMs - since >= interactiveGraceMs) {
                        ClearanceStep.FAILED
                    } else {
                        ClearanceStep.WAIT
                    }
                }
            }
            CloudFlarePageState.MANAGED_CHALLENGE -> {
                challengeSeen = true
                interactiveSinceMs = null
                ClearanceStep.WAIT
            }
            CloudFlarePageState.LOADING, CloudFlarePageState.NORMAL -> {
                interactiveSinceMs = null
                ClearanceStep.WAIT
            }
        }
    }
}

fun Interceptor.Chain.solveClearanceAndRetry(
    request: Request,
    response: Response,
    coordinator: CloudflareSolveCoordinator,
    bypassCooldown: Boolean,
    solver: suspend (onCancelled: () -> Boolean) -> Boolean,
    onFailed: () -> Nothing,
): Response {
    response.close()
    val solved = coordinator.solveBlocking(
        host = request.url.host,
        bypassCooldown = bypassCooldown,
        isCancelled = { call().isCanceled() },
        block = { solver { call().isCanceled() } },
    )
    if (!solved) {
        onFailed()
    }
    return proceed(request)
}
