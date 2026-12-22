package tachiyomi.data.source

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class BrowseCacheTest {

    @TempDir
    lateinit var tempDir: File

    private class TextFilter(name: String, state: String) : Filter.Text(name, state)
    private class CheckFilter(name: String, state: Boolean) : Filter.CheckBox(name, state)

    @Test
    fun `normalizes query and separates keys by filter hash`() {
        val k1 = BrowseCacheKey.of(1L, BrowseKind.SEARCH, "  One Piece  ", FilterList(), 1)
        val k2 = BrowseCacheKey.of(1L, BrowseKind.SEARCH, "one piece", FilterList(), 1)
        val k3 = BrowseCacheKey.of(1L, BrowseKind.SEARCH, "one piece", FilterList(CheckFilter("Completed", true)), 1)
        val k4 = BrowseCacheKey.of(1L, BrowseKind.SEARCH, "one piece", FilterList(TextFilter("Author", "Oda")), 1)

        k1.storageKey shouldBe k2.storageKey
        k1.storageKey shouldNotBe k3.storageKey
        k3.storageKey shouldNotBe k4.storageKey
    }

    @Test
    fun `persists atomically to disk and reads back across instances`() {
        var now = 1_000L
        val cache1 = BrowseCache(
            cacheDir = tempDir,
            nowMillis = { now },
        )
        val key = BrowseCacheKey.of(42L, BrowseKind.POPULAR, page = 1)
        cache1.put(key, samplePage("/m/1", "Title 1"))

        val jsonFiles = tempDir.listFiles()?.filter { it.name.endsWith(".json") }.orEmpty()
        val tmpFiles = tempDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        jsonFiles.size shouldBe 1
        tmpFiles.size shouldBe 0

        val cache2 = BrowseCache(
            cacheDir = tempDir,
            nowMillis = { now },
        )
        val loaded = cache2.get(key)
        loaded shouldNotBe null
        loaded!!.mangas.first().url shouldBe "/m/1"
        loaded.mangas.first().title shouldBe "Title 1"
    }

    @Test
    fun `respects TTL expiry and deletes expired or corrupt files`() {
        var now = 10_000L
        val cache = BrowseCache(
            cacheDir = tempDir,
            ttlMsProvider = { 5_000L },
            nowMillis = { now },
        )
        val key = BrowseCacheKey.of(7L, BrowseKind.LATEST, page = 1)
        cache.put(key, samplePage("/m/expired", "Old"))

        now += 4_999L
        cache.get(key) shouldNotBe null

        now += 2L
        cache.get(key) shouldBe null

        // Corrupt JSON file cleanup
        val corruptFile = File(tempDir, "${key.storageKey}.json")
        corruptFile.writeText("{not-valid-json")
        cache.get(key) shouldBe null
        corruptFile.exists() shouldBe false
    }

    @Test
    fun `prunes disk cache down to 75 percent and evicts by source`() {
        var now = 1_000L
        val cache = BrowseCache(
            cacheDir = tempDir,
            maxDiskEntriesProvider = { 8 },
            nowMillis = { now },
        )
        repeat(9) { idx ->
            now += 100L
            val sourceId = if (idx < 3) 10L else 20L
            val key = BrowseCacheKey.of(sourceId, BrowseKind.POPULAR, page = idx + 1)
            cache.put(key, samplePage("/m/$idx", "T$idx"))
            File(tempDir, "${key.storageKey}.json").setLastModified(now)
        }

        // 8 * 0.75 = 6 files remaining after exceeding 8
        val remaining = tempDir.listFiles()?.count { it.name.endsWith(".json") } ?: 0
        remaining shouldBe 6

        cache.evictSource(20L)
        tempDir.listFiles()?.count { it.name.endsWith(".json") } shouldBe 0
    }

    @Test
    fun `prunes disk cache by byte size when max disk entries is unlimited`() {
        var now = 1_000L
        val probeDir = File(tempDir, "probe").apply { mkdirs() }
        val probeCache = BrowseCache(cacheDir = probeDir, nowMillis = { now })
        val probeKey = BrowseCacheKey.of(1L, BrowseKind.POPULAR, page = 0)
        probeCache.put(probeKey, samplePage("/m/0", "T0"))
        val entryBytes = File(probeDir, "${probeKey.storageKey}.json").length()

        // Allow ~4 entries by byte size, unlimited entries (0)
        val maxBytes = entryBytes * 4L
        val targetDir = File(tempDir, "sized").apply { mkdirs() }
        val cache = BrowseCache(
            cacheDir = targetDir,
            maxDiskEntriesProvider = { 0 },
            maxDiskBytesProvider = { maxBytes },
            nowMillis = { now },
        )

        // Insert 5 files so the final write exceeds maxBytes and triggers pruning down to 75% (3 entries)
        repeat(5) { idx ->
            now += 1_000L
            val key = BrowseCacheKey.of(1L, BrowseKind.POPULAR, page = idx + 1)
            cache.put(key, samplePage("/m/$idx", "T$idx"))
            File(targetDir, "${key.storageKey}.json").setLastModified(now)
        }

        // Pruning targets 75% of maxBytes (~3 entries)
        val remainingFiles = targetDir.listFiles()?.filter { it.name.endsWith(".json") }.orEmpty()
        (remainingFiles.sumOf { it.length() } <= (maxBytes * 0.75).toLong()) shouldBe true
        (remainingFiles.size < 5) shouldBe true
        // Oldest entry (page 1) should be gone; newest entry (page 5) should remain
        val oldestKey = BrowseCacheKey.of(1L, BrowseKind.POPULAR, page = 1)
        val newestKey = BrowseCacheKey.of(1L, BrowseKind.POPULAR, page = 5)
        File(targetDir, "${oldestKey.storageKey}.json").exists() shouldBe false
        File(targetDir, "${newestKey.storageKey}.json").exists() shouldBe true
    }

    @Test
    fun `never expires entries when ttlMsProvider returns negative value`() {
        var now = 1_000L
        val cache = BrowseCache(
            cacheDir = tempDir,
            ttlMsProvider = { -1L },
            nowMillis = { now },
        )
        val key = BrowseCacheKey.of(99L, BrowseKind.SEARCH, query = "evergreen", page = 1)
        cache.put(key, samplePage("/m/forever", "Evergreen"))

        // Advance 10 years
        now += 10L * 365L * 24L * 60L * 60L * 1000L
        cache.get(key) shouldNotBe null

        // Reload from disk with a fresh instance
        val reloaded = BrowseCache(
            cacheDir = tempDir,
            ttlMsProvider = { -1L },
            nowMillis = { now },
        )
        reloaded.get(key)?.mangas?.firstOrNull()?.url shouldBe "/m/forever"
    }

    private fun samplePage(url: String, title: String) = MangasPage(
        mangas = listOf(
            SManga.create().also {
                it.url = url
                it.title = title
                it.thumbnail_url = "https://example.com$url.jpg"
            },
        ),
        hasNextPage = true,
    )
}
