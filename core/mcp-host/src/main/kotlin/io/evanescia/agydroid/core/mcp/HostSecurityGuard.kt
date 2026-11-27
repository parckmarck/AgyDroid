package io.evanescia.agydroid.core.mcp

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host-side independent security gate enforced at `LocalMcpServer` entry regardless of ACP prompt
 * state. Blocks self-clicking (`io.evanescia.agydroid`), permission controllers, root/Shizuku
 * managers, financial apps, enforces per-turn step limits, and trips `< 50ms` emergency halt.
 */
class HostSecurityGuard(
    val maxStepsPerTurn: Int = DEFAULT_MAX_STEPS_PER_TURN,
    userBlockedPackages: Set<String> = emptySet(),
) {
    private val halted = AtomicBoolean(false)
    private val deviceControlAuthorized = AtomicBoolean(false)
    private val stepsInCurrentTurn = AtomicInteger(0)

    @Volatile
    private var customBlockedPackages: Set<String> = userBlockedPackages.toSet()

    sealed interface GateVerdict {
        data object Allowed : GateVerdict
        data class Denied(val code: String, val reason: String) : GateVerdict
    }

    fun setDeviceControlAuthorized(enabled: Boolean) {
        deviceControlAuthorized.set(enabled)
        if (!enabled) {
            stepsInCurrentTurn.set(0)
        }
    }

    fun triggerEmergencyHalt() {
        halted.set(true)
        stepsInCurrentTurn.set(0)
    }

    fun resetEmergencyHalt() {
        halted.set(false)
        stepsInCurrentTurn.set(0)
    }

    fun resetTurnStepCounter() {
        stepsInCurrentTurn.set(0)
    }

    fun updateUserBlockedPackages(packages: Set<String>) {
        customBlockedPackages = packages.toSet()
    }

    fun evaluateToolCall(foregroundPackage: String?): GateVerdict {
        if (halted.get()) {
            return GateVerdict.Denied("HALTED", "Emergency stop circuit breaker is active")
        }
        if (!deviceControlAuthorized.get()) {
            return GateVerdict.Denied("UNAUTHORIZED", "Host V2 device control switch is disabled")
        }
        if (!foregroundPackage.isNullOrBlank() && isPackageBlocked(foregroundPackage)) {
            return GateVerdict.Denied(
                "BLOCKED_PACKAGE",
                "Foreground package '$foregroundPackage' is protected by immutable host blacklist",
            )
        }
        val currentStep = stepsInCurrentTurn.incrementAndGet()
        if (currentStep > maxStepsPerTurn) {
            return GateVerdict.Denied(
                "STEP_LIMIT_EXCEEDED",
                "Exceeded maximum continuous device actions ($maxStepsPerTurn) per user turn",
            )
        }
        return GateVerdict.Allowed
    }

    fun isPackageBlocked(packageName: String): Boolean =
        packageName in HARDCODED_PROTECTED_PACKAGES || packageName in customBlockedPackages

    companion object {
        const val SELF_PACKAGE = "io.evanescia.agydroid"
        const val DEFAULT_MAX_STEPS_PER_TURN = 25

        val HARDCODED_PROTECTED_PACKAGES: Set<String> = setOf(
            SELF_PACKAGE,
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "moe.shizuku.privileged.api",
            "com.topjohnwu.magisk",
            "me.weishu.kernelsu",
            "me.bmax.apatch",
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "com.bitwarden.mobile",
            "com.agilebits.onepassword",
        )
    }
}
