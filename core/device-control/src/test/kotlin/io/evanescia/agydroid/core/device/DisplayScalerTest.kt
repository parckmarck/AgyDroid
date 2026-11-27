package io.evanescia.agydroid.core.device

import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayScalerTest {
    @Test
    fun `scales portrait flagship resolution to 1280 long edge and maps back accurately`() {
        val scaler = DisplayScaler(maxLongEdgePx = 1280)
        val viewport = scaler.computeViewport(physicalWidth = 1440, physicalHeight = 3168)

        assertEquals(1280, viewport.scaledHeight)
        assertEquals(582, viewport.scaledWidth)

        val (physX, physY) = viewport.toPhysicalPoint(scaledX = 291, scaledY = 640)
        assertEquals(720, physX)
        assertEquals(1584, physY)
    }

    @Test
    fun `scales landscape resolution and clamps out of bounds coordinates`() {
        val scaler = DisplayScaler(maxLongEdgePx = 1280)
        val viewport = scaler.computeViewport(
            physicalWidth = 2400,
            physicalHeight = 1080,
            rotationDegrees = 90,
        )

        assertEquals(1280, viewport.scaledWidth)
        assertEquals(576, viewport.scaledHeight)

        val (maxX, maxY) = viewport.toPhysicalPoint(scaledX = 9999, scaledY = 9999)
        assertEquals(2399, maxX)
        assertEquals(1079, maxY)
    }

    @Test
    fun `router downgrades API 28 and 29 accessibility to UI tree only`() {
        val router = DeviceControlRouter()
        assertEquals(
            DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY,
            router.resolveAccessibilityCapability(sdkInt = 28, serviceEnabled = true),
        )
        assertEquals(
            DeviceController.BackendCapability.ACCESSIBILITY_SCREENSHOT_AND_TREE,
            router.resolveAccessibilityCapability(sdkInt = 30, serviceEnabled = true),
        )
    }
}
