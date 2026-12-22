package exh.util

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import exh.util.DataSaver.Companion.getImage
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference

class DataSaverTest {

    @AfterEach
    fun tearDown() {
        DataSaverFallbackRegistry.clear()
    }

    @Test
    fun `WsrvNlDataSaver properly encodes URLs with query and fragment characters`() {
        val prefs = mockPrefs(outputFormat = "webp", quality = 75)
        val saver = WsrvNlDataSaver(prefs)
        val original = "https://cdn.example.com/img/page.png?token=abc&sig=123#frag"

        val compressed = saver.compress(original)
        val parsed = compressed.toHttpUrl()

        parsed.host shouldBe "wsrv.nl"
        parsed.queryParameter("url") shouldBe original
        parsed.queryParameter("output") shouldBe "webp"
        parsed.queryParameter("q") shouldBe "75"
    }

    @Test
    fun `WsrvNlDataSaver compressCover includes resize and fit=cover parameters`() {
        val prefs = mockPrefs(outputFormat = "avif", quality = 80)
        val saver = WsrvNlDataSaver(prefs)
        val original = "https://cdn.example.com/cover.png?v=2&size=full"

        val compressed = saver.compressCover(original, maxWidth = 360, maxHeight = 540)
        val parsed = compressed.toHttpUrl()

        parsed.queryParameter("url") shouldBe original
        parsed.queryParameter("w") shouldBe "360"
        parsed.queryParameter("h") shouldBe "540"
        parsed.queryParameter("fit") shouldBe "cover"
        parsed.queryParameter("q") shouldBe "80"
        parsed.queryParameter("output") shouldBe "avif"
    }

    @Test
    fun `BandwidthHeroDataSaver properly encodes URLs with query and fragment characters`() {
        val prefs = mockPrefs(server = "https://bh.example.com/proxy", quality = 70, formatJpeg = true, colorBw = true)
        val saver = BandwidthHeroDataSaver(prefs)
        val original = "https://cdn.example.com/page.png?a=1&b=2#top"

        val compressed = saver.compress(original)
        val parsed = compressed.toHttpUrl()

        parsed.host shouldBe "bh.example.com"
        parsed.queryParameter("url") shouldBe original
        parsed.queryParameter("jpg") shouldBe "1"
        parsed.queryParameter("l") shouldBe "70"
        parsed.queryParameter("bw") shouldBe "1"
    }

    @Test
    fun `HttpSource getImage restores original page imageUrl and falls back on 403`() = runBlocking {
        val original = "https://hotlink.example.com/page1.png"
        val page = Page(0, imageUrl = original)
        val seenUrls = mutableListOf<String>()

        val source = mockk<HttpSource>()
        coEvery { source.getImage(page) } answers {
            val url = page.imageUrl!!
            seenUrls += url
            val code = if (url.contains("wsrv.nl")) 403 else 200
            Response.Builder()
                .request(Request.Builder().url(url).build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Forbidden")
                .body(ByteArray(0).toResponseBody("image/png".toMediaType()))
                .build()
        }

        val saver = WsrvNlDataSaver(mockPrefs())
        val response = with(DataSaver) { source.getImage(page, saver) }
        response.use {
            it.code shouldBe 200
        }

        page.imageUrl shouldBe original
        seenUrls.size shouldBe 2
        seenUrls[0].startsWith("https://wsrv.nl/") shouldBe true
        seenUrls[1] shouldBe original
        DataSaverFallbackRegistry.isBlocked(original) shouldBe true
    }

    private fun mockPrefs(
        server: String = "",
        ignoreJpeg: Boolean = false,
        ignoreGif: Boolean = true,
        quality: Int = 80,
        formatJpeg: Boolean = false,
        outputFormat: String = "webp",
        colorBw: Boolean = false,
    ): SourcePreferences = mockk {
        every { dataSaverServer } returns pref(server)
        every { dataSaverIgnoreJpeg } returns pref(ignoreJpeg)
        every { dataSaverIgnoreGif } returns pref(ignoreGif)
        every { dataSaverImageQuality } returns pref(quality)
        every { dataSaverImageFormatJpeg } returns pref(formatJpeg)
        every { dataSaverOutputFormat } returns pref(outputFormat)
        every { dataSaverColorBW } returns pref(colorBw)
    }

    private fun <T> pref(value: T): Preference<T> = mockk {
        every { get() } returns value
    }
}
