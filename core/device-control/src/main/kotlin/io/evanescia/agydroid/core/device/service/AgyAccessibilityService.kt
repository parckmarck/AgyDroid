@file:Suppress("DEPRECATION")
package io.evanescia.agydroid.core.device.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Xml
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Win
import androidx.annotation.RequiresApi
import io.evanescia.agydroid.core.device.DeviceControlException
import io.evanescia.agydroid.core.device.DeviceController.ForegroundWindowSnapshot as Window
import io.evanescia.agydroid.core.device.DeviceController.VisibleWindowInfo
import io.evanescia.agydroid.core.device.DeviceController.WindowBounds
import io.evanescia.agydroid.core.device.DisplayScaler
import io.evanescia.agydroid.core.device.driver.AccessibilityBridge
import io.evanescia.agydroid.core.device.driver.reject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.StringWriter
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class AgyAccessibilityService : AccessibilityService() {
    private data class ForegroundEvent(val id: Int, val pkg: String, val cls: String?)
    @Volatile private var foreground: ForegroundEvent? = null
    val latestForegroundPackage get() = foreground?.pkg
    val latestForegroundClass get() = foreground?.cls

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo?.let {
            it.flags = it.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            serviceInfo = it
        }
        synchronized(active) { active.set(this); connected.value = true }
        EmergencyStopOverlay.refreshAttachedWindowId()
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            foreground = event.packageName?.let { ForegroundEvent(event.windowId, it.toString(), event.className?.toString()) }
        }
    }
    private fun disconnect() {
        synchronized(active) { if (active.compareAndSet(this, null)) connected.value = false }
        foreground = null
    }
    override fun onUnbind(intent: Intent?): Boolean { disconnect(); return super.onUnbind(intent) }
    override fun onDestroy() { disconnect(); super.onDestroy() }
    override fun onInterrupt() {}

    internal fun inspect(): Window {
        val display = getSystemService(WindowManager::class.java)?.defaultDisplay
        val size = Point().also { display?.getRealSize(it) }
        val inventory = windows
        val activeRoot = rootInActiveWindow
        try {
            val list = inventory.sortedByDescending { it.layer }.map { win ->
                val root = win.root
                try {
                    val bounds = Rect().also(win::getBoundsInScreen).asWindowBounds()
                    val rawTitle = win.title?.toString()
                    val ownedId = win.type == Win.TYPE_SYSTEM && EmergencyStopOverlay.ownsWindowId(win.id)
                    val windowRoot = root ?: activeRoot?.takeIf { it.windowId == win.id }
                    val pkg = windowRoot?.packageName?.toString() ?: HOST_PACKAGE.takeIf { ownedId }
                    val ownedBall = win.type == Win.TYPE_SYSTEM && (ownedId ||
                        (EmergencyStopOverlay.isAttached() && pkg == HOST_PACKAGE && rawTitle == EmergencyStopOverlay.WINDOW_TITLE))
                    val title = rawTitle ?: EmergencyStopOverlay.WINDOW_TITLE.takeIf { ownedBall }
                    val cls = foreground?.takeIf { it.id == win.id && it.pkg == pkg }?.cls ?: windowRoot?.className?.toString()
                    VisibleWindowInfo(win.id.toString(), pkg, "${win.id}:$pkg/$cls:$title", bounds,
                        isSystemDecor = !ownedBall && isPassiveAccessibilityDecor(win.type, win.isFocused, win.isActive, pkg, title, cls),
                        isFocused = win.isFocused, isApplicationWindow = win.type == Win.TYPE_APPLICATION,
                        isOverlayWindow = ownedBall || win.type == Win.TYPE_ACCESSIBILITY_OVERLAY, windowTitle = title,
                        isActive = win.isActive)
                } finally { root?.recycle() }
            }
            val focused = selectAccessibilityTarget(list)
            val verified = focused != null && activeRoot != null && activeRoot.windowId.toString() == focused.windowToken &&
                activeRoot.packageName?.toString() == focused.packageName && !focused.packageName.isNullOrBlank()
            return accessibilitySnapshot(list, focused, verified, size.x, size.y, (display?.rotation ?: 0) * 90)
        } finally {
            activeRoot?.recycle()
            inventory.forEach { it.recycle() }
        }
    }

    private fun verifiedRoot(window: Window): Node {
        val root = rootInActiveWindow ?: reject("UI_TREE_UNAVAILABLE", "No active window root")
        val focused = selectAccessibilityTarget(window.visibleWindows)
        if (root.windowId.toString() == focused?.windowToken && root.packageName?.toString() == window.primaryForegroundPackage)
            return root
        root.recycle()
        reject("TARGET_WINDOW_CHANGED", "Active root no longer belongs to the verified window")
    }

    internal suspend fun hierarchy(window: Window): String {
        val context = currentCoroutineContext()
        val writer = StringWriter()
        val xml = Xml.newSerializer().apply { setOutput(writer) }
        var count = 0
        fun node(n: Node, depth: Int, index: Int) {
            context.ensureActive()
            if (depth > 64 || ++count > 4096 || writer.buffer.length > 1_500_000)
                reject("UI_TREE_TOO_LARGE", "Hierarchy exceeds traversal budget")
            xml.startTag(null, "node")
            fun attr(key: String, value: Any?) { xml.attribute(null, key, value?.toString().orEmpty().take(4096)) }
            attr("index", index)
            attr("package", n.packageName)
            attr("class", n.className)
            attr("text", if (n.isPassword) "" else n.text)
            attr("content-desc", if (n.isPassword) "" else n.contentDescription)
            attr("resource-id", n.viewIdResourceName)
            attr("bounds", Rect().also(n::getBoundsInScreen).asWindowBounds().toBoundsString())
            attr("clickable", n.isClickable); attr("long-clickable", n.isLongClickable)
            attr("focusable", n.isFocusable); attr("focused", n.isFocused)
            attr("scrollable", n.isScrollable); attr("enabled", n.isEnabled)
            attr("editable", n.isEditable); attr("password", n.isPassword)
            val children = n.childCount
            if (children > 4096) reject("UI_TREE_TOO_LARGE", "Too many children")
            for (i in 0 until children) {
                val child = n.getChild(i) ?: continue
                try { node(child, depth + 1, i) } finally { child.recycle() }
            }
            xml.endTag(null, "node")
        }
        val root = verifiedRoot(window)
        try {
            xml.startTag(null, "hierarchy").attribute(null, "rotation", (window.rotationDegrees / 90).toString())
            node(root, 0, 0)
            xml.endTag(null, "hierarchy")
            xml.flush()
            return writer.toString()
        } finally { root.recycle() }
    }

    internal fun focusedAction(window: Window, code: Int, text: String?, beforeDispatch: () -> Unit) {
        val root = verifiedRoot(window)
        try {
            val n = root.findFocus(Node.FOCUS_INPUT) ?: reject("NO_FOCUSED_INPUT_FIELD", "No input focus")
            try {
                fun refreshFocus() {
                    if (!n.refresh() || !n.isFocused || !n.isEnabled || n.windowId != root.windowId ||
                        n.packageName?.toString() != window.primaryForegroundPackage)
                        reject("NO_FOCUSED_INPUT_FIELD", "Focus owner is not verified")
                    if (n.isPassword) reject("SENSITIVE_PASSWORD_FIELD", "Password input is protected")
                    val rect = Rect().also(n::getBoundsInScreen)
                    if (!n.isVisibleToUser || !window.isPointInsideVerifiedWindow(rect.centerX(), rect.centerY()))
                        reject("OUT_OF_WINDOW_BOUNDS", "Focused node is occluded")
                }
                beforeDispatch()
                refreshFocus()
                val ok = when {
                    text != null || code == KeyEvent.KEYCODE_DEL -> {
                        if (!n.isEditable) reject("NO_FOCUSED_INPUT_FIELD", "Focus is not editable")
                        fun fieldValue() = if (n.isShowingHintText) "" else n.text?.toString().orEmpty()
                        val old = fieldValue()
                        val a = n.textSelectionStart
                        val b = n.textSelectionEnd
                        val rangeKnown = a in 0..old.length && b in 0..old.length
                        if (!rangeKnown && code == KeyEvent.KEYCODE_DEL)
                            reject("NO_FOCUSED_INPUT_FIELD", "Cannot verify deletion range")
                        val end = if (rangeKnown) maxOf(a,b) else old.length
                        val start = when {
                            !rangeKnown -> end
                            text == null && a == b && a > 0 -> old.offsetByCodePoints(a, -1)
                            else -> minOf(a,b)
                        }
                        val args = Bundle().apply {
                            putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, old.replaceRange(start, end, text.orEmpty()))
                        }
                        beforeDispatch()
                        refreshFocus()
                        if (!n.isEditable || fieldValue() != old || n.textSelectionStart != a || n.textSelectionEnd != b)
                            reject("NO_FOCUSED_INPUT_FIELD", "Editable field changed during input verification")
                        n.performAction(Node.ACTION_SET_TEXT, args)
                    }
                    code == KeyEvent.KEYCODE_ENTER && Build.VERSION.SDK_INT >= 30 && n.isEditable -> {
                        n.performAction(Node.AccessibilityAction.ACTION_IME_ENTER.id)
                    }
                    n.isClickable && (code == KeyEvent.KEYCODE_DPAD_CENTER || !n.isEditable) -> {
                        n.performAction(Node.ACTION_CLICK)
                    }
                    else -> reject("KEY_UNSUPPORTED_IN_ACCESSIBILITY", "No matching action on focused node")
                }
                if (!ok) reject("INPUT_FAILED", "Focused node rejected accessibility action")
            } finally { if (n !== root) n.recycle() }
        } finally { root.recycle() }
    }

    @RequiresApi(30)
    internal suspend fun captureBitmap(): Bitmap = suspendCancellableCoroutine { cont ->
        takeScreenshot(Display.DEFAULT_DISPLAY, ForkJoinPool.commonPool(), object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val buffer = result.hardwareBuffer
                var hardware: Bitmap? = null
                try {
                    if (!cont.isActive) return
                    hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    val copy = hardware?.copy(Bitmap.Config.ARGB_8888, true)
                        ?: reject("SCREENSHOT_DECODE_FAILED", "Cannot copy screenshot buffer")
                    cont.resume(copy) { _, bitmap, _ -> bitmap.recycle() }
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                } finally { hardware?.recycle(); buffer.close() }
            }
            override fun onFailure(errorCode: Int) {
                val code = mapAccessibilityScreenshotError(errorCode)
                cont.resumeWithException(DeviceControlException(code, "Accessibility screenshot failed ($errorCode)"))
            }
        })
    }

    companion object {
        private val active = AtomicReference<AgyAccessibilityService?>()
        private val connected = MutableStateFlow(false)
        val connectionState = connected.asStateFlow()
        fun isServiceConnected() = active.get() != null
        internal fun requireActive() = active.get() ?: reject("BACKEND_UNAVAILABLE", "Accessibility service is disconnected")
    }
}

