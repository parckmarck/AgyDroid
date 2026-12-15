package io.evanescia.agydroid.core.device.driver

import android.system.Os
import android.system.OsConstants
import android.view.KeyEvent
import io.evanescia.agydroid.core.device.DeviceControlException
import io.evanescia.agydroid.core.device.DeviceController
import io.evanescia.agydroid.core.device.DisplayScaler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks active shell child processes (`input`, `screencap`, `uiautomator`) and their descendant
 * process trees so emergency stop forcefully terminates in-flight blocking commands and closes
 * inherited stdout/stderr pipes within `<= 500ms`.
 *
 * Security invariants:
 * 1. `inspectForegroundWindow()` never overwrites [displayScaler]'s cached `latestViewport`
 *    (preserving custom `maxLongEdgePx` screenshot scales);
 * 2. `captureScreenshot` and `dumpUiTree` verify both pre-capture and post-capture window state
 *    (plus every `package` inside `uiautomator` XML) and discard frames/trees if the foreground
 *    window switched mid-capture;
 * 3. `tap`, `swipe`, `pressKey`, and `launchApp` verify live window identity and active execution
 *    lease immediately prior to final input/activity dispatch (preventing same-package window
 *    switches and mid-resolution turn/session revocations);
 * 4. `inputText` positively requires a focused editable non-password field (`hasFocusedEditableField`)
 *    and re-verifies target window & editable focus before falling back to clipboard paste.
 */
