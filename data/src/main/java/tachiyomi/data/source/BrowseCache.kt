package tachiyomi.data.source

import android.text.format.Formatter
import android.content.Context
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.MetadataMangasPage
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

enum class BrowseKind {
    POPULAR,
    LATEST,
    SEARCH,
    FEED,
}

data class BrowseCacheKey(
    val sourceId: Long,
    val kind: BrowseKind,
    val normalizedQuery: String = "",
    val filtersHash: String = "",
    val page: Int = 1,
) {
    val storageKey: String
        get() = sha256("$sourceId|${kind.name}|$normalizedQuery|$filtersHash|$page")

    companion object {
        fun of(
            sourceId: Long,
            kind: BrowseKind,
            query: String = "",
            filters: FilterList = FilterList(),
            page: Int = 1,
        ): BrowseCacheKey = BrowseCacheKey(
            sourceId = sourceId,
            kind = kind,
            normalizedQuery = query.trim().lowercase(Locale.ROOT),
            filtersHash = hashFilters(filters),
            page = page,
        )

        fun hashFilters(filters: FilterList): String {
            if (filters.isEmpty()) return ""
            val sb = StringBuilder()
            fun appendFilter(filter: Filter<*>) {
                when (filter) {
                    is Filter.Header, is Filter.Separator -> Unit
                    is Filter.Select<*> -> sb.append("sel:").append(filter.name).append('=').append(filter.state).append(';')
                    is Filter.Text -> sb.append("txt:").append(filter.name).append('=').append(filter.state).append(';')
                    is Filter.CheckBox -> sb.append("chk:").append(filter.name).append('=').append(filter.state).append(';')
                    is Filter.TriState -> sb.append("tri:").append(filter.name).append('=').append(filter.state).append(';')
                    is Filter.Sort -> {
                        val sel = filter.state
                        sb.append("srt:").append(filter.name).append('=')
                            .append(sel?.index).append(':').append(sel?.ascending).append(';')
                    }
                    is Filter.Group<*> -> {
                        sb.append("grp:").append(filter.name).append('[')
                        filter.state.forEach { child ->
                            if (child is Filter<*>) {
                                appendFilter(child)
                            } else {
                                sb.append(child).append(',')
                            }
                        }
                        sb.append("];")
                    }
                    is Filter.AutoComplete -> {
                        sb.append("ac:").append(filter.name).append('=')
                            .append(filter.state.joinToString(",")).append(';')
                    }
                }
            }
            filters.forEach(::appendFilter)
            return if (sb.isEmpty()) "" else sha256(sb.toString())
        }

        private fun sha256(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (b in digest) {
                    append(HEX_CHARS[(b.toInt() ushr 4) and 0x0F])
                    append(HEX_CHARS[b.toInt() and 0x0F])
                }
            }
        }

        private const val HEX_CHARS = "0123456789abcdef"
    }
}

@Serializable
internal data class CachedSManga(
    val url: String,
    val title: String,
    val thumbnailUrl: String? = null,
    val artist: String? = null,
    val author: String? = null,
    val status: Int = 0,
    val description: String? = null,
    val genre: String? = null,
    val updateStrategy: String = UpdateStrategy.ALWAYS_UPDATE.name,
    val initialized: Boolean = false,
) {
    fun toSManga(): SManga = SManga.create().also {
        it.url = url
        it.title = title
        it.thumbnail_url = thumbnailUrl
        it.artist = artist
        it.author = author
        it.status = status
        it.description = description
        it.genre = genre
        it.update_strategy = runCatching { UpdateStrategy.valueOf(updateStrategy) }
            .getOrDefault(UpdateStrategy.ALWAYS_UPDATE)
        it.initialized = initialized
        it.memo = JsonObject(emptyMap())
    }

    companion object {
        fun from(manga: SManga): CachedSManga = CachedSManga(
            url = manga.url,
            title = manga.originalTitle,
            thumbnailUrl = manga.originalThumbnailUrl,
            artist = manga.originalArtist,
            author = manga.originalAuthor,
            status = manga.originalStatus,
            description = manga.originalDescription,
            genre = manga.originalGenre,
            updateStrategy = manga.update_strategy.name,
            initialized = manga.initialized,
        )
    }
}