internal fun mapAccessibilityScreenshotError(errorCode: Int, sdkInt: Int = Build.VERSION.SDK_INT): String = when {
    errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "FLAG_SECURE_PROTECTED"
    sdkInt >= 34 && errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "FLAG_SECURE_PROTECTED"
    errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "SCREENSHOT_RATE_LIMITED"
    errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "ACCESSIBILITY_SCREENSHOT_DENIED"
    else -> "SCREENSHOT_FAILED"
}

private fun Rect.asWindowBounds() = WindowBounds(left, top, right, bottom)

private const val HOST_PACKAGE = "io.evanescia.agydroid"
private val passiveChrome = Regex(
    "(?:Status\\s?Bar|Navigation\\s?Bar|ScreenDecorOverlay(?:Top|Bottom|Left|Right)?|EdgeBackGesture(?:Handler)?" +
        "|SecondaryHomeHandle|GestureHandle|(?:Display)?Cutout(?:Overlay)?|RoundedCornerOverlay)(?:[ _-]?\\d+)?",
    RegexOption.IGNORE_CASE,
)
private val sensitiveChrome = Regex("shade|keyguard|bouncer|biometric|permission|installer|vpn|dialog", RegexOption.IGNORE_CASE)

internal fun isPassiveAccessibilityDecor(type: Int, focused: Boolean, active: Boolean, pkg: String?, title: String?, cls: String?): Boolean {
    if (type != Win.TYPE_SYSTEM || focused || active || (pkg != null && pkg != "com.android.systemui" && pkg != "android")) return false
    if (title == EmergencyStopOverlay.WINDOW_TITLE || sensitiveChrome.containsMatchIn("$title $cls")) return false
    // Rootlessness or zero bounds alone never attest a system bar: overlays also report TYPE_SYSTEM.
    return passiveChrome.matches(title.orEmpty()) ||
        (title.isNullOrBlank() && pkg == "com.android.systemui" && passiveChrome.matches(cls.orEmpty().substringAfterLast('.')))
}

