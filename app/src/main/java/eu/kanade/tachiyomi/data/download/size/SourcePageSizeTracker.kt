package eu.kanade.tachiyomi.data.download.size

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import tachiyomi.domain.download.service.DownloadPreferences

@Serializable
data class SourcePageStat(
    val totalBytes: Double,
    val totalPages: Double,
) {
    val avgBytesPerPage: Long
        get() = if (totalPages > 0.0) (totalBytes / totalPages).toLong() else 0L
}

class SourcePageSizeTracker(
    private val downloadPreferences: DownloadPreferences,
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(Long.serializer(), SourcePageStat.serializer())
    private var cache: MutableMap<Long, SourcePageStat>? = null

    fun record(sourceId: Long, chapterBytes: Long, pageCount: Int) {
        if (chapterBytes <= 0L || pageCount <= 0) return
        synchronized(lock) {
            val map = loadLocked()
            val prev = map[sourceId]
            val updated = if (prev == null) {
                SourcePageStat(chapterBytes.toDouble(), pageCount.toDouble())
            } else {
                val combinedPages = prev.totalPages + pageCount
                val decay = if (combinedPages > MAX_WEIGHT_PAGES) {
                    MAX_WEIGHT_PAGES / combinedPages
                } else {
                    1.0
                }
                SourcePageStat(
                    totalBytes = (prev.totalBytes + chapterBytes) * decay,
                    totalPages = combinedPages * decay,
                )
            }
            map[sourceId] = updated
            downloadPreferences.sourcePageSizeStats().set(json.encodeToString(serializer, map))
        }
    }

    fun getAvgBytesPerPage(sourceId: Long): Long? = synchronized(lock) {
        loadLocked()[sourceId]?.avgBytesPerPage?.takeIf { it > 0L }
    }

    fun clear() = synchronized(lock) {
        cache = mutableMapOf()
        downloadPreferences.sourcePageSizeStats().delete()
    }

    private fun loadLocked(): MutableMap<Long, SourcePageStat> {
        cache?.let { return it }
        val raw = downloadPreferences.sourcePageSizeStats().get()
        val parsed = runCatching {
            if (raw.isBlank()) {
                mutableMapOf()
            } else {
                json.decodeFromString(serializer, raw).toMutableMap()
            }
        }.getOrDefault(mutableMapOf())
        cache = parsed
        return parsed
    }

    companion object {
        private const val MAX_WEIGHT_PAGES = 500.0
    }
}
