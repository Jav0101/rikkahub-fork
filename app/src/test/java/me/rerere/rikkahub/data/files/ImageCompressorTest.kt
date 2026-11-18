package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 纯 JVM 单测：只测尺寸计算，不碰 Bitmap/解码。
 * 真正的像素处理要靠真机验证；这里守住「不放大、不裁剪、比例不变、长截图不被压扁」。
 */
class ImageCompressorTest {

    @Test
    fun `ordinary photo is limited by its long edge`() {
        assertEquals(600 to 600, ImageCompressor.targetSize(2000, 2000))
        assertEquals(600 to 450, ImageCompressor.targetSize(2000, 1500))
        assertEquals(450 to 600, ImageCompressor.targetSize(1500, 2000))
    }

    @Test
    fun `ratio of exactly two to one still counts as an ordinary photo`() {
        assertEquals(600 to 300, ImageCompressor.targetSize(1200, 600))
    }

    @Test
    fun `tall screenshot keeps its width so text survives`() {
        // 1000×3000 的聊天长截图：宽度不会掉到 200，长边被 1568 封顶
        assertEquals(523 to 1568, ImageCompressor.targetSize(1000, 3000))
        assertEquals(392 to 1568, ImageCompressor.targetSize(1000, 4000))
    }

    @Test
    fun `wide panorama follows the same short-edge rule`() {
        assertEquals(1568 to 392, ImageCompressor.targetSize(4000, 1000))
    }

    @Test
    fun `long screenshot already small enough is not upscaled`() {
        assertEquals(300 to 1200, ImageCompressor.targetSize(300, 1200))
    }

    @Test
    fun `images already within the limit are not upscaled`() {
        assertEquals(600 to 400, ImageCompressor.targetSize(600, 400))
        assertEquals(100 to 50, ImageCompressor.targetSize(100, 50))
    }

    @Test
    fun `every target keeps the aspect ratio`() {
        val cases = listOf(
            2000 to 1500, 1500 to 2000, 1000 to 3000,
            4000 to 1000, 1200 to 600, 3839 to 2159,
        )
        for ((w, h) in cases) {
            val (tw, th) = ImageCompressor.targetSize(w, h)
            val diff = abs(w.toDouble() / h - tw.toDouble() / th)
            assertTrue("$w×$h → $tw×$th，比例偏差 $diff", diff < 0.01)
        }
    }

    @Test
    fun `small images decode without subsampling`() {
        assertEquals(1, ImageCompressor.sampleSize(600, 600, 600))
        assertEquals(1, ImageCompressor.sampleSize(1200, 1200, 1568))
    }

    @Test
    fun `large images are subsampled before scaling`() {
        assertEquals(2, ImageCompressor.sampleSize(2000, 2000, 600))
        assertEquals(8, ImageCompressor.sampleSize(8000, 8000, 600))
        assertEquals(2, ImageCompressor.sampleSize(4000, 4000, 1568))
    }

    @Test
    fun `subsampling never overshoots the target`() {
        // 采样后的长边必须落在目标的两倍以内，再交给 createScaledBitmap 精缩
        for (edge in listOf(600, 1568)) {
            for (size in listOf(2000, 4000, 8000)) {
                val sample = ImageCompressor.sampleSize(size, size, edge)
                val decoded = size / sample
                assertTrue("size=$size edge=$edge sample=$sample decoded=$decoded", decoded <= edge * 2)
                assertTrue("size=$size edge=$edge sample=$sample decoded=$decoded", decoded >= edge)
            }
        }
    }
}
