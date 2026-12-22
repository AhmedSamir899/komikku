package eu.kanade.tachiyomi.network.cloudflare

enum class CloudflareStrategy {
    /** Off-screen WebView for non-interactive JS checks + optional interactive WebView fallback. */
    MIHON,

    /** Never spawn hidden WebViews; go straight to interactive WebView verification. */
    MANUAL,
}
