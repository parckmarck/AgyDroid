package io.evanescia.agydroid.core.device.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Host accessibility service used exclusively as V2 fallback backend when user-authorized.
 */
class AgyAccessibilityService : AccessibilityService() {
    @Volatile
    var latestForegroundPackage: String? = null
        private set

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.packageName?.toString()?.takeIf { it.isNotBlank() }?.let { pkg ->
            latestForegroundPackage = pkg
        }
    }

    override fun onInterrupt() {
        // Handled via EmergencyStopOverlay / HostSecurityGuard circuit breaker.
    }
}
