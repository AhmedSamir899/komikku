package eu.kanade.tachiyomi.network.cloudflare

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class CloudFlareSingleFlightTest {

    @Test
    fun `coalesces concurrent interactive resolve calls per host`() = runBlocking {
        val singleFlight = CloudFlareSingleFlight()
        val launches = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()

        val jobs = (1..4).map {
            async {
                singleFlight.run("Example.COM") {
                    launches.incrementAndGet()
                    gate.await()
                    true
                }
            }
        }
        delay(50)
        gate.complete(Unit)
        jobs.awaitAll() shouldBe listOf(true, true, true, true)
        launches.get() shouldBe 1
    }
}
