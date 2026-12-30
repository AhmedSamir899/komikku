package eu.kanade.tachiyomi.data.download.size

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.domain.download.model.SizeEstimateMode

class ChapterSizeEstimatorTest {

    @Test
    fun `pickSampleIndices skips cover page when chapter has 4 or more pages`() {
        assertEquals(listOf(1, 30, 59), ChapterSizeEstimator.pickSampleIndices(60, 3))
        assertEquals(listOf(1, 2, 3), ChapterSizeEstimator.pickSampleIndices(4, 3))
        assertEquals(listOf(0, 1, 2), ChapterSizeEstimator.pickSampleIndices(3, 3))
        assertEquals(listOf(0, 1), ChapterSizeEstimator.pickSampleIndices(2, 3))
        assertEquals(emptyList<Int>(), ChapterSizeEstimator.pickSampleIndices(0, 3))
    }

    @Test
    fun `estimateDataUrlBytes calculates base64 and plain payload sizes`() {
        // "hello" -> "aGVsbG8=" (5 bytes)
        assertEquals(5L, ChapterSizeEstimator.estimateDataUrlBytes("data:image/png;base64,aGVsbG8="))
        assertEquals(4L, ChapterSizeEstimator.estimateDataUrlBytes("data:text/plain,test"))
        assertNull(ChapterSizeEstimator.estimateDataUrlBytes("data:image/png;base64,"))
    }

    @Test
    fun `SizeEstimateMode falls back to SAMPLE_HEAD on unknown value`() {
        assertEquals(SizeEstimateMode.EXACT_HEAD, SizeEstimateMode.fromPrefValue("exact_head"))
        assertEquals(SizeEstimateMode.PAGE_AVG_ONLY, SizeEstimateMode.fromPrefValue("page_avg_only"))
        assertEquals(SizeEstimateMode.SAMPLE_HEAD, SizeEstimateMode.fromPrefValue("invalid"))
    }
}
