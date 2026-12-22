package tachiyomi.domain.source.interactor

import eu.kanade.tachiyomi.source.model.FilterList
import tachiyomi.domain.source.repository.SourcePagingSource
import tachiyomi.domain.source.repository.SourceRepository

class GetRemoteManga(
    private val repository: SourceRepository,
) {

    operator fun invoke(
        sourceId: Long,
        query: String,
        filterList: FilterList,
        // KMK -->
        bypassCache: Boolean = false,
        // KMK <--
    ): SourcePagingSource {
        return when (query) {
            // KMK -->
            QUERY_POPULAR -> repository.getPopular(sourceId, bypassCache = bypassCache)
            QUERY_LATEST -> repository.getLatest(sourceId, bypassCache = bypassCache)
            else -> repository.search(sourceId, query, filterList, bypassCache = bypassCache)
            // KMK <--
        }
    }

    companion object {
        const val QUERY_POPULAR = "eu.kanade.domain.source.interactor.POPULAR"
        const val QUERY_LATEST = "eu.kanade.domain.source.interactor.LATEST"
    }
}