internal fun selectAccessibilityTarget(list: List<VisibleWindowInfo>): VisibleWindowInfo? {
    val focused = list.filter { it.isFocused }
    if (focused.isNotEmpty()) return focused.singleOrNull()
    if (list.count { it.isApplicationWindow } > 1) return null
    return list.singleOrNull { it.isActive }
}

internal fun accessibilitySnapshot(list: List<VisibleWindowInfo>, focused: VisibleWindowInfo?, verified: Boolean,
    width: Int, height: Int, rotation: Int): Window {
    var approved = focused?.bounds
    val windows = list.filterNot { win ->
        if (!win.isSystemDecor) return@filterNot false
        val bar = win.bounds
        if (win.packageName != null || bar?.isValid != true) return@filterNot true
        val target = approved ?: return@filterNot false
        if (!bar.intersects(target)) return@filterNot true
        // A rootless bar's title cannot attest its owner. An edge strip may be excluded
        // from the authorized rectangle; a floating or full-screen lookalike fails closed.
        val clipped = when {
            bar.left <= target.left && bar.right >= target.right && bar.height <= height / 8 ->
                when {
                    bar.top <= 0 -> target.copy(top = bar.bottom)
                    bar.bottom >= height -> target.copy(bottom = bar.top)
                    else -> null
                }
            bar.top <= target.top && bar.bottom >= target.bottom && bar.width <= width / 8 ->
                when {
                    bar.left <= 0 -> target.copy(left = bar.right)
                    bar.right >= width -> target.copy(right = bar.left)
                    else -> null
                }
            else -> null
        }
        if (clipped?.isValid != true) return@filterNot false
        approved = clipped
        true
    }
    val upper = windows.takeWhile { it !== focused }
    val occlusion = upper.mapNotNull { it.bounds }
    val others = windows.filterNot { verified && it in upper && it.isEmergencyBallAbove(focused) }
    return Window(focusedWindowPackage = focused?.packageName, windowDescriptor = focused?.windowDescriptor,
        logicalWidth = width, logicalHeight = height, rotationDegrees = rotation,
        isFlagSecure = list.any { it.isFlagSecure }, focusedWindowBounds = approved,
        occludingWindowBounds = occlusion, visualOccludingWindowBounds = occlusion,
        coVisiblePackages = others.mapNotNull { it.packageName }.distinct(), visibleWindows = windows,
        isMultiWindowOrSplitScreen = list.count { it.isApplicationWindow } > 1 ||
            focused?.bounds?.let { it.width < width * 0.85 || it.height < height * 0.80 } == true,
        hasUnverifiedCoVisibleWindow = windows.any { it.packageName.isNullOrBlank() || it.bounds?.isValid != true },
        hasWindowInventory = verified && width > 0 && height > 0)
}

