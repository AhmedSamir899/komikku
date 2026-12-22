package eu.kanade.tachiyomi.data.coil.avif

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import org.aomedia.avif.android.AvifDecoder
import java.io.Closeable
import java.lang.ref.Reference
import java.nio.ByteBuffer

internal interface AvifAnimationFrames : Closeable {
    val width: Int
    val height: Int
    val frameCount: Int
    val repetitionCount: Int
    val frameDurationsMs: LongArray
    val bufferCount: Int
    val byteCount: Long
    val isClosed: Boolean

    fun initialFrame(): Bitmap
    fun decodeFrame(index: Int, displayed: Bitmap?): Bitmap?
}

internal class AvifFrameStream(
    private val decoder: AvifDecoder,
    private val inputBuffer: ByteBuffer,
    private val keepAliveRef: Any?,
    override val width: Int,
    override val height: Int,
    override val frameCount: Int,
    override val repetitionCount: Int,
    override val frameDurationsMs: LongArray,
    private val bitmapConfig: Bitmap.Config,
    bufferCount: Int,
    firstFrame: Bitmap,
) : AvifAnimationFrames {

    private val lock = Any()
    private val buffers: Array<Bitmap>
    private var bufferIndex = 0
    private var closed = false

    override val bufferCount: Int
        get() = buffers.size

    override val byteCount: Long
        get() = buffers.sumOf { it.allocationByteCount.toLong() }

    override val isClosed: Boolean
        get() = synchronized(lock) { closed }

    init {
        val count = bufferCount.coerceAtLeast(2)
        buffers = Array(count) { i ->
            if (i == 0) {
                firstFrame
            } else {
                Bitmap.createBitmap(width, height, bitmapConfig)
            }
        }
    }

    override fun initialFrame(): Bitmap = buffers[0]

    override fun decodeFrame(index: Int, displayed: Bitmap?): Bitmap? {
        synchronized(lock) {
            if (closed) return null
            var nextIdx = (bufferIndex + 1) % buffers.size
            var target = buffers[nextIdx]
            if (target === displayed) {
                nextIdx = (nextIdx + 1) % buffers.size
                target = buffers[nextIdx]
            }
            check(target !== displayed) { "No free ring buffer bitmap available" }
            val result = try {
                if (target.width == decoder.width && target.height == decoder.height) {
                    decoder.nthFrame(index, target)
                } else {
                    val temp = Bitmap.createBitmap(decoder.width, decoder.height, bitmapConfig)
                    try {
                        val r = decoder.nthFrame(index, temp)
                        if (r == AvifDecoder.AVIF_RESULT_OK) {
                            val canvas = Canvas(target)
                            target.eraseColor(0)
                            canvas.drawBitmap(temp, null, Rect(0, 0, target.width, target.height), null)
                        }
                        r
                    } finally {
                        temp.recycle()
                    }
                }
            } finally {
                keepAvifInputReachable(inputBuffer)
                keepAliveRef?.let { keepAvifInputReachable(it) }
            }
            if (result != AvifDecoder.AVIF_RESULT_OK) return null
            bufferIndex = nextIdx
            return target
        }
    }

    override fun close() {
        val toRecycle: Array<Bitmap>
        val decoderToRelease: AvifDecoder
        synchronized(lock) {
            if (closed) return
            closed = true
            toRecycle = buffers
            decoderToRelease = decoder
        }
        try {
            decoderToRelease.release()
        } finally {
            keepAvifInputReachable(inputBuffer)
            keepAliveRef?.let { keepAvifInputReachable(it) }
        }
        toRecycle.forEach { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }
}

internal class PredecodedAvifFrames(
    private val frames: List<Bitmap>,
    override val width: Int,
    override val height: Int,
    override val repetitionCount: Int,
    override val frameDurationsMs: LongArray,
) : AvifAnimationFrames {

    @Volatile
    private var closed = false

    override val frameCount: Int get() = frames.size
    override val bufferCount: Int get() = frames.size
    override val byteCount: Long get() = frames.sumOf { it.allocationByteCount.toLong() }
    override val isClosed: Boolean get() = closed

    override fun initialFrame(): Bitmap = frames[0]

    override fun decodeFrame(index: Int, displayed: Bitmap?): Bitmap? {
        if (closed) return null
        return frames.getOrNull(index)
    }

    override fun close() {
        if (closed) return
        closed = true
        frames.forEach { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }
}

internal fun keepAvifInputReachable(ref: Any?) {
    if (ref != null) {
        Reference.reachabilityFence(ref)
    }
}
