package eu.kanade.tachiyomi.data.coil.avif

import coil3.decode.DecodeUtils
import coil3.request.Options
import coil3.request.maxBitmapSize
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.Size
import kotlin.math.roundToInt

/**
 * Computes destination dimensions preserving the source aspect ratio,
 * preventing tall manga pages from being squashed into thumbnail cards.
 */
internal fun Options.aspectPreservingDstSize(srcWidth: Int, srcHeight: Int): Pair<Int, Int> =
    aspectPreservingDstSize(srcWidth, srcHeight, size, scale, precision, maxBitmapSize)

internal fun aspectPreservingDstSize(
    srcWidth: Int,
    srcHeight: Int,
    size: Size,
    scale: Scale,
    precision: Precision,
    maxSize: Size,
): Pair<Int, Int> {
    val (targetWidth, targetHeight) = DecodeUtils.computeDstSize(srcWidth, srcHeight, size, scale, maxSize)
    var multiplier = DecodeUtils.computeSizeMultiplier(srcWidth, srcHeight, targetWidth, targetHeight, scale)
    if (precision == Precision.INEXACT) {
        multiplier = multiplier.coerceAtMost(1.0)
    }
    return (srcWidth * multiplier).roundToInt().coerceAtLeast(1) to
        (srcHeight * multiplier).roundToInt().coerceAtLeast(1)
}
