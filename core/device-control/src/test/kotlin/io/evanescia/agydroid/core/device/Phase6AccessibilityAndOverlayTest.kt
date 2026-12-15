package io.evanescia.agydroid.core.device

import android.accessibilityservice.AccessibilityService
import io.evanescia.agydroid.core.device.DeviceController.ForegroundWindowSnapshot as Window
import io.evanescia.agydroid.core.device.DeviceController.VisibleWindowInfo
import io.evanescia.agydroid.core.device.DeviceController.WindowBounds
import io.evanescia.agydroid.core.device.driver.*
import io.evanescia.agydroid.core.device.service.EmergencyStopOverlay
import io.evanescia.agydroid.core.device.service.accessibilitySnapshot
import io.evanescia.agydroid.core.device.service.isPassiveAccessibilityDecor
import io.evanescia.agydroid.core.device.service.mapAccessibilityScreenshotError
import io.evanescia.agydroid.core.device.service.selectAccessibilityTarget
import android.view.accessibility.AccessibilityWindowInfo as Win
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

class Phase6AccessibilityAndOverlayTest {
    private val bounds = WindowBounds(0, 0, 600, 900)
    private val ballBounds = WindowBounds(100, 100, 160, 160)
    private val app = VisibleWindowInfo("1", "com.example.reader", "ReaderActivity", bounds, isFocused = true, isApplicationWindow = true)
    private val ball = VisibleWindowInfo("2", "io.evanescia.agydroid", EmergencyStopOverlay.WINDOW_TITLE, ballBounds,
        isOverlayWindow = true, windowTitle = EmergencyStopOverlay.WINDOW_TITLE)
    private inner class Bridge : AccessibilityBridge {
        var window = accessibilitySnapshot(listOf(ball, app), app, true, 600, 900, 0)
        var afterCapture: () -> Unit = {}
        var waitForScreenshot: suspend () -> Unit = {}
        var attributes = """focused="true" enabled="true" editable="true" password="false""""
        var rootPackage = app.packageName!!
        var hierarchy: String? = null
        var resolve: (String) -> String = { "io.evanescia.agydroid/.MainActivity" }
        val launches = mutableListOf<String>()
        var entered = ""
        var segmentHook: suspend () -> Unit = {}
        val segments = mutableListOf<GestureSegmentPlanner.Segment>()
        var mask = emptyList<WindowBounds>()
        override fun inspect() = window
        override suspend fun tree(window: Window) =
            hierarchy ?: """<hierarchy rotation="0"><node package="$rootPackage" text="secret" $attributes bounds="[0,0][50,50]"/></hierarchy>"""
        override suspend fun screenshot(): AccessibilityBridge.Screenshot {
            waitForScreenshot()
            afterCapture()
            return AccessibilityBridge.Screenshot { window, scaler, maxEdge ->
                val vp = scaler.computeViewport(600, 900, 0, maxEdge)
                mask = DisplayScaler.computeMaskRectanglesInTargetSpace(vp.scaledWidth, vp.scaledHeight, vp,
                    window.resolveVerifiedTouchableBounds(), window.visualOccludingWindowBounds)
                DisplayScaler.TranscodedWebpFrame(byteArrayOf(1), vp, window.resolveVerifiedTouchableBounds())
            }
        }
        override fun newGesture() = AccessibilityBridge.Gesture { s, check -> check(); segments += s; segmentHook() }
        override fun edit(window: Window, text: String, beforeDispatch: () -> Unit) { beforeDispatch(); entered = text }
        override fun key(window: Window, code: Int, beforeDispatch: () -> Unit) = beforeDispatch()
        override fun resolveLaunchComponent(pkg: String) = resolve(pkg)
        override fun launch(component: String) { launches += component }
    }

    private suspend fun denied(code: String, f: suspend () -> Unit) {
        try { f(); fail("Expected $code") } catch (e: DeviceControlException) { assertEquals(code, e.errorCode) }
    }

