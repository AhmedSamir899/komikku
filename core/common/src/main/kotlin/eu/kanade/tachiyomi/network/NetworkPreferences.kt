package eu.kanade.tachiyomi.network

// KMK -->
import eu.kanade.tachiyomi.network.cloudflare.CloudflareStrategy
// KMK <--
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
// KMK -->
import tachiyomi.core.common.preference.getEnum
// KMK <--

class NetworkPreferences(
    preferenceStore: PreferenceStore,
) {

    /* KMK --> fun verboseLogging(): Preference<Boolean> {
        return preferenceStore.getBoolean("verbose_logging", verboseLogging)
    } KMK <-- */

    val dohProvider: Preference<Int> = preferenceStore.getInt("doh_provider", -1)

    val defaultUserAgent: Preference<String> = preferenceStore.getString(
        "default_user_agent",
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Mobile Safari/537.36",
    )

    // KMK -->
    val httpCacheSizeMb: Preference<Int> = preferenceStore.getInt("http_cache_size_mb", 250)
    val httpCacheFallbackEnabled: Preference<Boolean> = preferenceStore.getBoolean("http_cache_fallback_enabled", false)
    val coverCacheSizeMb: Preference<Int> = preferenceStore.getInt("cover_cache_size_mb", 256)

    val cloudflareStrategy: Preference<CloudflareStrategy> = preferenceStore.getEnum(
        "cf_strategy",
        CloudflareStrategy.MIHON,
    )
    val cloudflareCooldownSeconds: Preference<Int> = preferenceStore.getInt("cf_cooldown_seconds", 30)
    val cloudflareAutoOpenWebView: Preference<Boolean> = preferenceStore.getBoolean("cf_auto_open_webview", true)
    val cloudflareInteractiveGraceSeconds: Preference<Int> = preferenceStore.getInt("cf_interactive_grace_seconds", 8)
    val cloudflareSolveTimeoutSeconds: Preference<Int> = preferenceStore.getInt("cf_solve_timeout_seconds", 30)
    // KMK <--
}
