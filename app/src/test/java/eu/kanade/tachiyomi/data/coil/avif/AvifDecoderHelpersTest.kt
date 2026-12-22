package eu.kanade.tachiyomi.data.coil.avif

import coil3.request.Options
import coil3.size.Dimension
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.Size
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AvifDecoderHelpersTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `isAvifFileType detects avif, avis, and mif1 compatible brands`() {
        val avifHeader = buildFtypHeader(major = "avif")
        val avisHeader = buildFtypHeader(major = "avis")
        val mif1WithAvif = buildFtypHeader(major = "mif1", compatible = listOf("heic", "avif"))
        val msf1WithAvis = buildFtypHeader(major = "msf1", compatible = listOf("avis"))
        val jpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

        AvifImageDecoder.isAvifFileType(avifHeader) shouldBe true
        AvifImageDecoder.isAvifFileType(avisHeader) shouldBe true
        AvifImageDecoder.isAvifFileType(mif1WithAvif) shouldBe true
        AvifImageDecoder.isAvifFileType(msf1WithAvis) shouldBe true
        AvifImageDecoder.isAvifFileType(jpegHeader) shouldBe false
    }

    @Test
    fun `aspectPreservingDstSize clamps upscaling under INEXACT precision`() {
        val (w, h) = aspectPreservingDstSize(
            srcWidth = 200,
            srcHeight = 400,
            size = Size(Dimension.Pixels(600), Dimension.Pixels(600)),
            scale = Scale.FIT,
            precision = Precision.INEXACT,
            maxSize = Size(Dimension.Pixels(4096), Dimension.Pixels(4096)),
        )
        w shouldBe 200
        h shouldBe 400

        val (downW, downH) = aspectPreservingDstSize(
            srcWidth = 1000,
            srcHeight = 2000,
            size = Size(Dimension.Pixels(500), Dimension.Pixels(500)),
            scale = Scale.FIT,
            precision = Precision.INEXACT,
            maxSize = Size(Dimension.Pixels(4096), Dimension.Pixels(4096)),
        )
        downW shouldBe 250
        downH shouldBe 500
    }

    @Test
    fun `resolveAvifAnimatedDecodeSize avoids overflow and clamps ultra-wide images`() {
        val fits = resolveAvifAnimatedDecodeSize(
            width = 100,
            height = 100,
            frameCount = 4,
            bytesPerPixel = 4,
            memoryBudgetBytes = 10L * 1024L * 1024L,
        )
        fits shouldBe (100 to 100)

        val scaled = resolveAvifAnimatedDecodeSize(
            width = 20_000,
            height = 1_000,
            frameCount = 8,
            bytesPerPixel = 4,
            memoryBudgetBytes = 16L * 1024L * 1024L,
            allowDownsampling = true,
        )!!
        val maxPixelsPerFrame = (16L * 1024L * 1024L) / 8L / 4L
        (scaled.first.toLong() * scaled.second.toLong() <= maxPixelsPerFrame) shouldBe true
        scaled.first shouldBeLessThanOrEqual 20_000

        val rejected = resolveAvifAnimatedDecodeSize(
            width = 4_000,
            height = 4_000,
            frameCount = 8,
            bytesPerPixel = 4,
            memoryBudgetBytes = 16L * 1024L * 1024L,
            allowDownsampling = false,
        )
        rejected shouldBe null
    }

    @Test
    fun `AvifAnimationDeviceProfile computes expected budgets across RAM tiers`() {
        val lowRam = AvifAnimationDeviceProfile(2L * AVIF_GIB, 256L * AVIF_MIB, isLowRam = true)
        lowRam.recommendedMemoryLimitMb shouldBe 16

        val fourGb = AvifAnimationDeviceProfile(4L * AVIF_GIB, 512L * AVIF_MIB, isLowRam = false)
        fourGb.recommendedMemoryLimitMb shouldBe 80

        val eightGb = AvifAnimationDeviceProfile(8L * AVIF_GIB, 512L * AVIF_MIB, isLowRam = false)
        eightGb.recommendedMemoryLimitMb shouldBe 128

        val sixteenGb = AvifAnimationDeviceProfile(16L * AVIF_GIB, 512L * AVIF_MIB, isLowRam = false)
        sixteenGb.recommendedMemoryLimitMb shouldBe 256
    }

    @Test
    fun `readSourceToBufferOrTempFile keeps small streams in direct ByteBuffer and spills large streams`() {
        val smallPayload = ByteArray(1024) { (it % 127).toByte() }
        val smallResult = AvifImageDecoder.readSourceToBufferOrTempFile(
            source = Buffer().write(smallPayload),
            cacheDir = tempDir,
            maxDirectBytes = 4096L,
        )
        smallResult.buffer.isDirect shouldBe true
        smallResult.buffer.remaining() shouldBe smallPayload.size
        smallResult.tempFile shouldBe null
        val smallOut = ByteArray(smallPayload.size)
        smallResult.buffer.get(smallOut)
        smallOut shouldBe smallPayload

        val largePayload = ByteArray(8192) { (it % 97).toByte() }
        val largeResult = AvifImageDecoder.readSourceToBufferOrTempFile(
            source = Buffer().write(largePayload),
            cacheDir = tempDir,
            maxDirectBytes = 4096L,
        )
        try {
            largeResult.tempFile shouldNotBe null
            largeResult.tempFile!!.exists() shouldBe true
            largeResult.buffer.remaining() shouldBe largePayload.size
        } finally {
            largeResult.tempFile?.delete()
        }
    }

    @Test
    fun `chooseThreadCount uses 1 thread for small thumbnails and DECODER_THREADS for original pages`() {
        val thumbOptions = Options(
            context = mockk(relaxed = true),
            size = Size(Dimension.Pixels(360), Dimension.Pixels(540)),
        )
        val originalOptions = Options(
            context = mockk(relaxed = true),
            size = Size.ORIGINAL,
        )
        AvifImageDecoder.chooseThreadCount(thumbOptions) shouldBe 1
        AvifImageDecoder.chooseThreadCount(originalOptions) shouldBe AvifImageDecoder.DECODER_THREADS
    }

    private fun buildFtypHeader(major: String, compatible: List<String> = emptyList()): ByteArray {
        val totalSize = 16 + compatible.size * 4
        val out = ByteArray(totalSize)
        out[0] = ((totalSize ushr 24) and 0xFF).toByte()
        out[1] = ((totalSize ushr 16) and 0xFF).toByte()
        out[2] = ((totalSize ushr 8) and 0xFF).toByte()
        out[3] = (totalSize and 0xFF).toByte()
        "ftyp".toByteArray().copyInto(out, 4)
        major.toByteArray().copyInto(out, 8)
        compatible.forEachIndexed { idx, brand ->
            brand.toByteArray().copyInto(out, 16 + idx * 4)
        }
        return out
    }
}
