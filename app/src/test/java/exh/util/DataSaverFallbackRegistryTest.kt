package exh.util

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class DataSaverFallbackRegistryTest {

    @AfterEach
    fun tearDown() {
        DataSaverFallbackRegistry.clear()
    }

    @Test
    fun `blocks hosts case-insensitively and tracks count`() {
        DataSaverFallbackRegistry.count() shouldBe 0
        DataSaverFallbackRegistry.isBlocked("https://CDN.Example.COM/a.jpg") shouldBe false

        DataSaverFallbackRegistry.block("https://CDN.Example.COM/a.jpg")
        DataSaverFallbackRegistry.isBlocked("https://cdn.example.com/b.png") shouldBe true
        DataSaverFallbackRegistry.count() shouldBe 1

        DataSaverFallbackRegistry.block("https://cdn.example.com/c.webp")
        DataSaverFallbackRegistry.count() shouldBe 1

        DataSaverFallbackRegistry.block("https://other.example.org/d.jpg")
        DataSaverFallbackRegistry.count() shouldBe 2

        DataSaverFallbackRegistry.clear()
        DataSaverFallbackRegistry.count() shouldBe 0
        DataSaverFallbackRegistry.isBlocked("https://cdn.example.com/b.png") shouldBe false
    }

    @Test
    fun `detects proxy rejection status codes and non-image content types`() {
        DataSaverFallbackRegistry.isProxyRejection(403, "image/webp") shouldBe true
        DataSaverFallbackRegistry.isProxyRejection(404, "text/html") shouldBe true
        DataSaverFallbackRegistry.isProxyRejection(429, "text/plain") shouldBe true
        DataSaverFallbackRegistry.isProxyRejection(502, "text/html") shouldBe true
        DataSaverFallbackRegistry.isProxyRejection(200, "text/html; charset=utf-8") shouldBe true
        DataSaverFallbackRegistry.isProxyRejection(200, "application/json") shouldBe true
        DataSaverFallbackRegistry.isProxyRejection(200, "application/xml") shouldBe true
        DataSaverFallbackRegistry.isProxyRejection(200, "application/xhtml+xml") shouldBe true
        DataSaverFallbackRegistry.isProxyRejection(200, "application/octet-stream") shouldBe false
        DataSaverFallbackRegistry.isProxyRejection(200, "image/webp") shouldBe false
        DataSaverFallbackRegistry.isProxyRejection(200, "image/avif") shouldBe false
    }
}
