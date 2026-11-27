package io.evanescia.agydroid.core.device.driver

import android.os.Build
import io.evanescia.agydroid.core.device.DeviceController
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility fallback driver using segmented short gestures (`<= 150ms` per segment),
 * `rootInActiveWindow`, and `takeScreenshot()` on API 30+.
 */
class AccessibilityDriver(
    sdkInt: Int = Build.VERSION.SDK_INT,
) : DeviceController {
    private val gestureAborted = AtomicBoolean(false)

    override val capability: DeviceController.BackendCapability =
        if (sdkInt >= 30) {
            DeviceController.BackendCapability.ACCESSIBILITY_SCREENSHOT_AND_TREE
        } else {
            DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY
        }

    override suspend fun cancelActiveOperations(): Long {
        val startNs = System.nanoTime()
        gestureAborted.set(true)
        return (System.nanoTime() - startNs) / 1_000_000L
    }

    companion object {
        const val GESTURE_SEGMENT_DURATION_MS = 150L
    }
}
