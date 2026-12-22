package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.palette.graphics.Palette
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.coil.MangaCoverMetadata.setRatioAndColors
import eu.kanade.tachiyomi.data.coil.avif.AvifImageDecoder
import eu.kanade.tachiyomi.data.coil.avif.keepAvifInputReachable
import eu.kanade.tachiyomi.ui.manga.MangaScreenModel
import okio.BufferedSource
import org.aomedia.avif.android.AvifDecoder
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.MangaCover
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Object that holds info about a covers size ratio + dominant colors
 * @author Jays2Kings
 */
object MangaCoverMetadata {
    private val preferences by injectLazy<LibraryPreferences>()
    private val coverCache by injectLazy<CoverCache>()

    fun load() {
        val ratios = preferences.coverRatios.get()
        MangaCover.coverRatioMap = ConcurrentHashMap(
            ratios.mapNotNull {
                val splits = it.split("|")
                val id = splits.firstOrNull()?.toLongOrNull()
                val ratio = splits.lastOrNull()?.toFloatOrNull()
                if (id != null && ratio != null) {
                    id to ratio
                } else {
                    null
                }
            }.toMap(),
        )
        val colors = preferences.coverColors.get()
        MangaCover.dominantCoverColorMap = ConcurrentHashMap(
            colors.mapNotNull {
                val splits = it.split("|")
                val id = splits.firstOrNull()?.toLongOrNull()
                val color = splits.getOrNull(1)?.toIntOrNull()
                val textColor = splits.getOrNull(2)?.toIntOrNull()
                if (id != null && color != null) {
                    id to (color to (textColor ?: 0))
                } else {
                    null
                }
            }.toMap(),
        )
    }

    /**
     * [setRatioAndColors] generate cover's color & ratio by reading cover's bitmap from [CoverCache].
     * It's called along with [MangaCoverFetcher.fetch] everytime a cover is **displayed** (anywhere).
     *
     * When called:
     *  - It removes saved ratio & [MangaCover.dominantCoverColors] if manga is not favorite.
     *  - It only reads the bitmap if [needsColorUpdate], otherwise it returns without touching ratio or colors.
     *  E.g. a favorite manga which already restored [MangaCover.dominantCoverColors] is skipped, unless its
     *  [MangaCover.vibrantCoverColor] is wanted too (not [onlyDominantColor]) and not loaded yet.
     *
     * Set [MangaCover.dominantCoverColors] and ratio for favorite manga only.
     * Set [MangaCover.vibrantCoverColor] for all mangas.
     *
     * @param bufferedSource if not null then it will load bitmap from [BufferedSource], regardless of [ogFile]
     * @param ogFile if not null then it will load bitmap from [File]. If it's null then it will try to load bitmap
     *  from [CoverCache] using either [CoverCache.customCoverCacheDir] or [CoverCache.cacheDir]
     * @param force if true then it will re-calculate ratio & colors even if they are known, except in the cases
     *  where [needsColorUpdate] always skips.
     *
     * This is only for loading color first time it appears on Library/Browse. Any new colors caused by loading new
     * cover when open a manga detail or change cover will be updated separately on [MangaScreenModel.setPaletteColor].
     *
     * @author Jays2Kings, cuong-tran
     */
    fun setRatioAndColors(
        mangaCover: MangaCover,
        bufferedSource: BufferedSource? = null,
        ogFile: File? = null,
        onlyDominantColor: Boolean = true,
        force: Boolean = false,
    ) {
        if (!mangaCover.isMangaFavorite) {
            mangaCover.remove()
        }

        // Ratio isn't used yet, so it's not worth decoding even the bounds when no color is needed
        if (!needsColorUpdate(mangaCover, onlyDominantColor, force)) return

        val options = BitmapFactory.Options().apply { inSampleSize = SUB_SAMPLE }
        // KMK -->
        var outWidth = -1
        var outHeight = -1

        val bitmap: Bitmap? = if (bufferedSource != null) {
            val isAvif = runCatching {
                bufferedSource.peek().inputStream().use {
                    ImageUtil.findImageType(it) == ImageUtil.ImageType.AVIF
                }
            }.getOrDefault(false)
            if (isAvif) {
                decodeAvifCoverForMetadata(bufferedSource = bufferedSource, ogFile = null)?.also {
                    outWidth = it.srcWidth
                    outHeight = it.srcHeight
                }?.bitmap
            } else {
                bufferedSource.inputStream().use { inputStream ->
                    BitmapFactory.decodeStream(inputStream, null, options)
                }.also {
                    outWidth = options.outWidth
                    outHeight = options.outHeight
                }
            }
        } else {
            val file = ogFile
                ?: coverCache.getCustomCoverFile(mangaCover.mangaId).takeIf { it.exists() }
                ?: coverCache.getCoverFile(mangaCover.url)
            if (file == null || !file.exists()) return
            val isAvif = runCatching {
                ImageUtil.findImageType { file.inputStream() } == ImageUtil.ImageType.AVIF
            }.getOrDefault(false)
            if (isAvif) {
                decodeAvifCoverForMetadata(bufferedSource = null, ogFile = file)?.also {
                    outWidth = it.srcWidth
                    outHeight = it.srcHeight
                }?.bitmap
            } else {
                // if the file exists and there was still an error then the file is corrupted
                BitmapFactory.decodeFile(file.path, options).also {
                    outWidth = options.outWidth
                    outHeight = options.outHeight
                }
            }
        }

        bitmap?.let {
            try {
                // Use synchronous generate() since we are already on Dispatchers.IO,
                // ensuring the bitmap is not recycled while an async task reads it
                val palette = Palette.from(it).generate()
                if (mangaCover.isMangaFavorite) {
                    palette.dominantSwatch?.let { swatch ->
                        mangaCover.dominantCoverColors = swatch.rgb to swatch.titleTextColor
                    }
                }
                val vibrantCoverColor = palette.getBestColor()
                if (vibrantCoverColor != null) {
                    mangaCover.vibrantCoverColor = vibrantCoverColor
                }
            } finally {
                if (!it.isRecycled) it.recycle()
            }
        }
        if (mangaCover.isMangaFavorite && outWidth > 0 && outHeight > 0) {
            mangaCover.ratio = outWidth / outHeight.toFloat()
        }
        // KMK <--
    }