open class ShellCommandDriver(
    override val displayScaler: DisplayScaler = DisplayScaler(),
    protected open val transportOverride: CommandTransport? = null,
) : DeviceController {

    internal class TrackedProcessEntry(
        val process: Process,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val privilegedKillHook: ((Process) -> Unit)? = null,
    )

    data class RawCommandResult(
        val exitCode: Int,
        val stdoutBytes: ByteArray,
        val stderrText: String,
        val timedOut: Boolean = false,
        val cancelled: Boolean = false,
    ) {
        val stdoutText: String
            get() = String(stdoutBytes, StandardCharsets.UTF_8)
    }

    enum class PasteResult {
        SUCCESS,
        CANCELLED,
        FAILED,
    }

    interface CommandTransport {
        suspend fun execute(
            script: String,
            stdinBytes: ByteArray? = null,
            timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
            maxStdoutBytes: Int = MAX_TEXT_OUTPUT_BYTES,
        ): RawCommandResult

        /**
         * Injects Unicode / CJK / multiline text into the currently focused non-password input field
         * from the privileged UID (`2000` shell or `0` root) by setting transient sensitive clipboard
         * (`EXTRA_IS_SENSITIVE = true`), dispatching tracked `KEYCODE_PASTE`, and unconditionally
         * clearing the clipboard (even when cancelled). Never dispatches `KEYCODE_ENTER` internally.
         */
        suspend fun pasteUnicodeText(
            text: String,
            timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        ): PasteResult

        /**
         * Captures the active UI hierarchy XML directly into memory (`stdout`) without writing
         * temporary files to `/sdcard`. Concrete privileged drivers (`ShizukuDriver`, `RootDriver`)
         * prefer [PrivilegedUiTreeDumper] so continuous 120Hz animations / ongoing status capsules
         * never trigger AOSP `DumpCommand`'s `ERROR: could not get idle state.` abort.
         */
        suspend fun dumpUiHierarchyXml(
            compact: Boolean,
            expectedPackage: String? = null,
            timeoutMs: Long = UI_TREE_DUMP_TIMEOUT_MS,
            maxStdoutBytes: Int = MAX_TEXT_OUTPUT_BYTES,
        ): RawCommandResult {
            val flag = if (compact) "--compressed " else ""
            return execute(
                script = "/system/bin/uiautomator dump ${flag}/proc/self/fd/1",
                timeoutMs = timeoutMs,
                maxStdoutBytes = maxStdoutBytes,
            )
        }

        fun killActiveCommands(): Int
    }

    override val capability: DeviceController.BackendCapability = DeviceController.BackendCapability.UNAVAILABLE

    internal val activeProcesses: MutableSet<TrackedProcessEntry> =
        Collections.synchronizedSet(mutableSetOf<TrackedProcessEntry>())

    /**
     * Tracks the last window observed directly on this driver instance so standalone driver calls
     * (`driver.captureScreenshot()` -> `driver.tap(...)`) also enforce window-level target identity
     * even when `LocalMcpServer`'s per-session `expectedWindow` parameter is omitted.
     */
    private val lastObservedWindow = AtomicReference<DeviceController.ForegroundWindowSnapshot?>(null)
    private val activeGestureDispatchIdRef = AtomicReference<String?>(null)
    private val screencapCommandCounter = AtomicInteger(0)
    private val inputCommandCounter = AtomicInteger(0)

    /**
     * Structural write-isolation switch used by non-destructive device verification runs so
     * skip-path executions have zero capability to mutate the user's personal clipboard.
     */
    @Volatile
    var clipboardMutationBlocked: Boolean = false

    fun activeGestureDispatchId(): String? = activeGestureDispatchIdRef.get()

    fun dispatchedScreencapCommandCount(): Int = screencapCommandCounter.get()

    fun dispatchedInputCommandCount(): Int = inputCommandCounter.get()

    fun activeProcessCount(): Int = synchronized(activeProcesses) {
        activeProcesses.removeIf { !it.process.isAlive }
        activeProcesses.size
    }

    open fun trackedRootProcessPids(): List<Long> = synchronized(activeProcesses) {
        activeProcesses.removeIf { !it.process.isAlive }
        activeProcesses
            .mapNotNull { extractPidOrNull(it.process)?.takeIf { pid -> pid > 1L } }
            .distinct()
    }

    protected open fun requireTransport(): CommandTransport =
        transportOverride ?: throw DeviceControlException(
            errorCode = "BACKEND_UNAVAILABLE",
            message = "Device control shell transport ($capability) is not initialized",
        )

    override suspend fun cancelActiveOperations(): Long {
        val startNs = System.nanoTime()
        killAllActiveProcesses()
        return ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
    }

    open fun killAllActiveProcesses(): Int {
        val localKilled = killTrackedLocalProcesses(activeProcesses)
        val overrideKilled = transportOverride?.killActiveCommands() ?: 0
        return localKilled + overrideKilled
    }

    override suspend fun inspectForegroundWindow(): DeviceController.ForegroundWindowSnapshot {
        currentCoroutineContext().ensureActive()
        val dumpsysRes = requireTransport().execute(
            script = "dumpsys window displays 2>/dev/null && dumpsys window windows 2>/dev/null || dumpsys window 2>/dev/null",
            timeoutMs = 5_000L,
            maxStdoutBytes = MAX_TEXT_OUTPUT_BYTES,
        )
        if (dumpsysRes.cancelled) {
            throw DeviceControlException("COMMAND_CANCELLED", "Foreground window inspection was cancelled")
        }
        if (dumpsysRes.timedOut || dumpsysRes.exitCode != 0 || dumpsysRes.stdoutText.isBlank()) {
            throw DeviceControlException(
                "WINDOW_INSPECTION_FAILED",
                "Foreground window query failed or timed out (exit=${dumpsysRes.exitCode}, timedOut=${dumpsysRes.timedOut})",
            )
        }
        val firstPass = ShellOutputParser.parseForegroundWindowSnapshot(dumpsysRes.stdoutText)
        val resolved = if (firstPass.logicalWidth != null && firstPass.logicalHeight != null) {
            firstPass
        } else {
            val wmRes = requireTransport().execute(
                script = "wm size 2>/dev/null",
                timeoutMs = 3_000L,
                maxStdoutBytes = 16 * 1024,
            )
            if (wmRes.cancelled) {
                throw DeviceControlException("COMMAND_CANCELLED", "Display size inspection was cancelled")
            }
            if (wmRes.timedOut || wmRes.exitCode != 0) {
                throw DeviceControlException(
                    "WINDOW_INSPECTION_FAILED",
                    "Display size fallback query failed or timed out (exit=${wmRes.exitCode}, timedOut=${wmRes.timedOut})",
                )
            }
            ShellOutputParser.parseForegroundWindowSnapshot(
                dumpsysWindowOutput = dumpsysRes.stdoutText,
                wmSizeFallbackOutput = wmRes.stdoutText,
            )
        }
        // NOTE: Do NOT call `displayScaler.updateLatestViewport(...)` here!
        // Updating viewport during foreground inspection would clobber custom `maxLongEdgePx` viewports!
        return resolved
    }

    override suspend fun captureScreenshot(
        maxLongEdgePx: Int,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
        additionalMasks: List<DeviceController.WindowBounds>,
    ): DeviceController.CapturedScreenFrame {
        val preSnap = inspectForegroundWindow()
        if (preSnap.isFlagSecure) {
            throw DeviceControlException(
                errorCode = "FLAG_SECURE_PROTECTED",
                message = "Foreground or co-visible window ('${preSnap.primaryForegroundPackage ?: "unknown"}') sets FLAG_SECURE; refusing capture",
            )
        }
        windowVerifier?.verifyOrThrow(preSnap, emptySet())
        val preVerifiedBounds = preSnap.resolveVerifiedTouchableBounds()
            ?: throw DeviceControlException(
                errorCode = "UNVERIFIED_WINDOW_BOUNDS",
                message = "Unable to reliably verify visible window bounds or co-visible window owners for '${preSnap.windowIdentitySummary()}'; refusing full-display capture",
            )

        screencapCommandCounter.incrementAndGet()
        val capRes = requireTransport().execute(
            script = "/system/bin/screencap -p",
            timeoutMs = 10_000L,
            maxStdoutBytes = MAX_SCREENSHOT_RAW_BYTES,
        )
        if (capRes.cancelled) {
            throw DeviceControlException("COMMAND_CANCELLED", "Screenshot capture was cancelled")
        }
        if (capRes.timedOut) {
            throw DeviceControlException("COMMAND_TIMEOUT", "screencap -p timed out")
        }
        if (capRes.exitCode != 0 || capRes.stdoutBytes.size < 32) {
            throw DeviceControlException(
                errorCode = "FLAG_SECURE_PROTECTED",
                message = "Screenshot capture blocked or empty (exit=${capRes.exitCode}, bytes=${capRes.stdoutBytes.size}; likely FLAG_SECURE or DRM surface)",
            )
        }

        // Post-capture sandwich check BEFORE transcoding/committing viewport or returning frame!
        currentCoroutineContext().ensureActive()
        val postSnap = inspectForegroundWindow()
        if (postSnap.isFlagSecure) {
            throw DeviceControlException(
                errorCode = "FLAG_SECURE_PROTECTED",
                message = "Foreground or co-visible window transitioned to FLAG_SECURE during screenshot capture; discarding frame",
            )
        }
        windowVerifier?.verifyOrThrow(postSnap, emptySet())
        val postVerifiedBounds = postSnap.resolveVerifiedTouchableBounds()
            ?: throw DeviceControlException(
                errorCode = "UNVERIFIED_WINDOW_BOUNDS",
                message = "Unable to reliably verify post-capture window bounds for '${postSnap.windowIdentitySummary()}'; discarding frame",
            )
        if (!preSnap.matchesSameTargetWindow(postSnap) || preVerifiedBounds != postVerifiedBounds) {
            throw DeviceControlException(
                errorCode = "WINDOW_CHANGED_DURING_CAPTURE",
                message = "Foreground window or bounds changed during screenshot capture ('${preSnap.windowIdentitySummary()}' -> '${postSnap.windowIdentitySummary()}'); discarding ambiguous frame",
            )
        }

        val transcoded = displayScaler.transcodePngScreenshotInMemory(
            rawPngBytes = capRes.stdoutBytes,
            rotationDegrees = postSnap.rotationDegrees,
            targetLongEdgePx = maxLongEdgePx,
            commitViewport = false,
            visibleBounds = postVerifiedBounds,
            occludingBounds = postSnap.visualOccludingWindowBounds + additionalMasks,
        )
        if (transcoded.viewport.physicalWidth != postSnap.logicalWidth ||
            transcoded.viewport.physicalHeight != postSnap.logicalHeight) {
            throw DeviceControlException("WINDOW_CHANGED_DURING_CAPTURE", "Screenshot dimensions differ from verified display")
        }
        displayScaler.updateLatestViewport(transcoded.viewport)
        lastObservedWindow.set(postSnap)
        return DeviceController.CapturedScreenFrame(
            webpBytes = transcoded.webpBytes,
            mimeType = "image/webp",
            viewport = transcoded.viewport,
            foregroundPackage = postSnap.primaryForegroundPackage,
            preCaptureWindow = preSnap,
            postCaptureWindow = postSnap,
            verifiedBounds = postVerifiedBounds,
        )
    }

    override suspend fun dumpUiTree(
        compact: Boolean,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
        preferredViewport: DisplayScaler.ScaleViewport?,
        useSharedViewport: Boolean,
    ): DeviceController.UiTreeSnapshot {
        val snapshot = dumpUiTreeInternal(
            compact = compact,
            preferredViewport = preferredViewport,
            useSharedViewport = useSharedViewport,
            commitSharedViewport = useSharedViewport,
            windowVerifier = windowVerifier,
        )
        if (useSharedViewport) {
            lastObservedWindow.set(snapshot.postCaptureWindow)
        }
        return snapshot
    }

    private suspend fun dumpUiTreeInternal(
        compact: Boolean,
        preferredViewport: DisplayScaler.ScaleViewport?,
        useSharedViewport: Boolean,
        commitSharedViewport: Boolean,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
    ): DeviceController.UiTreeSnapshot {
        val preSnap = inspectForegroundWindow()
        windowVerifier?.verifyOrThrow(preSnap, emptySet())
        val expectedPrePkg = preSnap.primaryForegroundPackage
            ?: throw DeviceControlException(
                errorCode = "UNKNOWN_FOREGROUND",
                message = "Unable to verify foreground window owner before UI tree capture",
            )
        val preVerifiedBounds = preSnap.resolveVerifiedTouchableBounds()
            ?: throw DeviceControlException(
                errorCode = "UNVERIFIED_WINDOW_BOUNDS",
                message = "Unable to reliably verify window inventory or visible bounds for '${preSnap.windowIdentitySummary()}' before UI tree capture",
            )

        // Streams UI hierarchy XML directly into memory (`/proc/self/fd/1` stdout) with zero files
        // written to `/sdcard`, preferring `PrivilegedUiTreeDumper` on real devices so continuous
        // 120Hz animations / ongoing foreground status capsules never trigger `could not get idle state`.
        val dumpRes = requireTransport().dumpUiHierarchyXml(
            compact = compact,
            expectedPackage = expectedPrePkg,
            timeoutMs = UI_TREE_DUMP_TIMEOUT_MS,
            maxStdoutBytes = MAX_TEXT_OUTPUT_BYTES,
        )
        if (dumpRes.cancelled) {
            throw DeviceControlException("COMMAND_CANCELLED", "uiautomator dump was cancelled")
        }
        if (dumpRes.timedOut) {
            throw DeviceControlException("COMMAND_TIMEOUT", "uiautomator dump timed out")
        }
        if (dumpRes.exitCode != 0 && dumpRes.stdoutBytes.isEmpty()) {
            throw DeviceControlException(
                errorCode = "UI_TREE_UNAVAILABLE",
                message = "uiautomator dump failed with exit=${dumpRes.exitCode} (${dumpRes.stderrText.trim().ifEmpty { "no verified window root" }.take(180)})",
            )
        }

        val sanitizedPre = ShellOutputParser.sanitizeUiTreeXml(dumpRes.stdoutText, viewport = null)
        if (sanitizedPre.xml.isEmpty()) {
            throw DeviceControlException(
                errorCode = "UI_TREE_UNAVAILABLE",
                message = "Failed to capture active UI hierarchy XML (${dumpRes.stderrText.trim().ifEmpty { "empty output" }.take(180)})",
            )
        }

        // Post-dump sandwich check + full node package blacklist check BEFORE returning XML!
        currentCoroutineContext().ensureActive()
        val postSnap = inspectForegroundWindow()
        windowVerifier?.verifyOrThrow(postSnap, sanitizedPre.allPackages)
        if (!preSnap.matchesSameTargetWindow(postSnap)) {
            throw DeviceControlException(
                errorCode = "WINDOW_CHANGED_DURING_CAPTURE",
                message = "Foreground window changed during UI tree dump ('${preSnap.windowIdentitySummary()}' -> '${postSnap.windowIdentitySummary()}'); discarding ambiguous tree",
            )
        }

        // Strict provenance check: confirm the dumped XML root `<node>` itself belongs to `postSnap`'s
        // authorized foreground window (rejecting split-screen/background app B trees or unowned roots).
        val authorizedForegroundPkg = postSnap.primaryForegroundPackage
            ?: throw DeviceControlException(
                errorCode = "UNKNOWN_FOREGROUND",
                message = "Unable to verify foreground window owner after UI tree capture",
            )
        val xmlRootOwnerPkg = sanitizedPre.rootPackage
        if (xmlRootOwnerPkg.isNullOrBlank() || !xmlRootOwnerPkg.equals(authorizedForegroundPkg, ignoreCase = true)) {
            throw DeviceControlException(
                errorCode = "UI_TREE_UNAVAILABLE",
                message = "Dumped UI hierarchy root owner ('${xmlRootOwnerPkg ?: "unknown"}') does not match authorized foreground window '${postSnap.windowIdentitySummary()}'; discarding mismatched tree",
            )
        }

        val physW = postSnap.logicalWidth ?: sanitizedPre.maxBoundsRight
        val physH = postSnap.logicalHeight ?: sanitizedPre.maxBoundsBottom
        val postVerifiedBounds = postSnap.resolveVerifiedTouchableBounds()
            ?: throw DeviceControlException(
                errorCode = "UNVERIFIED_WINDOW_BOUNDS",
                message = "Unable to reliably verify window inventory or touchable bounds for '${postSnap.windowIdentitySummary()}' after UI tree capture",
            )
        if (preVerifiedBounds != postVerifiedBounds) {
            throw DeviceControlException(
                errorCode = "WINDOW_CHANGED_DURING_CAPTURE",
                message = "Verified window bounds changed during UI tree capture (${preVerifiedBounds.toBoundsString()} -> ${postVerifiedBounds.toBoundsString()})",
            )
        }
        val candidateVp = preferredViewport ?: if (useSharedViewport) displayScaler.latestViewport else null
        val effectiveVp = when {
            candidateVp != null && physW > 0 && physH > 0 &&
                candidateVp.matchesPhysicalGeometry(physW, physH, postSnap.rotationDegrees) -> candidateVp

            physW > 0 && physH > 0 -> {
                val computed = displayScaler.computeViewport(
                    physicalWidth = physW,
                    physicalHeight = physH,
                    rotationDegrees = postSnap.rotationDegrees,
                )
                if (commitSharedViewport) {
                    displayScaler.updateLatestViewport(computed)
                } else {
                    computed
                }
            }

            else -> candidateVp
        }

        val finalSanitized = ShellOutputParser.sanitizeUiTreeXml(
            rawDumpOutput = dumpRes.stdoutText,
            viewport = effectiveVp,
            approvedBounds = postVerifiedBounds,
            occludingBounds = postSnap.occludingWindowBounds,
        )

        return DeviceController.UiTreeSnapshot(
            xml = finalSanitized.xml,
            viewport = effectiveVp,
            hasFocusedPasswordField = finalSanitized.hasFocusedPasswordField,
            passwordBounds = finalSanitized.passwordBounds,
            foregroundPackage = finalSanitized.rootPackage,
            hasFocusedNode = finalSanitized.hasFocusedNode,
            hasFocusedEditableField = finalSanitized.hasFocusedEditableField,
            allPackages = finalSanitized.allPackages,
            preCaptureWindow = preSnap,
            postCaptureWindow = postSnap,
            verifiedBounds = postVerifiedBounds,
        )
    }

    private suspend fun verifyPreDispatchTargetWindowOrThrow(
        actionLabel: String,
        expectedWindow: DeviceController.ForegroundWindowSnapshot?,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
        enforceStandaloneCachedWindow: Boolean,
    ): DeviceController.ForegroundWindowSnapshot {
        val referenceWindow = expectedWindow
            ?: if (enforceStandaloneCachedWindow) lastObservedWindow.get() else null
        val liveSnap = inspectForegroundWindow()
        windowVerifier?.verifyOrThrow(liveSnap, emptySet())
        if (referenceWindow != null && !referenceWindow.matchesSameTargetWindow(liveSnap)) {
            throw DeviceControlException(
                errorCode = "TARGET_WINDOW_CHANGED",
                message = "Foreground window changed ('${referenceWindow.windowIdentitySummary()}' -> '${liveSnap.windowIdentitySummary()}') before $actionLabel; aborting input dispatch",
            )
        }
        return liveSnap
    }

    override suspend fun tap(
        physicalX: Int,
        physicalY: Int,
        longPressMs: Int,
        expectedWindow: DeviceController.ForegroundWindowSnapshot?,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
    ) {
        val liveSnap = verifyPreDispatchTargetWindowOrThrow(
            actionLabel = if (longPressMs > 0) "long_press" else "tap",
            expectedWindow = expectedWindow,
            windowVerifier = windowVerifier,
            enforceStandaloneCachedWindow = true,
        )
        val verifiedBounds = liveSnap.resolveVerifiedTouchableBounds()
            ?: throw DeviceControlException(
                errorCode = "UNVERIFIED_WINDOW_BOUNDS",
                message = "Unable to verify touchable window bounds for '${liveSnap.windowIdentitySummary()}'; refusing tap",
            )
        if (physicalX < 0 || physicalY < 0 || !liveSnap.isPointInsideVerifiedWindow(physicalX, physicalY)) {
            throw DeviceControlException(
                errorCode = "OUT_OF_WINDOW_BOUNDS",
                message = "Tap coordinate ($physicalX, $physicalY) falls outside verified window bounds ${verifiedBounds.toBoundsString()} (or inside an occluding window)",
            )
        }

        val x = physicalX
        val y = physicalY
        val dispatchId = if (longPressMs > 0) "agydroid-gesture-${java.util.UUID.randomUUID()}" else null
        val cmd = if (longPressMs > 0) {
            val hold = longPressMs.coerceIn(100, 5_000)
            "AGY_GESTURE_DISPATCH_ID='$dispatchId' exec /system/bin/input touchscreen swipe $x $y $x $y $hold"
        } else {
            "/system/bin/input touchscreen tap $x $y"
        }
        if (dispatchId != null) {
            activeGestureDispatchIdRef.set(dispatchId)
        }
        inputCommandCounter.incrementAndGet()
        val res = try {
            requireTransport().execute(
                script = cmd,
                timeoutMs = (longPressMs.coerceAtLeast(0) + 5_000L),
            )
        } finally {
            if (dispatchId != null) {
                activeGestureDispatchIdRef.compareAndSet(dispatchId, null)
            }
        }
        if (res.cancelled) {
            throw DeviceControlException("COMMAND_CANCELLED", "Tap gesture was cancelled")
        }
        if (res.timedOut || res.exitCode != 0) {
            throw DeviceControlException(
                errorCode = "INPUT_FAILED",
                message = "Tap injection failed at ($x, $y) (exit=${res.exitCode})",
            )
        }
    }

    override suspend fun swipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Int,
        expectedWindow: DeviceController.ForegroundWindowSnapshot?,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
    ) {
        val liveSnap = verifyPreDispatchTargetWindowOrThrow(
            actionLabel = "swipe",
            expectedWindow = expectedWindow,
            windowVerifier = windowVerifier,
            enforceStandaloneCachedWindow = true,
        )
        val verifiedBounds = liveSnap.resolveVerifiedTouchableBounds()
            ?: throw DeviceControlException(
                errorCode = "UNVERIFIED_WINDOW_BOUNDS",
                message = "Unable to verify touchable window bounds for '${liveSnap.windowIdentitySummary()}'; refusing swipe",
            )
        if (startX < 0 || startY < 0 || endX < 0 || endY < 0 ||
            !liveSnap.isSegmentInsideVerifiedWindow(startX, startY, endX, endY)
        ) {
            throw DeviceControlException(
                errorCode = "OUT_OF_WINDOW_BOUNDS",
                message = "Swipe trajectory ($startX,$startY)->($endX,$endY) crosses outside verified window bounds ${verifiedBounds.toBoundsString()} (or intersects an occluding window)",
            )
        }

        val sx = startX
        val sy = startY
        val ex = endX
        val ey = endY
        val dur = durationMs.coerceIn(50, 5_000)
        val dispatchId = "agydroid-gesture-${java.util.UUID.randomUUID()}"
        activeGestureDispatchIdRef.set(dispatchId)
        inputCommandCounter.incrementAndGet()
        val res = try {
            requireTransport().execute(
                script = "AGY_GESTURE_DISPATCH_ID='$dispatchId' exec /system/bin/input touchscreen swipe $sx $sy $ex $ey $dur",
                timeoutMs = dur + 5_000L,
            )
        } finally {
            activeGestureDispatchIdRef.compareAndSet(dispatchId, null)
        }
        if (res.cancelled) {
            throw DeviceControlException("COMMAND_CANCELLED", "Swipe gesture was cancelled")
        }
        if (res.timedOut || res.exitCode != 0) {
            throw DeviceControlException(
                errorCode = "SWIPE_ABORTED_OR_FAILED",
                message = "Swipe gesture aborted or failed (exit=${res.exitCode}, timedOut=${res.timedOut})",
            )
        }
    }

    private suspend fun verifyEditableInputTargetOrThrow(
        expectedForegroundPackage: String?,
        expectedWindow: DeviceController.ForegroundWindowSnapshot?,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
    ): DeviceController.UiTreeSnapshot {
        val uiCheck = try {
            dumpUiTreeInternal(
                compact = true,
                preferredViewport = null,
                useSharedViewport = false,
                commitSharedViewport = false,
                windowVerifier = windowVerifier,
            )
        } catch (ce: CancellationException) {
            throw ce
        }

        val postWin = uiCheck.postCaptureWindow
        if (expectedWindow != null && (postWin == null || !expectedWindow.matchesSameTargetWindow(postWin))) {
            throw DeviceControlException(
                errorCode = "TARGET_WINDOW_CHANGED",
                message = "Foreground window changed ('${expectedWindow.windowIdentitySummary()}' -> '${postWin?.windowIdentitySummary() ?: "unknown"}') before text input; aborting",
            )
        }
        if (!expectedForegroundPackage.isNullOrBlank() &&
            uiCheck.foregroundPackage != expectedForegroundPackage
        ) {
            throw DeviceControlException(
                errorCode = "TARGET_WINDOW_CHANGED",
                message = "Foreground package changed from '$expectedForegroundPackage' to '${uiCheck.foregroundPackage}' before text input; aborting",
            )
        }
        if (uiCheck.hasFocusedPasswordField) {
            throw DeviceControlException(
                errorCode = "SENSITIVE_PASSWORD_FIELD",
                message = "Focused UI element is marked password=true; host security guard refuses automated password entry",
            )
        }
        if (!uiCheck.hasFocusedEditableField) {
            val detail = if (uiCheck.hasFocusedNode) {
                "Focused UI element is not a confirmed editable text field (e.g. button or non-editable view); refusing text input"
            } else {
                "Cannot confirm a focused editable input field in active UI tree; refusing blind text input"
            }
            throw DeviceControlException(
                errorCode = "NO_FOCUSED_INPUT_FIELD",
                message = detail,
            )
        }
        return uiCheck
    }

    override suspend fun inputText(
        text: String,
        pressEnter: Boolean,
        expectedForegroundPackage: String?,
        expectedWindow: DeviceController.ForegroundWindowSnapshot?,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
    ) {
        require(text.isNotEmpty()) { "Input text must not be empty" }
        require(text.length <= 4096) { "Input text exceeds 4096-character limit" }

        val referenceWindow = expectedWindow ?: lastObservedWindow.get()
        val initialCheck = verifyEditableInputTargetOrThrow(
            expectedForegroundPackage = expectedForegroundPackage,
            expectedWindow = referenceWindow,
            windowVerifier = windowVerifier,
        )
        val lockedTargetWindow = referenceWindow ?: initialCheck.postCaptureWindow

        // Report text insertion separately from submission.
        var textInserted = false
        if (isSafeDirectAsciiInput(text)) {
            val escaped = encodeForAndroidInputText(text)
            inputCommandCounter.incrementAndGet()
            val res = requireTransport().execute(
                script = "/system/bin/input keyboard text '$escaped'",
                timeoutMs = 8_000L,
            )
            if (res.cancelled) {
                throw DeviceControlException("COMMAND_CANCELLED", "ASCII text input was cancelled")
            }
            if (res.timedOut) {
                throw DeviceControlException("COMMAND_TIMEOUT", "ASCII text input timed out")
            }
            if (res.exitCode == 0) {
                textInserted = true
            } else {
                // ASCII `input keyboard text` itself failed -> refresh & re-verify window, session/turn lease,
                // non-password status, and confirmed editable focus BEFORE falling back to clipboard paste!
                verifyEditableInputTargetOrThrow(
                    expectedForegroundPackage = expectedForegroundPackage ?: initialCheck.foregroundPackage,
                    expectedWindow = lockedTargetWindow,
                    windowVerifier = windowVerifier,
                )
            }
        }

        if (!textInserted) {
            if (clipboardMutationBlocked) {
                throw DeviceControlException(
                    errorCode = "CLIPBOARD_MUTATION_FORBIDDEN",
                    message = "Clipboard paste text injection is structurally disabled while preserving non-restorable user clipboard",
                )
            }
            inputCommandCounter.incrementAndGet()
            when (requireTransport().pasteUnicodeText(text = text, timeoutMs = 10_000L)) {
                PasteResult.CANCELLED -> throw DeviceControlException(
                    errorCode = "COMMAND_CANCELLED",
                    message = "Unicode clipboard paste was cancelled",
                )
                PasteResult.FAILED -> throw DeviceControlException(
                    errorCode = "TEXT_INPUT_FAILED",
                    message = "Failed to inject Unicode/Chinese text into focused field",
                )
                PasteResult.SUCCESS -> {
                    textInserted = true
                }
            }
        }

        // Recheck authorization before submitting.
        // Re-confirms session liveness, active prompt turn, and target window identity right before ENTER,
        // and NEVER re-sends or re-pastes text if ENTER fails or is cancelled.
        if (pressEnter) {
            currentCoroutineContext().ensureActive()
            verifyPreDispatchTargetWindowOrThrow(
                actionLabel = "input_text_enter",
                expectedWindow = lockedTargetWindow,
                windowVerifier = windowVerifier,
                enforceStandaloneCachedWindow = true,
            )
            inputCommandCounter.incrementAndGet()
            val enterRes = requireTransport().execute(
                script = "/system/bin/input keyevent ${KeyEvent.KEYCODE_ENTER}",
                timeoutMs = 5_000L,
            )
            if (enterRes.cancelled) {
                throw DeviceControlException(
                    errorCode = "COMMAND_CANCELLED",
                    message = "Trailing ENTER key after text input was cancelled",
                )
            }
            if (enterRes.timedOut || enterRes.exitCode != 0) {
                throw DeviceControlException(
                    errorCode = "ENTER_KEY_FAILED",
                    message = "Text was inserted, but trailing ENTER key failed (exit=${enterRes.exitCode}, timedOut=${enterRes.timedOut}); text was not re-sent",
                )
            }
        }
    }

    override suspend fun pressKey(
        keyCode: Int,
        expectedWindow: DeviceController.ForegroundWindowSnapshot?,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
    ) {
        verifyPreDispatchTargetWindowOrThrow(
            actionLabel = "press_key($keyCode)",
            expectedWindow = expectedWindow,
            windowVerifier = windowVerifier,
            enforceStandaloneCachedWindow = false,
        )

        inputCommandCounter.incrementAndGet()
        val res = requireTransport().execute(
            script = "/system/bin/input keyevent $keyCode",
            timeoutMs = 5_000L,
        )
        if (keyCode == KeyEvent.KEYCODE_BACK ||
            keyCode == KeyEvent.KEYCODE_HOME ||
            keyCode == KeyEvent.KEYCODE_APP_SWITCH
        ) {
            lastObservedWindow.set(null)
        }
        if (res.cancelled) {
            throw DeviceControlException("COMMAND_CANCELLED", "Key event injection was cancelled")
        }
        if (res.timedOut || res.exitCode != 0) {
            throw DeviceControlException(
                errorCode = "KEYEVENT_FAILED",
                message = "Key event ($keyCode) injection failed (exit=${res.exitCode})",
            )
        }
    }

    override suspend fun launchApp(
        packageName: String,
        windowVerifier: DeviceController.InFlightWindowVerifier?,
    ) {
        val trimmed = packageName.trim()
        require(SAFE_PACKAGE_REGEX.matches(trimmed)) { "Invalid package name: $trimmed" }
        lastObservedWindow.set(null)

        val resolveRes = requireTransport().execute(
            script = "/system/bin/cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $trimmed",
            timeoutMs = 6_000L,
        )
        if (resolveRes.cancelled) {
            throw DeviceControlException("COMMAND_CANCELLED", "App launch resolution was cancelled")
        }
        val component = ShellOutputParser.parseResolvedActivityComponent(resolveRes.stdoutText)
            ?: throw DeviceControlException(
                errorCode = "LAUNCH_FAILED",
                message = "No launchable MAIN/LAUNCHER activity found for package '$trimmed'",
            )

        // Re-verify active session, prompt turn lease, target package blacklist, and foreground dialog state
        // between component resolution and final `am start` activity launch!
        if (windowVerifier != null) {
            val preStartSnap = inspectForegroundWindow()
            val resolvedComponentPkg = component.substringBefore('/').trim()
            val targetPackagesToVerify = buildSet {
                add(trimmed)
                if (resolvedComponentPkg.isNotEmpty()) add(resolvedComponentPkg)
            }
            windowVerifier.verifyOrThrow(preStartSnap, targetPackagesToVerify)
        }

        val startRes = requireTransport().execute(
            script = "/system/bin/am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n '$component'",
            timeoutMs = 10_000L,
        )
        if (startRes.cancelled) {
            throw DeviceControlException("COMMAND_CANCELLED", "App launch was cancelled")
        }
        val out = startRes.stdoutText + "\n" + startRes.stderrText
        if (startRes.timedOut || startRes.exitCode != 0 || out.contains("Error:", ignoreCase = true) || out.contains("SecurityException")) {
            throw DeviceControlException(
                errorCode = "LAUNCH_FAILED",
                message = "Failed to launch '$trimmed' ($component): ${out.trim().take(200)}",
            )
        }
    }

    protected suspend fun executeLocalProcessCommand(
        command: List<String>,
        stdinBytes: ByteArray? = null,
        timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        maxStdoutBytes: Int = MAX_TEXT_OUTPUT_BYTES,
        privilegedKillHook: ((Process) -> Unit)? = null,
    ): RawCommandResult = withContext(Dispatchers.IO) {
        ensureActive()
        runInterruptible {
            execProcessTracked(
                processRegistry = activeProcesses,
                command = command,
                stdinBytes = stdinBytes,
                timeoutMs = timeoutMs,
                maxStdoutBytes = maxStdoutBytes,
                privilegedKillHook = privilegedKillHook,
            )
        }
    }

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MS = 10_000L
        const val UI_TREE_DUMP_TIMEOUT_MS = 15_000L
        const val MAX_TEXT_OUTPUT_BYTES = 2 * 1024 * 1024
        const val MAX_SCREENSHOT_RAW_BYTES = 24 * 1024 * 1024

        internal suspend fun executePrivilegedUiTreeDumpWithFallback(
            transport: CommandTransport,
            apkPath: String?,
            compact: Boolean,
            expectedPackage: String? = null,
            timeoutMs: Long,
            maxStdoutBytes: Int,
            hasFrameworkUiAutomatorJar: Boolean = File("/system/framework/uiautomator.jar").isFile,
        ): RawCommandResult {
            val validApk = apkPath?.takeIf { it.isNotBlank() && File(it).isFile }
            if (validApk != null && hasFrameworkUiAutomatorJar) {
                val fastRes = transport.execute(
                    script = PrivilegedUiTreeDumper.buildAppProcessDumpScript(
                        apkPath = validApk,
                        compact = compact,
                        expectedPackage = expectedPackage,
                    ),
                    timeoutMs = timeoutMs,
                    maxStdoutBytes = maxStdoutBytes,
                )
                if (fastRes.cancelled || fastRes.timedOut) {
                    return fastRes
                }
                if (fastRes.exitCode == PrivilegedUiTreeDumper.EXIT_UNVERIFIED_WINDOW ||
                    fastRes.stderrText.contains(PrivilegedUiTreeDumper.UNVERIFIED_WINDOW_MARKER)
                ) {
                    // Window focus/owner verification explicitly rejected the live window state:
                    // NEVER fall back to `/system/bin/uiautomator dump` to bypass window attribution!
                    return fastRes
                }
                if (fastRes.exitCode == 0 && fastRes.stdoutText.contains("<hierarchy")) {
                    return fastRes
                }
            }
            val flag = if (compact) "--compressed " else ""
            return transport.execute(
                script = "/system/bin/uiautomator dump ${flag}/proc/self/fd/1",
                timeoutMs = timeoutMs,
                maxStdoutBytes = maxStdoutBytes,
            )
        }

        private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

        internal fun isSafeDirectAsciiInput(text: String): Boolean {
            if (text.isEmpty() || text.length > 240) return false
            for (ch in text) {
                if (ch.code !in 0x20..0x7E) return false
                if (ch == '%' || ch == '\'' || ch == '\\' || ch == '`' || ch == '$' || ch == '"' || ch == ';' || ch == '&' || ch == '|' || ch == '<' || ch == '>' || ch == '(' || ch == ')') {
                    return false
                }
            }
            return true
        }

        internal fun encodeForAndroidInputText(ascii: String): String =
            ascii.replace(" ", "%s")

        internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                val remaining = maxBytes - total
                if (n > remaining) {
                    if (remaining > 0) {
                        out.write(buf, 0, remaining)
                    }
                    throw IllegalStateException("Command output exceeded safety ceiling ($maxBytes bytes)")
                }
                out.write(buf, 0, n)
                total += n
            }
            return out.toByteArray()
        }

        internal fun execProcessTracked(
            processRegistry: MutableSet<TrackedProcessEntry>,
            command: List<String>,
            stdinBytes: ByteArray?,
            timeoutMs: Long,
            maxStdoutBytes: Int,
            privilegedKillHook: ((Process) -> Unit)? = null,
            processStarterGate: (((() -> Process) -> TrackedProcessEntry?))? = null,
        ): RawCommandResult {
            val pb = ProcessBuilder(command)
            val entry: TrackedProcessEntry
            val proc: Process
            if (processStarterGate != null) {
                val gatedEntry = processStarterGate { pb.start() }
                    ?: return RawCommandResult(
                        exitCode = -1,
                        stdoutBytes = ByteArray(0),
                        stderrText = "Cancelled prior to process dispatch",
                        timedOut = true,
                        cancelled = true,
                    )
                entry = gatedEntry
                proc = gatedEntry.process
            } else {
                proc = pb.start()
                entry = TrackedProcessEntry(proc, privilegedKillHook = privilegedKillHook)
                processRegistry.add(entry)
            }

            fun terminateTrackedEntry() {
                runCatching { entry.privilegedKillHook?.invoke(proc) }
                forceKillProcessAndGroup(proc)
            }

            val stdoutHolder = AtomicReference(ByteArray(0))
            val stderrHolder = AtomicReference("")
            val overflowError = AtomicReference<Throwable?>(null)

            val outReader = Thread(
                {
                    try {
                        stdoutHolder.set(readBoundedBytes(proc.inputStream, maxStdoutBytes))
                    } catch (t: Throwable) {
                        if (!entry.cancelled.get()) {
                            overflowError.set(t)
                        }
                        terminateTrackedEntry()
                    }
                },
                "agydroid-shell-stdout",
            ).apply { isDaemon = true; start() }

            val errReader = Thread(
                {
                    try {
                        val bytes = readBoundedBytes(proc.errorStream, 64 * 1024)
                        stderrHolder.set(String(bytes, StandardCharsets.UTF_8))
                    } catch (_: Throwable) {
                    }
                },
                "agydroid-shell-stderr",
            ).apply { isDaemon = true; start() }

            if (stdinBytes != null && stdinBytes.isNotEmpty()) {
                runCatching {
                    proc.outputStream.use { out ->
                        out.write(stdinBytes)
                        out.flush()
                    }
                }
            } else {
                runCatching { proc.outputStream.close() }
            }

            var timedOut = false
            try {
                val exited = try {
                    proc.waitFor(timeoutMs.coerceAtLeast(50L), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    entry.cancelled.set(true)
                    terminateTrackedEntry()
                    Thread.currentThread().interrupt()
                    false
                }
                if (!exited) {
                    timedOut = true
                    terminateTrackedEntry()
                    runCatching { proc.waitFor(120L, TimeUnit.MILLISECONDS) }
                }
                val joinBudgetMs = if (entry.cancelled.get() || timedOut) 150L else 1_000L
                runCatching { outReader.join(joinBudgetMs) }
                runCatching { errReader.join(joinBudgetMs) }
            } finally {
                processRegistry.remove(entry)
            }

            val wasCancelled = entry.cancelled.get()
            if (!wasCancelled) {
                overflowError.get()?.let { err ->
                    throw DeviceControlException("OUTPUT_TOO_LARGE", err.message ?: "Command stdout exceeded limit", err)
                }
            }

            val exit = if (timedOut || wasCancelled) {
                -1
            } else {
                runCatching { proc.exitValue() }.getOrDefault(-1)
            }

            return RawCommandResult(
                exitCode = exit,
                stdoutBytes = stdoutHolder.get(),
                stderrText = stderrHolder.get(),
                timedOut = timedOut || wasCancelled,
                cancelled = wasCancelled,
            )
        }

        internal fun killTrackedLocalProcesses(registry: MutableSet<TrackedProcessEntry>): Int {
            val snapshot = synchronized(registry) {
                val list = registry.toList()
                registry.clear()
                list
            }
            var firstFailure: Throwable? = null
            for (entry in snapshot) {
                entry.cancelled.set(true)
                runCatching { entry.privilegedKillHook?.invoke(entry.process) }.onFailure {
                    if (firstFailure == null) firstFailure = it
                }
                runCatching { forceKillProcessAndGroup(entry.process) }.onFailure {
                    if (firstFailure == null) firstFailure = it
                }
            }
            firstFailure?.let { throw it }
            return snapshot.size
        }

        /**
         * Kills [proc] AND all of its descendant subprocesses (`sleep`, `screencap`, `uiautomator`,
         * `input swipe`) across Android (`Os.kill` + `/proc` scan) and host Linux/Windows JVMs
         * (`ProcessHandle` reflection + `/proc` scan), ensuring inherited stdout/stderr pipes hit EOF
         * immediately (`< 50ms`) instead of hanging reader threads.
         */
        internal fun forceKillProcessAndGroup(proc: Process) {
            val rootPid = extractPidOrNull(proc)

            // 1. Host JVM (JDK 9+): kill all descendants bottom-up via public `Stream` & `ProcessHandle` interfaces
            killViaProcessHandleTreeReflectively(proc)

            // 2. Linux / Android `/proc` descendant tree + process-group SIGKILL (when process is group leader)
            if (rootPid != null && rootPid > 1L) {
                val rPid = rootPid.toInt()
                val isGroupLeader = readPgrpFromProcStat(File("/proc/$rPid")) == rPid
                val linuxDescendants = collectLinuxProcDescendantsBottomUp(rPid)
                for (childPid in linuxDescendants) {
                    sendUnixSigkillBestEffort(childPid)
                }
                if (isGroupLeader) {
                    sendUnixSigkillBestEffort(-rPid)
                }
                sendUnixSigkillBestEffort(rPid)
            }

            // 3. Direct Process termination (triggers immediate OS pipe handle EOF once children are dead)
            runCatching { proc.destroyForcibly() }
        }

        private fun killViaProcessHandleTreeReflectively(proc: Process) {
            runCatching {
                val handleClass = Class.forName("java.lang.ProcessHandle")
                val streamClass = Class.forName("java.util.stream.Stream")
                val toHandleMethod = Process::class.java.getMethod("toHandle")
                val rootHandle = toHandleMethod.invoke(proc) ?: return
                val descendantsMethod = handleClass.getMethod("descendants")
                val toArrayMethod = streamClass.getMethod("toArray")
                val destroyForciblyMethod = handleClass.getMethod("destroyForcibly")

                val streamObj = descendantsMethod.invoke(rootHandle)
                val descArray = (toArrayMethod.invoke(streamObj) as? Array<*>) ?: emptyArray<Any?>()
                for (idx in descArray.indices.reversed()) {
                    val childHandle = descArray[idx] ?: continue
                    runCatching { destroyForciblyMethod.invoke(childHandle) }
                }
                runCatching { destroyForciblyMethod.invoke(rootHandle) }
            }
        }

        private fun collectLinuxProcDescendantsBottomUp(rootPid: Int): List<Int> {
            val procDir = File("/proc")
            if (!procDir.isDirectory) return emptyList()
            val childrenByParent = HashMap<Int, MutableList<Int>>()
            val entries = procDir.listFiles() ?: return emptyList()
            for (dir in entries) {
                val pid = dir.name.toIntOrNull() ?: continue
                if (pid <= 1) continue
                val ppid = readPpidFromProcStat(dir) ?: continue
                childrenByParent.getOrPut(ppid) { ArrayList(2) }.add(pid)
            }
            val ordered = ArrayList<Int>()
            val visited = HashSet<Int>()
            fun dfs(current: Int) {
                if (!visited.add(current)) return
                val kids = childrenByParent[current] ?: emptyList()
                for (kid in kids) {
                    dfs(kid)
                }
                if (current != rootPid) {
                    ordered.add(current)
                }
            }
            dfs(rootPid)
            return ordered
        }

        private fun readPpidFromProcStat(pidDir: File): Int? = runCatching {
            val statText = File(pidDir, "stat").readText(StandardCharsets.US_ASCII)
            val closeParen = statText.lastIndexOf(')')
            if (closeParen < 0 || closeParen + 2 >= statText.length) return null
            val fieldsAfterComm = statText.substring(closeParen + 2).trim().split(' ')
            // Field 0 is state ('S', 'R', ...), Field 1 is ppid
            fieldsAfterComm.getOrNull(1)?.toIntOrNull()
        }.getOrNull()

        private fun readPgrpFromProcStat(pidDir: File): Int? = runCatching {
            val statText = File(pidDir, "stat").readText(StandardCharsets.US_ASCII)
            val closeParen = statText.lastIndexOf(')')
            if (closeParen < 0 || closeParen + 2 >= statText.length) return null
            val fieldsAfterComm = statText.substring(closeParen + 2).trim().split(' ')
            // Field 0 is state, Field 1 is ppid, Field 2 is pgrp
            fieldsAfterComm.getOrNull(2)?.toIntOrNull()
        }.getOrNull()

        private fun sendUnixSigkillBestEffort(pidOrNegativeGroup: Int) {
            runCatching { Os.kill(pidOrNegativeGroup, OsConstants.SIGKILL) }
            if (File("/bin/kill").canExecute()) {
                runCatching {
                    ProcessBuilder("/bin/kill", "-s", "KILL", "--", pidOrNegativeGroup.toString())
                        .start()
                        .waitFor(80L, TimeUnit.MILLISECONDS)
                }
            }
        }

        internal fun extractPidOrNull(proc: Process): Long? {
            runCatching {
                val pidMethod = Process::class.java.getMethod("pid")
                val v = pidMethod.invoke(proc) as? Long
                if (v != null && v > 0L) return v
            }
            return runCatching {
                val f = proc.javaClass.getDeclaredField("pid")
                f.isAccessible = true
                (f.get(proc) as? Number)?.toLong()?.takeIf { it > 0L }
            }.getOrNull()
        }
    }
}
