package eu.kanade.tachiyomi.network

import android.content.Context
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
// KMK -->
import eu.kanade.tachiyomi.network.cloudflare.CloudflareHostCooldown
import eu.kanade.tachiyomi.network.cloudflare.CloudflareSolveCoordinator
import okhttp3.CacheControl
import okhttp3.Interceptor
// KMK <--
import eu.kanade.tachiyomi.network.interceptor.MangaDexUserAgentInterceptor
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import eu.kanade.tachiyomi.network.interceptor.isAndroidChrome
import exh.log.EHLogLevel
import logcat.LogPriority
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import okio.IOException
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.math.pow
import kotlin.random.Random

/* SY --> */ open /* SY <-- */ class NetworkHelper(
    private val context: Context,
    private val preferences: NetworkPreferences,
) {

    /* SY --> */ open /* SY <-- */val cookieJar = AndroidCookieJar()

    // KMK -->
    val cloudflareHostCooldown: CloudflareHostCooldown = CloudflareHostCooldown.Default.apply {
        cooldownMsProvider = { preferences.cloudflareCooldownSeconds.get().coerceIn(0, 600) * 1000L }
    }
    val cloudflareSolveCoordinator: CloudflareSolveCoordinator = CloudflareSolveCoordinator.Default

    private val httpCache: Cache by lazy {
        val sizeMb = preferences.httpCacheSizeMb.get().toLong().coerceIn(32L, 2048L)
        val cacheDir = File(context.filesDir, "persistent_cache/network_cache").apply {
            mkdirs()
        }
        val legacyCacheDir = File(context.cacheDir, "network_cache")
        if (legacyCacheDir.exists()) {
            runCatching { legacyCacheDir.deleteRecursively() }
        }
        Cache(
            directory = cacheDir,
            maxSize = sizeMb * 1024L * 1024L,
        )
    }

    val httpCacheSizeBytes: Long
        get() = try {
            httpCache.size()
        } catch (_: Throwable) {
            0L
        }

    fun clearHttpCache(): Long {
        val before = httpCacheSizeBytes
        try {
            httpCache.evictAll()
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to clear HTTP cache" }
        }
        return before
    }

    private fun createCacheFallbackInterceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        if (!preferences.httpCacheFallbackEnabled.get() ||
            request.method != "GET" ||
            request.cacheControl.noStore ||
            request.cacheControl.noCache ||
            request.header("Authorization") != null
        ) {
            return@Interceptor chain.proceed(request)
        }
        try {
            chain.proceed(request)
        } catch (original: IOException) {
            val cachedRequest = request.newBuilder()
                .cacheControl(CacheControl.FORCE_CACHE)
                .build()
            val cached = try {
                chain.proceed(cachedRequest)
            } catch (_: IOException) {
                throw original
            }
            if (cached.code == 504) {
                cached.close()
                throw original
            }
            cached
        }
    }
    // KMK <--

    /**
     * Timeout in unit of seconds.
     */
    private /* KMK --> */ fun /* KMK <-- */ clientBuilder(
        // KMK -->
        connectTimeout: Long = 30,
        readTimeout: Long = 30,
        callTimeout: Long = 120,
        // KMK <--
    ): OkHttpClient.Builder = run {
        val builder = OkHttpClient.Builder()
            .cookieJar(cookieJar)
            // KMK -->
            .connectTimeout(connectTimeout, TimeUnit.SECONDS)
            .readTimeout(readTimeout, TimeUnit.SECONDS)
            .callTimeout(callTimeout, TimeUnit.SECONDS)
            // KMK <--
            // KMK -->
            .cache(httpCache)
            // KMK <--
            .addInterceptor(UncaughtExceptionInterceptor())
            // KMK -->
            .addUserAgentInterceptors(::defaultUserAgentProvider)
            .addInterceptor(createCacheFallbackInterceptor())
        // KMK <--

        // KMK -->
        builder.addNetworkInterceptor(WebViewProxy.okHttpAddressRecorder)
        // KMK <--

        // KMK -->
        if (EHLogLevel.isExtraLogging()) {
            // KMK <--
            val httpLoggingInterceptor = HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.HEADERS
                // KMK -->
                // These carry the Discord and tracker login tokens, Kavita sends its API key in the URL
                redactHeader("Authorization")
                redactQueryParams("access_token", "api_key", "apiKey")
                // KMK <--
            }
            builder.addNetworkInterceptor(httpLoggingInterceptor)
        }

        when (preferences.dohProvider.get()) {
            PREF_DOH_CLOUDFLARE -> builder.dohCloudflare()
            PREF_DOH_GOOGLE -> builder.dohGoogle()
            PREF_DOH_ADGUARD -> builder.dohAdGuard()
            PREF_DOH_QUAD9 -> builder.dohQuad9()
            PREF_DOH_ALIDNS -> builder.dohAliDNS()
            PREF_DOH_DNSPOD -> builder.dohDNSPod()
            PREF_DOH_360 -> builder.doh360()
            PREF_DOH_QUAD101 -> builder.dohQuad101()
            PREF_DOH_MULLVAD -> builder.dohMullvad()
            PREF_DOH_CONTROLD -> builder.dohControlD()
            PREF_DOH_NJALLA -> builder.dohNajalla()
            PREF_DOH_SHECAN -> builder.dohShecan()
            else -> builder
        }
    }

    /* SY --> */ open /* SY <-- */ val client /* KMK --> */ by lazy /* KMK <-- */ {
        clientBuilder()
            .addInterceptor(
                // KMK -->
                CloudflareInterceptor(
                    context = context,
                    cookieManager = cookieJar,
                    defaultUserAgentProvider = ::defaultUserAgentProvider,
                    androidUserAgentProvider = ::androidUserAgentProvider,
                    networkPreferences = preferences,
                    solveCoordinator = cloudflareSolveCoordinator,
                    hostCooldown = cloudflareHostCooldown,
                ),
                // KMK <--
            )
            .build()
    }

    // KMK -->
    /**
     * Timeout in unit of seconds.
     */
    private fun clientWithTimeOut(
        connectTimeout: Long = 30,
        readTimeout: Long = 30,
        callTimeout: Long = 120,
    ) = clientBuilder(connectTimeout, readTimeout, callTimeout)
        .addInterceptor(
            CloudflareInterceptor(
                context = context,
                cookieManager = cookieJar,
                defaultUserAgentProvider = ::defaultUserAgentProvider,
                androidUserAgentProvider = ::androidUserAgentProvider,
                networkPreferences = preferences,
                solveCoordinator = cloudflareSolveCoordinator,
                hostCooldown = cloudflareHostCooldown,
            ),
        )
        .build()

    /**
     * Allow to download a big file with retry & resume capability because
     * normally it would get a Timeout exception.
     */
    fun downloadFileWithResume(url: String, outputFile: File, progressListener: ProgressListener) {
        val client = clientWithTimeOut(
            callTimeout = 120,
        )

        var downloadedBytes: Long

        var attempt = 0

        while (attempt < MAX_RETRY) {
            try {
                // Check how much has already been downloaded
                downloadedBytes = outputFile.length()
                // Set up request with Range header to resume from the last byte
                val request = GET(
                    url = url,
                    headers = Headers.Builder()
                        .add("Range", "bytes=$downloadedBytes-")
                        .build(),
                )

                var failed = false
                client.newCachelessCallWithProgress(request, progressListener).execute().use { response ->
                    if (response.isSuccessful || response.code == 206) { // 206 indicates partial content
                        saveResponseToFile(response, outputFile, downloadedBytes)
                        if (response.isSuccessful) {
                            return
                        }
                    } else {
                        attempt++
                        logcat(LogPriority.ERROR) { "Unexpected response code: ${response.code}. Retrying..." }
                        if (response.code == 416) {
                            // 416: Range Not Satisfiable
                            outputFile.delete()
                        }
                        failed = true
                    }
                }
                if (failed) exponentialBackoff(attempt - 1)
            } catch (e: IOException) {
                logcat(LogPriority.ERROR) { "Download interrupted: ${e.message}. Retrying..." }
                // Wait or handle as needed before retrying
                attempt++
                exponentialBackoff(attempt - 1)
            }
        }
        throw IOException("Max retry attempts reached.")
    }

    // Helper function to save data incrementally
    private fun saveResponseToFile(response: Response, outputFile: File, startPosition: Long) {
        val body = response.body

        // Use RandomAccessFile to write from specific position
        RandomAccessFile(outputFile, "rw").use { file ->
            file.seek(startPosition)
            body.byteStream().use { input ->
                val buffer = ByteArray(8 * 1024)
                var bytesRead: Int
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    file.write(buffer, 0, bytesRead)
                }
            }
        }
    }

    // Increment attempt and apply exponential backoff
    private fun exponentialBackoff(attempt: Int) {
        val backoffDelay = calculateExponentialBackoff(attempt)
        Thread.sleep(backoffDelay)
    }

    // Helper function to calculate exponential backoff with jitter
    private fun calculateExponentialBackoff(attempt: Int, baseDelay: Long = 1000L, maxDelay: Long = 32000L): Long {
        // Calculate the exponential delay
        val delay = baseDelay * 2.0.pow(attempt).toLong()
        logcat(LogPriority.ERROR) { "Exponential backoff delay: $delay ms" }
        // Apply jitter by adding a random value to avoid synchronized retries in distributed systems
        return (delay + Random.nextLong(0, 1000)).coerceAtMost(maxDelay)
    }
    // KMK <--

    /**
     * @deprecated Since extension-lib 1.5
     */
    @Deprecated("The regular client handles Cloudflare by default", ReplaceWith("client"))
    @Suppress("UNUSED")
    /* SY --> */
    open /* SY <-- */val cloudflareClient: OkHttpClient
        get() = client

    fun defaultUserAgentProvider() = preferences.defaultUserAgent.get().trim()

    // KMK -->
    /** The default user agent, or the one the app comes with if the user changed it to another browser's. */
    private fun androidUserAgentProvider(): String {
        return defaultUserAgentProvider().takeIf(::isAndroidChrome) ?: preferences.defaultUserAgent.defaultValue()
    }
    // KMK <--

    companion object {
        // KMK -->
        private const val MAX_RETRY = 5

        /**
         * Adds the User-Agent interceptors in the order the shared client needs: [MangaDexUserAgentInterceptor]
         * first, because MangaDex challenges the default browser User-Agent and [UserAgentInterceptor] only fills
         * in a User-Agent that is still missing.
         */
        internal fun OkHttpClient.Builder.addUserAgentInterceptors(
            defaultUserAgentProvider: () -> String,
        ): OkHttpClient.Builder = this
            .addInterceptor(MangaDexUserAgentInterceptor())
            .addInterceptor(UserAgentInterceptor(defaultUserAgentProvider))
        // KMK <--
    }
}