    // KMK -->
    private data class DecodedCoverMetadata(
        val bitmap: Bitmap,
        val srcWidth: Int,
        val srcHeight: Int,
    )

    private fun decodeAvifCoverForMetadata(
        bufferedSource: BufferedSource?,
        ogFile: File?,
    ): DecodedCoverMetadata? {
        return try {
            val buffer: ByteBuffer = if (ogFile != null) {
                val len = ogFile.length()
                if (len <= 0L || len > MAX_AVIF_METADATA_BYTES) return null
                FileInputStream(ogFile).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, len)
                }
            } else if (bufferedSource != null) {
                val bytes = bufferedSource.use { it.readByteArray() }
                if (bytes.isEmpty() || bytes.size.toLong() > MAX_AVIF_METADATA_BYTES) return null
                ByteBuffer.allocateDirect(bytes.size).apply {
                    put(bytes)
                    flip()
                }
            } else {
                return null
            }

            val decoder = AvifDecoder.create(buffer, AvifImageDecoder.THUMBNAIL_DECODER_THREADS) ?: return null
            val srcWidth = decoder.width
            val srcHeight = decoder.height
            if (srcWidth <= 0 || srcHeight <= 0) {
                decoder.release()
                keepAvifInputReachable(buffer)
                return null
            }
            val raw = Bitmap.createBitmap(srcWidth, srcHeight, Bitmap.Config.ARGB_8888)
            val status = try {
                decoder.nextFrame(raw)
            } finally {
                decoder.release()
                keepAvifInputReachable(buffer)
            }
            if (status != 0) {
                raw.recycle()
                return null
            }
            val maxDim = max(srcWidth, srcHeight)
            val thumb = if (maxDim > PALETTE_MAX_DIMENSION) {
                val scale = PALETTE_MAX_DIMENSION.toFloat() / maxDim.toFloat()
                val dstW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
                val dstH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(raw, dstW, dstH, true)
                if (scaled !== raw) raw.recycle()
                scaled
            } else {
                raw
            }
            DecodedCoverMetadata(thumb, srcWidth, srcHeight)
        } catch (_: Throwable) {
            null
        }
    }
    // KMK <--

    /**
     * Whether [setRatioAndColors] would actually decode the cover's bitmap to extract colors:
     *  - Non-favorite manga: if it has no [MangaCover.vibrantCoverColor] yet, and that is wanted (not
     *  [onlyDominantColor]) or [force]d.
     *  - Favorite manga with [onlyDominantColor]: if it has no [MangaCover.dominantCoverColors] yet (ignores [force]).
     *  - Other favorite manga: if it misses either color, or if [force]d.
     *
     * Callers can use this to avoid opening or buffering a source which would never be read.
     */
    fun needsColorUpdate(
        mangaCover: MangaCover,
        onlyDominantColor: Boolean = true,
        force: Boolean = false,
    ): Boolean {
        return when {
            !mangaCover.isMangaFavorite -> mangaCover.vibrantCoverColor == null && (!onlyDominantColor || force)
            onlyDominantColor -> mangaCover.dominantCoverColors == null
            else -> mangaCover.dominantCoverColors == null || mangaCover.vibrantCoverColor == null || force
        }
    }

    fun MangaCover.remove() {
        MangaCover.coverRatioMap.remove(mangaId)
        MangaCover.dominantCoverColorMap.remove(mangaId)
    }

    fun savePrefs() {
        val mapCopy = MangaCover.coverRatioMap.toMap()
        preferences.coverRatios.set(mapCopy.map { "${it.key}|${it.value}" }.toSet())
        val mapColorCopy = MangaCover.dominantCoverColorMap.toMap()
        preferences.coverColors.set(mapColorCopy.map { "${it.key}|${it.value.first}|${it.value.second}" }.toSet())
    }

    private const val SUB_SAMPLE = 4
    // KMK -->
    private const val PALETTE_MAX_DIMENSION = 128
    private const val MAX_AVIF_METADATA_BYTES = 16L * 1024L * 1024L
    // KMK <--
}
