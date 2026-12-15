package io.evanescia.agydroid.core.mcp

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Host-side independent security gate enforced at `LocalMcpServer` entry AND post-capture/pre-input
 * verification points regardless of ACP prompt state.
 *
 * Enforces:
 * 1. Explicit V2 host mode (`DISABLED`, `OBSERVE_ONLY`, `FULL_CONTROL`);
 * 2. Active user prompt turn lease (`beginPromptTurn` / `endPromptTurn`) so idle, completed, or
 *    cancelled turns immediately lose tool execution rights and remaining step quota;
 * 3. Immutable sensitive package & system-dialog blacklist (including `io.evanescia.agydroid` self-protection)
 *    plus user custom blocked packages;
 * 4. Per-turn continuous step limit (`maxStepsPerTurn = 25`) and `<= 50ms` emergency halt circuit breaker.
 */
class HostSecurityGuard(
    val maxStepsPerTurn: Int = DEFAULT_MAX_STEPS_PER_TURN,
    userBlockedPackages: Set<String> = emptySet(),
) {
    enum class AuthorizationMode {
        /** V2 device control completely disabled (default). Rejects all MCP tool calls. */
        DISABLED,

        /** Allows read-only screen/tree inspection on non-blacklisted apps; blocks all input/launch actions. */
        OBSERVE_ONLY,

        /** Allows observation and touch/text/key/app-launch actions on non-blacklisted apps. */
        FULL_CONTROL,
    }

    sealed interface GateVerdict {
        data object Allowed : GateVerdict
        data class Denied(val code: String, val reason: String) : GateVerdict
    }

    private val halted = AtomicBoolean(false)
    private val haltEpochCounter = AtomicLong(0L)
    private val authEpochCounter = AtomicLong(0L)
    private val lastHaltLatencyMsHolder = AtomicLong(0L)
    private val pendingQueuedCalls = AtomicInteger(0)
    private val stepsInCurrentTurn = AtomicInteger(0)
    private val promptTurnActive = AtomicBoolean(false)
    private val turnIdCounter = AtomicLong(0L)
    private val stateTransitionLock = ReentrantLock()

    /**
     * Serializes fast in-memory authorization/turn/halt state transitions with HTTP/SSE commit
     * decisions in [LocalMcpServer] so revocations and response commits have a strict total order
     * without blocking on payload serialization or socket I/O.
     */
    internal inline fun <T> withStateTransitionLock(block: () -> T): T =
        stateTransitionLock.withLock(block)

    @Volatile
    private var authorizationMode: AuthorizationMode = AuthorizationMode.DISABLED

    @Volatile
    private var customBlockedPackages: Set<String> = normalizePackageSet(userBlockedPackages)

    val isHalted: Boolean
        get() = halted.get()

    val haltEpoch: Long
        get() = haltEpochCounter.get()

    val authEpoch: Long
        get() = authEpochCounter.get()

    val lastHaltLatencyMs: Long
        get() = lastHaltLatencyMsHolder.get()

    val pendingQueueDepth: Int
        get() = pendingQueuedCalls.get()

    val currentTurnStepCount: Int
        get() = stepsInCurrentTurn.get()

    val isPromptTurnActive: Boolean
        get() = promptTurnActive.get()

    val activeTurnId: Long
        get() = turnIdCounter.get()

    val isDeviceControlAuthorized: Boolean
        get() = authorizationMode != AuthorizationMode.DISABLED

    fun currentAuthorizationMode(): AuthorizationMode = authorizationMode

    fun setAuthorizationMode(mode: AuthorizationMode) {
        stateTransitionLock.withLock {
            authorizationMode = mode
            authEpochCounter.incrementAndGet()
            if (mode == AuthorizationMode.DISABLED) {
                promptTurnActive.set(false)
                turnIdCounter.incrementAndGet()
                stepsInCurrentTurn.set(maxStepsPerTurn)
            }
        }
    }

    fun setDeviceControlAuthorized(enabled: Boolean) {
        setAuthorizationMode(
            if (enabled) AuthorizationMode.FULL_CONTROL else AuthorizationMode.DISABLED,
        )
    }

    /**
     * Opens an active user prompt turn lease and resets the per-turn continuous action budget.
     */
    fun beginPromptTurn(): Long = stateTransitionLock.withLock {
        val nextId = turnIdCounter.incrementAndGet()
        stepsInCurrentTurn.set(0)
        promptTurnActive.set(!halted.get())
        nextId
    }

    /**
     * Closes the active user prompt turn lease and immediately revokes any unspent step quota so
     * idle, completed, or cancelled turns cannot execute device actions.
     *
     * When [expectedTurnId] is provided, closes the turn **only** if [activeTurnId] still matches
     * [expectedTurnId] — preventing a stale or late callback from closing a newer turn's lease.
     */
    fun endPromptTurn(expectedTurnId: Long? = null): Boolean = stateTransitionLock.withLock {
        if (expectedTurnId != null && (!promptTurnActive.get() || turnIdCounter.get() != expectedTurnId)) {
            return@withLock false
        }
        promptTurnActive.set(false)
        turnIdCounter.incrementAndGet()
        stepsInCurrentTurn.set(maxStepsPerTurn)
        true
    }

    /**
     * Trips the local circuit breaker (`halted = true`), increments [haltEpoch] so any queued
     * coroutines immediately abort on wakeup, revokes active turn lease, and returns trip latency in ms.
     */
    fun triggerEmergencyHalt(): Long {
        val startNs = System.nanoTime()
        stateTransitionLock.withLock {
            halted.set(true)
            promptTurnActive.set(false)
            turnIdCounter.incrementAndGet()
            haltEpochCounter.incrementAndGet()
            pendingQueuedCalls.set(0)
            stepsInCurrentTurn.set(maxStepsPerTurn)
        }
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        lastHaltLatencyMsHolder.set(elapsedMs)
        return elapsedMs
    }

    fun resetEmergencyHalt() {
        stateTransitionLock.withLock {
            halted.set(false)
            if (!promptTurnActive.get()) {
                stepsInCurrentTurn.set(0)
            }
        }
    }

    fun resetTurnStepCounter() {
        stepsInCurrentTurn.set(0)
    }

    fun onEnterPendingQueue(): Long {
        pendingQueuedCalls.incrementAndGet()
        return haltEpochCounter.get()
    }

    fun onExitPendingQueue() {
        pendingQueuedCalls.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
    }

    fun updateUserBlockedPackages(packages: Set<String>) {
        stateTransitionLock.withLock {
            customBlockedPackages = normalizePackageSet(packages)
            authEpochCounter.incrementAndGet()
        }
    }

    fun userBlockedPackagesSnapshot(): Set<String> = customBlockedPackages

    /**
     * Baseline foreground evaluation API (preserves backward compatibility with standalone guard unit tests).
     */
    fun evaluateToolCall(foregroundPackage: String?): GateVerdict =
        evaluateToolInvocation(
            toolName = DeviceToolRegistry.TOOL_TAP,
            foregroundPackages = listOfNotNull(foregroundPackage?.takeIf { it.isNotBlank() }),
            targetPackage = null,
            activeWindowDescriptor = null,
            requireResolvedForeground = false,
            requireActiveTurn = false,
        )

    /**
     * Full MCP entry-point policy check executed inside `LocalMcpServer` before any `DeviceController`
     * action is dispatched (consumes 1 step from the active turn's step budget on allow).
     */
    fun evaluateToolInvocation(
        toolName: String,
        foregroundPackages: Collection<String>,
        targetPackage: String? = null,
        activeWindowDescriptor: String? = null,
        additionalWindowDescriptors: Collection<String> = emptySet(),
        requireResolvedForeground: Boolean = true,
        requireActiveTurn: Boolean = true,
        expectedTurnId: Long? = null,
    ): GateVerdict {
        val preCheck = evaluateWindowAndPolicyWithoutStepConsumption(
            toolName = toolName,
            foregroundPackages = foregroundPackages,
            additionalObservedPackages = emptySet(),
            targetPackage = targetPackage,
            activeWindowDescriptor = activeWindowDescriptor,
            additionalWindowDescriptors = additionalWindowDescriptors,
            requireResolvedForeground = requireResolvedForeground,
            requireActiveTurn = requireActiveTurn,
            expectedTurnId = expectedTurnId,
        )
        if (preCheck is GateVerdict.Denied) {
            return preCheck
        }

        while (true) {
            if (requireActiveTurn) {
                if (!promptTurnActive.get()) {
                    return GateVerdict.Denied(
                        "NO_ACTIVE_TURN",
                        "No active user prompt turn is running; out-of-turn MCP tool execution is denied",
                    )
                }
                if (expectedTurnId != null && turnIdCounter.get() != expectedTurnId) {
                    return GateVerdict.Denied(
                        "NO_ACTIVE_TURN",
                        "Active prompt turn changed before step allocation; stale batch/request rejected",
                    )
                }
            }
            val prev = stepsInCurrentTurn.get()
            if (prev >= maxStepsPerTurn) {
                return GateVerdict.Denied(
                    "STEP_LIMIT_EXCEEDED",
                    "Exceeded maximum continuous device actions ($maxStepsPerTurn) per user turn",
                )
            }
            if (stepsInCurrentTurn.compareAndSet(prev, prev + 1)) {
                break
            }
        }
        return GateVerdict.Allowed
    }

    /**
     * Non-consuming re-verification used mid-flight / post-capture (e.g., after `screencap -p` or
     * `uiautomator dump`, or right before `inputText` keystrokes/paste) to confirm the turn is still
     * active on [expectedTurnId] and neither the foreground window nor any observed UI-tree package
     * switched to a protected/ambiguous target.
     */
    fun verifyInFlightWindowState(
        toolName: String,
        expectedTurnId: Long?,
        foregroundPackages: Collection<String>,
        additionalObservedPackages: Collection<String> = emptySet(),
        targetPackage: String? = null,
        activeWindowDescriptor: String? = null,
        additionalWindowDescriptors: Collection<String> = emptySet(),
        requireResolvedForeground: Boolean = true,
        requireActiveTurn: Boolean = true,
    ): GateVerdict = evaluateWindowAndPolicyWithoutStepConsumption(
        toolName = toolName,
        foregroundPackages = foregroundPackages,
        additionalObservedPackages = additionalObservedPackages,
        targetPackage = targetPackage,
        activeWindowDescriptor = activeWindowDescriptor,
        additionalWindowDescriptors = additionalWindowDescriptors,
        requireResolvedForeground = requireResolvedForeground,
        requireActiveTurn = requireActiveTurn,
        expectedTurnId = expectedTurnId,
    )

    private fun evaluateWindowAndPolicyWithoutStepConsumption(
        toolName: String,
        foregroundPackages: Collection<String>,
        additionalObservedPackages: Collection<String>,
        targetPackage: String?,
        activeWindowDescriptor: String?,
        additionalWindowDescriptors: Collection<String> = emptySet(),
        requireResolvedForeground: Boolean,
        requireActiveTurn: Boolean,
        expectedTurnId: Long?,
    ): GateVerdict {
        if (halted.get()) {
            return GateVerdict.Denied("HALTED", "Emergency stop circuit breaker is active")
        }

        val mode = authorizationMode
        if (mode == AuthorizationMode.DISABLED) {
            return GateVerdict.Denied("UNAUTHORIZED", "Host V2 device control switch is disabled")
        }
        if (mode == AuthorizationMode.OBSERVE_ONLY && !DeviceToolRegistry.isReadOnlyObservationTool(toolName)) {
            return GateVerdict.Denied(
                "READ_ONLY_MODE",
                "Host V2 device control is set to observe-only mode; mutating tool '$toolName' is denied",
            )
        }
        if (requireActiveTurn) {
            if (!promptTurnActive.get()) {
                return GateVerdict.Denied(
                    "NO_ACTIVE_TURN",
                    "No active user prompt turn is running (session is idle, completed, or cancelled)",
                )
            }
            if (expectedTurnId != null && turnIdCounter.get() != expectedTurnId) {
                return GateVerdict.Denied(
                    "NO_ACTIVE_TURN",
                    "Active prompt turn changed or ended while '$toolName' was executing",
                )
            }
        }

        val allWindowDescriptors = buildList {
            if (!activeWindowDescriptor.isNullOrBlank()) add(activeWindowDescriptor)
            for (d in additionalWindowDescriptors) {
                if (d.isNotBlank()) add(d)
            }
        }
        for (winDesc in allWindowDescriptors) {
            val matchedMarker = findProtectedWindowMarker(winDesc)
            if (matchedMarker != null) {
                return GateVerdict.Denied(
                    "BLOCKED_SYSTEM_WINDOW",
                    "Active or co-visible system security window ('$matchedMarker') is protected by host security guard",
                )
            }
        }

        val cleanForegrounds = foregroundPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val cleanAdditional = additionalObservedPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        if (toolName == DeviceToolRegistry.TOOL_LAUNCH_APP) {
            val target = targetPackage?.trim().orEmpty()
            if (target.isEmpty() || !DeviceToolRegistry.isValidAndroidPackageName(target)) {
                return GateVerdict.Denied(
                    "INVALID_PACKAGE",
                    "Invalid or missing Android package name '$target'",
                )
            }
            if (isPackageBlocked(target)) {
                return GateVerdict.Denied(
                    "BLOCKED_PACKAGE",
                    "Target package '$target' is protected by host security blacklist",
                )
            }
            val blockedResolvedPkg = cleanAdditional.firstOrNull { isPackageBlocked(it) }
            if (blockedResolvedPkg != null) {
                return GateVerdict.Denied(
                    "BLOCKED_PACKAGE",
                    "Resolved launch component package '$blockedResolvedPkg' is protected by host security blacklist",
                )
            }
            val activeDialogPkg = (cleanForegrounds + cleanAdditional).firstOrNull { pkg ->
                pkg != SELF_PACKAGE && pkg in SYSTEM_SECURITY_DIALOG_PACKAGES
            }
            if (activeDialogPkg != null) {
                return GateVerdict.Denied(
                    "BLOCKED_PACKAGE",
                    "Cannot launch apps while system security dialog '$activeDialogPkg' is active",
                )
            }
        } else {
            if (requireResolvedForeground && cleanForegrounds.isEmpty()) {
                return GateVerdict.Denied(
                    "UNKNOWN_FOREGROUND",
                    "Unable to verify current foreground application package; refusing blind '$toolName' execution",
                )
            }
            val blockedFg = (cleanForegrounds + cleanAdditional).firstOrNull { isPackageBlocked(it) }
            if (blockedFg != null) {
                val hint = if (blockedFg == SELF_PACKAGE) {
                    " (AgyDroid blocks screenshot, UI tree, and input on itself; use 'device_launch_app' to switch to a target app)"
                } else {
                    ""
                }
                return GateVerdict.Denied(
                    "BLOCKED_PACKAGE",
                    "Foreground or UI-tree package '$blockedFg' is protected by immutable host blacklist$hint",
                )
            }
        }

        return GateVerdict.Allowed
    }

    fun isPackageBlocked(packageName: String): Boolean {
        val normalized = packageName.trim()
        if (normalized.isEmpty()) return false
        if (normalized in HARDCODED_PROTECTED_PACKAGES || normalized in customBlockedPackages) {
            return true
        }
        val lower = normalized.lowercase(Locale.ROOT)
        if (lower.startsWith("${SELF_PACKAGE.lowercase(Locale.ROOT)}.")) {
            return true
        }
        return HARDCODED_PROTECTED_LOWER.contains(lower) ||
            customBlockedPackages.any { it.equals(normalized, ignoreCase = true) }
    }

    fun findProtectedWindowMarker(windowDescriptor: String): String? {
        val hay = windowDescriptor.lowercase(Locale.ROOT)
        return PROTECTED_WINDOW_MARKERS_LOWER.firstOrNull { (_, lowerMarker) ->
            hay.contains(lowerMarker)
        }?.first
    }

    companion object {
        const val SELF_PACKAGE = "io.evanescia.agydroid"
        const val DEFAULT_MAX_STEPS_PER_TURN = 25

        private val SYSTEM_SECURITY_DIALOG_PACKAGES: Set<String> = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.oplus.permissioncontroller",
            "com.coloros.securitypermission",
            "com.miui.securitycenter",
            "com.samsung.android.permissioncontroller",
            "com.huawei.systemmanager",
            "com.vivo.permissionmanager",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.oplus.appdetail",
            "com.android.vpndialogs",
            "com.android.certinstaller",
            "com.android.keychain",
            "com.android.managedprovisioning",
        )

        val HARDCODED_PROTECTED_PACKAGES: Set<String> = setOf(
            // Self-protection (anti-self-approval & settings tampering)
            SELF_PACKAGE,
            // AOSP & OEM permission controllers / installers / VPN / credential dialogs
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.oplus.permissioncontroller",
            "com.coloros.securitypermission",
            "com.miui.securitycenter",
            "com.samsung.android.permissioncontroller",
            "com.huawei.systemmanager",
            "com.vivo.permissionmanager",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.oplus.appdetail",
            "com.android.vpndialogs",
            "com.android.certinstaller",
            "com.android.keychain",
            "com.android.managedprovisioning",
            // Privileged / Root / Framework managers
            "moe.shizuku.privileged.api",
            "rikka.sui",
            "com.topjohnwu.magisk",
            "io.github.vvb2060.magisk",
            "me.weishu.kernelsu",
            "com.rifsxd.ksunext",
            "me.bmax.apatch",
            "org.lsposed.manager",
            // Mainstream payment, banking & wallet apps
            "com.eg.android.AlipayGphone",
            "hk.alipay.wallet",
            "com.unionpay",
            "com.paypal.android.p2pmobile",
            "com.google.android.apps.walletnfcrel",
            "com.icbc",
            "com.chinamworld.main",
            "com.cmbchina.ccd.pluto.cmbActivity",
            "com.android.bankabc",
            "com.chinamworld.bocmbci",
            "com.pingan.paces.ccms",
            // Password & 2FA authenticators
            "com.bitwarden.mobile",
            "com.x8bit.bitwarden",
            "com.agilebits.onepassword",
            "com.keepassdroid",
            "keepass2android.keepass2android",
            "com.kunzisoft.keepass.free",
            "com.google.android.apps.authenticator2",
            "com.azure.authenticator",
            "org.fedorahosted.freeotp",
        )

        private val HARDCODED_PROTECTED_LOWER: Set<String> =
            HARDCODED_PROTECTED_PACKAGES.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

        val PROTECTED_WINDOW_MARKERS: List<String> = listOf(
            "GrantPermissionsActivity",
            "PermissionController",
            "PackageInstallerActivity",
            "InstallInstalling",
            "UninstallerActivity",
            "BiometricPrompt",
            "AuthBiometric",
            "ConfirmDeviceCredential",
            "ConfirmLockPassword",
            "ConfirmLockPattern",
            "Keyguard",
            "Bouncer",
            "NotificationShade",
            "SystemUIDialog",
            "VpnDialog",
            "VpnConfirm",
            "RequestPermissionActivity",
            "AllowRestrictedSettings",
            "DeviceAdmin",
            "DevicePolicyManagement",
            "ManagedProvisioning",
        )

        private val PROTECTED_WINDOW_MARKERS_LOWER: List<Pair<String, String>> =
            PROTECTED_WINDOW_MARKERS.map { it to it.lowercase(Locale.ROOT) }

        private fun normalizePackageSet(input: Set<String>): Set<String> =
            input.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && isValidPackageShape(it) }
                .toSet()

        private fun isValidPackageShape(pkg: String): Boolean =
            DeviceToolRegistry.isValidAndroidPackageName(pkg)
    }
}
