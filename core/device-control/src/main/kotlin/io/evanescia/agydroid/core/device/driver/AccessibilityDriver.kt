package io.evanescia.agydroid.core.device.driver

import android.content.Context
import android.os.Build
import android.view.KeyEvent
import io.evanescia.agydroid.core.device.DeviceControlException
import io.evanescia.agydroid.core.device.DeviceController
import io.evanescia.agydroid.core.device.DeviceController.ForegroundWindowSnapshot as Window
import io.evanescia.agydroid.core.device.DeviceController.InFlightWindowVerifier as Verifier
import io.evanescia.agydroid.core.device.DisplayScaler
import io.evanescia.agydroid.core.device.service.AndroidAccessibilityBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.util.concurrent.atomic.AtomicReference

interface AccessibilityBridge {
    fun inspect(): Window
    suspend fun tree(window: Window): String
    suspend fun screenshot(): Screenshot
    fun interface Screenshot : AutoCloseable {
        fun encode(window: Window, scaler: DisplayScaler, maxEdge: Int): DisplayScaler.TranscodedWebpFrame
        override fun close() {}
    }
    fun newGesture(): Gesture
    fun interface Gesture {
        suspend fun dispatch(segment: GestureSegmentPlanner.Segment, beforeDispatch: () -> Unit)
    }
    fun edit(window: Window, text: String, beforeDispatch: () -> Unit)
    fun key(window: Window, code: Int, beforeDispatch: () -> Unit)
    fun resolveLaunchComponent(pkg: String): String
    fun launch(component: String)
}

object GestureSegmentPlanner {
    const val GESTURE_SEGMENT_DURATION_MS = 150L
    data class Segment(val x: Float, val y: Float, val endX: Float, val endY: Float, val ms: Long, val willContinue: Boolean)

    fun plan(x: Int, y: Int, endX: Int, endY: Int, durationMs: Long): List<Segment> {
        require(durationMs in 1..5000)
        fun point(start: Int, end: Int, t: Long) = (start + (end.toDouble() - start) * t / durationMs).toFloat()
        return buildList {
            var t = 0L
            while (t < durationMs) {
                val next = minOf(t + GESTURE_SEGMENT_DURATION_MS, durationMs)
                add(Segment(point(x, endX, t), point(y, endY, t), point(x, endX, next), point(y, endY, next),
                    next - t, next < durationMs))
                t = next
            }
        }
    }
}

internal fun reject(code: String, message: String): Nothing = throw DeviceControlException(code, message)

