package io.evanescia.agydroid.core.device.driver

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.graphics.Point
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.Keep
import java.io.File
import java.util.concurrent.TimeoutException

/**
 * Privileged in-memory UI hierarchy dumper executed via `app_process` (`Shizuku` `uid=2000` or
 * `Root` `uid=0`) with `/system/framework/uiautomator.jar` on `CLASSPATH`.
 *
 * Security & correctness invariants:
 * 1. Bounded best-effort `waitForIdle(150L, 600L)` catches [TimeoutException] so continuous 120Hz
 *    animations or ongoing status capsules never abort with `ERROR: could not get idle state.`;
 * 2. Accepts ONLY a root node from an active/focused window whose package matches `--expected-package`
 *    (when provided) — NEVER falling back to an arbitrary `TYPE_APPLICATION` window in split-screen
 *    or multi-window transitions;
 * 3. Streams XML directly to `/proc/self/fd/1` (`stdout`) with zero temporary XML files on disk.
 */
@Keep
object PrivilegedUiTreeDumper {
    const val EXIT_RUNTIME_ERROR = 2
    const val EXIT_UNVERIFIED_WINDOW = 4
    const val UNVERIFIED_WINDOW_MARKER = "UNVERIFIED_WINDOW_ROOT"

    private const val QUIET_IDLE_WINDOW_MS = 150L
    private const val MAX_IDLE_WAIT_MS = 600L
    private const val EXPECTED_PKG_PREFIX = "--expected-package="
    private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    @Keep
    @JvmStatic
    fun main(args: Array<String>) {
        val compact = args.any { it == "--compressed" }
        val expectedArg = args.firstOrNull { it.startsWith(EXPECTED_PKG_PREFIX) }
        val expectedPackage = if (expectedArg != null) {
            val parsed = expectedArg.removePrefix(EXPECTED_PKG_PREFIX).trim()
            if (parsed.isEmpty() || !SAFE_PACKAGE_REGEX.matches(parsed)) {
                System.err.println("ERROR: $UNVERIFIED_WINDOW_MARKER invalid --expected-package argument.")
                System.exit(EXIT_UNVERIFIED_WINDOW)
                return
            }
            parsed
        } else {
            null
        }

        val code = runCatching {
            dumpActiveHierarchyToStdout(compact = compact, expectedPackage = expectedPackage)
        }.getOrElse { t ->
            System.err.println("PrivilegedUiTreeDumper error: ${t.javaClass.simpleName}: ${t.message}")
            EXIT_RUNTIME_ERROR
        }
        System.exit(code)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun dumpActiveHierarchyToStdout(
        compact: Boolean,
        expectedPackage: String?,
    ): Int {
        val wrapperClass = Class.forName("com.android.uiautomator.core.UiAutomationShellWrapper")
        val wrapper = wrapperClass.getDeclaredConstructor().newInstance()
        val connectMethod = wrapperClass.getMethod("connect")
        val disconnectMethod = wrapperClass.getMethod("disconnect")
        val setCompressedMethod = wrapperClass.getMethod(
            "setCompressedLayoutHierarchy",
            Boolean::class.javaPrimitiveType,
        )
        val getUiAutomationMethod = wrapperClass.getMethod("getUiAutomation")

        connectMethod.invoke(wrapper)
        try {
            setCompressedMethod.invoke(wrapper, compact)
            val uiAutomation = getUiAutomationMethod.invoke(wrapper) as? UiAutomation
                ?: run {
                    System.err.println("ERROR: UiAutomationShellWrapper returned null UiAutomation.")
                    return 2
                }

            try {
                uiAutomation.waitForIdle(QUIET_IDLE_WINDOW_MS, MAX_IDLE_WAIT_MS)
            } catch (_: TimeoutException) {
                // Continuous animation / live notification capsule active: proceed with live snapshot!
            }

            val rootNode = acquireVerifiedRootNode(uiAutomation, expectedPackage)
            if (rootNode == null) {
                System.err.println(
                    "ERROR: $UNVERIFIED_WINDOW_MARKER no focused/active window root matching expectedPackage=${expectedPackage ?: "*"}.",
                )
                return EXIT_UNVERIFIED_WINDOW
            }

            val (rotation, width, height) = queryDefaultDisplayGeometry()
            val dumperClass = Class.forName("com.android.uiautomator.core.AccessibilityNodeInfoDumper")
            val dumpMethod = dumperClass.getMethod(
                "dumpWindowToFile",
                AccessibilityNodeInfo::class.java,
                File::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            dumpMethod.invoke(null, rootNode, File("/proc/self/fd/1"), rotation, width, height)
            System.out.flush()
            return 0
        } finally {
            runCatching { disconnectMethod.invoke(wrapper) }
        }
    }

    private fun matchesExpectedPackage(node: AccessibilityNodeInfo?, expectedPackage: String?): Boolean {
        if (node == null) return false
        val nodePkg = node.packageName?.toString()?.trim().orEmpty()
        if (nodePkg.isEmpty()) return false
        return expectedPackage == null || nodePkg.equals(expectedPackage, ignoreCase = true)
    }

    private fun acquireVerifiedRootNode(
        uiAutomation: UiAutomation,
        expectedPackage: String?,
    ): AccessibilityNodeInfo? {
        runCatching {
            val info = uiAutomation.serviceInfo
            if (info != null) {
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                uiAutomation.serviceInfo = info
            }
        }

        for (attempt in 0 until 4) {
            val windows = runCatching { uiAutomation.windows }.getOrNull().orEmpty()
            if (windows.isNotEmpty()) {
                val focusedWindows = windows.filter { it.isFocused }
                if (focusedWindows.isNotEmpty()) {
                    // Input focus is explicitly assigned: accept ONLY the input-focused window's root
                    // if it uniquely matches [expectedPackage] (never falling back to an unfocused split-screen window!).
                    val singleFocused = focusedWindows.singleOrNull()
                    val focusedRoot = singleFocused?.root
                    if (matchesExpectedPackage(focusedRoot, expectedPackage)) {
                        return focusedRoot
                    }
                } else {
                    // No window currently reports input focus: ONLY accept the active window when at most
                    // ONE application window is interactive on screen (preventing split-screen/multi-window ambiguity).
                    val appWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    if (appWindows.size <= 1) {
                        val activeWinRoot = windows.firstOrNull { it.isActive }?.root
                            ?: uiAutomation.rootInActiveWindow
                        if (matchesExpectedPackage(activeWinRoot, expectedPackage)) {
                            return activeWinRoot
                        }
                    }
                }
            } else {
                val activeRoot = uiAutomation.rootInActiveWindow
                if (matchesExpectedPackage(activeRoot, expectedPackage)) {
                    return activeRoot
                }
            }

            if (attempt < 3) {
                try {
                    Thread.sleep(75L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        return null
    }

    @SuppressLint("PrivateApi")
    private fun queryDefaultDisplayGeometry(): Triple<Int, Int, Int> {
        var rotation = 0
        var width = 1080
        var height = 2400
        runCatching {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val display = dmgClass
                .getMethod("getRealDisplay", Int::class.javaPrimitiveType)
                .invoke(dmg, Display.DEFAULT_DISPLAY) as? Display
            if (display != null) {
                rotation = display.rotation
                val size = Point()
                @Suppress("DEPRECATION")
                display.getRealSize(size)
                if (size.x > 0 && size.y > 0) {
                    width = size.x
                    height = size.y
                }
            }
        }
        return Triple(rotation, width, height)
    }

    internal fun buildAppProcessDumpScript(
        apkPath: String,
        compact: Boolean,
        expectedPackage: String? = null,
    ): String {
        val escapedApk = apkPath.replace("'", "'\\''")
        val helperClass = PrivilegedUiTreeDumper::class.java.name
        val flag = if (compact) " --compressed" else ""
        val pkgArg = if (expectedPackage != null) {
            val trimmed = expectedPackage.trim()
            require(SAFE_PACKAGE_REGEX.matches(trimmed)) {
                "Invalid expectedPackage for PrivilegedUiTreeDumper: '$expectedPackage'"
            }
            " $EXPECTED_PKG_PREFIX$trimmed"
        } else {
            ""
        }
        return buildString {
            append("if [ \"$(id -u)\" != \"0\" ]; then ")
            append("mkdir -p /data/local/tmp/dalvik-cache 2>/dev/null; ")
            append("export ANDROID_DATA=/data/local/tmp; ")
            append("fi; ")
            append("export CLASSPATH='/system/framework/android.test.runner.jar:/system/framework/uiautomator.jar:")
            append(escapedApk)
            append("'; ")
            append("exec /system/bin/app_process /system/bin ")
            append(helperClass)
            append(flag)
            append(pkgArg)
        }
    }
}
