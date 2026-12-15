package io.evanescia.agydroid.core.device

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import io.evanescia.agydroid.core.device.driver.AccessibilityDriver
import io.evanescia.agydroid.core.device.driver.RootDriver
import io.evanescia.agydroid.core.device.driver.ShellCommandDriver
import io.evanescia.agydroid.core.device.driver.ShizukuDriver
import io.evanescia.agydroid.core.device.service.AgyAccessibilityService

/**
 * Selects the highest-priority available V2 device control backend:
 * `Shizuku` -> `Root` -> `Accessibility` (API 30+ screenshot+tree / API 28–29 UI-tree-only fallback).
 *
 * Probing invariants:
 * 1. Passive UI refreshes (`allowInteractiveRootProbe = false`, the default) NEVER spawn `su` or
 *    trigger Root manager authorization popups;
 * 2. Whenever Shizuku is already running and granted (`shizukuGranted == true`), Root (`su`) probing
 *    is short-circuited completely even during active resolution.
 */
class DeviceControlRouter(
    val displayScaler: DisplayScaler = DisplayScaler(),
    private val shizukuDriverOverride: ShizukuDriver? = null,
    private val rootDriverOverride: RootDriver? = null,
    private val accessibilityDriverOverride: AccessibilityDriver? = null,
    private val shizukuReadyProbe: (() -> Boolean)? = null,
    private val rootReadyProbe: (suspend () -> Boolean)? = null,
    private val accessibilityEnabledProbe: (() -> Boolean)? = null,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val accessibilityConnectedProbe: () -> Boolean = { AgyAccessibilityService.isServiceConnected() },
) {
    enum class RootProbeState {
        GRANTED,
        DENIED_OR_UNAVAILABLE,
        SKIPPED_SHIZUKU_READY,
        NOT_PROBED_PASSIVE,
    }

    data class BackendStatusSnapshot(
        val activeBackend: DeviceController.BackendCapability,
        val shizukuBinderAlive: Boolean,
        val shizukuGranted: Boolean,
        val rootGranted: Boolean,
        val rootProbeState: RootProbeState = if (rootGranted) RootProbeState.GRANTED else RootProbeState.NOT_PROBED_PASSIVE,
        val accessibilityEnabled: Boolean,
        val sdkInt: Int,
        val accessibilityServiceConnected: Boolean = false,
    ) {
        fun summaryText(): String = when (activeBackend) {
            DeviceController.BackendCapability.SHIZUKU_FULL ->
                "Shizuku 特权驱动就绪（支持内存截屏、UI 树、精准触控与中文输入；已自动短路 Root 探测）"
            DeviceController.BackendCapability.ROOT_FULL ->
                "Root (su) 特权驱动就绪（支持内存截屏、UI 树、精准触控与中文输入）"
            DeviceController.BackendCapability.ACCESSIBILITY_SCREENSHOT_AND_TREE ->
                "无障碍兜底驱动就绪（API $sdkInt，支持截屏与 UI 树）"
            DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY ->
                "无障碍受限兜底模式（API $sdkInt 无截屏接口，仅 UI 树模式）"
            DeviceController.BackendCapability.UNAVAILABLE ->
                when {
                    accessibilityEnabled && !accessibilityServiceConnected ->
                        "系统无障碍开关已开启，但服务尚未连接。请在无障碍设置中关闭后重新开启 AgyDroid 服务。"
                    rootProbeState == RootProbeState.NOT_PROBED_PASSIVE ->
                        "尚未激活可用驱动（Shizuku 未授权；为避免后台误弹 Root 提示，可在开启 V2 后手动点击检测 Root）"
                    else ->
                        "尚未激活可用驱动后端（请授权 Shizuku、授予 Root 权限或启用无障碍服务）"
                }
        }
    }

    @Volatile
    private var boundContext: Context? = null

    private val shizukuDriverLazy: Lazy<ShizukuDriver> = lazy {
        shizukuDriverOverride ?: boundContext?.let { ShizukuDriver(it, displayScaler) }
            ?: ShizukuDriver(displayScaler = displayScaler)
    }
    private val lazyShizukuDriver: ShizukuDriver get() = shizukuDriverLazy.value

    private val rootDriverLazy: Lazy<RootDriver> = lazy {
        rootDriverOverride ?: boundContext?.let { RootDriver(it, displayScaler) }
            ?: RootDriver(displayScaler = displayScaler)
    }
    private val lazyRootDriver: RootDriver get() = rootDriverLazy.value

    private val accessibilityDriverLazy: Lazy<AccessibilityDriver> = lazy {
        accessibilityDriverOverride ?: AccessibilityDriver(sdkIntProvider(), displayScaler, boundContext)
    }
    private val lazyAccessibilityDriver: AccessibilityDriver get() = accessibilityDriverLazy.value

    @Volatile
    private var lastSelectedController: DeviceController? = null

    constructor(context: Context, displayScaler: DisplayScaler = DisplayScaler()) : this(
        displayScaler = displayScaler,
    ) {
        boundContext = context.applicationContext
    }

    fun resolveAccessibilityCapability(sdkInt: Int, serviceEnabled: Boolean): DeviceController.BackendCapability {
        if (!serviceEnabled) return DeviceController.BackendCapability.UNAVAILABLE
        return if (sdkInt >= 30) {
            DeviceController.BackendCapability.ACCESSIBILITY_SCREENSHOT_AND_TREE
        } else {
            DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY
        }
    }

    /**
     * Inspects backend availability.
     *
     * @param allowInteractiveRootProbe When `false` (default for Settings open & passive status polling),
     *   never executes `su` subprocesses (only checks cached Root state). When `true`, still short-circuits
     *   `su` if Shizuku is already available and granted!
     */
    suspend fun probeBackendStatus(
        allowInteractiveRootProbe: Boolean = false,
    ): BackendStatusSnapshot {
        val sdk = sdkIntProvider()
        val connected = accessibilityConnectedProbe()
        val shizukuAlive = shizukuReadyProbe?.invoke() ?: ShizukuDriver.isShizukuBinderAlive()
        val shizukuGranted = shizukuReadyProbe?.invoke() ?: ShizukuDriver.isShizukuReadyAndGranted()
        val a11yEnabled = accessibilityEnabledProbe?.invoke()
            ?: boundContext?.let { isAccessibilityServiceEnabled(it) }
            ?: false

        // Short-circuit Root probing completely when Shizuku is already ready & granted!
        if (shizukuGranted) {
            return BackendStatusSnapshot(
                activeBackend = DeviceController.BackendCapability.SHIZUKU_FULL,
                shizukuBinderAlive = shizukuAlive,
                shizukuGranted = true,
                rootGranted = false,
                rootProbeState = RootProbeState.SKIPPED_SHIZUKU_READY,
                accessibilityEnabled = a11yEnabled,
                sdkInt = sdk,
                accessibilityServiceConnected = connected,
            )
        }

        val (rootGranted, rootState) = when {
            lazyRootDriver.hasCachedRootGrant() -> true to RootProbeState.GRANTED
            allowInteractiveRootProbe -> {
                val ok = rootReadyProbe?.invoke() ?: lazyRootDriver.probeRootAccess()
                ok to if (ok) RootProbeState.GRANTED else RootProbeState.DENIED_OR_UNAVAILABLE
            }
            else -> false to RootProbeState.NOT_PROBED_PASSIVE
        }

        val activeCap = when {
            rootGranted -> DeviceController.BackendCapability.ROOT_FULL
            else -> resolveAccessibilityCapability(sdkInt = sdk, serviceEnabled = a11yEnabled && connected)
        }

        return BackendStatusSnapshot(
            activeBackend = activeCap,
            shizukuBinderAlive = shizukuAlive,
            shizukuGranted = false,
            rootGranted = rootGranted,
            rootProbeState = rootState,
            accessibilityEnabled = a11yEnabled,
            sdkInt = sdk,
            accessibilityServiceConnected = connected,
        )
    }

    suspend fun resolveActiveController(): DeviceController? {
        val status = probeBackendStatus(allowInteractiveRootProbe = true)
        val selected = when (status.activeBackend) {
            DeviceController.BackendCapability.SHIZUKU_FULL -> lazyShizukuDriver
            DeviceController.BackendCapability.ROOT_FULL -> lazyRootDriver
            DeviceController.BackendCapability.ACCESSIBILITY_SCREENSHOT_AND_TREE,
            DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY,
            -> lazyAccessibilityDriver
            DeviceController.BackendCapability.UNAVAILABLE -> null
        }
        lastSelectedController = selected
        return selected
    }

    private fun initializedControllersSnapshot(): Set<DeviceController> {
        val set = LinkedHashSet<DeviceController>(4)
        lastSelectedController?.let { set.add(it) }
        shizukuDriverOverride?.let { set.add(it) }
        rootDriverOverride?.let { set.add(it) }
        accessibilityDriverOverride?.let { set.add(it) }
        if (shizukuDriverLazy.isInitialized()) set.add(shizukuDriverLazy.value)
        if (rootDriverLazy.isInitialized()) set.add(rootDriverLazy.value)
        if (accessibilityDriverLazy.isInitialized()) set.add(accessibilityDriverLazy.value)
        return set
    }

    // Return only backend and exception types: transport messages can contain command arguments.
    private inline fun collectCancelFailures(
        controllers: Iterable<DeviceController>,
        cancel: (DeviceController) -> Unit,
    ): List<String> = controllers.mapNotNull { controller ->
        try {
            cancel(controller)
            null
        } catch (failure: Throwable) {
            "${controller.javaClass.simpleName}: ${failure.javaClass.simpleName}"
        }
    }

    suspend fun cancelAllActiveDriverOperations(): List<String> =
        collectCancelFailures(initializedControllersSnapshot()) { it.cancelActiveOperations() }

    fun abortAccessibilityOperationsSync(): List<String> =
        collectCancelFailures(initializedControllersSnapshot()) {
            if (it is AccessibilityDriver) it.abortActiveOperationsSync()
        }

    fun abortActiveDriverProcessesSync(): List<String> {
        val accessibilityFailures = abortAccessibilityOperationsSync()
        return accessibilityFailures + collectCancelFailures(initializedControllersSnapshot()) {
            if (it is ShellCommandDriver) it.killAllActiveProcesses()
        }
    }

    fun shutdown() {
        abortActiveDriverProcessesSync()
        if (shizukuDriverLazy.isInitialized()) {
            runCatching { shizukuDriverLazy.value.unbindQuietly() }
        } else {
            runCatching { shizukuDriverOverride?.unbindQuietly() }
        }
    }

    companion object {
        fun isAccessibilityServiceEnabled(context: Context): Boolean = runCatching {
            val expected = ComponentName(context, AgyAccessibilityService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            enabledServices.split(':').any { ComponentName.unflattenFromString(it) == expected }
        }.getOrDefault(false)
    }
}