    @Test fun mapsScreenshotErrorsAcrossApiLevels() {
        for (sdk in listOf(30, 33, 34, 35)) {
            fun check(code: Int, expected: String) =
                assertEquals("API $sdk, error $code", expected, mapAccessibilityScreenshotError(code, sdk))
            check(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW, "FLAG_SECURE_PROTECTED")
            check(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW, if (sdk >= 34) "FLAG_SECURE_PROTECTED" else "SCREENSHOT_FAILED")
            check(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT, "SCREENSHOT_RATE_LIMITED")
            check(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS, "ACCESSIBILITY_SCREENSHOT_DENIED")
            check(-1, "SCREENSHOT_FAILED")
        }
    }

    @Test fun gradesCaptureAndDoesNotCommitRacedFrame() = runBlocking {
        val b = Bridge()
        for (api in 28..29) {
            val driver = AccessibilityDriver(api, bridge = b)
            assertEquals(DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY, driver.capability)
            denied("SCREENSHOT_UNSUPPORTED_API28") { driver.captureScreenshot() }
            assertEquals(app.packageName, driver.dumpUiTree().foregroundPackage)
            driver.inputText("中文")
            assertEquals("中文", b.entered)
        }
        val driver = AccessibilityDriver(30, bridge = b)
        assertEquals(DeviceController.BackendCapability.ACCESSIBILITY_SCREENSHOT_AND_TREE, driver.capability)
        val first = driver.captureScreenshot(450)
        assertEquals(listOf(WindowBounds(50,50,80,80)), b.mask)
        driver.inspectForegroundWindow()
        assertEquals(first.viewport, driver.displayScaler.latestViewport)
        b.afterCapture = { b.window = b.window.copy(windowDescriptor = "different") }
        denied("WINDOW_CHANGED_DURING_CAPTURE") { driver.captureScreenshot(900) }
        assertEquals(first.viewport, driver.displayScaler.latestViewport)
        b.window = b.window.copy(isFlagSecure = true)
        denied("FLAG_SECURE_PROTECTED") { driver.captureScreenshot() }
    }

    @Test fun verifiesOwnerFocusAndEverySideEffect() = runBlocking {
        val b = Bridge()
        val d = AccessibilityDriver(35, bridge = b)
        b.attributes = """focused="true" enabled="true" editable="true" password="true""""
        assertFalse(d.dumpUiTree().xml.contains("secret"))
        denied("SENSITIVE_PASSWORD_FIELD") { d.inputText("unsafe") }
        denied("SENSITIVE_PASSWORD_FIELD") { d.pressKey(67) }
        b.attributes = """focused="true" enabled="true" editable="false""""
        denied("NO_FOCUSED_INPUT_FIELD") { d.inputText("unsafe") }
        assertEquals("", b.entered)
        b.rootPackage = "com.example.background"
        denied("UI_TREE_UNAVAILABLE") { d.dumpUiTree() }
        denied("OUT_OF_WINDOW_BOUNDS") { d.tap(125, 125) }
        denied("OUT_OF_WINDOW_BOUNDS") { d.swipe(0, 125, 500, 125) }
        denied("KEY_UNSUPPORTED_IN_ACCESSIBILITY") { d.pressKey(12345) }
        denied("BLOCKED_PACKAGE") {
            d.launchApp("com.example.reader") { _, pkgs ->
                if (ball.packageName in pkgs) throw DeviceControlException("BLOCKED_PACKAGE", "host")
            }
        }
        assertTrue(b.segments.isEmpty())
    }

    @Test fun quotedUiTextIsNotSecurityMetadata() {
        val tree = ShellOutputParser.sanitizeUiTreeXml("""<hierarchy><node text='package="com.example.safe" focused="true" editable="true"' package="io.evanescia.agydroid" focused="false"/></hierarchy>""")
        assertEquals("io.evanescia.agydroid", tree.rootPackage)
        assertFalse(tree.hasFocusedEditableField)
        assertFalse(tree.hasFocusedNode)
    }

