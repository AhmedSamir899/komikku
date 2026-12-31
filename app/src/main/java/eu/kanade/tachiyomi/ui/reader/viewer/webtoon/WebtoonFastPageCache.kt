package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.util.LruCache
import eu.kanade.tachiyomi.data.coil.avif.AvifImageDecoder
import eu.kanade.tachiyomi.data.coil.avif.keepAvifInputReachable
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import exh.log.xLogE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.aomedia.avif.android.AvifDecoder
import tachiyomi.decoder.ImageDecoder as TachiyomiDecoder
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Marker BitmapDrawable so ReaderPageImageView uses ImageSource.cachedBitmap()
 * and SubsamplingScaleImageView NEVER calls recycle() on a RAM-cached bitmap.
 */
class CachedBitmapDrawable(
    resources: Resources,
    bitmap: Bitmap,
) : BitmapDrawable(resources, bitmap)

/**
 * 100% RAM-only, zero-SSD-write sliding-window preloader for WebtoonViewer.
 *
 * - Normal/tall pages (<= 8192 px): kept as lossless ARGB_8888 Bitmaps in RAM (0 ms reload).
 * - Ultra-tall strips (> 8192 px): kept as lossless PNG ByteArrays in RAM so
 *   SubsamplingScaleImageView region-tiles them cleanly without GPU texture crashes.
 * - Never writes a single byte to internal storage / UFS flash.
 */
