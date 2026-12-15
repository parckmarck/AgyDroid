package io.evanescia.agydroid.core.device

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Computes aspect-ratio downscaling (`maxLongEdge = 1280` WebP quality `78`, purely in memory,
 * never touching disk) and maps model-space coordinates back to physical/logical screen pixels.
 *
 * Viewport invariants:
 * 1. Non-default `maxLongEdgePx` viewports (e.g. `640` -> `288x640` on `1080x2400`) are preserved
 *    across subsequent foreground window checks and inputs;
 * 2. If screen resolution or orientation (`rotationDegrees`) changes after an observation frame was
 *    captured, stale coordinates are rejected (`STALE_VIEWPORT`) until a fresh observation is taken.
 */
class DisplayScaler(
    val maxLongEdgePx: Int = DEFAULT_MAX_LONG_EDGE_PX,
    private val transcoder: ImageTranscoder = AndroidBitmapWebpTranscoder,
) {
    data class ScaleViewport(
        val physicalWidth: Int,
        val physicalHeight: Int,
        val scaledWidth: Int,
        val scaledHeight: Int,
        val rotationDegrees: Int = 0,
    ) {
        val scaleX: Double get() = physicalWidth.toDouble() / scaledWidth.toDouble()
        val scaleY: Double get() = physicalHeight.toDouble() / scaledHeight.toDouble()
        val isLandscape: Boolean get() = physicalWidth > physicalHeight

        fun matchesPhysicalGeometry(width: Int, height: Int, rotationDeg: Int): Boolean =
            physicalWidth == width &&
                physicalHeight == height &&
                rotationDegrees == normalizeRotation(rotationDeg)

        fun toPhysicalPoint(
            scaledX: Int,
            scaledY: Int,
            rejectOutOfBounds: Boolean = false,
        ): Pair<Int, Int> {
            if (rejectOutOfBounds && (scaledX < 0 || scaledX >= scaledWidth || scaledY < 0 || scaledY >= scaledHeight)) {
                throw DeviceControlException(
                    errorCode = "OUT_OF_WINDOW_BOUNDS",
                    message = "Scaled coordinate ($scaledX, $scaledY) is outside viewport bounds [0,0][${scaledWidth},${scaledHeight}]",
                )
            }
            val clampedX = scaledX.coerceIn(0, scaledWidth)
            val clampedY = scaledY.coerceIn(0, scaledHeight)
            val physX = (clampedX * scaleX).roundToInt().coerceIn(0, (physicalWidth - 1).coerceAtLeast(0))
            val physY = (clampedY * scaleY).roundToInt().coerceIn(0, (physicalHeight - 1).coerceAtLeast(0))
            return physX to physY
        }

        fun toScaledPoint(physicalX: Int, physicalY: Int): Pair<Int, Int> {
            val clampedX = physicalX.coerceIn(0, (physicalWidth - 1).coerceAtLeast(0))
            val clampedY = physicalY.coerceIn(0, (physicalHeight - 1).coerceAtLeast(0))
            val scX = (clampedX / scaleX).roundToInt().coerceIn(0, (scaledWidth - 1).coerceAtLeast(0))
            val scY = (clampedY / scaleY).roundToInt().coerceIn(0, (scaledHeight - 1).coerceAtLeast(0))
            return scX to scY
        }
    }

    data class TranscodedWebpFrame(
        val webpBytes: ByteArray,
        val viewport: ScaleViewport,
        val appliedVisibleBounds: DeviceController.WindowBounds? = null,
    )

    fun interface ImageTranscoder {
        fun transcodeToScaledWebp(
            rawImageBytes: ByteArray,
            targetLongEdgePx: Int,
            webpQuality: Int,
            rotationDegrees: Int,
            viewportComputer: (Int, Int, Int) -> ScaleViewport,
        ): TranscodedWebpFrame

        fun transcodeToScaledWebpMasked(
            rawImageBytes: ByteArray,
            targetLongEdgePx: Int,
            webpQuality: Int,
            rotationDegrees: Int,
            visibleBounds: DeviceController.WindowBounds?,
            occludingBounds: List<DeviceController.WindowBounds>,
            viewportComputer: (Int, Int, Int) -> ScaleViewport,
        ): TranscodedWebpFrame = transcodeToScaledWebp(
            rawImageBytes = rawImageBytes,
            targetLongEdgePx = targetLongEdgePx,
            webpQuality = webpQuality,
            rotationDegrees = rotationDegrees,
            viewportComputer = viewportComputer,
        ).copy(appliedVisibleBounds = visibleBounds)
    }

    @Volatile
    var latestViewport: ScaleViewport? = null
        private set

    fun updateLatestViewport(viewport: ScaleViewport): ScaleViewport {
        latestViewport = viewport
        return viewport
    }

    fun clearLatestViewport() {
        latestViewport = null
    }

    fun computeViewport(
        physicalWidth: Int,
        physicalHeight: Int,
        rotationDegrees: Int = 0,
        overrideMaxLongEdgePx: Int = maxLongEdgePx,
    ): ScaleViewport {
        require(physicalWidth > 0 && physicalHeight > 0) { "Screen dimensions must be positive" }
        val ceiling = overrideMaxLongEdgePx.coerceIn(MIN_LONG_EDGE_PX, DEFAULT_MAX_LONG_EDGE_PX)
        val longEdge = max(physicalWidth, physicalHeight)
        if (longEdge <= ceiling) {
            return ScaleViewport(
                physicalWidth = physicalWidth,
                physicalHeight = physicalHeight,
                scaledWidth = physicalWidth,
                scaledHeight = physicalHeight,
                rotationDegrees = normalizeRotation(rotationDegrees),
            )
        }
        val ratio = ceiling.toDouble() / longEdge.toDouble()
        val scaledW = (physicalWidth * ratio).roundToInt().coerceAtLeast(1)
        val scaledH = (physicalHeight * ratio).roundToInt().coerceAtLeast(1)
        return ScaleViewport(
            physicalWidth = physicalWidth,
            physicalHeight = physicalHeight,
            scaledWidth = scaledW,
            scaledHeight = scaledH,
            rotationDegrees = normalizeRotation(rotationDegrees),
        )
    }

    /**
     * Resolves tool input coordinates (`scaled` or `physical`) against [referenceViewport] (or [latestViewport]).
     * Rejects stale coordinates with `STALE_VIEWPORT` whenever live display dimensions or rotation
     * no longer match the observed frame's geometry.
     */
    fun resolveToPhysicalPoint(
        inputX: Int,
        inputY: Int,
        coordinateSpace: String = COORDINATE_SPACE_SCALED,
        liveDisplaySize: Pair<Int, Int>? = null,
        liveRotationDegrees: Int = 0,
        referenceViewport: ScaleViewport? = latestViewport,
        rejectOutOfBounds: Boolean = true,
    ): Pair<Int, Int> {
        val normRot = normalizeRotation(liveRotationDegrees)

        if (referenceViewport != null &&
            liveDisplaySize != null &&
            liveDisplaySize.first > 0 &&
            liveDisplaySize.second > 0 &&
            !referenceViewport.matchesPhysicalGeometry(liveDisplaySize.first, liveDisplaySize.second, normRot)
        ) {
            clearLatestViewport()
            throw DeviceControlException(
                errorCode = "STALE_VIEWPORT",
                message = "Display geometry changed from ${referenceViewport.physicalWidth}x${referenceViewport.physicalHeight}@${referenceViewport.rotationDegrees}deg to ${liveDisplaySize.first}x${liveDisplaySize.second}@${normRot}deg; previous coordinates are invalid. Capture a fresh device_screenshot or device_ui_tree first.",
            )
        }

        if (coordinateSpace.equals(COORDINATE_SPACE_PHYSICAL, ignoreCase = true)) {
            val w = liveDisplaySize?.first ?: referenceViewport?.physicalWidth
            val h = liveDisplaySize?.second ?: referenceViewport?.physicalHeight
            if (w != null && h != null && w > 0 && h > 0) {
                if (rejectOutOfBounds && (inputX < 0 || inputX >= w || inputY < 0 || inputY >= h)) {
                    throw DeviceControlException(
                        errorCode = "OUT_OF_WINDOW_BOUNDS",
                        message = "Physical coordinate ($inputX, $inputY) is outside display bounds [0,0][$w,$h]",
                    )
                }
                return inputX.coerceIn(0, w - 1) to inputY.coerceIn(0, h - 1)
            }
            if (rejectOutOfBounds && (inputX < 0 || inputY < 0)) {
                throw DeviceControlException(
                    errorCode = "OUT_OF_WINDOW_BOUNDS",
                    message = "Negative physical coordinate ($inputX, $inputY) is out of bounds",
                )
            }
            return inputX.coerceAtLeast(0) to inputY.coerceAtLeast(0)
        }

        val activeVp = referenceViewport ?: throw DeviceControlException(
            errorCode = "VIEWPORT_UNINITIALIZED",
            message = "No display viewport available yet; call device_screenshot or device_ui_tree first",
        )

        return activeVp.toPhysicalPoint(inputX, inputY, rejectOutOfBounds = rejectOutOfBounds)
    }

    /**
     * Decodes raw PNG screenshot bytes in memory, masks any pixels outside [visibleBounds] or inside
     * [occludingBounds], downscales proportionally to `<= targetLongEdgePx`, encodes as WebP (`quality = 78`),
     * optionally commits [latestViewport], and releases native bitmaps immediately.
     */
    fun transcodePngScreenshotInMemory(
        rawPngBytes: ByteArray,
        rotationDegrees: Int = 0,
        targetLongEdgePx: Int = maxLongEdgePx,
        webpQuality: Int = DEFAULT_WEBP_QUALITY,
        commitViewport: Boolean = true,
        visibleBounds: DeviceController.WindowBounds? = null,
        occludingBounds: List<DeviceController.WindowBounds> = emptyList(),
    ): TranscodedWebpFrame {
        if (!hasPngMagicHeader(rawPngBytes)) {
            throw DeviceControlException(
                errorCode = "FLAG_SECURE_PROTECTED",
                message = "Screenshot stream is empty or lacks valid PNG header (window may set FLAG_SECURE)",
            )
        }
        val ceiling = targetLongEdgePx.coerceIn(MIN_LONG_EDGE_PX, DEFAULT_MAX_LONG_EDGE_PX)
        val frame = transcoder.transcodeToScaledWebpMasked(
            rawImageBytes = rawPngBytes,
            targetLongEdgePx = ceiling,
            webpQuality = webpQuality.coerceIn(30, 95),
            rotationDegrees = normalizeRotation(rotationDegrees),
            visibleBounds = visibleBounds,
            occludingBounds = occludingBounds,
        ) { physW, physH, rot ->
            computeViewport(
                physicalWidth = physW,
                physicalHeight = physH,
                rotationDegrees = rot,
                overrideMaxLongEdgePx = ceiling,
            )
        }
        if (commitViewport) {
            updateLatestViewport(frame.viewport)
        }
        return frame
    }

    /** Consumes a mutable software bitmap, including on encode failure. */
    fun transcodeBitmapScreenshotInMemory(
        bitmap: Bitmap,
        rotationDegrees: Int = 0,
        targetLongEdgePx: Int = maxLongEdgePx,
        commitViewport: Boolean = true,
        visibleBounds: DeviceController.WindowBounds? = null,
        occludingBounds: List<DeviceController.WindowBounds> = emptyList(),
    ): TranscodedWebpFrame = try {
        val viewport = computeViewport(bitmap.width, bitmap.height, rotationDegrees, targetLongEdgePx)
        // Mask source pixels before filtering so interpolation cannot expose occluded edges.
        AndroidBitmapWebpTranscoder.applyApprovedWindowMaskInPlace(bitmap, viewport, visibleBounds, occludingBounds)
        AndroidBitmapWebpTranscoder.encode(bitmap, viewport, DEFAULT_WEBP_QUALITY, visibleBounds, occludingBounds)
            .also { if (commitViewport) updateLatestViewport(it.viewport) }
    } finally {
        if (!bitmap.isRecycled) bitmap.recycle()
    }

    object AndroidBitmapWebpTranscoder : ImageTranscoder {
        override fun transcodeToScaledWebp(
            rawImageBytes: ByteArray,
            targetLongEdgePx: Int,
            webpQuality: Int,
            rotationDegrees: Int,
            viewportComputer: (Int, Int, Int) -> ScaleViewport,
        ): TranscodedWebpFrame = transcodeToScaledWebpMasked(
            rawImageBytes = rawImageBytes,
            targetLongEdgePx = targetLongEdgePx,
            webpQuality = webpQuality,
            rotationDegrees = rotationDegrees,
            visibleBounds = null,
            occludingBounds = emptyList(),
            viewportComputer = viewportComputer,
        )

        override fun transcodeToScaledWebpMasked(
            rawImageBytes: ByteArray,
            targetLongEdgePx: Int,
            webpQuality: Int,
            rotationDegrees: Int,
            visibleBounds: DeviceController.WindowBounds?,
            occludingBounds: List<DeviceController.WindowBounds>,
            viewportComputer: (Int, Int, Int) -> ScaleViewport,
        ): TranscodedWebpFrame {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size, boundsOpts)
            val srcW = boundsOpts.outWidth
            val srcH = boundsOpts.outHeight
            if (srcW <= 0 || srcH <= 0) {
                throw DeviceControlException(
                    errorCode = "FLAG_SECURE_PROTECTED",
                    message = "Failed to decode screenshot dimensions (protected FLAG_SECURE surface or invalid frame)",
                )
            }

            val viewport = viewportComputer(srcW, srcH, rotationDegrees)
            val sampleSize = computePowerOfTwoSampleSize(srcW, srcH, viewport.scaledWidth, viewport.scaledHeight)

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = true
            }
            val decodedRaw = BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size, decodeOpts)
                ?: throw DeviceControlException(
                    errorCode = "SCREENSHOT_DECODE_FAILED",
                    message = "Failed to decode screenshot pixels in memory",
                )

            return try {
                applyApprovedWindowMaskInPlace(decodedRaw, viewport, visibleBounds, occludingBounds)
                encode(decodedRaw, viewport, webpQuality, visibleBounds, occludingBounds)
            } finally {
                if (!decodedRaw.isRecycled) decodedRaw.recycle()
            }
        }

        internal fun encode(
            decodedRaw: Bitmap,
            viewport: ScaleViewport,
            webpQuality: Int,
            visibleBounds: DeviceController.WindowBounds?,
            occludingBounds: List<DeviceController.WindowBounds>,
        ): TranscodedWebpFrame {
            val scaledBitmap = if (decodedRaw.width == viewport.scaledWidth && decodedRaw.height == viewport.scaledHeight) {
                if (decodedRaw.isMutable) {
                    decodedRaw
                } else {
                    val copy = decodedRaw.copy(Bitmap.Config.ARGB_8888, true)
                    decodedRaw.recycle()
                    copy
                }
            } else {
                val resized = Bitmap.createScaledBitmap(decodedRaw, viewport.scaledWidth, viewport.scaledHeight, true)
                if (resized !== decodedRaw) {
                    decodedRaw.recycle()
                }
                if (resized.isMutable) {
                    resized
                } else {
                    val copy = resized.copy(Bitmap.Config.ARGB_8888, true)
                    resized.recycle()
                    copy
                }
            }

            try {
                applyApprovedWindowMaskInPlace(
                    bitmap = scaledBitmap,
                    viewport = viewport,
                    visibleBounds = visibleBounds,
                    occludingBounds = occludingBounds,
                )
                val out = ByteArrayOutputStream(96 * 1024)
                val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                val ok = scaledBitmap.compress(format, webpQuality, out)
                if (!ok) {
                    throw DeviceControlException(
                        errorCode = "WEBP_ENCODE_FAILED",
                        message = "Bitmap WebP compression returned false",
                    )
                }
                return TranscodedWebpFrame(
                    webpBytes = out.toByteArray(),
                    viewport = viewport,
                    appliedVisibleBounds = visibleBounds,
                )
            } finally {
                scaledBitmap.recycle()
            }
        }

        internal fun applyApprovedWindowMaskInPlace(
            bitmap: Bitmap,
            viewport: ScaleViewport,
            visibleBounds: DeviceController.WindowBounds?,
            occludingBounds: List<DeviceController.WindowBounds>,
        ) {
            val rects = computeMaskRectanglesInTargetSpace(
                targetWidth = bitmap.width,
                targetHeight = bitmap.height,
                viewport = viewport,
                visibleBounds = visibleBounds,
                occludingBounds = occludingBounds,
            )
            if (rects.isEmpty()) return
            val canvas = Canvas(bitmap)
            val maskPaint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.FILL
            }
            for (r in rects) {
                canvas.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), maskPaint)
            }
        }

        private fun computePowerOfTwoSampleSize(
            srcWidth: Int,
            srcHeight: Int,
            targetWidth: Int,
            targetHeight: Int,
        ): Int {
            var inSampleSize = 1
            if (srcHeight > targetHeight || srcWidth > targetWidth) {
                val halfH = srcHeight / 2
                val halfW = srcWidth / 2
                while ((halfH / inSampleSize) >= targetHeight && (halfW / inSampleSize) >= targetWidth) {
                    inSampleSize *= 2
                }
            }
            return inSampleSize
        }
    }

    companion object {
        const val MIN_LONG_EDGE_PX = 320
        const val DEFAULT_MAX_LONG_EDGE_PX = 1280
        const val DEFAULT_WEBP_QUALITY = 78
        const val COORDINATE_SPACE_SCALED = "scaled"
        const val COORDINATE_SPACE_PHYSICAL = "physical"

        private val PNG_MAGIC = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )

        fun hasPngMagicHeader(bytes: ByteArray): Boolean {
            if (bytes.size < 24) return false
            for (i in PNG_MAGIC.indices) {
                if (bytes[i] != PNG_MAGIC[i]) return false
            }
            return true
        }

        fun readPngDimensionsFromHeader(bytes: ByteArray): Pair<Int, Int>? {
            if (!hasPngMagicHeader(bytes)) return null
            if (bytes[12] != 'I'.code.toByte() ||
                bytes[13] != 'H'.code.toByte() ||
                bytes[14] != 'D'.code.toByte() ||
                bytes[15] != 'R'.code.toByte()
            ) {
                return null
            }
            val width = ((bytes[16].toInt() and 0xFF) shl 24) or
                ((bytes[17].toInt() and 0xFF) shl 16) or
                ((bytes[18].toInt() and 0xFF) shl 8) or
                (bytes[19].toInt() and 0xFF)
            val height = ((bytes[20].toInt() and 0xFF) shl 24) or
                ((bytes[21].toInt() and 0xFF) shl 16) or
                ((bytes[22].toInt() and 0xFF) shl 8) or
                (bytes[23].toInt() and 0xFF)
            if (width <= 0 || height <= 0) return null
            return width to height
        }

        internal fun normalizeRotation(degrees: Int): Int {
            val mod = ((degrees % 360) + 360) % 360
            return when (mod) {
                90, 180, 270 -> mod
                else -> 0
            }
        }

        /**
         * Computes opaque-black pixel mask rectangles in target output coordinates (`[0, targetWidth]` x `[0, targetHeight]`)
         * covering any area outside [visibleBounds] as well as any higher-Z [occludingBounds] (including visible
         * `FLAG_NOT_TOUCHABLE` overlays). Conservative rounding expands masked bounds outward so zero unapproved
         * border pixels leak along scaled edges.
         */
        fun computeMaskRectanglesInTargetSpace(
            targetWidth: Int,
            targetHeight: Int,
            viewport: ScaleViewport,
            visibleBounds: DeviceController.WindowBounds?,
            occludingBounds: List<DeviceController.WindowBounds>,
        ): List<DeviceController.WindowBounds> {
            if (targetWidth <= 0 || targetHeight <= 0 || viewport.physicalWidth <= 0 || viewport.physicalHeight <= 0) {
                return emptyList()
            }
            val sx = targetWidth.toDouble() / viewport.physicalWidth.toDouble()
            val sy = targetHeight.toDouble() / viewport.physicalHeight.toDouble()
            val rects = ArrayList<DeviceController.WindowBounds>(4 + occludingBounds.size)

            val clampedVisible = visibleBounds?.clampTo(viewport.physicalWidth, viewport.physicalHeight)
            if (clampedVisible != null) {
                if (!clampedVisible.isValid) {
                    rects.add(DeviceController.WindowBounds(0, 0, targetWidth, targetHeight))
                    return rects
                }
                val l = kotlin.math.ceil(clampedVisible.left * sx).toInt().coerceIn(0, targetWidth)
                val t = kotlin.math.ceil(clampedVisible.top * sy).toInt().coerceIn(0, targetHeight)
                val r = kotlin.math.floor(clampedVisible.right * sx).toInt().coerceIn(0, targetWidth)
                val b = kotlin.math.floor(clampedVisible.bottom * sy).toInt().coerceIn(0, targetHeight)
                if (t > 0) rects.add(DeviceController.WindowBounds(0, 0, targetWidth, t))
                if (b < targetHeight) rects.add(DeviceController.WindowBounds(0, b, targetWidth, targetHeight))
                if (l > 0 && b > t) rects.add(DeviceController.WindowBounds(0, t, l, b))
                if (r < targetWidth && b > t) rects.add(DeviceController.WindowBounds(r, t, targetWidth, b))
            }

            for (occ in occludingBounds) {
                val c = occ.clampTo(viewport.physicalWidth, viewport.physicalHeight)
                if (!c.isValid) continue
                val ol = kotlin.math.floor(c.left * sx).toInt().coerceIn(0, targetWidth)
                val ot = kotlin.math.floor(c.top * sy).toInt().coerceIn(0, targetHeight)
                val oright = kotlin.math.ceil(c.right * sx).toInt().coerceIn(0, targetWidth)
                val ob = kotlin.math.ceil(c.bottom * sy).toInt().coerceIn(0, targetHeight)
                if (oright > ol && ob > ot) {
                    rects.add(DeviceController.WindowBounds(ol, ot, oright, ob))
                }
            }
            return rects
        }
    }
}
