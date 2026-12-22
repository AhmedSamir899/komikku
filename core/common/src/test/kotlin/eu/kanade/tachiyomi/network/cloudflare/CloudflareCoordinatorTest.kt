package eu.kanade.tachiyomi.network.cloudflare

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CloudflareCoordinatorTest {

    @Test
    fun `CloudflareHostCooldown expires deterministically and clears`() {
        var now = 1_000L
        val cooldown = CloudflareHostCooldown(
            cooldownMsProvider = { 30_000L },
            nowMillis = { now },
        )

        cooldown.isInCooldown("Example.COM") shouldBe false
        cooldown.coolDown("Example.COM")
        cooldown.isInCooldown("example.com") shouldBe true
        cooldown.activeCooldownCount() shouldBe 1

        now += 29_999L
        cooldown.isInCooldown("example.com") shouldBe true

        now += 1L
        cooldown.isInCooldown("example.com") shouldBe false
        cooldown.activeCooldownCount() shouldBe 0

        cooldown.coolDown("a.example")
        cooldown.clear()
        cooldown.activeCooldownCount() shouldBe 0
    }

    @Test
    fun `CloudflareSolveCoordinator coalesces concurrent solves and cancels on last waiter`() = runBlocking {
        var now = 0L
        val cooldown = CloudflareHostCooldown(cooldownMsProvider = { 30_000L }, nowMillis = { now })
        val coordinator = CloudflareSolveCoordinator(hostCooldown = cooldown)
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()

        val jobs = (1..3).map {
            async {
                coordinator.solve("site.test") {
                    calls.incrementAndGet()
                    gate.await()
                    true
                }
            }
        }
        delay(50)
        gate.complete(Unit)
        jobs.awaitAll() shouldBe listOf(true, true, true)
        calls.get() shouldBe 1

        // Failed solve triggers cooldown
        coordinator.solve("fail.test") { false } shouldBe false
        cooldown.isInCooldown("fail.test") shouldBe true
        val afterCooldownCalls = AtomicInteger(0)
        coordinator.solve("fail.test") {
            afterCooldownCalls.incrementAndGet()
            true
        } shouldBe false
        afterCooldownCalls.get() shouldBe 0

        // Cancelling last waiter cancels active solve immediately
        val cancelled = AtomicBoolean(false)
        val started = CompletableDeferred<Unit>()
        val waiter = async {
            coordinator.solve("cancel.test") {
                started.complete(Unit)
                try {
                    delay(10_000)
                    true
                } finally {
                    cancelled.set(true)
                }
            }
        }
        started.await()
        waiter.cancel()
        delay(50)
        cancelled.get() shouldBe true
    }

    @Test
    fun `ClearanceSolveTracker handles http errors, hard block, interactive grace, and solved`() {
        val tracker = ClearanceSolveTracker("https://example.com/", interactiveGraceMs = 8_000L)

        tracker.onMainFrameHttpError(403, isCloudflareChallenge = true) shouldBe ClearanceStep.WAIT
        tracker.onPageState(CloudFlarePageState.INTERACTIVE_CHALLENGE, hasNewClearance = false, nowMs = 1_000L) shouldBe ClearanceStep.WAIT
        tracker.onPageState(CloudFlarePageState.INTERACTIVE_CHALLENGE, hasNewClearance = false, nowMs = 8_999L) shouldBe ClearanceStep.WAIT
        tracker.onPageState(CloudFlarePageState.INTERACTIVE_CHALLENGE, hasNewClearance = false, nowMs = 9_000L) shouldBe ClearanceStep.FAILED

        tracker.onPageState(CloudFlarePageState.HARD_BLOCK, hasNewClearance = false, nowMs = 10_000L) shouldBe ClearanceStep.FAILED
        tracker.onPageState(CloudFlarePageState.MANAGED_CHALLENGE, hasNewClearance = true, nowMs = 11_000L) shouldBe ClearanceStep.SOLVED
    }

    @Test
    fun `parseCloudFlarePageState and BrowserDocumentReadinessTracker behave accurately`() {
        parseCloudFlarePageState("\"HARD_BLOCK\"") shouldBe CloudFlarePageState.HARD_BLOCK
        parseCloudFlarePageState("interactive_challenge") shouldBe CloudFlarePageState.INTERACTIVE_CHALLENGE
        parseCloudFlarePageState("unknown") shouldBe CloudFlarePageState.LOADING

        val tracker = BrowserDocumentReadinessTracker(quietWindowMs = 1_000L)
        tracker.update(CloudFlarePageState.NORMAL, "complete", "https://example.com/", 10, 0L) shouldBe false
        tracker.update(CloudFlarePageState.NORMAL, "complete", "https://example.com/", 10, 999L) shouldBe false
        tracker.update(CloudFlarePageState.NORMAL, "complete", "https://example.com/", 10, 1_000L) shouldBe true
        tracker.update(CloudFlarePageState.NORMAL, "complete", "https://example.com/__cf_chl_rt", 10, 2_000L) shouldBe false
    }
}
