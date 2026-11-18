package me.rerere.rikkahub.data.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import me.rerere.common.android.Logging
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 压缩后的图片：字节、扩展名、MIME。三者必须一起换，否则服务商按错的格式解析会报错 */
data class CompressedImage(
    val bytes: ByteArray,
    val extension: String,
    val mimeType: String,
)

/**
 * 发送前的图片压缩：等比缩小，不裁剪、不放大。
 *
 * 尺寸规则分两种，因为「长边」对长截图不公平：
 * - 普通照片（长宽比不超过 2:1）按长边 [NORMAL_LONG_EDGE] 缩——图越大越费 token，够看就行；
 * - 长截图（比例超过 2:1）改按短边 [LONG_SHORT_EDGE] 缩，长边只封顶 [LONG_LONG_EDGE]。
 *   文字是横排的，宽度方向留多少像素才决定能不能看清；只卡长边会把一行字压成十几个像素。
 *
 * 只在导入时跑一次，压缩后的文件就是消息里实际发送的那份；原图不保留。
 * 动图（GIF / 动态 WebP）直接跳过——缩完只剩第一帧，不如不缩。
 */
object ImageCompressor {
    private const val JPEG_QUALITY = 85

    /** 普通照片的长边上限 */
    private const val NORMAL_LONG_EDGE = 600

    /** 长截图的短边上限（也就是宽度方向保留多少像素） */
    private const val LONG_SHORT_EDGE = 600

    /** 长截图的长边封顶：多数模型服务端自己也会缩到 1568，传更大只是白费流量 */
    private const val LONG_LONG_EDGE = 1568

    /** 长宽比超过这个值就按长截图处理 */
    private const val LONG_RATIO = 2

    fun compress(context: Context, uri: Uri): CompressedImage? {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri)?.lowercase()

        // 先看文件头：动图跳过；顺便给 content:// 拿不到 MIME 的情况兜底
        val header = readHeader(context, uri)
        if (header == null) {
            log("跳过压缩：读不出文件头 ${label(uri)}")
            return null
        }
        if (isAnimated(header)) {
            log("跳过压缩：动图 ${label(uri)}")
            return null
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // 只读尺寸模式下 decodeStream 按设计返回 null，宽高只写进 bounds。
        // 早先这里拿返回值判空，于是每张图都在这一步被判成“读不出来”，压缩从未真正跑过
        runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) {
            log("跳过压缩：读不出尺寸（文件打不开或格式不支持）${label(uri)}")
            return null
        }
        val (plannedWidth, plannedHeight) = targetSize(width, height)
        if (plannedWidth == width && plannedHeight == height) {
            log("跳过压缩：${width}×${height} 已在限值内")
            return null
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(width, height, max(plannedWidth, plannedHeight))
        }
        val decoded = runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }.getOrNull()
        if (decoded == null) {
            log("跳过压缩：解码失败 ${label(uri)}")
            return null
        }

        val oriented = applyOrientation(decoded, readOrientation(context, uri))
        // EXIF 摆正后尺寸才是用户眼里的宽高，日志和等比计算都用它
        val sourceWidth = oriented.width
        val sourceHeight = oriented.height
        val (targetWidth, targetHeight) = targetSize(sourceWidth, sourceHeight)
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

        log(
            "压缩 ${label(uri)}：$sourceWidth×$sourceHeight → $targetWidth×$targetHeight，" +
                "${bytes.size / 1024}KB" + if (transparent) "（含透明，PNG）" else ""
        )

        return CompressedImage(
            bytes = bytes,
            extension = if (transparent) "png" else "jpg",
            mimeType = if (transparent) "image/png" else "image/jpeg",
        )
    }

    private const val TAG = "ImageCompressor"

    private fun log(message: String) = Logging.log(TAG, message)

    /** 日志里不打印整条 content:// 地址，只留文件名的尾巴 */
    private fun label(uri: Uri): String = uri.lastPathSegment ?: uri.toString()

    /**
     * 解码时的采样倍数：先把长边粗降到不超过目标的两倍，避免 8000×8000 的图直接 OOM。
     * 采样只按 2 的幂走，这是 BitmapFactory 唯一认的值。
     */
    internal fun sampleSize(width: Int, height: Int, targetEdge: Int): Int {
        var sample = 1
        while (max(width / sample, height / sample) / 2 >= targetEdge) {
            sample *= 2
        }
        return sample
    }

    /**
     * 等比缩到限值内，不裁剪、不放大。
     *
     * 普通照片卡长边；长截图卡短边、长边只封顶。返回原尺寸表示不需要压缩。
     */
    internal fun targetSize(width: Int, height: Int): Pair<Int, Int> {
        val longest = max(width, height)
        val shortest = min(width, height)
        val scale = if (longest > shortest * LONG_RATIO) {
            minOf(
                LONG_SHORT_EDGE.toFloat() / shortest,
                LONG_LONG_EDGE.toFloat() / longest,
            )
        } else {
            NORMAL_LONG_EDGE.toFloat() / longest
        }
        if (scale >= 1f) return width to height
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
