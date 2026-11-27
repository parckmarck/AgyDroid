package io.evanescia.agydroid.core.device

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Computes aspect-ratio downscaling (`maxLongEdge = 1280` WebP) and maps model-space coordinates
 * back to physical screen pixels across portrait and landscape orientations.
 */
class DisplayScaler(
    val maxLongEdgePx: Int = DEFAULT_MAX_LONG_EDGE_PX,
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

        fun toPhysicalPoint(scaledX: Int, scaledY: Int): Pair<Int, Int> {
            val clampedX = scaledX.coerceIn(0, scaledWidth)
            val clampedY = scaledY.coerceIn(0, scaledHeight)
            val physX = (clampedX * scaleX).roundToInt().coerceIn(0, (physicalWidth - 1).coerceAtLeast(0))
            val physY = (clampedY * scaleY).roundToInt().coerceIn(0, (physicalHeight - 1).coerceAtLeast(0))
            return physX to physY
        }
    }

    fun computeViewport(
        physicalWidth: Int,
        physicalHeight: Int,
        rotationDegrees: Int = 0,
    ): ScaleViewport {
        require(physicalWidth > 0 && physicalHeight > 0) { "Screen dimensions must be positive" }
        val longEdge = max(physicalWidth, physicalHeight)
        if (longEdge <= maxLongEdgePx) {
            return ScaleViewport(
                physicalWidth = physicalWidth,
                physicalHeight = physicalHeight,
                scaledWidth = physicalWidth,
                scaledHeight = physicalHeight,
                rotationDegrees = rotationDegrees,
            )
        }
        val ratio = maxLongEdgePx.toDouble() / longEdge.toDouble()
        val scaledW = (physicalWidth * ratio).roundToInt().coerceAtLeast(1)
        val scaledH = (physicalHeight * ratio).roundToInt().coerceAtLeast(1)
        return ScaleViewport(
            physicalWidth = physicalWidth,
            physicalHeight = physicalHeight,
            scaledWidth = scaledW,
            scaledHeight = scaledH,
            rotationDegrees = rotationDegrees,
        )
    }

    companion object {
        const val DEFAULT_MAX_LONG_EDGE_PX = 1280
        const val DEFAULT_WEBP_QUALITY = 78
    }
}
