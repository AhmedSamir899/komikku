package eu.kanade.tachiyomi.network.cloudflare

import java.io.IOException

/**
 * Typed [IOException] thrown when a Cloudflare challenge could not be cleared automatically
 * (or when [CloudflareStrategy.MANUAL] is active), so foreground callers can hand off to the
 * interactive in-app WebView cleanly.
 */
class CloudflareChallengeException(
    val url: String,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)
