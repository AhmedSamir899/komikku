package tachiyomi.domain.download.model

enum class SizeEstimateMode(val prefValue: String) {
    SAMPLE_HEAD("sample_head"),
    EXACT_HEAD("exact_head"),
    PAGE_AVG_ONLY("page_avg_only"),
    ;

    companion object {
        fun fromPrefValue(value: String): SizeEstimateMode {
            return entries.firstOrNull { it.prefValue == value } ?: SAMPLE_HEAD
        }
    }
}

sealed interface ChapterSizeState {
    data object Idle : ChapterSizeState
    data class Loading(val checked: Int = 0, val total: Int = 0) : ChapterSizeState
    data class Ready(val estimate: ChapterSizeEstimate) : ChapterSizeState
    data class Error(val message: String?) : ChapterSizeState
}

data class ChapterSizeEstimate(
    val bytes: Long?,
    val pageCount: Int,
    val checkedPages: Int,
    val accuracy: Accuracy,
    val computedAtMs: Long = System.currentTimeMillis(),
) {
    enum class Accuracy {
        EXACT_DISK,
        EXACT_HEADERS,
        SAMPLED_HEADERS,
        SOURCE_AVERAGE,
        UNKNOWN,
    }
}
