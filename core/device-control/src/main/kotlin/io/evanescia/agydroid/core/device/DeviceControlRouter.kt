package io.evanescia.agydroid.core.device

/**
 * Selects the highest-priority available backend:
 * Shizuku -> Root -> Accessibility (API 30+ with screenshot / API 28–29 UI-tree-only fallback).
 */
class DeviceControlRouter {
    fun resolveAccessibilityCapability(sdkInt: Int, serviceEnabled: Boolean): DeviceController.BackendCapability {
        if (!serviceEnabled) return DeviceController.BackendCapability.UNAVAILABLE
        return if (sdkInt >= 30) {
            DeviceController.BackendCapability.ACCESSIBILITY_SCREENSHOT_AND_TREE
        } else {
            DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY
        }
    }
}
