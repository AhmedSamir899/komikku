package eu.kanade.tachiyomi.data.coil.avif

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AvifAnimationPool(
    private val budgetProvider: () -> Long = { DEFAULT_BUDGET_BYTES },
) : ComponentCallbacks2 {

    data class Key(
        val path: String,
        val length: Long,
        val lastModifiedMillis: Long,
        val request: String,
    )

    private class Entry(
        val frames: AvifAnimationFrames,
        val byteCount: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<Key, Entry>(8, 0.75f, true)
    private var currentBytes = 0L

    internal fun take(key: Key): AvifAnimationFrames? {
        val entry = synchronized(lock) {
            entries.remove(key)?.also {
                currentBytes -= it.byteCount
            }
        } ?: return null
        return if (entry.frames.isClosed) null else entry.frames
    }

    internal fun park(key: Key, frames: AvifAnimationFrames) {
        if (frames.isClosed) return
        val budget = budgetProvider().coerceAtLeast(0L)
        val size = frames.byteCount
        if (budget <= 0L || size <= 0L || size > budget) {
            releaseAsync(listOf(frames))
            return
        }
        val evicted = mutableListOf<AvifAnimationFrames>()
        synchronized(lock) {
            entries.remove(key)?.let { old ->
                currentBytes -= old.byteCount
                if (old.frames !== frames) {
                    evicted += old.frames
                }
            }
            entries[key] = Entry(frames, size)
            currentBytes += size
            evicted += trimLocked(budget)
        }
        if (evicted.isNotEmpty()) {
            releaseAsync(evicted)
        }
    }

    fun trimToBudget(budget: Long = budgetProvider()) {
        val targetBudget = budget.coerceAtLeast(0L)
        val evicted = synchronized(lock) { trimLocked(targetBudget) }
        if (evicted.isNotEmpty()) {
            releaseAsync(evicted)
        }
    }

    fun clear() {
        val evicted = synchronized(lock) {
            val all = entries.values.map { it.frames }
            entries.clear()
            currentBytes = 0L
            all
        }
        if (evicted.isNotEmpty()) {
            releaseAsync(evicted)
        }
    }

    private fun trimLocked(budget: Long): List<AvifAnimationFrames> {
        val evicted = mutableListOf<AvifAnimationFrames>()
        val iterator = entries.entries.iterator()
        while (currentBytes > budget && iterator.hasNext()) {
            val next = iterator.next()
            currentBytes -= next.value.byteCount
            evicted += next.value.frames
            iterator.remove()
        }
        return evicted
    }

    private fun releaseAsync(frames: List<AvifAnimationFrames>) {
        CLEANUP_SCOPE.launch {
            frames.forEach { it.close() }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        val budget = budgetProvider().coerceAtLeast(0L)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> clear()
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> trimToBudget(budget / 4L)
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> trimToBudget(budget / 2L)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        clear()
    }

    companion object {
        const val DEFAULT_BUDGET_BYTES: Long = 128L * 1024L * 1024L
        private val CLEANUP_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
