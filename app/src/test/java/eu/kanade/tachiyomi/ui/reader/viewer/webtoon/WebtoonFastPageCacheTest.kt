package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.content.ComponentCallbacks2
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonFastPageCache.TrimAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebtoonFastPageCacheTest {

    @Test
    fun `buildWindowIndices prioritizes scroll direction and clamps bounds`() {
        assertEquals(
            listOf(5, 6, 7, 4, 3),
            WebtoonFastPageCache.buildWindowIndices(totalSize = 10, centerIdx = 5, radius = 2, movingForward = true),
        )
        assertEquals(
            listOf(5, 4, 3, 6, 7),
            WebtoonFastPageCache.buildWindowIndices(totalSize = 10, centerIdx = 5, radius = 2, movingForward = false),
        )
        assertEquals(
            listOf(0, 1, 2),
            WebtoonFastPageCache.buildWindowIndices(totalSize = 3, centerIdx = 0, radius = 60, movingForward = true),
        )
    }

    @Test
    fun `isAvifOrHeif detects static avif and ignores jpeg`() {
        val avif = byteArrayOf(
            0, 0, 0, 0x1c,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'a'.code.toByte(), 'v'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(),
        )
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0, 0, 0, 0, 0, 0, 0, 0,
        )
        assertTrue(WebtoonFastPageCache.isAvifOrHeif(avif))
        assertFalse(WebtoonFastPageCache.isAvifOrHeif(jpeg))
    }

    @Test
    fun `isAnimatedFormat detects gif, avis, compatible avis brand, and animated webp`() {
        val gif = "GIF89a123456".toByteArray(Charsets.US_ASCII)
        val avis = byteArrayOf(
            0, 0, 0, 0x1c,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'a'.code.toByte(), 'v'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(),
        )
        val mif1WithAvis = byteArrayOf(
            0, 0, 0, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'm'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), '1'.code.toByte(),
            0, 0, 0, 0,
            'm'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), '1'.code.toByte(),
            'a'.code.toByte(), 'v'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(),
        )
        val animWebp = "RIFF0000WEBPVP8X0000".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x02)
        val staticWebp = "RIFF0000WEBPVP8X0000".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00)
        assertTrue(WebtoonFastPageCache.isAnimatedFormat(gif))
        assertTrue(WebtoonFastPageCache.isAnimatedFormat(avis))
        assertTrue(WebtoonFastPageCache.isAnimatedFormat(mif1WithAvis))
        assertTrue(WebtoonFastPageCache.isAnimatedFormat(animWebp))
        assertFalse(WebtoonFastPageCache.isAnimatedFormat(staticWebp))
    }

    @Suppress("DEPRECATION")
    @Test
    fun `trimActionForLevel does not evict entire cache on UI_HIDDEN`() {
        assertEquals(TrimAction.TRIM_HALF, WebtoonFastPageCache.trimActionForLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertEquals(TrimAction.TRIM_QUARTER, WebtoonFastPageCache.trimActionForLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertEquals(TrimAction.EVICT_ALL, WebtoonFastPageCache.trimActionForLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertEquals(TrimAction.TRIM_HALF, WebtoonFastPageCache.trimActionForLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertEquals(TrimAction.TRIM_QUARTER, WebtoonFastPageCache.trimActionForLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertEquals(TrimAction.TRIM_QUARTER, WebtoonFastPageCache.trimActionForLevel(ComponentCallbacks2.TRIM_MEMORY_MODERATE))
        assertEquals(TrimAction.EVICT_ALL, WebtoonFastPageCache.trimActionForLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }
}