class AccessibilityDriver(
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    override val displayScaler: DisplayScaler = DisplayScaler(),
    context: Context? = null,
    private val bridge: AccessibilityBridge = AndroidAccessibilityBridge(context),
) : DeviceController {
    override val capability = if (sdkInt >= 30) DeviceController.BackendCapability.ACCESSIBILITY_SCREENSHOT_AND_TREE
        else DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY
    override fun actionCancellability(toolName: String) = when (toolName) {
        "device_swipe", "device_screenshot", "device_ui_tree" -> DeviceController.ActionCancellability.CANCELLABLE_SEGMENTED_GESTURE
        else -> DeviceController.ActionCancellability.INSTANT_IRREVERSIBLE
    }

    private class DriverAbort : CancellationException("Accessibility operation aborted")
    private val jobs = mutableSetOf<Job>()
    @Volatile private var epoch = 0L
    private val observed = AtomicReference<Window?>()

    fun abortActiveOperationsSync(): Long {
        val start = System.nanoTime()
        val pending = synchronized(jobs) {
            epoch++
            observed.set(null)
            displayScaler.clearLatestViewport()
            jobs.toList()
        }
        pending.forEach { it.cancel(DriverAbort()) }
        return (System.nanoTime() - start) / 1_000_000
    }
    override suspend fun cancelActiveOperations() = abortActiveOperationsSync()

    private suspend fun <T> operation(block: suspend (check: () -> Unit) -> T): T = try {
        coroutineScope {
            val job = coroutineContext.job
            val start = synchronized(jobs) { jobs.add(job); epoch }
            val check = { if (start != epoch) throw DriverAbort(); job.ensureActive() }
            try {
                check()
                block(check).also { check() }
            } finally {
                synchronized(jobs) { jobs.remove(job) }
            }
        }
    } catch (_: DriverAbort) {
        reject("COMMAND_CANCELLED", "Accessibility operation was stopped")
    }

    override suspend fun inspectForegroundWindow(): Window {
        currentCoroutineContext().ensureActive()
        return bridge.inspect()
    }

    private fun verified(verifier: Verifier?, expected: Window? = null, packages: Set<String> = emptySet()): Window {
        val live = bridge.inspect()
        if (live.isFlagSecure) reject("FLAG_SECURE_PROTECTED", "Secure window")
        verifier?.verifyOrThrow(live, packages)
        if (live.primaryForegroundPackage.isNullOrEmpty() || live.logicalWidth == null || live.logicalHeight == null ||
            live.resolveVerifiedTouchableBounds() == null) reject("UNVERIFIED_WINDOW_BOUNDS", "Incomplete interactive window inventory")
        if (expected != null && !expected.matchesSameTargetWindow(live)) reject("TARGET_WINDOW_CHANGED", "Target window changed")
        return live
    }

    private fun afterCapture(pre: Window, verifier: Verifier?, packages: Set<String> = emptySet()): Window {
        val post = verified(verifier, packages = packages)
        if (!pre.matchesSameTargetWindow(post)) reject("WINDOW_CHANGED_DURING_CAPTURE", "Window changed during capture")
        return post
    }

    override suspend fun captureScreenshot(maxLongEdgePx: Int, windowVerifier: Verifier?,
        additionalMasks: List<DeviceController.WindowBounds>) = operation { check ->
        if (sdkInt < 30) reject("SCREENSHOT_UNSUPPORTED_API28", "Use device_ui_tree on API 28-29")
        val pre = verified(windowVerifier)
        check()
        val frame = bridge.screenshot().use { raw ->
            check()
            val post = afterCapture(pre, windowVerifier)
            raw.encode(post.copy(visualOccludingWindowBounds = post.visualOccludingWindowBounds + additionalMasks),
                displayScaler, maxLongEdgePx)
        }
        check()
        val post = afterCapture(pre, windowVerifier)
        if (!frame.viewport.matchesPhysicalGeometry(post.logicalWidth!!, post.logicalHeight!!, post.rotationDegrees)) {
            reject("WINDOW_CHANGED_DURING_CAPTURE", "Screenshot dimensions differ from verified display")
        }
        synchronized(jobs) {
            check()
            observed.set(post)
            displayScaler.updateLatestViewport(frame.viewport)
        }
        DeviceController.CapturedScreenFrame(frame.webpBytes, viewport = frame.viewport, foregroundPackage = post.primaryForegroundPackage,
            preCaptureWindow = pre, postCaptureWindow = post, verifiedBounds = post.resolveVerifiedTouchableBounds())
    }

    override suspend fun dumpUiTree(compact: Boolean, windowVerifier: Verifier?, preferredViewport: DisplayScaler.ScaleViewport?,
        useSharedViewport: Boolean) = operation { check ->
        val pre = verified(windowVerifier)
        val xml = bridge.tree(pre)
        check()
        val width = pre.logicalWidth!!
        val height = pre.logicalHeight!!
        val vp = (preferredViewport ?: displayScaler.latestViewport.takeIf { useSharedViewport })
            ?.takeIf { it.matchesPhysicalGeometry(width, height, pre.rotationDegrees) }
            ?: displayScaler.computeViewport(width, height, pre.rotationDegrees)
        val bounds = pre.resolveVerifiedTouchableBounds()
        val tree = ShellOutputParser.sanitizeUiTreeXml(xml, vp, maxChars = 120_000,
            approvedBounds = bounds, occludingBounds = pre.occludingWindowBounds)
        val post = afterCapture(pre, windowVerifier, tree.allPackages)
        if (tree.rootPackage != post.primaryForegroundPackage) reject("UI_TREE_UNAVAILABLE", "Unverified XML root owner")
        check()
        if (useSharedViewport) {
            synchronized(jobs) {
                check()
                displayScaler.updateLatestViewport(vp)
                observed.set(post)
            }
        }
        DeviceController.UiTreeSnapshot(tree.xml, vp, tree.hasFocusedPasswordField, tree.rootPackage, tree.hasFocusedNode,
            tree.hasFocusedEditableField, tree.allPackages, pre, post, bounds, tree.passwordBounds)
    }

    private suspend fun gesture(x: Int, y: Int, ex: Int, ey: Int, duration: Long, expected: Window?, verifier: Verifier?) = operation { check ->
        var locked = expected ?: observed.get()
        val chain = bridge.newGesture()
        for (part in GestureSegmentPlanner.plan(x, y, ex, ey, duration)) {
            check()
            val live = verified(verifier, locked)
            locked = live
            if (!live.isSegmentInsideVerifiedWindow(x, y, ex, ey)) reject("OUT_OF_WINDOW_BOUNDS", "Gesture crosses unapproved pixels")
            chain.dispatch(part, check)
        }
    }
    override suspend fun tap(physicalX: Int, physicalY: Int, longPressMs: Int, expectedWindow: Window?, windowVerifier: Verifier?) =
        gesture(physicalX, physicalY, physicalX, physicalY, if (longPressMs > 0) longPressMs.coerceAtMost(5000).toLong() else 40L,
            expectedWindow, windowVerifier)
    override suspend fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int, expectedWindow: Window?, windowVerifier: Verifier?) =
        gesture(startX, startY, endX, endY, durationMs.coerceIn(50, 5000).toLong(), expectedWindow, windowVerifier)

    private suspend fun editable(expected: Window?, verifier: Verifier?): Window {
        val tree = dumpUiTree(true, verifier, null, false)
        val win = tree.postCaptureWindow!!
        if (expected != null && !expected.matchesSameTargetWindow(win)) reject("TARGET_WINDOW_CHANGED", "Input window changed")
        if (tree.hasFocusedPasswordField) reject("SENSITIVE_PASSWORD_FIELD", "Password input is protected")
        if (!tree.hasFocusedEditableField) reject("NO_FOCUSED_INPUT_FIELD", "No verified editable focus")
        return win
    }
    override suspend fun inputText(text: String, pressEnter: Boolean, expectedForegroundPackage: String?, expectedWindow: Window?,
        windowVerifier: Verifier?) = operation { check ->
        require(text.length in 1..4096)
        val win = editable(expectedWindow ?: observed.get(), windowVerifier)
        if (expectedForegroundPackage != null && win.primaryForegroundPackage != expectedForegroundPackage)
            reject("TARGET_WINDOW_CHANGED", "Input owner changed")
        val confirm = { verified(windowVerifier, win); check() }
        bridge.edit(win, text, confirm)
        if (pressEnter) bridge.key(win, KeyEvent.KEYCODE_ENTER, confirm)
    }

    override suspend fun pressKey(keyCode: Int, expectedWindow: Window?, windowVerifier: Verifier?) = operation { check ->
        val win = verified(windowVerifier, expectedWindow ?: observed.get())
        when (keyCode) {
            KeyEvent.KEYCODE_DEL -> editable(win, windowVerifier)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH -> Unit
            else -> reject("KEY_UNSUPPORTED_IN_ACCESSIBILITY", "No accessibility action for key $keyCode")
        }
        bridge.key(win, keyCode) { verified(windowVerifier, win); check() }
        observed.set(null)
    }
    override suspend fun launchApp(packageName: String, windowVerifier: Verifier?) = operation { check ->
        require(PACKAGE.matches(packageName))
        val pre = inspectForegroundWindow()
        windowVerifier?.verifyOrThrow(pre, setOf(packageName))
        val component = bridge.resolveLaunchComponent(packageName)
        val owner = component.substringBefore('/')
        if (!PACKAGE.matches(owner) || component.substringAfter('/', "").isBlank())
            reject("LAUNCH_FAILED", "Invalid launch component")
        val post = inspectForegroundWindow()
        windowVerifier?.verifyOrThrow(post, setOf(packageName, owner))
        check()
        bridge.launch(component)
        observed.set(null)
    }
    companion object {
        const val GESTURE_SEGMENT_DURATION_MS = GestureSegmentPlanner.GESTURE_SEGMENT_DURATION_MS
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    }
}