internal class AndroidAccessibilityBridge(private val context: Context?) : AccessibilityBridge {
    private val service get() = AgyAccessibilityService.requireActive()
    override fun inspect() = service.inspect()
    override suspend fun tree(window: Window) = service.hierarchy(window)
    override suspend fun screenshot(): AccessibilityBridge.Screenshot {
        val bitmap = try {
            if (Build.VERSION.SDK_INT >= 30) service.captureBitmap()
            else reject("SCREENSHOT_UNSUPPORTED_API28", "No accessibility screenshot API")
        } catch (e: SecurityException) {
            throw DeviceControlException("ACCESSIBILITY_SCREENSHOT_DENIED", "Accessibility screenshot permission denied", e)
        }
        return object : AccessibilityBridge.Screenshot {
            override fun encode(window: Window, scaler: DisplayScaler, maxEdge: Int) =
                scaler.transcodeBitmapScreenshotInMemory(bitmap, window.rotationDegrees, maxEdge, false,
                    window.resolveVerifiedTouchableBounds(), window.visualOccludingWindowBounds)
            override fun close() { if (!bitmap.isRecycled) bitmap.recycle() }
        }
    }
    override fun newGesture(): AccessibilityBridge.Gesture {
        val owner = service
        var previous: GestureDescription.StrokeDescription? = null
        return AccessibilityBridge.Gesture { part, check ->
            val path = Path().apply {
                moveTo(part.x, part.y)
                if (part.x != part.endX || part.y != part.endY) lineTo(part.endX, part.endY)
            }
            val stroke = previous?.continueStroke(path, 0, part.ms, part.willContinue)
                ?: GestureDescription.StrokeDescription(path, 0, part.ms, part.willContinue)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            suspendCancellableCoroutine<Unit> { cont ->
                if (owner !== service) reject("COMMAND_CANCELLED", "Accessibility connection changed")
                check()
                if (!owner.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) = cont.resume(Unit)
                    override fun onCancelled(gestureDescription: GestureDescription?) =
                        cont.resumeWithException(DeviceControlException("COMMAND_CANCELLED", "System cancelled gesture"))
                }, null)) cont.resumeWithException(DeviceControlException("INPUT_FAILED", "System rejected gesture"))
            }
            previous = stroke
        }
    }
    override fun edit(window: Window, text: String, beforeDispatch: () -> Unit) = service.focusedAction(window, 0, text, beforeDispatch)
    override fun key(window: Window, code: Int, beforeDispatch: () -> Unit) {
        val action = when (code) {
            KeyEvent.KEYCODE_BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            KeyEvent.KEYCODE_HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            KeyEvent.KEYCODE_APP_SWITCH -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return service.focusedAction(window, code, null, beforeDispatch)
        }
        beforeDispatch()
        if (!service.performGlobalAction(action)) reject("KEYEVENT_FAILED", "Global action rejected")
    }
    override fun resolveLaunchComponent(pkg: String): String {
        val pm = (context ?: service).packageManager
        val intent = pm.getLaunchIntentForPackage(pkg) ?: reject("LAUNCH_FAILED", "No launcher activity")
        return intent.resolveActivity(pm)?.flattenToString() ?: reject("LAUNCH_FAILED", "Unresolved launcher activity")
    }
    override fun launch(component: String) {
        val name = ComponentName.unflattenFromString(component) ?: reject("LAUNCH_FAILED", "Invalid component")
        (context ?: service).startActivity(Intent.makeMainActivity(name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
