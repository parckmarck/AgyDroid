package io.evanescia.agydroid.core.device.service

/**
 * Global floating emergency stop controller (`SYSTEM_ALERT_WINDOW`) triggering the 3-tier halt:
 * 1. Immediate `HostSecurityGuard` local circuit breaker (`<= 50ms`)
 * 2. Force-kill active driver child processes (`<= 500ms`)
 * 3. Cooperative ACP `session/cancel` with `2000ms` process-group termination fallback.
 */
class EmergencyStopOverlay(
    private val onTriggerEmergencyStop: () -> Unit,
) {
    fun triggerStopNow() {
        onTriggerEmergencyStop()
    }
}