class WebtoonFastPageCache(
    private val context: Context,
    private val readerPreferences: ReaderPreferences = Injekt.get(),
) : ComponentCallbacks2 {

    sealed interface CacheEntry {
        val sizeKb: Int

        data class BitmapEntry(val bitmap: Bitmap) : CacheEntry {
            override val sizeKb: Int = (bitmap.allocationByteCount / 1024).coerceAtLeast(1)
        }

        data class PngBytesEntry(val bytes: ByteArray) : CacheEntry {
            override val sizeKb: Int = (bytes.size / 1024).coerceAtLeast(1)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val decodeDispatcher = Dispatchers.IO.limitedParallelism(WORKER_THREADS)
    private val scope = CoroutineScope(SupervisorJob() + decodeDispatcher)

    private val budgetMb: Int
        get() = readerPreferences.webtoonRamCacheMb().get().coerceIn(MIN_BUDGET_MB, MAX_BUDGET_MB)

    private val windowRadius: Int
        get() = readerPreferences.webtoonPreloadRadius().get().coerceIn(MIN_RADIUS, MAX_RADIUS)

    private val isEnabled: Boolean
        get() = readerPreferences.webtoonRamPreloadEnabled().get()

    // Sized in kilobytes so budgets >= 1 GB never overflow Int.
    // Never call bitmap.recycle() on eviction; let ART GC collect once views release references.
    private val ramCache = object : LruCache<String, CacheEntry>(budgetMb * 1024) {
        override fun sizeOf(key: String, value: CacheEntry): Int = value.sizeKb
    }

    private val inFlightJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var activeWindowKeys: Set<String> = emptySet()

    @Volatile
    private var isDestroyed: Boolean = false
    private var lastCenterIndex: Int = -1
    private var registeredCallbacks = false

    init {
        runCatching {
            context.applicationContext.registerComponentCallbacks(this)
            registeredCallbacks = true
        }
    }

    fun pageKey(page: ReaderPage): String {
        val chapterId = page.chapter.chapter.id ?: page.chapter.chapter.url.hashCode().toLong()
        return "$chapterId:${page.index}"
    }

    fun get(page: ReaderPage): CacheEntry? {
        if (!isEnabled || isDestroyed) return null
        val key = pageKey(page)
        val entry = ramCache.get(key) ?: return null
        if (entry is CacheEntry.BitmapEntry && entry.bitmap.isRecycled) {
            ramCache.remove(key)
            return null
        }
        return entry
    }

    fun onCenterPageChanged(adapterItems: List<Any>, currentPage: ReaderPage) {
        if (!isEnabled || isDestroyed) {
            cancelAllJobs()
            return
        }

        // Extract ReaderPages across chapter transitions so the window crosses chapter boundaries seamlessly
        val pages = adapterItems.filterIsInstance<ReaderPage>()
        if (pages.isEmpty()) return

        val centerIdx = pages.indexOfFirst { pageKey(it) == pageKey(currentPage) }
        if (centerIdx < 0) return

        val movingForward = lastCenterIndex < 0 || centerIdx >= lastCenterIndex
        lastCenterIndex = centerIdx

        val radius = windowRadius
        val orderedIndices = buildWindowIndices(pages.size, centerIdx, radius, movingForward)
        val newWindowKeys = orderedIndices.mapTo(HashSet(orderedIndices.size)) { pageKey(pages[it]) }

        activeWindowKeys = newWindowKeys

        // Cancel pending decodes for pages that scrolled outside [center - radius .. center + radius]
        for ((key, job) in inFlightJobs) {
            if (key !in newWindowKeys) {
                job.cancel()
                inFlightJobs.remove(key, job)
            }
        }

        // Trim RAM cache to latest preference size in case user lowered it in settings
        val targetMaxKb = budgetMb * 1024
        if (ramCache.maxSize() != targetMaxKb) {
            ramCache.resize(targetMaxKb)
        }

        for (idx in orderedIndices) {
            val page = pages[idx]
            val key = pageKey(page)
            if (ramCache.get(key) != null || inFlightJobs.containsKey(key)) continue
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                try {
                    var streamFn = page.stream
                    if (streamFn == null) {
                        val becameReady = withTimeoutOrNull(WAIT_READY_TIMEOUT_MS) {
                            page.statusFlow.first { it is Page.State.Ready || it is Page.State.Error }
                        }
                        if (becameReady !is Page.State.Ready) return@launch
                        streamFn = page.stream ?: return@launch
                    }
                    if (isDestroyed || key !in activeWindowKeys || ramCache.get(key) != null) return@launch
                    val rawBytes = streamFn().use { it.readBytes() }
                    if (isDestroyed || key !in activeWindowKeys || isAnimatedFormat(rawBytes)) return@launch
                    val entry = decodeToLosslessEntry(rawBytes) ?: return@launch
                    if (!isDestroyed && key in activeWindowKeys) {
                        ramCache.put(key, entry)
                    } else if (entry is CacheEntry.BitmapEntry && !entry.bitmap.isRecycled) {
                        entry.bitmap.recycle()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    xLogE("WebtoonFastPageCache: preload failed for $key", e)
                } finally {
                    if (self != null) {
                        inFlightJobs.remove(key, self)
                    }
                }
            }
            if (inFlightJobs.putIfAbsent(key, job) == null) {
                job.start()
            } else {
                job.cancel()
            }
        }
    }

    /** Called by WebtoonPageHolder right after displaying an uncached page so scrolling back is instant. */
    fun cacheAsyncIfInWindow(page: ReaderPage, rawBytes: ByteArray) {
        if (!isEnabled || isDestroyed || rawBytes.isEmpty()) return
        val key = pageKey(page)
        if (ramCache.get(key) != null || inFlightJobs.containsKey(key)) return
        val snapshot = activeWindowKeys
        if (snapshot.isNotEmpty() && key !in snapshot) return
        if (isAnimatedFormat(rawBytes)) return

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]
            try {
                if (isDestroyed || ramCache.get(key) != null) return@launch
                val entry = decodeToLosslessEntry(rawBytes) ?: return@launch
                if (!isDestroyed && (activeWindowKeys.isEmpty() || key in activeWindowKeys)) {
                    ramCache.put(key, entry)
                } else if (entry is CacheEntry.BitmapEntry && !entry.bitmap.isRecycled) {
                    entry.bitmap.recycle()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                xLogE("WebtoonFastPageCache: warm-cache failed for $key", e)
            } finally {
                if (self != null) {
                    inFlightJobs.remove(key, self)
                }
            }
        }
        if (inFlightJobs.putIfAbsent(key, job) == null) {
            job.start()
        } else {
            job.cancel()
        }
    }

    private sealed interface DecodeOutcome {
        data class Decoded(val bitmap: Bitmap) : DecodeOutcome
        data object Animated : DecodeOutcome
        data object TooLarge : DecodeOutcome
        data object Failed : DecodeOutcome
    }

    private fun decodeToLosslessEntry(rawBytes: ByteArray): CacheEntry? {
        // Probe dimensions first so ultra-tall strips (> MAX_GPU_TEXTURE_DIM) never allocate a giant bitmap
        // or get re-encoded to PNG — store original lossless compressed bytes directly in RAM instead.
        val probed = probeDimensions(rawBytes)
        if (probed != null && (probed.first > MAX_GPU_TEXTURE_DIM || probed.second > MAX_GPU_TEXTURE_DIM)) {
            return CacheEntry.PngBytesEntry(rawBytes)
        }

        return when (val outcome = decodeBitmapLossless(rawBytes)) {
            is DecodeOutcome.Animated, DecodeOutcome.Failed -> null
            DecodeOutcome.TooLarge -> CacheEntry.PngBytesEntry(rawBytes)
            is DecodeOutcome.Decoded -> {
                val bitmap = outcome.bitmap
                if (bitmap.width > MAX_GPU_TEXTURE_DIM || bitmap.height > MAX_GPU_TEXTURE_DIM) {
                    // Fallback when header probe returned null — recycle temporary full bitmap and keep raw bytes
                    bitmap.recycle()
                    CacheEntry.PngBytesEntry(rawBytes)
                } else {
                    CacheEntry.BitmapEntry(bitmap)
                }
            }
        }
    }

    private fun probeDimensions(rawBytes: ByteArray): Pair<Int, Int>? {
        if (AvifImageDecoder.isAvifFileType(rawBytes, minOf(rawBytes.size, AvifImageDecoder.FTYP_PROBE_BYTES.toInt()))) {
            return runCatching {
                val info = AvifDecoder.Info()
                val direct = ByteBuffer.allocateDirect(rawBytes.size)
                direct.put(rawBytes)
                direct.flip()
                val ok = try {
                    AvifDecoder.getInfo(direct, rawBytes.size, info)
                } finally {
                    keepAvifInputReachable(direct)
                }
                if (ok && info.width > 0 && info.height > 0) info.width to info.height else null
            }.getOrNull()
        }

        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        }.getOrNull()
    }

    private fun decodeBitmapLossless(rawBytes: ByteArray): DecodeOutcome {
        val isAvif = AvifImageDecoder.isAvifFileType(
            rawBytes,
            minOf(rawBytes.size, AvifImageDecoder.FTYP_PROBE_BYTES.toInt()),
        )
        if (isAvif && readerPreferences.avifDecoderEnabled.get()) {
            when (val libavifOutcome = decodeAvifWithLibavif(rawBytes)) {
                is DecodeOutcome.Decoded, DecodeOutcome.Animated, DecodeOutcome.TooLarge -> return libavifOutcome
                DecodeOutcome.Failed -> Unit
            }
        }

        // Prefer Android 12+ platform ImageDecoder for HEIF (or AVIF fallback if libavif is disabled/failed)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isAvifOrHeif(rawBytes)) {
            val platformBitmap = runCatching {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(rawBytes))
                ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = false
                }
            }.getOrNull()
            if (platformBitmap != null) return DecodeOutcome.Decoded(platformBitmap)
        }

        val fallback = runCatching {
            val decoder = ByteArrayInputStream(rawBytes).use { input ->
                TachiyomiDecoder.newInstance(input)
            } ?: return@runCatching null
            try {
                decoder.decode()
            } finally {
                decoder.recycle()
            }
        }.getOrNull()
        return if (fallback != null) DecodeOutcome.Decoded(fallback) else DecodeOutcome.Failed
    }

    private fun decodeAvifWithLibavif(rawBytes: ByteArray): DecodeOutcome {
        return runCatching {
            val direct = ByteBuffer.allocateDirect(rawBytes.size)
            direct.put(rawBytes)
            direct.flip()
            val decoder = AvifDecoder.create(direct, AVIF_PRELOAD_THREADS) ?: run {
                keepAvifInputReachable(direct)
                return@runCatching DecodeOutcome.Failed
            }
            val srcWidth = decoder.width
            val srcHeight = decoder.height
            val frameCount = decoder.frameCount
            if (frameCount > 1) {
                decoder.release()
                keepAvifInputReachable(direct)
                return@runCatching DecodeOutcome.Animated
            }
            if (srcWidth <= 0 || srcHeight <= 0) {
                decoder.release()
                keepAvifInputReachable(direct)
                return@runCatching DecodeOutcome.Failed
            }
            if (srcWidth > MAX_GPU_TEXTURE_DIM || srcHeight > MAX_GPU_TEXTURE_DIM) {
                decoder.release()
                keepAvifInputReachable(direct)
                return@runCatching DecodeOutcome.TooLarge
            }
            val bitmap = Bitmap.createBitmap(srcWidth, srcHeight, Bitmap.Config.ARGB_8888)
            val status = try {
                decoder.nextFrame(bitmap)
            } finally {
                decoder.release()
                keepAvifInputReachable(direct)
            }
            if (status != 0) {
                bitmap.recycle()
                DecodeOutcome.Failed
            } else {
                DecodeOutcome.Decoded(bitmap)
            }
        }.getOrDefault(DecodeOutcome.Failed)
    }

    fun clear() {
        cancelAllJobs()
        ramCache.evictAll()
    }

    private fun cancelAllJobs() {
        inFlightJobs.values.forEach { it.cancel() }
        inFlightJobs.clear()
    }

    fun destroy() {
        isDestroyed = true
        if (registeredCallbacks) {
            runCatching { context.applicationContext.unregisterComponentCallbacks(this) }
            registeredCallbacks = false
        }
        cancelAllJobs()
        scope.cancel()
        ramCache.evictAll()
    }

    override fun onTrimMemory(level: Int) {
        when (trimActionForLevel(level)) {
            TrimAction.EVICT_ALL -> {
                cancelAllJobs()
                ramCache.evictAll()
            }
            TrimAction.TRIM_QUARTER -> ramCache.trimToSize(ramCache.maxSize() / 4)
            TrimAction.TRIM_HALF -> ramCache.trimToSize(ramCache.maxSize() / 2)
            TrimAction.NONE -> Unit
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        cancelAllJobs()
        ramCache.evictAll()
    }

    internal enum class TrimAction {
        NONE,
        TRIM_HALF,
        TRIM_QUARTER,
        EVICT_ALL,
    }

    companion object {
        private const val WORKER_THREADS = 2
        private const val AVIF_PRELOAD_THREADS = 1
        private const val MAX_GPU_TEXTURE_DIM = 8192
        private const val MIN_BUDGET_MB = 64
        private const val MAX_BUDGET_MB = 2048
        private const val MIN_RADIUS = 1
        private const val MAX_RADIUS = 100
        private const val WAIT_READY_TIMEOUT_MS = 30_000L

        @Suppress("DEPRECATION")
        internal fun trimActionForLevel(level: Int): TrimAction = when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> TrimAction.EVICT_ALL
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> TrimAction.TRIM_QUARTER
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> TrimAction.TRIM_HALF
            else -> TrimAction.NONE
        }

        /**
         * Returns indices in [center - radius .. center + radius] ordered by priority:
         * scroll direction first (closest -> farthest), then opposite direction (closest -> farthest).
         */
        internal fun buildWindowIndices(
            totalSize: Int,
            centerIdx: Int,
            radius: Int,
            movingForward: Boolean,
        ): List<Int> {
            if (totalSize <= 0 || centerIdx !in 0 until totalSize || radius <= 0) return emptyList()
            val primary = ArrayList<Int>(radius)
            val secondary = ArrayList<Int>(radius)
            for (d in 1..radius) {
                val fwd = centerIdx + d
                val bwd = centerIdx - d
                if (movingForward) {
                    if (fwd < totalSize) primary.add(fwd)
                    if (bwd >= 0) secondary.add(bwd)
                } else {
                    if (bwd >= 0) primary.add(bwd)
                    if (fwd < totalSize) secondary.add(fwd)
                }
            }
            val out = ArrayList<Int>(1 + primary.size + secondary.size)
            out.add(centerIdx)
            out.addAll(primary)
            out.addAll(secondary)
            return out
        }

        internal fun isAvifOrHeif(bytes: ByteArray): Boolean {
            if (bytes.size < 12) return false
            if (bytes[4] != 'f'.code.toByte() ||
                bytes[5] != 't'.code.toByte() ||
                bytes[6] != 'y'.code.toByte() ||
                bytes[7] != 'p'.code.toByte()
            ) {
                return false
            }
            val brand = String(bytes, 8, 4, Charsets.US_ASCII)
            return brand in setOf("avif", "heic", "heix", "hevc", "hevx", "mif1", "msf1")
        }

        internal fun isAnimatedFormat(bytes: ByteArray): Boolean {
            if (bytes.size < 12) return false
            // GIF87a / GIF89a
            if (bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()) {
                return true
            }
            // Animated AVIF ("avis" major or compatible brand)
            if (bytes[4] == 'f'.code.toByte() &&
                bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() &&
                bytes[7] == 'p'.code.toByte()
            ) {
                val boxSize = (
                    ((bytes[0].toInt() and 0xFF) shl 24) or
                        ((bytes[1].toInt() and 0xFF) shl 16) or
                        ((bytes[2].toInt() and 0xFF) shl 8) or
                        (bytes[3].toInt() and 0xFF)
                    )
                val scanLimit = if (boxSize in 12..bytes.size) boxSize else minOf(bytes.size, 64)
                if (isAvisBrand(bytes, 8)) return true
                var offset = 16
                while (offset + 4 <= scanLimit) {
                    if (isAvisBrand(bytes, offset)) return true
                    offset += 4
                }
            }
            // Animated WebP: RIFF....WEBPVP8X with animation flag bit 0x02 at byte 20
            if (bytes.size >= 21 &&
                bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() &&
                bytes[12] == 'V'.code.toByte() && bytes[13] == 'P'.code.toByte() &&
                bytes[14] == '8'.code.toByte() && bytes[15] == 'X'.code.toByte()
            ) {
                if ((bytes[20].toInt() and 0x02) != 0) return true
            }
            return false
        }
        private fun isAvisBrand(header: ByteArray, offset: Int): Boolean {
            return header[offset] == 'a'.code.toByte() &&
                header[offset + 1] == 'v'.code.toByte() &&
                header[offset + 2] == 'i'.code.toByte() &&
                header[offset + 3] == 's'.code.toByte()
        }
    }
}
