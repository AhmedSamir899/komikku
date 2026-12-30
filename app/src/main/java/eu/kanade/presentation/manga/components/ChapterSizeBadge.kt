package eu.kanade.presentation.manga.components

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.model.ChapterSizeEstimate
import tachiyomi.domain.download.model.ChapterSizeEstimate.Accuracy
import tachiyomi.domain.download.model.ChapterSizeState
import tachiyomi.domain.download.model.SizeEstimateMode
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.i18n.stringResource

@Immutable
data class ChapterSizeController(
    val states: Map<Long, ChapterSizeState>,
    val onCheckSize: (chapter: Chapter, modeOverride: SizeEstimateMode?, forceRefresh: Boolean) -> Unit,
    val onCancelCheck: (chapterId: Long) -> Unit,
)

/** Bridged from ui/manga/MangaScreen.kt so zero intermediate Compose signatures need edits. */
val LocalChapterSizeController = compositionLocalOf<ChapterSizeController?> { null }

/** Provided around each MangaChapterListItem call site inside presentation/manga/MangaScreen.kt. */
val LocalCurrentChapter = compositionLocalOf<Chapter?> { null }

fun formatChapterSizeEstimate(context: Context, estimate: ChapterSizeEstimate): String {
    val sizeText = estimate.bytes?.let { Formatter.formatShortFileSize(context, it) }
    return when (estimate.accuracy) {
        Accuracy.EXACT_DISK,
        Accuracy.EXACT_HEADERS,
        -> sizeText ?: "${estimate.pageCount}p"

        Accuracy.SAMPLED_HEADERS -> {
            if (sizeText != null) {
                "~$sizeText (${estimate.checkedPages}/${estimate.pageCount}p)"
            } else {
                "${estimate.pageCount}p"
            }
        }

        Accuracy.SOURCE_AVERAGE -> {
            if (sizeText != null) {
                "~$sizeText (${estimate.pageCount}p avg)"
            } else {
                "${estimate.pageCount}p"
            }
        }

        Accuracy.UNKNOWN -> {
            if (estimate.pageCount > 0) "${estimate.pageCount}p (?)" else "?"
        }
    }
}

@Composable
fun ChapterSizeInlineControl(
    modifier: Modifier = Modifier,
) {
    val controller = LocalChapterSizeController.current ?: return
    val chapter = LocalCurrentChapter.current ?: return
    val context = LocalContext.current
    val state = controller.states[chapter.id] ?: ChapterSizeState.Idle

    Text(
        text = " · ",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.alpha(0.6f),
    )

    when (state) {
        ChapterSizeState.Idle -> {
            Text(
                text = stringResource(KMR.strings.action_check_chapter_size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier
                    .alpha(0.75f)
                    .clickable { controller.onCheckSize(chapter, null, false) },
            )
        }

        is ChapterSizeState.Loading -> {
            Row(
                modifier = modifier.clickable { controller.onCancelCheck(chapter.id) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(11.dp),
                    strokeWidth = 1.5.dp,
                )
                val label = if (state.total > 0) "${state.checked}/${state.total}" else "..."
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        is ChapterSizeState.Ready -> {
            val isRough = state.estimate.accuracy == Accuracy.SAMPLED_HEADERS ||
                state.estimate.accuracy == Accuracy.SOURCE_AVERAGE ||
                state.estimate.accuracy == Accuracy.UNKNOWN
            Text(
                text = formatChapterSizeEstimate(context, state.estimate),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = modifier.clickable {
                    // Tapping a rough estimate upgrades to an exact HEAD check; tapping exact refreshes.
                    val nextMode = if (isRough) SizeEstimateMode.EXACT_HEAD else null
                    controller.onCheckSize(chapter, nextMode, true)
                },
            )
        }

        is ChapterSizeState.Error -> {
            Text(
                text = stringResource(KMR.strings.chapter_size_check_failed),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = modifier.clickable { controller.onCheckSize(chapter, null, true) },
            )
        }
    }
}

@Composable
fun SingleChapterDownloadSizeDialog(
    state: ChapterSizeState,
    onDownload: () -> Unit,
    onCheckExact: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val canCheckExact = state is ChapterSizeState.Ready &&
        state.estimate.accuracy != Accuracy.EXACT_HEADERS &&
        state.estimate.accuracy != Accuracy.EXACT_DISK

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(KMR.strings.chapter_size_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state) {
                    ChapterSizeState.Idle,
                    is ChapterSizeState.Loading,
                    -> {
                        val progress = (state as? ChapterSizeState.Loading)?.let {
                            if (it.total > 0) " (${it.checked}/${it.total})" else ""
                        }.orEmpty()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                            Text(text = stringResource(KMR.strings.chapter_size_checking) + progress)
                        }
                    }

                    is ChapterSizeState.Ready -> {
                        Text(
                            text = formatChapterSizeEstimate(context, state.estimate),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (state.estimate.accuracy == Accuracy.SAMPLED_HEADERS ||
                            state.estimate.accuracy == Accuracy.SOURCE_AVERAGE
                        ) {
                            Text(
                                text = stringResource(KMR.strings.chapter_size_estimate_disclaimer),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    is ChapterSizeState.Error -> {
                        Text(
                            text = stringResource(KMR.strings.chapter_size_check_failed),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDownload) {
                Text(text = stringResource(KMR.strings.chapter_size_download_anyway))
            }
        },
        dismissButton = {
            Row {
                if (canCheckExact) {
                    TextButton(onClick = onCheckExact) {
                        Text(text = stringResource(KMR.strings.action_check_exact_chapter_size))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(text = stringResource(KMR.strings.chapter_size_cancel))
                }
            }
        },
    )
}
