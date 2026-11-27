package io.evanescia.agydroid.core.device

/**
 * Unified V2 device control contract running strictly outside `proot` inside the Android host.
 */
interface DeviceController {
    enum class BackendCapability {
        SHIZUKU_FULL,
        ROOT_FULL,
        ACCESSIBILITY_SCREENSHOT_AND_TREE,
        ACCESSIBILITY_UI_TREE_ONLY,
        UNAVAILABLE,
    }

    val capability: BackendCapability

    suspend fun cancelActiveOperations(): Long
}