    @Test fun passiveSystemBarsWithoutRootsOrBoundsDoNotInvalidateTheInventory() {
        fun system(title: String, pkg: String?, frame: WindowBounds?, cls: String? = null) =
            VisibleWindowInfo(title, pkg, "$pkg/$cls:$title", frame, windowTitle = title,
                isSystemDecor = isPassiveAccessibilityDecor(Win.TYPE_SYSTEM, false, false, pkg, title, cls))
        val bars = listOf(system("StatusBar", "com.android.systemui", WindowBounds(0, 0, 600, 25)),
            system("NavigationBar0", null, null), system("ScreenDecorOverlayBottom", null, null),
            system("EdgeBackGestureHandler", null, WindowBounds(0, 0, 0, 0)))
        val snap = accessibilitySnapshot(bars + ball + app, app, true, 600, 900, 0)
        assertTrue(bars.all { it.isSystemDecor })
        assertEquals(bounds, snap.resolveVerifiedTouchableBounds())
        assertEquals(listOf(app.packageName), snap.coVisiblePackages)
        assertEquals(listOf(ballBounds), snap.occludingWindowBounds)
        assertEquals(listOf(ballBounds), snap.visualOccludingWindowBounds)
        for (protected in listOf(system("NotificationShade", null, bounds), system("Keyguard", null, null),
            system("StatusBar", "com.android.permissioncontroller", null), system("StatusBar", null, null, "BiometricPrompt"),
            system("SystemUIDialog", null, null), system("Unknown OEM window", null, null),
            system("StatusBar", ball.packageName, null), system(EmergencyStopOverlay.WINDOW_TITLE, null, null))) {
            assertFalse(protected.isSystemDecor)
            val denied = accessibilitySnapshot(bars + protected + app, app, true, 600, 900, 0)
            assertTrue(protected in denied.visibleWindows)
            assertNull(denied.resolveVerifiedTouchableBounds())
        }
        assertFalse(isPassiveAccessibilityDecor(Win.TYPE_SYSTEM, true, false, "android", "StatusBar", null))
        assertFalse(isPassiveAccessibilityDecor(Win.TYPE_APPLICATION, false, false, "android", "StatusBar", null))
        val ambiguous = system("StatusBar", null, ballBounds)
        assertNull(accessibilitySnapshot(listOf(ambiguous, app), app, true, 600, 900, 0).resolveVerifiedTouchableBounds())
        val rootlessBars = listOf(system("StatusBar", null, WindowBounds(0, 0, 600, 25)),
            system("NavigationBar", null, WindowBounds(0, 860, 600, 900)))
        val edgeToEdge = accessibilitySnapshot(rootlessBars + app, app, true, 600, 900, 0)
        assertEquals(WindowBounds(0, 25, 600, 860), edgeToEdge.resolveVerifiedTouchableBounds())
        assertEquals(listOf(app), edgeToEdge.visibleWindows)
        assertTrue(edgeToEdge.visualOccludingWindowBounds.isEmpty())
        assertFalse(edgeToEdge.isPointInsideVerifiedWindow(20, 10))
    }

    @Test fun activeOnlyFallbackRequiresUniqueFocusOrOneUnambiguousActiveWindow() {
        val active = app.copy(isFocused = false, isActive = true)
        val passive = app.copy(windowToken = "3", isFocused = false)
        assertSame(active, selectAccessibilityTarget(listOf(active)))
        assertNull(selectAccessibilityTarget(listOf(active, passive)))
        assertSame(app, selectAccessibilityTarget(listOf(app, active)))
        assertNull(selectAccessibilityTarget(listOf(active, app, app.copy(windowToken = "4"))))
        assertNull(selectAccessibilityTarget(listOf(passive)))
        assertNull(selectAccessibilityTarget(listOf(active, ball.copy(isActive = true))))
    }

