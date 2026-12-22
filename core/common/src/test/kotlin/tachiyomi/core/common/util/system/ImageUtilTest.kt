package tachiyomi.core.common.util.system

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class ImageUtilTest {

    private val originalThreshold = ImageUtil.hardwareBitmapThreshold

    @AfterEach
    fun tearDown() {
        ImageUtil.hardwareBitmapThreshold = originalThreshold
    }

    @Test
    fun `canUseHardwareBitmap rejects non-positive dimensions and zero threshold`() {
        ImageUtil.hardwareBitmapThreshold = 4096

        ImageUtil.canUseHardwareBitmap(0, 0) shouldBe false
        ImageUtil.canUseHardwareBitmap(-1, -1) shouldBe false
        ImageUtil.canUseHardwareBitmap(100, 0) shouldBe false
        ImageUtil.canUseHardwareBitmap(0, 100) shouldBe false
        ImageUtil.canUseHardwareBitmap(1000, 2000) shouldBe true
        ImageUtil.canUseHardwareBitmap(5000, 2000) shouldBe false

        ImageUtil.hardwareBitmapThreshold = 0
        ImageUtil.canUseHardwareBitmap(100, 100) shouldBe false
        ImageUtil.canUseHardwareBitmap(1000, 2000) shouldBe false
    }
}
