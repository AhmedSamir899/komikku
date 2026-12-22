package eu.kanade.tachiyomi.data.coil.avif

import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Computes safe decode dimensions for an animated AVIF within [memoryBudgetBytes].
 *
 * Returns `null` if the animation cannot fit even after downsampling (or when
 * [allowDownsampling] is `false` and the unscaled frame set exceeds the budget).
 */
internal fun resolveAvifAnimatedDecodeSize(
    width: Int,
    height: Int,
    frameCount: Int,
    bytesPerPixel: Int,
    memoryBudgetBytes: Long,
    allowDownsampling: Boolean = true,
): Pair<Int, Int>? {
    if (width <= 0 || height <= 0 || frameCount <= 0 || bytesPerPixel <= 0 || memoryBudgetBytes <= 0L) {
        return null
    }
    val pixels = width.toLong() * height.toLong()
    if (pixels <= 0L) return null

    // Overflow-safe check for bytesPerPixel * pixels * frameCount
    val maxBytesPerFrame = memoryBudgetBytes / frameCount.toLong()
    val maxPixelsPerFrame = maxBytesPerFrame / bytesPerPixel.toLong()
    if (maxPixelsPerFrame <= 0L) return null

    if (pixels <= maxPixelsPerFrame) {
        return width to height
    }
    if (!allowDownsampling) {
        return null
    }

    val scale = sqrt(maxPixelsPerFrame.toDouble() / pixels.toDouble())
    if (!scale.isFinite() || scale <= 0.0) return null

    var dstWidth = floor(width * scale).toInt().coerceIn(1, width)
    var dstHeight = floor(height * scale).toInt().coerceIn(1, height)

    // Guard against rounding pushing total pixels above maxPixelsPerFrame on ultra-wide/tall images
    while (dstWidth.toLong() * dstHeight.toLong() > maxPixelsPerFrame) {
        if (dstWidth >= dstHeight && dstWidth > 1) {
            dstWidth--
        } else if (dstHeight > 1) {
            dstHeight--
        } else {
            return null
        }
    }
    return dstWidth to dstHeight
}