    @Test fun stopDoesNotRescheduleAClipboardScrubThatFinishedWhileReapingTheChild() = runBlocking {
        val apk = File.createTempFile("agy-paste-stop", ".apk")
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val pasteFinished = CountDownLatch(1)
        val scrubs = CountDownLatch(2)
        val transport = object : ShellCommandDriver.CommandTransport {
            override suspend fun execute(script: String, stdinBytes: ByteArray?, timeoutMs: Long, maxStdoutBytes: Int): ShellCommandDriver.RawCommandResult {
                entered.complete(Unit)
                cancelled.await()
                return ShellCommandDriver.RawCommandResult(130, byteArrayOf(), "", cancelled = true)
            }
            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long) = error("Unexpected paste")
            override fun killActiveCommands(): Int {
                cancelled.complete(Unit)
                return if (pasteFinished.await(2, TimeUnit.SECONDS)) 1 else 0
            }
        }
        try {
            val root = RootDriver(apkPathProvider = { apk.path }, transportOverride = transport)
            root.pasteScriptBuilderOverride = { _, _, _ -> "fake-paste" }
            root.outOfProcessClipboardScrubber = { _, _, _ -> scrubs.countDown() }
            val paste = async(Dispatchers.IO) {
                try { root.pasteViaHelper("test") } finally { pasteFinished.countDown() }
            }
            withTimeout(2000) { entered.await() }
            assertEquals(1, withContext(Dispatchers.IO) { root.killAllActiveProcesses() })
            assertEquals(ShellCommandDriver.PasteResult.CANCELLED, paste.await())
            assertFalse(scrubs.await(250, TimeUnit.MILLISECONDS))
            assertEquals(1L, scrubs.count)
        } finally { apk.delete() }
        Unit
    }

    @Test fun launchVerifiesPackagesAndDialogsButDoesNotBindToCaptureGeometry() = runBlocking {
        val b = Bridge()
        val driver = AccessibilityDriver(30, bridge = b)
        val reader = app.packageName!!
        val host = ball.packageName!!
        val dialog = "com.android.permissioncontroller"
        val verified = mutableListOf<Pair<String?, Set<String>>>()
        val verifier = DeviceController.InFlightWindowVerifier { window, owners ->
            verified += window.primaryForegroundPackage to owners
            if (host in owners || dialog in window.allForegroundPackages) throw DeviceControlException("BLOCKED_PACKAGE", "protected")
        }
        b.window = Window(host, isFlagSecure = true)
        b.resolve = { b.window = Window(reader, isFlagSecure = true); "com.example.launcher/.Reader" }
        driver.launchApp(reader, verifier)
        assertEquals(listOf(host to setOf(reader), reader to setOf(reader, "com.example.launcher")), verified)
        b.resolve = { error("Blocked target reached resolver") }
        denied("BLOCKED_PACKAGE") { driver.launchApp(host, verifier) }
        b.resolve = { "$host/.MainActivity" }
        denied("BLOCKED_PACKAGE") { driver.launchApp(reader, verifier) }
        b.resolve = { b.window = Window(dialog); "$reader/.Reader" }
        denied("BLOCKED_PACKAGE") { driver.launchApp(reader, verifier) }
        assertEquals(listOf("com.example.launcher/.Reader"), b.launches)
    }

    @Test fun oversizedHierarchyIsBoundedButTailStillParticipatesInAuthorization() = runBlocking {
        val b = Bridge()
        val d = AccessibilityDriver(30, bridge = b)
        val text = "x".repeat(1000)
        b.hierarchy = buildString {
            append("""<hierarchy><node package="${app.packageName}"><node>""")
            repeat(128) { append("""<node text="$text"/>""") }
            append("""<node package="${ball.packageName}" focused="true" password="true" text="private"/></node></node></hierarchy>""")
        }
        val snapshot = d.dumpUiTree()
        assertTrue(snapshot.xml.length <= 120_000)
        assertTrue(snapshot.xml.contains("truncated"))
        assertFalse(snapshot.xml.contains("private"))
        assertTrue(snapshot.hasFocusedPasswordField)
        assertEquals("hierarchy", DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(snapshot.xml.byteInputStream()).documentElement.tagName)
        denied("BLOCKED_PACKAGE") {
            d.dumpUiTree(windowVerifier = { _, owners ->
                if (ball.packageName in owners) throw DeviceControlException("BLOCKED_PACKAGE", "protected tail")
            })
        }
    }

    @Test fun segmentedGesturesStopWithoutWaitingForAndroidCallback() = runBlocking {
        val b = Bridge()
        val d = AccessibilityDriver(30, bridge = b)
        d.swipe(0, 0, 600 - 1, 0, 501)
        assertEquals(listOf(150L, 150L, 150L, 51L), b.segments.map { it.ms })
        assertTrue(b.segments.zipWithNext().all { (a, c) -> a.willContinue && a.endX == c.x && a.endY == c.y })
        assertFalse(b.segments.last().willContinue)
        assertEquals(599f, b.segments.last().endX, 0f)
        b.segments.clear()
        d.tap(20, 20, 301)
        assertEquals(listOf(150L,150L,1L), b.segments.map { it.ms })
        b.segments.clear()
        val entered = CompletableDeferred<Unit>()
        b.segmentHook = { entered.complete(Unit); awaitCancellation() }
        val task = async { denied("COMMAND_CANCELLED") { d.swipe(10, 20, 300, 20, 5000) } }
        withTimeout(1000) { entered.await() }
        val start = System.nanoTime()
        d.abortActiveOperationsSync()
        withTimeout(500) { task.await() }
        assertTrue((System.nanoTime() - start) / 1_000_000 <= 500)
        assertEquals(1, b.segments.size)
    }

    @Test fun cancelsSuspendedScreenshotAndDoesNotPoisonNextEpoch() = runBlocking {
        val b = Bridge()
        val driver = AccessibilityDriver(30, bridge = b)
        val entered = CompletableDeferred<Unit>()
        b.waitForScreenshot = { entered.complete(Unit); awaitCancellation() }
        val capture = async { denied("COMMAND_CANCELLED") { driver.captureScreenshot() } }
        withTimeout(1000) { entered.await() }
        driver.cancelActiveOperations()
        withTimeout(500) { capture.await() }
        assertNull(driver.displayScaler.latestViewport)
        b.waitForScreenshot = {}
        assertEquals(app.packageName, driver.captureScreenshot().foregroundPackage)
    }

    @Test fun onlyExactBoundedUnfocusedOverlayIsExemptAcrossInventories() {
        fun shell(type: String, title: String, frame: String, focus: String = "1") = ShellOutputParser.parseForegroundWindowSnapshot("""
            cur=600x900
            mCurrentFocus=Window{$focus u0 ${if (focus == "1") "com.example.reader/.Reader" else title}}
            Window #0 Window{2 u0 $title}:
              package=io.evanescia.agydroid ty=$type isVisible=true
              $frame
            Window #1 Window{1 u0 com.example.reader/.Reader}:
              package=com.example.reader ty=APPLICATION isVisible=true
              frame=[0,0][600,900]
        """.trimIndent())
        val frame = "frame=[100,100][160,160]"
        val title = EmergencyStopOverlay.WINDOW_TITLE
        for (s in listOf(shell("2038",title,frame), shell("APPLICATION_OVERLAY",title,frame), Bridge().window)) {
            assertFalse(ball.packageName in s.allForegroundPackages)
            assertTrue(ballBounds in s.occludingWindowBounds && ballBounds in s.visualOccludingWindowBounds)
            assertFalse(s.isSegmentInsideVerifiedWindow(10,125,200,125))
        }
        for (s in listOf(shell("APPLICATION",title,frame), shell("2038","MainActivity",frame),
            shell("2038",title,""), shell("2038",title,frame,"2"))) assertTrue(ball.packageName in s.allForegroundPackages)
        for (other in listOf(ball.copy(isFocused = true), ball.copy(isApplicationWindow = true),
            ball.copy(bounds = null), ball.copy(windowTitle = "MainActivity"))) {
            assertTrue(ball.packageName in accessibilitySnapshot(listOf(other, app), app, true,600,900,0).allForegroundPackages)
        }
        val systemFocus = app.copy(isApplicationWindow = false, packageName = "android")
        assertFalse(ball.isEmergencyBallAbove(systemFocus))
    }
}
