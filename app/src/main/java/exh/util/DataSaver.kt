package exh.util

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.source.service.SourcePreferences.DataSaver.BANDWIDTH_HERO
import eu.kanade.domain.source.service.SourcePreferences.DataSaver.NONE
import eu.kanade.domain.source.service.SourcePreferences.DataSaver.WSRV_NL
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
// KMK -->
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
// KMK <--
import okhttp3.Response
import tachiyomi.core.common.preference.Preference

interface DataSaver {

    fun compress(imageUrl: String): String

    // KMK -->
    fun compressCover(imageUrl: String, maxWidth: Int, maxHeight: Int): String = compress(imageUrl)
    // KMK <--

    companion object {
        val NoOp = object : DataSaver {
            override fun compress(imageUrl: String): String {
                return imageUrl
            }
        }

        suspend fun HttpSource.getImage(page: Page, dataSaver: DataSaver): Response {
            val imageUrl = page.imageUrl ?: return getImage(page)
            // KMK -->
            if (DataSaverFallbackRegistry.isBlocked(imageUrl)) {
                return getImage(page)
            }
            val compressedUrl = dataSaver.compress(imageUrl)
            if (compressedUrl == imageUrl) {
                return getImage(page)
            }
            page.imageUrl = compressedUrl
            // KMK <--
            return try {
                // KMK -->
                val response = getImage(page)
                if (DataSaverFallbackRegistry.isProxyRejection(response.code, response.header("Content-Type"))) {
                    response.close()
                    DataSaverFallbackRegistry.block(imageUrl)
                    page.imageUrl = imageUrl
                    getImage(page)
                } else {
                    response
                }
                // KMK <--
            } finally {
                page.imageUrl = imageUrl
            }
        }
    }
}

fun DataSaver(source: Source, preferences: SourcePreferences): DataSaver {
    val dataSaver = preferences.dataSaver.get()
    if (dataSaver != NONE && source.id.toString() in preferences.dataSaverExcludedSources.get()) {
        return DataSaver.NoOp
    }
    return when (dataSaver) {
        NONE -> DataSaver.NoOp
        BANDWIDTH_HERO -> BandwidthHeroDataSaver(preferences)
        WSRV_NL -> WsrvNlDataSaver(preferences)
    }
}

internal class BandwidthHeroDataSaver(preferences: SourcePreferences) : DataSaver {
    private val dataSavedServer = preferences.dataSaverServer.get().trimEnd('/')

    private val ignoreJpg = preferences.dataSaverIgnoreJpeg.get()
    private val ignoreGif = preferences.dataSaverIgnoreGif.get()

    private val format = preferences.dataSaverImageFormatJpeg.toIntRepresentation()
    private val quality = preferences.dataSaverImageQuality.get()
    private val colorBW = preferences.dataSaverColorBW.toIntRepresentation()

    override fun compress(imageUrl: String): String {
        return if (dataSavedServer.isNotBlank() && !imageUrl.contains(dataSavedServer)) {
            when {
                imageUrl.contains(".jpeg", true) || imageUrl.contains(".jpg", true) -> if (ignoreJpg) imageUrl else getUrl(imageUrl)
                imageUrl.contains(".gif", true) -> if (ignoreGif) imageUrl else getUrl(imageUrl)
                else -> getUrl(imageUrl)
            }
        } else {
            imageUrl
        }
    }

    private fun getUrl(imageUrl: String): String {
        // KMK -->
        // Properly URL-encode the target imageUrl using HttpUrl.Builder (#1549)
        val base = dataSavedServer.toHttpUrlOrNull() ?: return imageUrl
        return base.newBuilder()
            .addQueryParameter("jpg", format)
            .addQueryParameter("l", quality.toString())
            .addQueryParameter("bw", colorBW)
            .addQueryParameter("url", imageUrl)
            .build()
            .toString()
        // KMK <--
    }

    private fun Preference<Boolean>.toIntRepresentation() = if (get()) "1" else "0"
}

internal class WsrvNlDataSaver(preferences: SourcePreferences) : DataSaver {
    private val ignoreJpg = preferences.dataSaverIgnoreJpeg.get()
    private val ignoreGif = preferences.dataSaverIgnoreGif.get()

    private val formatJpeg = preferences.dataSaverImageFormatJpeg.get()
    // KMK -->
    private val outputFormat = preferences.dataSaverOutputFormat.get()
    // KMK <--
    private val quality = preferences.dataSaverImageQuality.get()

    override fun compress(imageUrl: String): String {
        return when {
            imageUrl.contains(".jpeg", true) || imageUrl.contains(".jpg", true) -> if (ignoreJpg) imageUrl else getUrl(imageUrl)
            imageUrl.contains(".gif", true) -> if (ignoreGif) imageUrl else getUrl(imageUrl)
            else -> getUrl(imageUrl)
        }
    }

    // KMK -->
    override fun compressCover(imageUrl: String, maxWidth: Int, maxHeight: Int): String {
        val outputParam = resolveOutputFormat()
        return WSRV_BASE_URL.toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("url", imageUrl)
            .addQueryParameter("w", maxWidth.coerceAtLeast(1).toString())
            .addQueryParameter("h", maxHeight.coerceAtLeast(1).toString())
            .addQueryParameter("fit", "cover")
            .addQueryParameter("q", quality.toString())
            .addQueryParameter("output", outputParam)
            .build()
            .toString()
    }

    private fun resolveOutputFormat(): String {
        return when (outputFormat.lowercase()) {
            "jpeg", "jpg" -> "jpg"
            "avif" -> "avif"
            "webp" -> "webp"
            else -> if (formatJpeg) "jpg" else "webp"
        }
    }
    // KMK <--

    private fun getUrl(imageUrl: String): String {
        // KMK -->
        // Properly URL-encode the target imageUrl using HttpUrl.Builder (#1549)
        val builder = WSRV_BASE_URL.toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("url", imageUrl)
        val isAnimatedCandidate = imageUrl.contains(".webp", true) || imageUrl.contains(".gif", true)
        val resolvedFormat = resolveOutputFormat()
        if (isAnimatedCandidate) {
            if (resolvedFormat == "jpg") {
                builder.addQueryParameter("output", "jpg")
            } else if (resolvedFormat == "avif") {
                builder.addQueryParameter("output", "avif")
            }
            builder.addQueryParameter("q", quality.toString())
            if (resolvedFormat != "jpg" && resolvedFormat != "avif") {
                builder.addQueryParameter("n", "-1")
            }
        } else {
            builder.addQueryParameter("output", resolvedFormat)
            builder.addQueryParameter("q", quality.toString())
        }
        return builder.build().toString()
        // KMK <--
    }

    companion object {
        private const val WSRV_BASE_URL = "https://wsrv.nl/"
    }
}
