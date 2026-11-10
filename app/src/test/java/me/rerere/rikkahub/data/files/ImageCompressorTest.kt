package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯 JVM 单测：只测尺寸计算，不碰 Bitmap/解码。
 * 真正的像素处理要靠真机验证；这里守住"不放大、不裁剪、比例不变"这三条。
 */
class ImageCompressorTest {

    @Test
    fun `square image scales to the edge limit`() {
        assertEquals(600 to 600, ImageCompressor.targetSize(2000, 2000, 600))
    }

    @Test
    fun `landscape keeps its aspect ratio`() {
        assertEquals(600 to 450, ImageCompressor.targetSize(2000, 1500, 600))
        assertEquals(600 to 150, ImageCompressor.targetSize(4000, 1000, 600))
    }

    @Test
    fun `portrait keeps its aspect ratio`() {
        assertEquals(512 to 1024, ImageCompressor.targetSize(1000, 2000, 1024))
    }

    @Test
    fun `images already within the limit are not upscaled`() {
        assertEquals(600 to 400, ImageCompressor.targetSize(600, 400, 600))
        assertEquals(100 to 50, ImageCompressor.targetSize(100, 50, 600))
    }

    @Test
    fun `small images decode without subsampling`() {
        assertEquals(1, ImageCompressor.sampleSize(600, 600, 600))
        assertEquals(1, ImageCompressor.sampleSize(1000, 1000, 1024))
    }

    @Test
    fun `large images are subsampled before scaling`() {
        assertEquals(2, ImageCompressor.sampleSize(2000, 2000, 600))
        assertEquals(8, ImageCompressor.sampleSize(8000, 8000, 600))
        assertEquals(2, ImageCompressor.sampleSize(2048, 1024, 1024))
    }

    @Test
    fun `subsampling never overshoots the target`() {
        // 采样后的长边必须落在目标的两倍以内，再交给 createScaledBitmap 精缩
        for (edge in listOf(600, 1024)) {
            for (size in listOf(1200, 2000, 4000, 8000)) {
                val sample = ImageCompressor.sampleSize(size, size, edge)
                val decoded = size / sample
                assertTrue("size=$size edge=$edge sample=$sample decoded=$decoded", decoded <= edge * 2)
                assertTrue("size=$size edge=$edge sample=$sample decoded=$decoded", decoded >= edge)
            }
        }
    }
}