@Serializable
internal data class CachedMangasPage(
    val sourceId: Long,
    val cachedAtEpochMs: Long,
    val hasNextPage: Boolean,
    val mangas: List<CachedSManga>,
) {
    fun toMangasPage(): MangasPage = MangasPage(
        mangas = mangas.map { it.toSManga() },
        hasNextPage = hasNextPage,
    )
}

/**
 * Expiring in-memory LRU + optional atomic JSON disk cache for Browse, Popular, Latest,
 * Search, Global Search, Feed, and SourceFeed responses.
 *
 * Modeled after Kotatsu-Redo's atomic `.tmp` -> `renameTo` `DiscoverCache`.
 */
class BrowseCache(
    private val cacheDir: File,
    private val context: Context? = null,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    },
    private val enabledProvider: () -> Boolean = { true },
    private val diskEnabledProvider: () -> Boolean = { true },
    private val ttlMsProvider: () -> Long = { DEFAULT_TTL_MS },
    private val maxMemoryEntriesProvider: () -> Int = { DEFAULT_MAX_MEMORY_ENTRIES },
    private val maxDiskEntriesProvider: () -> Int = { DEFAULT_MAX_DISK_ENTRIES },
    private val maxDiskBytesProvider: () -> Long = { DEFAULT_MAX_DISK_BYTES },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val diskLock = Any()
    private val memory = object : LinkedHashMap<String, CachedMangasPage>(32, 0.75f, true) {}

    val sizeBytes: Long
        get() = cacheDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(JSON_SUFFIX) }
            ?.sumOf { it.length() }
            ?: 0L

    val readableSize: String
        get() {
            val bytes = sizeBytes
            val ctx = context
            return if (ctx != null) {
                Formatter.formatFileSize(ctx, bytes)
            } else {
                "$bytes B"
            }
        }

    fun entryCounts(): Pair<Int, Int> {
        val memCount = synchronized(lock) { memory.size }
        val diskCount = cacheDir.listFiles()?.count { it.isFile && it.name.endsWith(JSON_SUFFIX) } ?: 0
        return memCount to diskCount
    }

    suspend fun getOrFetch(
        key: BrowseCacheKey,
        bypassCache: Boolean = false,
        fetcher: suspend () -> MangasPage,
    ): MangasPage {
        if (!bypassCache) {
            get(key)?.let { return it }
        }
        val fetched = fetcher()
        put(key, fetched)
        return fetched
    }

    fun get(key: BrowseCacheKey): MangasPage? {
        if (!enabledProvider()) return null
        val ttlMs = ttlMsProvider()
        if (ttlMs == 0L) return null
        val neverExpires = ttlMs < 0L
        val storageKey = key.storageKey
        val now = nowMillis()

        synchronized(lock) {
            val inMem = memory[storageKey]
            if (inMem != null) {
                if (neverExpires || now - inMem.cachedAtEpochMs < ttlMs) {
                    return inMem.toMangasPage()
                }
                memory.remove(storageKey)
            }
        }

        if (!diskEnabledProvider()) return null
        val file = File(cacheDir, "$storageKey$JSON_SUFFIX")
        if (!file.isFile) return null
        val entry = try {
            json.decodeFromString<CachedMangasPage>(file.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            file.delete()
            return null
        }

        if (entry.sourceId != key.sourceId || (!neverExpires && now - entry.cachedAtEpochMs >= ttlMs)) {
            file.delete()
            return null
        }

        putInMemory(storageKey, entry)
        return entry.toMangasPage()
    }

    fun put(key: BrowseCacheKey, page: MangasPage) {
        if (!enabledProvider()) return
        // Avoid dropping RaisedSearchMetadata for EH/ExHentai pages
        if (page is MetadataMangasPage) return
        val storageKey = key.storageKey
        val entry = CachedMangasPage(
            sourceId = key.sourceId,
            cachedAtEpochMs = nowMillis(),
            hasNextPage = page.hasNextPage,
            mangas = page.mangas.map(CachedSManga::from),
        )
        putInMemory(storageKey, entry)

        if (!diskEnabledProvider()) return
        synchronized(diskLock) {
            val tmp = File(cacheDir, "$storageKey.${System.nanoTime()}$TMP_SUFFIX")
            try {
                if (!cacheDir.exists()) {
                    cacheDir.mkdirs()
                }
                val target = File(cacheDir, "$storageKey$JSON_SUFFIX")
                tmp.writeText(json.encodeToString(CachedMangasPage.serializer(), entry), Charsets.UTF_8)
                // POSIX renameTo replaces atomically; never delete target first
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                pruneDiskIfNeeded()
            } catch (_: Throwable) {
                tmp.delete()
            }
        }
    }

    fun evictSource(sourceId: Long) {
        synchronized(lock) {
            val iterator = memory.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.sourceId == sourceId) {
                    iterator.remove()
                }
            }
        }
        cacheDir.listFiles()?.forEach { file ->
            if (!file.isFile || !file.name.endsWith(JSON_SUFFIX)) return@forEach
            try {
                val entry = json.decodeFromString<CachedMangasPage>(file.readText(Charsets.UTF_8))
                if (entry.sourceId == sourceId) {
                    file.delete()
                }
            } catch (_: Throwable) {
                file.delete()
            }
        }
    }

    fun clear(): Int {
        val memCount = synchronized(lock) {
            val count = memory.size
            memory.clear()
            count
        }
        var diskDeleted = 0
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(JSON_SUFFIX) || file.name.endsWith(TMP_SUFFIX))) {
                if (file.delete()) diskDeleted++
            }
        }
        return if (diskDeleted > 0) diskDeleted else memCount
    }

    private fun putInMemory(storageKey: String, entry: CachedMangasPage) {
        val rawMax = maxMemoryEntriesProvider()
        val maxEntries = if (rawMax <= 0) MAX_SAFE_MEMORY_ENTRIES else rawMax.coerceAtMost(MAX_SAFE_MEMORY_ENTRIES)
        synchronized(lock) {
            memory[storageKey] = entry
            val iterator = memory.entries.iterator()
            while (memory.size > maxEntries && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun pruneDiskIfNeeded() {
        val maxDiskEntries = maxDiskEntriesProvider()
        val maxDiskBytes = maxDiskBytesProvider()
        val checkEntries = maxDiskEntries > 0
        val checkBytes = maxDiskBytes > 0L
        if (!checkEntries && !checkBytes) return

        val files = cacheDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(JSON_SUFFIX) }
            ?: return
        if (files.isEmpty()) return

        var totalBytes = if (checkBytes) files.sumOf { it.length() } else 0L
        val exceedsEntries = checkEntries && files.size > maxDiskEntries
        val exceedsBytes = checkBytes && totalBytes > maxDiskBytes
        if (!exceedsEntries && !exceedsBytes) return

        val targetCount = if (checkEntries) (maxDiskEntries * PRUNE_TARGET_RATIO).toInt().coerceAtLeast(1) else Int.MAX_VALUE
        val targetBytes = if (checkBytes) (maxDiskBytes * PRUNE_TARGET_RATIO).toLong().coerceAtLeast(1L) else Long.MAX_VALUE

        val sorted = files.sortedWith(
            compareBy<File> { it.lastModified() }.thenBy { it.name },
        )
        var remainingCount = sorted.size
        for (file in sorted) {
            val needMoreEntries = checkEntries && remainingCount > targetCount
            val needMoreBytes = checkBytes && totalBytes > targetBytes
            if (!needMoreEntries && !needMoreBytes) break
            val fileLen = file.length()
            if (file.delete()) {
                remainingCount--
                totalBytes -= fileLen
            }
        }
    }

    companion object {
        const val DIR_NAME = "browse_cache"
        const val DEFAULT_TTL_MS = 24L * 60L * 60L * 1000L
        const val DEFAULT_MAX_MEMORY_ENTRIES = 1000
        const val DEFAULT_MAX_DISK_ENTRIES = 5000
        const val DEFAULT_MAX_DISK_BYTES = 0L
        const val MAX_SAFE_MEMORY_ENTRIES = 50_000
        private const val PRUNE_TARGET_RATIO = 0.75
        private const val JSON_SUFFIX = ".json"
        private const val TMP_SUFFIX = ".tmp"
    }
}
