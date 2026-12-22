package eu.kanade.tachiyomi.network.cloudflare

enum class CloudFlarePageState {
    NORMAL,
    LOADING,
    MANAGED_CHALLENGE,
    INTERACTIVE_CHALLENGE,
    HARD_BLOCK,
}

const val CF_CLEARANCE_COOKIE = "cf_clearance"

const val CF_CHALLENGE_SELECTOR =
    "#challenge-running, #challenge-stage, #turnstile-wrapper, " +
        "iframe[title*=\"Widget containing a Cloudflare security challenge\"], " +
        "input[name=\"cf-turnstile-response\"]"

/**
 * Read-only DOM/title classifier JS executed inside the WebView to determine challenge state.
 * Never clicks checkboxes or alters challenge widgets.
 */
val CF_STATE_JS: String = """
    (function() {
        try {
            var title = (document.title || "").toLowerCase();
            var bodyText = document.body ? (document.body.innerText || "").slice(0, 2000).toLowerCase() : "";
            var ready = document.readyState || "loading";
            var href = (location && location.href) ? location.href.toLowerCase() : "";

            if (title.indexOf("attention required") !== -1 ||
                bodyText.indexOf("sorry, you have been blocked") !== -1 ||
                bodyText.indexOf("error 1020") !== -1 ||
                bodyText.indexOf("access denied") !== -1) {
                return "HARD_BLOCK";
            }

            var hasTurnstile = !!document.querySelector(
                'iframe[title*="Widget containing a Cloudflare security challenge"], ' +
                '#turnstile-wrapper, input[name="cf-turnstile-response"]'
            );
            if (hasTurnstile) {
                return "INTERACTIVE_CHALLENGE";
            }

            var hasChallengeDom = !!document.querySelector('#challenge-running, #challenge-stage, #cf-challenge-running');
            var hasChallengeTitle =
                title.indexOf("just a moment") !== -1 ||
                title.indexOf("un instant") !== -1 ||
                title.indexOf("einen moment") !== -1 ||
                title.indexOf("un momento") !== -1 ||
                title.indexOf("один момент") !== -1 ||
                title.indexOf("请稍候") !== -1 ||
                title.indexOf("稍等") !== -1;
            if (hasChallengeDom || hasChallengeTitle || href.indexOf("__cf_chl_") !== -1) {
                return "MANAGED_CHALLENGE";
            }

            if (ready !== "complete") {
                return "LOADING";
            }
            return "NORMAL";
        } catch (e) {
            return "LOADING";
        }
    })();
""".trimIndent()

fun parseCloudFlarePageState(raw: String?): CloudFlarePageState {
    val cleaned = raw?.trim()?.trim('"')?.uppercase() ?: return CloudFlarePageState.LOADING
    return CloudFlarePageState.entries.firstOrNull { it.name == cleaned } ?: CloudFlarePageState.LOADING
}

class BrowserDocumentReadinessTracker(
    private val quietWindowMs: Long = 1_500L,
) {
    private var stableSinceMs: Long? = null
    private var lastResourceCount: Int = -1

    fun update(
        state: CloudFlarePageState,
        readyState: String,
        url: String,
        resourceCount: Int,
        nowMs: Long,
    ): Boolean {
        val isCandidate = state == CloudFlarePageState.NORMAL &&
            readyState.equals("complete", ignoreCase = true) &&
            !url.contains("__cf_chl_", ignoreCase = true)
        if (!isCandidate || resourceCount != lastResourceCount) {
            stableSinceMs = if (isCandidate) nowMs else null
            lastResourceCount = resourceCount
            return false
        }
        val since = stableSinceMs ?: run {
            stableSinceMs = nowMs
            return false
        }
        return (nowMs - since) >= quietWindowMs
    }

    fun reset() {
        stableSinceMs = null
        lastResourceCount = -1
    }
}
