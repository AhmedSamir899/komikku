package eu.kanade.tachiyomi.data.coil.avif

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.request.bitmapConfig
import coil3.size.Dimension
import coil3.size.Size
import eu.kanade.tachiyomi.data.coil.cropBorders
import eu.kanade.tachiyomi.util.system.DeviceUtil
import okio.BufferedSource
import okio.FileSystem
import org.aomedia.avif.android.AvifDecoder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.roundToLong

class AvifImageDecoder(
    private val source: ImageSource,
    private val options: Options,
    private val animatedEnabled: Boolean,
    private val preferRgb565: Boolean,
    private val disableHardwareBitmap: Boolean,
    private val policyProvider: () -> AvifAnimationPolicy,
    private val animationPool: AvifAnimationPool?,
) : Decoder {

    override suspend fun decode(): DecodeResult {
        val (buffer, fileMeta, tempFile) = openMappedBuffer()
        try {
            // Single parse: create decoder directly without a redundant getInfo() pass
            val threads = chooseThreadCount(options)
            val decoder = AvifDecoder.create(buffer, threads)
                ?: throw ImageDecodeException(
                    uri = fileMeta?.path,
                    format = "avif",
                    message = "Failed to initialize AvifDecoder",
                )

            val srcWidth = decoder.width
            val srcHeight = decoder.height
            val alphaPresent = decoder.alphaPresent
            val frameCount = decoder.frameCount

            try {
                validateDimensions(srcWidth, srcHeight, fileMeta?.path)
            } catch (e: Throwable) {
                decoder.release()
                keepAvifInputReachable(buffer)
                throw e
            }

            val (dstWidth, dstHeight) = options.aspectPreservingDstSize(srcWidth, srcHeight)
            val bitmapConfig = chooseBitmapConfig(alphaPresent)

            if (frameCount > 1 && animatedEnabled) {
                var ownsDecoder = true
                return try {
                    decodeAnimated(
                        decoder = decoder,
                        buffer = buffer,
                        fileMeta = fileMeta,
                        tempFile = tempFile,
                        srcWidth = srcWidth,
                        srcHeight = srcHeight,
                        requestedWidth = dstWidth,
                        requestedHeight = dstHeight,
                        bitmapConfig = bitmapConfig,
                        onOwnershipTransferred = { ownsDecoder = false },
                    )
                } catch (e: Throwable) {
                    if (ownsDecoder) {
                        decoder.release()
                        keepAvifInputReachable(buffer)
                    }
                    throw e
                }
            }

            // Static AVIF or animation disabled (frame 0 only) — reuse already-created decoder
            return decodeStaticFromDecoder(
                decoder = decoder,
                buffer = buffer,
                fileMeta = fileMeta,
                tempFile = tempFile,
                srcWidth = srcWidth,
                srcHeight = srcHeight,
                dstWidth = dstWidth,
                dstHeight = dstHeight,
                bitmapConfig = bitmapConfig,
            )
        } catch (e: Throwable) {
            tempFile?.delete()
            throw e
        }
    }

    private fun decodeStaticFromDecoder(
        decoder: AvifDecoder,
        buffer: ByteBuffer,
        fileMeta: FileMeta?,
        tempFile: File?,
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
        bitmapConfig: Bitmap.Config,
    ): DecodeResult {
        val rawBitmap = Bitmap.createBitmap(srcWidth, srcHeight, bitmapConfig)
        val status = try {
            decoder.nextFrame(rawBitmap)
        } finally {
            decoder.release()
            keepAvifInputReachable(buffer)
        }
        if (status != 0) {
            rawBitmap.recycle()
            throw ImageDecodeException(
                uri = fileMeta?.path,
                format = "avif",
                message = "libavif decode failed: ${AvifDecoder.resultToString(status)}",
            )
        }

        val finalBitmap = if (dstWidth != srcWidth || dstHeight != srcHeight) {
            val scaled = Bitmap.createScaledBitmap(rawBitmap, dstWidth, dstHeight, true)
            if (scaled !== rawBitmap) rawBitmap.recycle()
            scaled
        } else {
            rawBitmap
        }

        val hwBitmap = maybeCopyToHardware(finalBitmap)
        tempFile?.delete()
        return DecodeResult(
            image = hwBitmap.asImage(),
            isSampled = dstWidth < srcWidth || dstHeight < srcHeight,
        )
    }

    private fun decodeAnimated(
        decoder: AvifDecoder,
        buffer: ByteBuffer,
        fileMeta: FileMeta?,
        tempFile: File?,
        srcWidth: Int,
        srcHeight: Int,
        requestedWidth: Int,
        requestedHeight: Int,
        bitmapConfig: Bitmap.Config,
        onOwnershipTransferred: () -> Unit,
    ): DecodeResult {
        val frameCount = decoder.frameCount
        val policy = policyProvider()
        val bytesPerPixel = if (bitmapConfig == Bitmap.Config.RGB_565) 2 else 4
        val poolKey = fileMeta?.let {
            AvifAnimationPool.Key(
                path = it.path,
                length = it.length,
                lastModifiedMillis = it.lastModifiedMillis,
                request = "${requestedWidth}x${requestedHeight}_${bitmapConfig.name}",
            )
        }

        if (poolKey != null && animationPool != null) {
            val cached = animationPool.take(poolKey)
            if (cached != null) {
                // Capture dimensions BEFORE releasing native decoder to avoid use-after-free
                val decodedWidth = decoder.width
                val decodedHeight = decoder.height
                onOwnershipTransferred()
                decoder.release()
                keepAvifInputReachable(buffer)
                tempFile?.delete()
                return DecodeResult(
                    image = AvifAnimatedDrawable(cached, poolKey, animationPool).asImage(),
                    isSampled = cached.width < decodedWidth || cached.height < decodedHeight,
                )
            }
        }

        val totalPixels = requestedWidth.toLong() * requestedHeight.toLong() * frameCount.toLong()
        if (totalPixels <= 0L || totalPixels > MAX_ANIMATION_PIXELS) {
            // Gracefully fall back to static frame 0 instead of failing oversized animations
            onOwnershipTransferred()
            return decodeStaticFromDecoder(decoder, buffer, fileMeta, tempFile, srcWidth, srcHeight, requestedWidth, requestedHeight, bitmapConfig)
        }

        val targetSize = resolveAvifAnimatedDecodeSize(
            width = requestedWidth,
            height = requestedHeight,
            frameCount = minOf(frameCount, MAX_PLAYBACK_BUFFERS),
            bytesPerPixel = bytesPerPixel,
            memoryBudgetBytes = policy.memoryBudgetBytes,
            allowDownsampling = policy.allowDownsampling,
        ) ?: run {
            onOwnershipTransferred()
            return decodeStaticFromDecoder(decoder, buffer, fileMeta, tempFile, srcWidth, srcHeight, requestedWidth, requestedHeight, bitmapConfig)
        }

        val (dstWidth, dstHeight) = targetSize
        val durationsSec = decoder.frameDurations
        val durationsMs = LongArray(frameCount) { i ->
            val sec = durationsSec.getOrElse(i) { DEFAULT_FRAME_DURATION_SEC }
            if (sec.isFinite() && sec > 0.0) {
                (sec * 1000.0).roundToLong().coerceAtLeast(10L)
            } else {
                (DEFAULT_FRAME_DURATION_SEC * 1000.0).roundToLong()
            }
        }

        val firstFrame = decodeSingleFrameScaled(decoder, 0, dstWidth, dstHeight, bitmapConfig, buffer)
        val perFrameBytes = dstWidth.toLong() * dstHeight.toLong() * bytesPerPixel.toLong()
        val desiredBuffers = if (perFrameBytes > 0L) {
            (policy.memoryBudgetBytes / perFrameBytes).toInt().coerceIn(2, MAX_PLAYBACK_BUFFERS)
        } else {
            2
        }

        val frames = AvifFrameStream(
            decoder = decoder,
            inputBuffer = buffer,
            keepAliveRef = tempFile,
            width = dstWidth,
            height = dstHeight,
            frameCount = frameCount,
            repetitionCount = decoder.repetitionCount,
            frameDurationsMs = durationsMs,
            bitmapConfig = bitmapConfig,
            bufferCount = desiredBuffers,
            firstFrame = firstFrame,
        )
        onOwnershipTransferred()

        return DecodeResult(
            image = AvifAnimatedDrawable(frames, poolKey, animationPool).asImage(),
            isSampled = dstWidth < decoder.width || dstHeight < decoder.height,
        )
    }

    private fun decodeSingleFrameScaled(
        decoder: AvifDecoder,
        index: Int,
        dstWidth: Int,
        dstHeight: Int,
        bitmapConfig: Bitmap.Config,
        buffer: ByteBuffer,
    ): Bitmap {
        val target = Bitmap.createBitmap(dstWidth, dstHeight, bitmapConfig)
        val status = try {
            if (dstWidth == decoder.width && dstHeight == decoder.height) {
                decoder.nthFrame(index, target)
            } else {
                val raw = Bitmap.createBitmap(decoder.width, decoder.height, bitmapConfig)
                try {
                    val r = decoder.nthFrame(index, raw)
                    if (r == 0) {
                        val canvas = Canvas(target)
                        canvas.drawBitmap(raw, null, Rect(0, 0, dstWidth, dstHeight), null)
                    }
                    r
                } finally {
                    raw.recycle()
                }
            }
        } finally {
            keepAvifInputReachable(buffer)
        }
        if (status != 0) {
            target.recycle()
            throw ImageDecodeException(
                uri = null,
                format = "avif",
                message = "Failed decoding AVIF frame $index: ${AvifDecoder.resultToString(status)}",
            )
        }
        return target
    }

    private fun chooseBitmapConfig(alphaPresent: Boolean): Bitmap.Config {
        val requested = options.bitmapConfig
        if (requested == Bitmap.Config.RGB_565 && !alphaPresent) return Bitmap.Config.RGB_565
        if (preferRgb565 && !alphaPresent) return Bitmap.Config.RGB_565
        return Bitmap.Config.ARGB_8888
    }

    private fun maybeCopyToHardware(bitmap: Bitmap): Bitmap {
        // Controlled by the Reader -> AVIF toggle (defaults to true on MIUI to avoid stalls/artifacts),
        // and skip extra GPU uploads on small cover thumbnails
        if (disableHardwareBitmap) return bitmap
        if (bitmap.width <= HW_COPY_MIN_DIMENSION && bitmap.height <= HW_COPY_MIN_DIMENSION) return bitmap
        if (options.bitmapConfig == Bitmap.Config.HARDWARE && !bitmap.isRecycled) {
            val hw = bitmap.copy(Bitmap.Config.HARDWARE, false)
            if (hw != null) {
                bitmap.recycle()
                return hw
            }
        }
        return bitmap
    }

    private fun validateDimensions(width: Int, height: Int, uri: String?) {
        val pixels = width.toLong() * height.toLong()
        if (width <= 0 || height <= 0 ||
            width > MAX_IMAGE_DIMENSION || height > MAX_IMAGE_DIMENSION ||
            pixels <= 0L || pixels > MAX_IMAGE_PIXELS
        ) {
            throw ImageDecodeException(
                uri = uri,
                format = "avif",
                message = "Unsupported AVIF dimensions: ${width}x$height",
            )
        }
    }

    internal data class FileMeta(
        val path: String,
        val length: Long,
        val lastModifiedMillis: Long,
    )

    internal data class MappedInput(
        val buffer: ByteBuffer,
        val fileMeta: FileMeta?,
        val tempFile: File?,
    )

    private fun openMappedBuffer(): MappedInput {
        val existingFile = source.fileOrNull()?.takeIf { source.fileSystem == FileSystem.SYSTEM }?.toFile()
        if (existingFile != null && existingFile.isFile) {
            val len = existingFile.length()
            if (len <= 0L || len > MAX_INPUT_BYTES) {
                throw ImageDecodeException(existingFile.path, "avif", "AVIF file size out of range: $len")
            }
            val buffer = FileInputStream(existingFile).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, len)
            }
            return MappedInput(
                buffer = buffer,
                fileMeta = FileMeta(existingFile.path, len, existingFile.lastModified()),
                tempFile = null,
            )
        }

        // Stream/CBZ source: keep up to 32 MiB in a direct ByteBuffer (zero flash I/O); spill larger inputs to temp file + mmap
        return readSourceToBufferOrTempFile(
            source = source.source(),
            cacheDir = options.context.cacheDir,
            maxDirectBytes = DIRECT_BUFFER_MAX_BYTES,
            maxInputBytes = MAX_INPUT_BYTES,
        )
    }

    class Factory(
        private val enabledProvider: () -> Boolean = { true },
        private val animatedEnabledProvider: () -> Boolean = { true },
        private val preferRgb565Provider: () -> Boolean = { false },
        private val disableHardwareBitmapProvider: () -> Boolean = { DeviceUtil.isMiui },
        private val policyProvider: () -> AvifAnimationPolicy = {
            AvifAnimationPolicy(
                memoryBudgetBytes = 64L * AVIF_MIB,
                allowDownsampling = true,
            )
        },
        private val animationPool: AvifAnimationPool? = null,
    ) : Decoder.Factory {

        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
            if (!enabledProvider()) return null
            // CRITICAL: Let TachiyomiImageDecoder handle border cropping when cropBorders is requested
            if (options.cropBorders) return null
            if (!isAvifSource(result.source.source(), result.mimeType)) return null

            return AvifImageDecoder(
                source = result.source,
                options = options,
                animatedEnabled = animatedEnabledProvider(),
                preferRgb565 = preferRgb565Provider(),
                disableHardwareBitmap = disableHardwareBitmapProvider(),
                policyProvider = policyProvider,
                animationPool = animationPool,
            )
        }

        override fun equals(other: Any?): Boolean = other is Factory

        override fun hashCode(): Int = javaClass.hashCode()
    }

    companion object {
        const val DEFAULT_FRAME_DURATION_SEC = 0.042
        const val FTYP_PROBE_BYTES = 64L
        const val MAX_PLAYBACK_BUFFERS = 8
        const val DIRECT_BUFFER_MAX_BYTES = 32L * 1024L * 1024L
        const val MAX_INPUT_BYTES = 512L * 1024L * 1024L
        const val MAX_IMAGE_DIMENSION = 32_768
        const val MAX_IMAGE_PIXELS = 1L shl 28
        const val MAX_ANIMATION_PIXELS = 1L shl 34
        const val THUMBNAIL_DECODER_THREADS = 1
        private const val THUMBNAIL_MAX_PIXELS = 1_000_000L
        private const val HW_COPY_MIN_DIMENSION = 512
        private val PROBE_HEADER_SIZES = longArrayOf(64L * 1024L, 256L * 1024L, 1024L * 1024L)
        val DECODER_THREADS: Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

        /**
         * Uses 1 libavif thread for small cover/thumbnail decodes to avoid thread contention on
         * big.LITTLE CPUs (e.g. Helio G95's 2xA76 + 6xA55), and [DECODER_THREADS] for full pages.
         */
        internal fun chooseThreadCount(options: Options): Int {
            val size = options.size
            if (size == Size.ORIGINAL) return DECODER_THREADS
            val w = (size.width as? Dimension.Pixels)?.px ?: return DECODER_THREADS
            val h = (size.height as? Dimension.Pixels)?.px ?: return DECODER_THREADS
            return if (w.toLong() * h.toLong() <= THUMBNAIL_MAX_PIXELS) {
                THUMBNAIL_DECODER_THREADS
            } else {
                DECODER_THREADS
            }
        }

        /**
         * Reads [source] directly into a direct [ByteBuffer] when `<= maxDirectBytes` to avoid
         * temp-file flash I/O on reader pages. Spills to a temp file + read-only mmap when larger.
         */
        internal fun readSourceToBufferOrTempFile(
            source: BufferedSource,
            cacheDir: File,
            maxDirectBytes: Long = DIRECT_BUFFER_MAX_BYTES,
            maxInputBytes: Long = MAX_INPUT_BYTES,
        ): MappedInput {
            val memOut = ByteArrayOutputStream(minOf(64 * 1024, maxDirectBytes.toInt().coerceAtLeast(1)))
            val chunk = ByteArray(16 * 1024)
            var totalRead = 0L
            var temp: File? = null
            var fos: FileOutputStream? = null
            return try {
                source.use { src ->
                    while (true) {
                        val read = src.read(chunk)
                        if (read == -1) break
                        totalRead += read
                        if (totalRead > maxInputBytes) {
                            throw ImageDecodeException(null, "avif", "AVIF stream exceeds max size")
                        }
                        if (fos == null && totalRead <= maxDirectBytes) {
                            memOut.write(chunk, 0, read)
                        } else {
                            if (fos == null) {
                                val file = File.createTempFile("avif_", ".tmp", cacheDir)
                                temp = file
                                fos = FileOutputStream(file).also {
                                    memOut.writeTo(it)
                                    memOut.reset()
                                }
                            }
                            fos!!.write(chunk, 0, read)
                        }
                    }
                }
                if (fos != null) {
                    fos!!.close()
                    fos = null
                    val file = temp!!
                    val buffer = FileInputStream(file).use { fis ->
                        fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, totalRead)
                    }
                    MappedInput(buffer = buffer, fileMeta = null, tempFile = file)
                } else {
                    val bytes = memOut.toByteArray()
                    val direct = ByteBuffer.allocateDirect(bytes.size)
                    direct.put(bytes)
                    direct.flip()
                    MappedInput(buffer = direct, fileMeta = null, tempFile = null)
                }
            } catch (e: Throwable) {
                runCatching { fos?.close() }
                temp?.delete()
                throw e
            }
        }

        /**
         * Quickly probes AVIF dimensions from header bytes without performing a full pixel decode.
         * Returns `null` if the header cannot be parsed within the probe cap.
         */
        internal fun probeAvifDimensions(source: BufferedSource): Pair<Int, Int>? {
            val info = AvifDecoder.Info()
            for (limit in PROBE_HEADER_SIZES) {
                val parsed = try {
                    val peek = source.peek()
                    val hasMore = peek.request(limit)
                    val available = minOf(peek.buffer.size, limit)
                    if (available < 12L) return null
                    val bytes = peek.readByteArray(available)
                    val direct = ByteBuffer.allocateDirect(bytes.size)
                    direct.put(bytes)
                    direct.flip()
                    if (AvifDecoder.getInfo(direct, bytes.size, info) && info.width > 0 && info.height > 0) {
                        info.width to info.height
                    } else if (!hasMore) {
                        return null
                    } else {
                        null
                    }
                } catch (_: Throwable) {
                    return null
                }
                if (parsed != null) return parsed
            }
            return null
        }

        internal fun isAvifSource(source: BufferedSource, mimeType: String?): Boolean {
            if (mimeType.equals("image/avif", ignoreCase = true)) return true
            return try {
                val peek = source.peek()
                peek.request(FTYP_PROBE_BYTES)
                val available = peek.buffer.size
                if (available < 12L) return false
                val bytes = peek.readByteArray(minOf(FTYP_PROBE_BYTES, available))
                isAvifFileType(bytes, bytes.size)
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Inspects an ISO-BMFF `ftyp` header box for `avif` or `avis` major or compatible brands.
         * Also catches `mif1` / `msf1` container files that list `avif` / `avis` as a compatible brand.
         */
        internal fun isAvifFileType(header: ByteArray, length: Int = header.size): Boolean {
            if (length < 12) return false
            // Box type at bytes 4..7 must be "ftyp"
            if (header[4] != 'f'.code.toByte() ||
                header[5] != 't'.code.toByte() ||
                header[6] != 'y'.code.toByte() ||
                header[7] != 'p'.code.toByte()
            ) {
                return false
            }
            val boxSize = (
                ((header[0].toInt() and 0xFF) shl 24) or
                    ((header[1].toInt() and 0xFF) shl 16) or
                    ((header[2].toInt() and 0xFF) shl 8) or
                    (header[3].toInt() and 0xFF)
                )
            val scanLimit = if (boxSize in 12..length) boxSize else length
            // Major brand at bytes 8..11
            if (isAvifBrand(header, 8)) return true
            // Compatible brands start at byte 16 (bytes 12..15 are minor_version)
            var offset = 16
            while (offset + 4 <= scanLimit) {
                if (isAvifBrand(header, offset)) return true
                offset += 4
            }
            return false
        }

        private fun isAvifBrand(header: ByteArray, offset: Int): Boolean {
            return header[offset] == 'a'.code.toByte() &&
                header[offset + 1] == 'v'.code.toByte() &&
                header[offset + 2] == 'i'.code.toByte() &&
                (header[offset + 3] == 'f'.code.toByte() || header[offset + 3] == 's'.code.toByte())
        }
    }
}
