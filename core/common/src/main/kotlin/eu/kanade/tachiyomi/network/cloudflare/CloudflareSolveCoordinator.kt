package eu.kanade.tachiyomi.network.cloudflare

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Single-flights Cloudflare clearance solves per host.
 *
 * - At most one active solve per host runs at a time; concurrent waiters share its result.
 * - Cancelling the last waiter immediately cancels the active solve so hidden WebViews tear down.
 * - Failed solves trigger [hostCooldown]; successful solves clear it.
 */
class CloudflareSolveCoordinator(
    private val hostCooldown: CloudflareHostCooldown = CloudflareHostCooldown.Default,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private class HostGate {
        val mutex = Mutex()
        var active: Deferred<Boolean>? = null
        var waiters: Int = 0
    }

    private val gates = ConcurrentHashMap<String, HostGate>()

    suspend fun solve(
        host: String,
        bypassCooldown: Boolean = false,
        block: suspend () -> Boolean,
    ): Boolean {
        val key = host.trim().lowercase(Locale.ROOT)
        if (!bypassCooldown && hostCooldown.isInCooldown(key)) {
            return false
        }

        val gate = gates.computeIfAbsent(key) { HostGate() }
        val deferred: Deferred<Boolean> = gate.mutex.withLock {
            if (!bypassCooldown && hostCooldown.isInCooldown(key)) {
                return false
            }
            gate.waiters++
            val existing = gate.active
            if (existing != null && existing.isActive) {
                existing
            } else {
                val created = scope.async {
                    val succeeded = try {
                        block()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                    if (succeeded) {
                        hostCooldown.clearHost(key)
                    } else {
                        hostCooldown.coolDown(key)
                    }
                    succeeded
                }
                gate.active = created
                created.invokeOnCompletion {
                    gate.mutex.tryLock().let { locked ->
                        if (locked) {
                            try {
                                if (gate.active === created) {
                                    gate.active = null
                                }
                            } finally {
                                gate.mutex.unlock()
                            }
                        }
                    }
                }
                created
            }
        }

        return try {
            deferred.await()
        } finally {
            var toCancel: Deferred<Boolean>? = null
            gate.mutex.withLock {
                gate.waiters = (gate.waiters - 1).coerceAtLeast(0)
                if (gate.waiters == 0 && gate.active === deferred && deferred.isActive) {
                    toCancel = deferred
                    gate.active = null
                }
            }
            toCancel?.cancel()
        }
    }

    fun solveBlocking(
        host: String,
        bypassCooldown: Boolean = false,
        isCancelled: () -> Boolean,
        block: suspend () -> Boolean,
    ): Boolean {
        if (isCancelled()) return false
        return runBlocking {
            val result = CompletableDeferred<Boolean>()
            val worker = scope.async {
                solve(host, bypassCooldown, block)
            }
            val watcher = scope.async {
                while (!result.isCompleted) {
                    if (isCancelled()) {
                        worker.cancel()
                        return@async false
                    }
                    delay(CANCELLATION_POLL_MS)
                }
                false
            }
            try {
                select<Boolean> {
                    worker.onAwait { solved ->
                        result.complete(solved)
                        watcher.cancel()
                        solved
                    }
                    watcher.onAwait {
                        result.complete(false)
                        worker.cancel()
                        false
                    }
                }
            } finally {
                result.cancel()
                watcher.cancel()
            }
        }
    }

    companion object {
        val Default = CloudflareSolveCoordinator(CloudflareHostCooldown.Default)
    }
}
