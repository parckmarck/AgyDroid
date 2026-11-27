package io.evanescia.agydroid.feature.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import io.evanescia.agydroid.core.acp.client.SessionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Downscales user-selected gallery photos to `longEdge <= 1536px` and compresses them as JPEG
 * starting at quality `82` (stepping down if needed so raw bytes stay `<= 1 MB`) before Base64
 * encoding into ACP `session/prompt` `image` content blocks.
 */
object ChatImageProcessor {
    const val MAX_LONG_EDGE_PX: Int = 1536
    const val DEFAULT_JPEG_QUALITY: Int = 82
    const val MAX_RAW_IMAGE_BYTES: Int = 1024 * 1024 // 1 MB

    /**
     * Pure aspect-ratio scaling calculation (100% JVM unit-testable).
     */
    fun computeScaledDimensions(
        srcWidth: Int,
        srcHeight: Int,
        maxLongEdge: Int = MAX_LONG_EDGE_PX,
    ): Pair<Int, Int> {
        require(srcWidth > 0 && srcHeight > 0) { "Invalid image dimensions: ${srcWidth}x${srcHeight}" }
        val longEdge = max(srcWidth, srcHeight)
        if (longEdge <= maxLongEdge) {
            return srcWidth to srcHeight
        }
        val scale = maxLongEdge.toDouble() / longEdge.toDouble()
        val dstW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
        val dstH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
        return dstW to dstH
    }

    fun computePowerOfTwoSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): Int {
        var inSampleSize = 1
        if (srcHeight > targetHeight || srcWidth > targetWidth) {
            val halfHeight = srcHeight / 2
            val halfWidth = srcWidth / 2
            while ((halfHeight / inSampleSize) >= targetHeight && (halfWidth / inSampleSize) >= targetWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    suspend fun compressUriToAttachment(
        context: Context,
        uri: Uri,
    ): SessionRepository.ImageAttachmentPreview = withContext(Dispatchers.Default) {
        val displayName = resolveFileName(context, uri)

        // Pass 1: Read bounds without pixel allocation (`decodeStream` returns null by design when inJustDecodeBounds=true)
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = openUriStream(context, uri) ?: throw IOException("无法读取所选图片文件")
        boundsStream.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }

        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) {
            throw IOException("无法解码图片尺寸，文件可能损坏或格式不受支持")
        }

        val (targetW, targetH) = computeScaledDimensions(rawW, rawH, MAX_LONG_EDGE_PX)
        val sampleSize = computePowerOfTwoSampleSize(rawW, rawH, targetW, targetH)

        // Pass 2: Subsampled decode + exact bilinear resize
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = openUriStream(context, uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: throw IOException("解码图片像素失败")

        val scaledBitmap = if (decoded.width == targetW && decoded.height == targetH) {
            decoded
        } else {
            val resized = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            if (resized !== decoded) {
                decoded.recycle()
            }
            resized
        }

        try {
            val finalW = scaledBitmap.width
            val finalH = scaledBitmap.height
            val jpegBytes = encodeUnderByteLimit(scaledBitmap, MAX_RAW_IMAGE_BYTES)
            val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            SessionRepository.ImageAttachmentPreview(
                fileName = displayName,
                mimeType = "image/jpeg",
                width = finalW,
                height = finalH,
                compressedBytes = jpegBytes.size,
                base64Data = base64,
            )
        } finally {
            scaledBitmap.recycle()
        }
    }

    private fun encodeUnderByteLimit(bitmap: Bitmap, maxBytes: Int): ByteArray {
        val qualities = intArrayOf(DEFAULT_JPEG_QUALITY, 72, 60, 48, 36)
        var lastBytes = ByteArray(0)
        for (q in qualities) {
            val out = ByteArrayOutputStream(65536)
            bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)
            lastBytes = out.toByteArray()
            if (lastBytes.size <= maxBytes) {
                return lastBytes
            }
        }
        if (lastBytes.size > maxBytes) {
            throw IOException("压缩后图片仍超过 1 MB 上限 (${lastBytes.size / 1024} KB)，请选择分辨率较低的图片")
        }
        return lastBytes
    }

    private fun openUriStream(context: Context, uri: Uri): java.io.InputStream? =
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val filePath = uri.path ?: return null
            java.io.File(filePath).takeIf { it.isFile }?.inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
        }

    private fun resolveFileName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "image.jpg"
    }
}
