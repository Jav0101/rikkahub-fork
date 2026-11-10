package me.rerere.rikkahub.data.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** 压缩后的图片：字节、扩展名、MIME。三者必须一起换，否则服务商按错的格式解析会报错 */
data class CompressedImage(
    val bytes: ByteArray,
    val extension: String,
    val mimeType: String,
)

/**
 * 发送前的图片压缩：等比缩到长边上限，不裁剪、不放大。
 *
 * 只在导入时跑一次，压缩后的文件就是消息里实际发送的那份；原图不保留。
 * 动图（GIF / 动态 WebP）直接跳过——缩完只剩第一帧，不如不缩。
 */
object ImageCompressor {
    private const val JPEG_QUALITY = 85

    /** 长边低于这个值就不叫压缩了，直接拒绝，防止设置传错把图缩成缩略图 */
    private const val MIN_EDGE = 64

    fun compress(context: Context, uri: Uri, maxEdge: Int): CompressedImage? {
        if (maxEdge < MIN_EDGE) return null
        val resolver = context.contentResolver
        val mime = resolver.getType(uri)?.lowercase()

        // 先看文件头：动图跳过；顺便给 content:// 拿不到 MIME 的情况兜底
        val header = readHeader(context, uri) ?: return null
        if (isAnimated(header)) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        if (max(width, height) <= maxEdge) return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(width, height, maxEdge)
        }
        val decoded = resolver.openInputStream(uri)
            ?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: return null

        val oriented = applyOrientation(decoded, readOrientation(context, uri))
        val (targetWidth, targetHeight) = targetSize(oriented.width, oriented.height, maxEdge)
        val scaled = if (targetWidth == oriented.width && targetHeight == oriented.height) {
            oriented
        } else {
            Bitmap.createScaledBitmap(oriented, targetWidth, targetHeight, true)
        }

        // JPEG 一定没有透明；PNG/WebP/HEIC 可能有，逐像素确认后再决定编码格式。
        // 无脑走 JPEG 会把透明背景压成黑色，logo 和贴纸直接毁掉
        val jpegSource = mime in JPEG_MIMES || isJpeg(header)
        val transparent = !jpegSource && hasTransparency(scaled)
        val format = if (transparent) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val bytes = ByteArrayOutputStream().use { out ->
            scaled.compress(format, JPEG_QUALITY, out)
            out.toByteArray()
        }

        // 只回收自己创建的中间位图；scaled 和 oriented 可能是同一张
        if (scaled !== oriented) scaled.recycle()
        if (oriented !== decoded) oriented.recycle()
        decoded.recycle()

        return CompressedImage(
            bytes = bytes,
            extension = if (transparent) "png" else "jpg",
            mimeType = if (transparent) "image/png" else "image/jpeg",
        )
    }

    /**
     * 解码时的采样倍数：先把长边粗降到不超过目标的两倍，避免 8000×8000 的图直接 OOM。
     * 采样只按 2 的幂走，这是 BitmapFactory 唯一认的值。
     */
    internal fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        while (max(width / sample, height / sample) / 2 >= maxEdge) {
            sample *= 2
        }
        return sample
    }

    /** 等比缩到长边不超过 [maxEdge]，不裁剪、不放大 */
    internal fun targetSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        val longest = max(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toFloat() / longest
        return (width * scale).roundToInt().coerceAtLeast(1) to
            (height * scale).roundToInt().coerceAtLeast(1)
    }

    private val JPEG_MIMES = setOf("image/jpeg", "image/jpg")

    private fun readHeader(context: Context, uri: Uri): ByteArray? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(64)
            val read = input.read(buffer)
            if (read <= 0) null else buffer.copyOf(read)
        }
    }.getOrNull()

    private fun isJpeg(header: ByteArray): Boolean =
        header.size >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte()

    /** GIF 一定有动图可能；WebP 看容器里有没有 ANIM 块 */
    private fun isAnimated(header: ByteArray): Boolean {
        if (header.size >= 3 && String(header, 0, 3, Charsets.US_ASCII) == "GIF") return true
        if (header.size >= 12 &&
            String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(header, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) {
            return String(header, 0, header.size, Charsets.US_ASCII).contains("ANIM")
        }
        return false
    }

    private fun readOrientation(context: Context, uri: Uri): Int = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            ExifInterface(input).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    /** 手机照片常靠 EXIF 标记旋转，直接缩会躺倒；翻转（前置摄像头）也要一起摆正 */
    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { setScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { setRotate(180f) }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { setScale(1f, -1f) }
            ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply {
                setRotate(90f)
                postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { setRotate(90f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply {
                setRotate(-90f)
                postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { setRotate(-90f) }
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    private fun hasTransparency(bitmap: Bitmap): Boolean {
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (pixel in row) {
                if (pixel ushr 24 != 255) return true
            }
        }
        return false
    }
}
