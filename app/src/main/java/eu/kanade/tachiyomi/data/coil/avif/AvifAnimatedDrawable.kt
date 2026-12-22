package eu.kanade.tachiyomi.data.coil.avif

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.ArrayDeque

class AvifAnimatedDrawable internal constructor(
    private val frames: AvifAnimationFrames,
    private val poolKey: AvifAnimationPool.Key? = null,
    private val pool: AvifAnimationPool? = null,
) : Drawable(), Animatable {

    private val lock = Any()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var currentBitmap: Bitmap? = frames.initialFrame()
    private var currentIndex = 0
    private var nextDecodeIndex = if (frames.frameCount > 1) 1 else 0
    private var completedLoops = 0
    private var running = false
    private var released = false
    private var decoding = false
    private var decodeJob: Job? = null
    private var scheduledNextAtMs = 0L

    private val readyFrames = ArrayDeque<DecodedFrame>()

    private data class DecodedFrame(val index: Int, val bitmap: Bitmap)

    private val advanceRunnable = Runnable {
        advanceFrame()
    }

    override fun getIntrinsicWidth(): Int = frames.width

    override fun getIntrinsicHeight(): Int = frames.height

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val bitmap = synchronized(lock) {
            if (released || frames.isClosed) return
            currentBitmap
        } ?: return
        if (bitmap.isRecycled) return
        canvas.drawBitmap(bitmap, null, bounds, paint)
    }

    override fun isRunning(): Boolean = synchronized(lock) { running }

    override fun start() {
        val delayMs: Long
        synchronized(lock) {
            if (running || released || frames.isClosed || frames.frameCount <= 1) return
            running = true
            completedLoops = 0
            delayMs = frameDelayMs(currentIndex)
            scheduledNextAtMs = SystemClock.uptimeMillis() + delayMs
            scheduleDecodeAheadLocked()
        }
        scheduleSelf(advanceRunnable, scheduledNextAtMs)
    }

    override fun stop() {
        var shouldPark = false
        val jobToCancel: Job?
        synchronized(lock) {
            if (!running) return
            running = false
            jobToCancel = decodeJob
            decodeJob = null
            readyFrames.clear()
            shouldPark = pool != null && poolKey != null && !released && !frames.isClosed
        }
        unscheduleSelf(advanceRunnable)
        jobToCancel?.cancel()
        if (shouldPark && pool != null && poolKey != null) {
            pool.park(poolKey, frames)
        }
    }

    fun release() {
        val jobToCancel: Job?
        val shouldClose: Boolean
        synchronized(lock) {
            if (released) return
            released = true
            running = false
            jobToCancel = decodeJob
            decodeJob = null
            readyFrames.clear()
            currentBitmap = null
            shouldClose = !frames.isClosed
        }
        unscheduleSelf(advanceRunnable)
        jobToCancel?.cancel()
        if (shouldClose) {
            CLEANUP_SCOPE.launch {
                frames.close()
            }
        }
    }

    private fun advanceFrame() {
        val nextScheduleAt: Long
        val shouldStop: Boolean
        val didUpdate: Boolean
        synchronized(lock) {
            if (!running || released || frames.isClosed) return

            val next = readyFrames.pollFirst()
            if (next != null) {
                if (next.index < currentIndex) {
                    completedLoops++
                }
                currentIndex = next.index
                currentBitmap = next.bitmap
                didUpdate = true
                // libavif repetitionCount: repetitions AFTER first play; negative = infinite
                val maxReps = frames.repetitionCount
                shouldStop = maxReps >= 0 && completedLoops > maxReps
                if (!shouldStop) {
                    // Display late frames immediately instead of dropping them
                    val now = SystemClock.uptimeMillis()
                    nextScheduleAt = maxOf(now + MIN_FRAME_DELAY_MS, now + frameDelayMs(currentIndex))
                    scheduledNextAtMs = nextScheduleAt
                    scheduleDecodeAheadLocked()
                } else {
                    nextScheduleAt = 0L
                }
            } else {
                didUpdate = false
                shouldStop = false
                nextScheduleAt = SystemClock.uptimeMillis() + MIN_FRAME_DELAY_MS
                scheduledNextAtMs = nextScheduleAt
                scheduleDecodeAheadLocked()
            }
        }

        if (didUpdate) {
            invalidateSelf()
        }
        if (shouldStop) {
            stop()
        } else {
            scheduleSelf(advanceRunnable, nextScheduleAt)
        }
    }

    private fun scheduleDecodeAheadLocked() {
        if (decoding || !running || released || frames.isClosed) return
        val maxQueued = (frames.bufferCount - 1).coerceAtLeast(1)
        if (readyFrames.size >= maxQueued) return

        val indexToDecode = nextDecodeIndex
        val displayed = currentBitmap
        decoding = true
        decodeJob = CLEANUP_SCOPE.launch(FRAME_DISPATCHER) {
            val bitmap = try {
                frames.decodeFrame(indexToDecode, displayed)
            } catch (_: Throwable) {
                null
            }
            synchronized(lock) {
                decoding = false
                if (!running || released || frames.isClosed) return@launch
                if (bitmap != null) {
                    readyFrames.addLast(DecodedFrame(indexToDecode, bitmap))
                    nextDecodeIndex = (indexToDecode + 1) % frames.frameCount
                    scheduleDecodeAheadLocked()
                }
            }
        }
    }

    private fun frameDelayMs(index: Int): Long {
        val raw = frames.frameDurationsMs.getOrElse(index) { DEFAULT_FRAME_DELAY_MS }
        return raw.coerceIn(MIN_FRAME_DELAY_MS, MAX_FRAME_DELAY_MS)
    }

    companion object {
        private val FRAME_DISPATCHER = Dispatchers.IO.limitedParallelism(2)
        private val CLEANUP_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private const val MIN_FRAME_DELAY_MS = 10L
        private const val MAX_FRAME_DELAY_MS = 60_000L
        private const val DEFAULT_FRAME_DELAY_MS = 42L
    }
}
