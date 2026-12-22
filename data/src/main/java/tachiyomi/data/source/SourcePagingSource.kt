package tachiyomi.data.source

import androidx.paging.PagingState
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.MetadataMangasPage
import exh.log.xLogE
import exh.metadata.metadata.RaisedSearchMetadata
import mihon.domain.manga.model.toDomainManga
import tachiyomi.core.common.util.QuerySanitizer.sanitize
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.repository.SourcePagingSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class SourceSearchPagingSource(
    source: Source,
    private val query: String,
    private val filters: FilterList,
    // KMK -->
    private val browseCache: BrowseCache? = runCatching { Injekt.get<BrowseCache>() }.getOrNull(),
    private val bypassCache: Boolean = false,
    // KMK <--
) : BaseSourcePagingSource(source) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        // KMK -->
        val sanitized = query.sanitize()
        val cache = browseCache ?: return source.getSearchManga(currentPage, sanitized, filters)
        val key = BrowseCacheKey.of(source.id, BrowseKind.SEARCH, sanitized, filters, currentPage)
        return cache.getOrFetch(key, bypassCache = bypassCache) {
            source.getSearchManga(currentPage, sanitized, filters)
        }
        // KMK <--
    }
}

class SourcePopularPagingSource(
    source: Source,
    // KMK -->
    private val browseCache: BrowseCache? = runCatching { Injekt.get<BrowseCache>() }.getOrNull(),
    private val bypassCache: Boolean = false,
    // KMK <--
) : BaseSourcePagingSource(source) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        // KMK -->
        val cache = browseCache ?: return source.getPopularManga(currentPage)
        val key = BrowseCacheKey.of(source.id, BrowseKind.POPULAR, page = currentPage)
        return cache.getOrFetch(key, bypassCache = bypassCache) {
            source.getPopularManga(currentPage)
        }
        // KMK <--
    }
}

class SourceLatestPagingSource(
    source: Source,
    // KMK -->
    private val browseCache: BrowseCache? = runCatching { Injekt.get<BrowseCache>() }.getOrNull(),
    private val bypassCache: Boolean = false,
    // KMK <--
) : BaseSourcePagingSource(source) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        // KMK -->
        val cache = browseCache ?: return source.getLatestUpdates(currentPage)
        val key = BrowseCacheKey.of(source.id, BrowseKind.LATEST, page = currentPage)
        return cache.getOrFetch(key, bypassCache = bypassCache) {
            source.getLatestUpdates(currentPage)
        }
        // KMK <--
    }
}

abstract class BaseSourcePagingSource(
    protected val source: Source,
    protected val networkToLocalManga: NetworkToLocalManga = Injekt.get(),
) : SourcePagingSource() {

    protected val seenManga = hashSetOf<String>()

    abstract suspend fun requestNextPage(currentPage: Int): MangasPage

    override suspend fun load(
        params: LoadParams<Long>,
    ): LoadResult<Long, /*SY --> */ Pair<Manga, RaisedSearchMetadata?>/*SY <-- */> {
        val page = params.key ?: 1

        return try {
            val mangasPage = withIOContext {
                requestNextPage(page.toInt())
                    .takeIf { it.mangas.isNotEmpty() }
                    ?: throw NoResultsException()
            }

            // SY -->
            getPageLoadResult(params, mangasPage)
            // SY <--
            // KMK -->
            // Throwable, not Exception: an Error from an extension (TODO(), a class missing from the app) would crash
            // the app instead of showing as the page's error
        } catch (e: Throwable) {
            // KMK <--
            xLogE("${this::class.simpleName}: Failed to load paging source", e)
            LoadResult.Error(e)
        }
    }

    // SY -->
    open suspend fun getPageLoadResult(
        params: LoadParams<Long>,
        mangasPage: MangasPage,
    ): LoadResult.Page<Long, /*SY --> */ Pair<Manga, RaisedSearchMetadata?>/*SY <-- */> {
        val page = params.key ?: 1

        // SY -->
        val metadata = if (mangasPage is MetadataMangasPage) {
            mangasPage.mangasMetadata
        } else {
            emptyList()
        }
        // SY <--

        val manga = mangasPage.mangas
            // SY -->
            .mapIndexed { index, sManga -> sManga.toDomainManga(source.id) to metadata.getOrNull(index) }
            .filter { seenManga.add(it.first.url) }
            // KMK -->
            .let { pairs -> networkToLocalManga(pairs.map { it.first }).zip(pairs.map { it.second }) }
        // KMK <--
        // SY <--

        return LoadResult.Page(
            data = manga,
            prevKey = null,
            nextKey = if (mangasPage.hasNextPage) page + 1 else null,
        )
    }
    // SY <--

    override fun getRefreshKey(
        state: PagingState<Long, /*SY --> */ Pair<Manga, RaisedSearchMetadata?>/*SY <-- */>,
    ): Long? {
        return state.anchorPosition?.let { anchorPosition ->
            val anchorPage = state.closestPageToPosition(anchorPosition)
            anchorPage?.prevKey ?: anchorPage?.nextKey
        }
    }
}

class NoResultsException : Exception()
