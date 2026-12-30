package eu.kanade.domain.download.interactor

import eu.kanade.tachiyomi.data.download.size.ChapterSizeEstimator
import eu.kanade.tachiyomi.source.Source
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.model.ChapterSizeEstimate
import tachiyomi.domain.download.model.SizeEstimateMode
import tachiyomi.domain.manga.model.Manga

class EstimateChapterSize(
    private val estimator: ChapterSizeEstimator,
) {
    suspend fun await(
        manga: Manga,
        chapter: Chapter,
        source: Source,
        modeOverride: SizeEstimateMode? = null,
        forceRefresh: Boolean = false,
        onProgress: (checked: Int, total: Int) -> Unit = { _, _ -> },
    ): ChapterSizeEstimate {
        return estimator.estimate(
            manga = manga,
            chapter = chapter,
            source = source,
            modeOverride = modeOverride,
            forceRefresh = forceRefresh,
            onProgress = onProgress,
        )
    }

    fun getCached(chapterId: Long, forceRefresh: Boolean = false): ChapterSizeEstimate? {
        return estimator.getCached(chapterId, forceRefresh)
    }
}
