package io.evanescia.agydroid.core.device

/**
 * Structured device-control domain exception carrying a stable machine-readable [errorCode]
 * (e.g., `FLAG_SECURE_PROTECTED`, `SENSITIVE_PASSWORD_FIELD`, `BACKEND_UNAVAILABLE`).
 */
class DeviceControlException(
    val errorCode: String,
    override val message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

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

    enum class ActionCancellability {
        /** Instantaneous once dispatched (`tap`, `pressKey`, `launchApp`); guarded pre-dispatch by `HostSecurityGuard`. */
        INSTANT_IRREVERSIBLE,

        /** Blocking shell child process (`screencap`, `uiautomator`, `swipe`, long-press) killed via `SIGKILL` (`<= 500ms`). */
        CANCELLABLE_SUBPROCESS,

        /** Segmented accessibility gesture (`<= 150ms` slices) aborted between slices. */
        CANCELLABLE_SEGMENTED_GESTURE,
    }

    fun interface InFlightWindowVerifier {
        fun verifyOrThrow(
            window: ForegroundWindowSnapshot,
            uiTreePackages: Set<String>,
        )
    }

    /**
     * Physical display rectangle `[left, top][right, bottom]` (`left` & `top` inclusive,
     * `right` & `bottom` exclusive) bounding a verified target or occluding window.
     */
    data class WindowBounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val isValid: Boolean get() = right > left && bottom > top

        fun containsPoint(x: Int, y: Int): Boolean =
            isValid && x in left until right && y in top until bottom

        fun containsSegment(startX: Int, startY: Int, endX: Int, endY: Int): Boolean =
            containsPoint(startX, startY) && containsPoint(endX, endY)

        fun intersects(other: WindowBounds): Boolean =
            isValid && other.isValid &&
                left < other.right && right > other.left &&
                top < other.bottom && bottom > other.top

        /**
         * Liang-Barsky segment vs half-open rectangle `[left, right) x [top, bottom)` test
         * used to reject swipes whose trajectory crosses an occluding window.
         */
        fun intersectsSegment(x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
            if (!isValid) return false
            if (containsPoint(x0, y0) || containsPoint(x1, y1)) return true
            val minX = left.toDouble()
            val maxX = (right - 1).toDouble()
            val minY = top.toDouble()
            val maxY = (bottom - 1).toDouble()
            if (maxX < minX || maxY < minY) return false

            val dx = (x1 - x0).toDouble()
            val dy = (y1 - y0).toDouble()
            var t0 = 0.0
            var t1 = 1.0
            val p = doubleArrayOf(-dx, dx, -dy, dy)
            val q = doubleArrayOf(x0 - minX, maxX - x0, y0 - minY, maxY - y0)
            for (i in 0..3) {
                val pi = p[i]
                val qi = q[i]
                if (pi == 0.0) {
                    if (qi < 0.0) return false
                } else {
                    val r = qi / pi
                    if (pi < 0.0) {
                        if (r > t1) return false
                        if (r > t0) t0 = r
                    } else {
                        if (r < t0) return false
                        if (r < t1) t1 = r
                    }
                }
            }
            return t0 <= t1
        }

        fun clampTo(displayWidth: Int, displayHeight: Int): WindowBounds =
            WindowBounds(
                left = left.coerceIn(0, displayWidth),
                top = top.coerceIn(0, displayHeight),
                right = right.coerceIn(0, displayWidth),
                bottom = bottom.coerceIn(0, displayHeight),
            )

        fun toBoundsString(): String = "[$left,$top][$right,$bottom]"
    }

    data class VisibleWindowInfo(
        val windowToken: String,
        val packageName: String?,
        val windowDescriptor: String,
        val bounds: WindowBounds?,
        val isFocused: Boolean = false,
        val isFlagSecure: Boolean = false,
        val isSystemDecor: Boolean = false,
        val isTouchable: Boolean = true,
        val isApplicationWindow: Boolean = false,
        val isOverlayWindow: Boolean = false,
        val windowTitle: String? = null,
        val isActive: Boolean = false,
    ) {
        fun isEmergencyBallAbove(focused: VisibleWindowInfo?): Boolean =
            focused?.isFocused == true && focused.isApplicationWindow && !focused.packageName.isNullOrBlank() &&
                focused.packageName != "io.evanescia.agydroid" && focused.windowToken != windowToken &&
                packageName == "io.evanescia.agydroid" && !isFocused && isOverlayWindow &&
                !isApplicationWindow && bounds?.isValid == true &&
                windowTitle == io.evanescia.agydroid.core.device.service.EmergencyStopOverlay.WINDOW_TITLE
    }

    data class ForegroundWindowSnapshot(
        val focusedWindowPackage: String? = null,
        val resumedActivityPackage: String? = null,
        val windowDescriptor: String? = null,
        val resumedActivityDescriptor: String? = null,
        val logicalWidth: Int? = null,
        val logicalHeight: Int? = null,
        val rotationDegrees: Int = 0,
        val isFlagSecure: Boolean = false,
        val focusedWindowBounds: WindowBounds? = null,
        val occludingWindowBounds: List<WindowBounds> = emptyList(),
        val visualOccludingWindowBounds: List<WindowBounds> = occludingWindowBounds,
        val coVisiblePackages: List<String> = emptyList(),
        val visibleWindows: List<VisibleWindowInfo> = emptyList(),
        val isMultiWindowOrSplitScreen: Boolean = false,
        val hasUnverifiedCoVisibleWindow: Boolean = false,
        val hasWindowInventory: Boolean = false,
    ) {
        val primaryForegroundPackage: String?
            get() = focusedWindowPackage?.takeIf { it.isNotBlank() }
                ?: resumedActivityPackage?.takeIf { it.isNotBlank() }

        val allForegroundPackages: List<String>
            get() = buildList {
                focusedWindowPackage?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                resumedActivityPackage?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                for (pkg in coVisiblePackages) {
                    val clean = pkg.trim()
                    if (clean.isNotEmpty()) add(clean)
                }
            }.distinct()

        /**
         * Resolves the verified physical pixel bounds of the active target window.
         * Strictly requires a parsed `Window #` inventory ([hasWindowInventory]) AND explicit
         * [focusedWindowBounds] — never authorizing full-display coordinates when the window
         * inventory is missing, truncated, or contains unverified co-visible windows.
         */
        fun resolveVerifiedTouchableBounds(): WindowBounds? {
            if (hasUnverifiedCoVisibleWindow || !hasWindowInventory) return null
            val dispW = logicalWidth?.takeIf { it > 0 }
            val dispH = logicalHeight?.takeIf { it > 0 }
            val explicit = focusedWindowBounds?.takeIf { it.isValid } ?: return null
            val clamped = if (dispW != null && dispH != null) {
                explicit.clampTo(dispW, dispH)
            } else {
                explicit
            }
            return clamped.takeIf { it.isValid }
        }

        fun isPointInsideVerifiedWindow(x: Int, y: Int): Boolean {
            val verified = resolveVerifiedTouchableBounds() ?: return false
            if (!verified.containsPoint(x, y)) return false
            return occludingWindowBounds.none { it.containsPoint(x, y) }
        }

        fun isSegmentInsideVerifiedWindow(startX: Int, startY: Int, endX: Int, endY: Int): Boolean {
            val verified = resolveVerifiedTouchableBounds() ?: return false
            if (!verified.containsSegment(startX, startY, endX, endY)) return false
            return occludingWindowBounds.none { it.intersectsSegment(startX, startY, endX, endY) }
        }

        fun windowIdentitySummary(): String =
            windowDescriptor?.takeIf { it.isNotBlank() }
                ?: resumedActivityDescriptor?.takeIf { it.isNotBlank() }
                ?: primaryForegroundPackage
                ?: "unknown"

        fun matchesSameWindowIdentity(other: ForegroundWindowSnapshot): Boolean {
            val p1 = primaryForegroundPackage
            val p2 = other.primaryForegroundPackage
            if (p1.isNullOrBlank() || p2.isNullOrBlank() || p1 != p2) return false
            if (allForegroundPackages.toSet() != other.allForegroundPackages.toSet()) return false
            val w1 = windowDescriptor?.trim().orEmpty()
            val w2 = other.windowDescriptor?.trim().orEmpty()
            if (w1.isEmpty() || w2.isEmpty() || w1 != w2) return false
            val a1 = resumedActivityDescriptor?.trim().orEmpty()
            val a2 = other.resumedActivityDescriptor?.trim().orEmpty()
            if (a1 != a2) return false
            if (isFlagSecure || other.isFlagSecure) return false
            if (!hasWindowInventory || !other.hasWindowInventory) return false
            if (hasUnverifiedCoVisibleWindow || other.hasUnverifiedCoVisibleWindow) return false
            if (isMultiWindowOrSplitScreen != other.isMultiWindowOrSplitScreen) return false
            return true
        }

        fun matchesSameDisplayGeometry(other: ForegroundWindowSnapshot): Boolean =
            logicalWidth == other.logicalWidth &&
                logicalHeight == other.logicalHeight &&
                rotationDegrees == other.rotationDegrees &&
                resolveVerifiedTouchableBounds() == other.resolveVerifiedTouchableBounds() &&
                occludingWindowBounds == other.occludingWindowBounds &&
                visualOccludingWindowBounds == other.visualOccludingWindowBounds

        /**
         * Strict window-level target equivalence check: requires matching foreground and co-visible
         * packages, concrete non-blank [windowDescriptor], matching [resumedActivityDescriptor],
         * identical display geometry, rotation, verified window bounds, and non-`FLAG_SECURE`.
         */
        fun matchesSameTargetWindow(other: ForegroundWindowSnapshot): Boolean =
            matchesSameWindowIdentity(other) && matchesSameDisplayGeometry(other)
    }

    data class CapturedScreenFrame(
        val webpBytes: ByteArray,
        val mimeType: String = "image/webp",
        val viewport: DisplayScaler.ScaleViewport,
        val foregroundPackage: String?,
        val preCaptureWindow: ForegroundWindowSnapshot? = null,
        val postCaptureWindow: ForegroundWindowSnapshot? = null,
        val verifiedBounds: WindowBounds? = null,
    )

    data class UiTreeSnapshot(
        val xml: String,
        val viewport: DisplayScaler.ScaleViewport?,
        val hasFocusedPasswordField: Boolean,
        val foregroundPackage: String?,
        val hasFocusedNode: Boolean = false,
        val hasFocusedEditableField: Boolean = false,
        val allPackages: Set<String> = emptySet(),
        val preCaptureWindow: ForegroundWindowSnapshot? = null,
        val postCaptureWindow: ForegroundWindowSnapshot? = null,
        val verifiedBounds: WindowBounds? = null,
        val passwordBounds: List<WindowBounds> = emptyList(),
    )

    val capability: BackendCapability

    val displayScaler: DisplayScaler
        get() = DisplayScaler()

    fun actionCancellability(toolName: String): ActionCancellability =
        when (toolName) {
            "device_screenshot", "device_ui_tree", "device_swipe" -> ActionCancellability.CANCELLABLE_SUBPROCESS
            else -> ActionCancellability.INSTANT_IRREVERSIBLE
        }

    suspend fun cancelActiveOperations(): Long

    suspend fun inspectForegroundWindow(): ForegroundWindowSnapshot =
        throw DeviceControlException("BACKEND_UNAVAILABLE", "Backend $capability does not implement inspectForegroundWindow")

    suspend fun captureScreenshot(
        maxLongEdgePx: Int = DisplayScaler.DEFAULT_MAX_LONG_EDGE_PX,
        windowVerifier: InFlightWindowVerifier? = null,
        additionalMasks: List<WindowBounds> = emptyList(),
    ): CapturedScreenFrame =
        throw DeviceControlException("BACKEND_UNAVAILABLE", "Backend $capability does not support screenshot capture")

    suspend fun dumpUiTree(
        compact: Boolean = true,
        windowVerifier: InFlightWindowVerifier? = null,
        preferredViewport: DisplayScaler.ScaleViewport? = null,
        useSharedViewport: Boolean = true,
    ): UiTreeSnapshot =
        throw DeviceControlException("BACKEND_UNAVAILABLE", "Backend $capability does not support UI tree dump")

    suspend fun tap(
        physicalX: Int,
        physicalY: Int,
        longPressMs: Int = 0,
        expectedWindow: ForegroundWindowSnapshot? = null,
        windowVerifier: InFlightWindowVerifier? = null,
    ): Unit =
        throw DeviceControlException("BACKEND_UNAVAILABLE", "Backend $capability does not support tap")

    suspend fun swipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Int = 350,
        expectedWindow: ForegroundWindowSnapshot? = null,
        windowVerifier: InFlightWindowVerifier? = null,
    ): Unit =
        throw DeviceControlException("BACKEND_UNAVAILABLE", "Backend $capability does not support swipe")

    suspend fun inputText(
        text: String,
        pressEnter: Boolean = false,
        expectedForegroundPackage: String? = null,
        expectedWindow: ForegroundWindowSnapshot? = null,
        windowVerifier: InFlightWindowVerifier? = null,
    ): Unit =
        throw DeviceControlException("BACKEND_UNAVAILABLE", "Backend $capability does not support inputText")

    suspend fun pressKey(
        keyCode: Int,
        expectedWindow: ForegroundWindowSnapshot? = null,
        windowVerifier: InFlightWindowVerifier? = null,
    ): Unit =
        throw DeviceControlException("BACKEND_UNAVAILABLE", "Backend $capability does not support pressKey")

    suspend fun launchApp(
        packageName: String,
        windowVerifier: InFlightWindowVerifier? = null,
    ): Unit =
        throw DeviceControlException("BACKEND_UNAVAILABLE", "Backend $capability does not support launchApp")
}
