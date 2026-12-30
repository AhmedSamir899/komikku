package eu.kanade.tachiyomi.data.download.size

import android.util.LruCache
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import exh.log.xLogE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.model.ChapterSizeEstimate
import tachiyomi.domain.download.model.ChapterSizeEstimate.Accuracy
import tachiyomi.domain.download.model.SizeEstimateMode
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.atomic.AtomicInteger

class ChapterSizeEstimator(
    private val chapterCache: ChapterCache,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val sourcePageSizeTracker: SourcePageSizeTracker,
    private val downloadPreferences: DownloadPreferences,
) {
    private val memoryCache = LruCache<Long, ChapterSizeEstimate>(200)

    fun getCached(chapterId: Long, forceRefresh: Boolean = false): ChapterSizeEstimate? {
        if (forceRefresh) return null
        return memoryCache.get(chapterId)?.takeIf {
            System.currentTimeMillis() - it.computedAtMs < CACHE_TTL_MS
        }
    }

    fun clearMemoryCache() {
        memoryCache.evictAll()
    }

    suspend fun estimate(
        manga: Manga,
        chapter: Chapter,
        source: Source,
        modeOverride: SizeEstimateMode? = null,
        forceRefresh: Boolean = false,
        onProgress: (checked: Int, total: Int) -> Unit = { _, _ -> },
    ): ChapterSizeEstimate = withIOContext {
        val mode = modeOverride ?: SizeEstimateMode.fromPrefValue(
            downloadPreferences.chapterSizeEstimateMode().get(),
        )
        if (!forceRefresh) {
            getCached(chapter.id)?.let { cached ->
                if (mode != SizeEstimateMode.EXACT_HEAD ||
                    cached.accuracy == Accuracy.EXACT_HEADERS ||
                    cached.accuracy == Accuracy.EXACT_DISK
                ) {
                    return@withIOContext cached
                }
            }
        }

        // 1. Check local disk if chapter is already downloaded
        val downloadedBytes = getDownloadedChapterSizeBytes(manga, chapter, source)
        if (downloadedBytes != null && downloadedBytes > 0L) {
            return@withIOContext ChapterSizeEstimate(
                bytes = downloadedBytes,
                pageCount = 0,
                checkedPages = 0,
                accuracy = Accuracy.EXACT_DISK,
            ).also { memoryCache.put(chapter.id, it) }
        }

        if (source !is HttpSource) {
            return@withIOContext ChapterSizeEstimate(null, 0, 0, Accuracy.UNKNOWN)
        }

        // 2. Reuse ChapterCache so checking then downloading skips duplicate getPageList()
        val sChapter = chapter.toProbeSChapter()
        var usedCachedPages = false
        val pages = try {
            val cached = if (!forceRefresh) {
                runCatching { chapterCache.getPageListFromCache(sChapter) }.getOrNull()
            } else {
                null
            }
            if (!cached.isNullOrEmpty()) {
                usedCachedPages = true
                cached
            } else {
                source.getPageList(sChapter).also { fetched ->
                    if (fetched.isNotEmpty()) {
                        runCatching { chapterCache.putPageListToCache(sChapter, fetched) }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            xLogE("ChapterSizeEstimator: getPageList failed for ${chapter.url}", e)
            throw e
        }

        if (pages.isEmpty()) {
            return@withIOContext ChapterSizeEstimate(null, 0, 0, Accuracy.UNKNOWN)
        }

        if (mode == SizeEstimateMode.PAGE_AVG_ONLY) {
            return@withIOContext fallbackToSourceAvg(source.id, pages.size)
                .also { memoryCache.put(chapter.id, it) }
        }

        // 3. Probe selected pages with strictly HTTP HEAD (never GET / Range)
        val indices = when (mode) {
            SizeEstimateMode.SAMPLE_HEAD -> pickSampleIndices(pages.size, maxSamples = 3)
            SizeEstimateMode.EXACT_HEAD -> pages.indices.toList()
            SizeEstimateMode.PAGE_AVG_ONLY -> emptyList()
        }

        var result = probePages(source, pages, indices, onProgress)

        // Retry once if cached signed URLs expired (all probes returned 403/410)
        if (result.expired && usedCachedPages) {
            val freshPages = source.getPageList(sChapter)
            if (freshPages.isNotEmpty()) {
                runCatching { chapterCache.putPageListToCache(sChapter, freshPages) }
                val freshIndices = if (mode == SizeEstimateMode.SAMPLE_HEAD) {
                    pickSampleIndices(freshPages.size, maxSamples = 3)
                } else {
                    freshPages.indices.toList()
                }
                result = probePages(source, freshPages, freshIndices, onProgress)
            }
        }

        // 4. Compute estimate or fall back to learned source average
        val estimate = when {
            result.sizes.isEmpty() -> fallbackToSourceAvg(source.id, pages.size)
            mode == SizeEstimateMode.EXACT_HEAD && result.sizes.size == pages.size -> {
                ChapterSizeEstimate(
                    bytes = result.sizes.sum(),
                    pageCount = pages.size,
                    checkedPages = result.sizes.size,
                    accuracy = Accuracy.EXACT_HEADERS,
                )
            }
            else -> {
                val avgPageBytes = result.sizes.average()
                val totalEstimated = if (mode == SizeEstimateMode.EXACT_HEAD) {
                    result.sizes.sum() + ((pages.size - result.sizes.size) * avgPageBytes).toLong()
                } else {
                    (avgPageBytes * pages.size).toLong()
                }
                ChapterSizeEstimate(
                    bytes = totalEstimated,
                    pageCount = pages.size,
                    checkedPages = result.sizes.size,
                    accuracy = Accuracy.SAMPLED_HEADERS,
                )
            }
        }

        memoryCache.put(chapter.id, estimate)
        estimate
    }

    private data class ProbeResult(val sizes: List<Long>, val expired: Boolean)

    private suspend fun probePages(
        source: HttpSource,
        pages: List<Page>,
        indices: List<Int>,
        onProgress: (checked: Int, total: Int) -> Unit,
    ): ProbeResult = coroutineScope {
        val semaphore = Semaphore(MAX_CONCURRENT_HEAD_REQUESTS)
        val allowLazyResolve = downloadPreferences.resolveLazyImageUrlsForSize().get()
        val done = AtomicInteger(0)
        val expiredCount = AtomicInteger(0)

        onProgress(0, indices.size)

        val results = indices.map { idx ->
            async {
                semaphore.withPermit {
                    val size = try {
                        probeSinglePage(source, pages[idx], allowLazyResolve, expiredCount)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Guards against extension interceptors crashing on empty HEAD responses
                        xLogE("ChapterSizeEstimator: HEAD probe failed page $idx on ${source.name}", e)
                        null
                    }
                    onProgress(done.incrementAndGet(), indices.size)
                    size
                }
            }
        }.awaitAll().filterNotNull()

        ProbeResult(
            sizes = results,
            expired = results.isEmpty() && expiredCount.get() == indices.size && indices.isNotEmpty(),
        )
    }

    private suspend fun probeSinglePage(
        source: HttpSource,
        page: Page,
        allowLazyResolve: Boolean,
        expiredCount: AtomicInteger,
    ): Long? {
        val imageUrl = page.imageUrl?.takeIf { it.isNotBlank() }
            ?: if (allowLazyResolve) source.getImageUrl(page) else return null

        if (imageUrl.startsWith("data:")) {
            return estimateDataUrlBytes(imageUrl)
        }

        val request = Request.Builder()
            .url(imageUrl)
            .headers(source.headers)
            .head()
            .build()

        return source.client.newCall(request).await().use { response ->
            if (response.code == 403 || response.code == 410) {
                expiredCount.incrementAndGet()
                return@use null
            }
            if (!response.isSuccessful) return@use null

            response.header("Content-Length")
                ?.toLongOrNull()
                ?.takeIf { it > MIN_VALID_IMAGE_BYTES }
        }
    }

    private fun fallbackToSourceAvg(sourceId: Long, pageCount: Int): ChapterSizeEstimate {
        val avg = sourcePageSizeTracker.getAvgBytesPerPage(sourceId)
        return if (avg != null) {
            ChapterSizeEstimate(
                bytes = avg * pageCount,
                pageCount = pageCount,
                checkedPages = 0,
                accuracy = Accuracy.SOURCE_AVERAGE,
            )
        } else {
            ChapterSizeEstimate(null, pageCount, 0, Accuracy.UNKNOWN)
        }
    }

    private fun getDownloadedChapterSizeBytes(manga: Manga, chapter: Chapter, source: Source): Long? {
        return runCatching {
            if (!downloadManager.isChapterDownloaded(chapter.name, chapter.scanlator, chapter.url, manga.ogTitle, source.id)) {
                return null
            }
            val file = downloadProvider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, manga.ogTitle, source) ?: return null
            if (file.isFile) {
                file.length()
            } else {
                file.listFiles().orEmpty().sumOf { it.length() }
            }
        }.getOrNull()
    }

    private fun Chapter.toProbeSChapter(): SChapter = SChapter.create().apply {
        url = this@toProbeSChapter.url
        name = this@toProbeSChapter.name
        date_upload = this@toProbeSChapter.dateUpload
        chapter_number = this@toProbeSChapter.chapterNumber.toFloat()
        scanlator = this@toProbeSChapter.scanlator
    }

    companion object {
        private const val MAX_CONCURRENT_HEAD_REQUESTS = 3
        private const val MIN_VALID_IMAGE_BYTES = 1_024L
        private const val CACHE_TTL_MS = 30 * 60 * 1_000L

        /** Picks interior pages, skipping index 0 (cover) when pageCount >= 4. */
        internal fun pickSampleIndices(pageCount: Int, maxSamples: Int = 3): List<Int> {
            if (pageCount <= 0 || maxSamples <= 0) return emptyList()
            if (pageCount <= maxSamples) return (0 until pageCount).toList()
            val start = if (pageCount >= 4) 1 else 0
            val end = pageCount - 1
            if (maxSamples == 1) return listOf((start + end) / 2)
            val step = (end - start).toDouble() / (maxSamples - 1)
            return (0 until maxSamples)
                .map { (start + it * step).toInt() }
                .distinct()
        }

        internal fun estimateDataUrlBytes(dataUrl: String): Long? {
            val commaIdx = dataUrl.indexOf(',')
            if (commaIdx < 0) return null
            val header = dataUrl.substring(0, commaIdx)
            val payload = dataUrl.substring(commaIdx + 1)
            if (payload.isEmpty()) return null
            return if (header.contains(";base64", ignoreCase = true)) {
                val clean = payload.filterNot { it.isWhitespace() }
                val padding = clean.takeLastWhile { it == '=' }.length
                ((clean.length * 3L) / 4L - padding).coerceAtLeast(0L)
            } else {
                payload.toByteArray(Charsets.UTF_8).size.toLong()
            }
        }
    }
}
