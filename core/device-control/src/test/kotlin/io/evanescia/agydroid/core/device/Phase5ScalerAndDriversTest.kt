package io.evanescia.agydroid.core.device

import io.evanescia.agydroid.core.device.driver.RootDriver
import io.evanescia.agydroid.core.device.driver.ShellCommandDriver
import io.evanescia.agydroid.core.device.driver.ShellOutputParser
import io.evanescia.agydroid.core.device.driver.ShizukuDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Phase5ScalerAndDriversTest {

    companion object {
        fun buildSyntheticPngHeaderBytes(width: Int, height: Int): ByteArray {
            val out = ByteArrayOutputStream(64)
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            out.write(byteArrayOf(0, 0, 0, 13))
            out.write("IHDR".toByteArray(StandardCharsets.US_ASCII))
            out.write(
                byteArrayOf(
                    ((width ushr 24) and 0xFF).toByte(),
                    ((width ushr 16) and 0xFF).toByte(),
                    ((width ushr 8) and 0xFF).toByte(),
                    (width and 0xFF).toByte(),
                ),
            )
            out.write(
                byteArrayOf(
                    ((height ushr 24) and 0xFF).toByte(),
                    ((height ushr 16) and 0xFF).toByte(),
                    ((height ushr 8) and 0xFF).toByte(),
                    (height and 0xFF).toByte(),
                ),
            )
            out.write(byteArrayOf(8, 6, 0, 0, 0, 0, 0, 0, 0))
            return out.toByteArray()
        }

        val jvmTestWebpTranscoder = DisplayScaler.ImageTranscoder { rawBytes, _, quality, rot, computeVp ->
            val (w, h) = DisplayScaler.readPngDimensionsFromHeader(rawBytes)
                ?: throw DeviceControlException("FLAG_SECURE_PROTECTED", "Missing PNG IHDR")
            val vp = computeVp(w, h, rot)
            val syntheticWebp = "RIFF_WEBP_q${quality}_${vp.scaledWidth}x${vp.scaledHeight}".toByteArray(StandardCharsets.US_ASCII)
            DisplayScaler.TranscodedWebpFrame(webpBytes = syntheticWebp, viewport = vp)
        }

        private fun isPidAliveOnHostJvm(pid: Long): Boolean =
            runCatching {
                val procStat = java.io.File("/proc/$pid/stat")
                if (procStat.isFile) {
                    val statText = procStat.readText(StandardCharsets.US_ASCII)
                    val closeParen = statText.lastIndexOf(')')
                    if (closeParen >= 0 && closeParen + 2 < statText.length) {
                        val state = statText.substring(closeParen + 2).trim().firstOrNull()
                        if (state == 'Z' || state == 'X') return false
                    }
                }
                val handleClass = Class.forName("java.lang.ProcessHandle")
                val ofMethod = handleClass.getMethod("of", Long::class.javaPrimitiveType)
                val opt = ofMethod.invoke(null, pid) ?: return false
                val optClass = Class.forName("java.util.Optional")
                val present = optClass.getMethod("isPresent").invoke(opt) as? Boolean ?: false
                if (!present) return false
                val handle = optClass.getMethod("get").invoke(opt) ?: return false
                handleClass.getMethod("isAlive").invoke(handle) as? Boolean ?: false
            }.getOrDefault(false)
    }

    @Test
    fun `parses ColorOS 16 override resolution, collects all UI tree packages, and distinguishes focused button from editable field`() {
        val sampleDumpsys = """
            Display: mDisplayId=0
              init=1440x3168 640dpi mMinSizeOfResizeableTaskDp=220 base=1080x2376 480dpi cur=1080x2376 app=1080x2376 rng=1080x1080-2376x2376
              mCurrentRotation=ROTATION_0
              mCurrentFocus=Window{dd6fe60 u0 NotificationShade}
              mFocusedApp=ActivityRecord{117450758 u0 io.evanescia.agydroid/io.evanescia.agydroid.app.MainActivity t12162}
        """.trimIndent()

        val snap = ShellOutputParser.parseForegroundWindowSnapshot(
            dumpsysWindowOutput = sampleDumpsys,
            wmSizeFallbackOutput = "Physical size: 1440x3168\nOverride size: 1080x2376\n",
        )

        assertEquals(1080, snap.logicalWidth)
        assertEquals(2376, snap.logicalHeight)
        assertEquals(0, snap.rotationDegrees)
        assertEquals("com.android.systemui", snap.focusedWindowPackage)
        assertEquals("io.evanescia.agydroid", snap.resumedActivityPackage)
        assertEquals(listOf("com.android.systemui", "io.evanescia.agydroid"), snap.allForegroundPackages)

        // Focused permission button: hasFocusedNode = true, hasFocusedEditableField = false!
        val overlayXml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <hierarchy rotation="0">
              <node index="0" text="" class="android.widget.FrameLayout" package="com.example.reader" clickable="true" bounds="[0,0][1080,2376]" />
              <node index="1" text="允许" class="android.widget.Button" package="com.android.permissioncontroller" clickable="true" focusable="true" focused="true" bounds="[200,1200][880,1360]" />
            </hierarchy>
        """.trimIndent()
        val parsedOverlay = ShellOutputParser.sanitizeUiTreeXml(overlayXml)
        assertEquals(
            setOf("com.example.reader", "com.android.permissioncontroller"),
            parsedOverlay.allPackages,
        )
        assertTrue(parsedOverlay.hasFocusedNode)
        assertFalse("Focused Button must NOT be treated as an editable text field", parsedOverlay.hasFocusedEditableField)

        // Focused EditText: both hasFocusedNode = true and hasFocusedEditableField = true!
        val editableXml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <hierarchy rotation="0">
              <node index="0" text="" class="android.widget.EditText" package="com.example.notes" clickable="true" focusable="true" focused="true" enabled="true" password="false" bounds="[80,300][1000,420]" />
            </hierarchy>
        """.trimIndent()
        val parsedEditable = ShellOutputParser.sanitizeUiTreeXml(editableXml)
        assertTrue(parsedEditable.hasFocusedNode)
        assertTrue(parsedEditable.hasFocusedEditableField)
    }

    @Test
    fun `preserves non-default maxLongEdgePx across foreground checks and rejects stale coordinates on rotation`() = runTest {
        val scaler = DisplayScaler(maxLongEdgePx = 1280, transcoder = jvmTestWebpTranscoder)
        var currentW = 1080
        var currentH = 2400
        var currentRot = 0

        val transport = object : ShellCommandDriver.CommandTransport {
            override suspend fun execute(
                script: String,
                stdinBytes: ByteArray?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): ShellCommandDriver.RawCommandResult = when {
                script.startsWith("dumpsys window") -> {
                    val out = """
                        init=1080x2400 480dpi cur=${currentW}x${currentH} app=${currentW}x${currentH}
                        mCurrentRotation=ROTATION_$currentRot
                        mCurrentFocus=Window{11aa u0 com.example.notes/.Editor}
                        mFocusedApp=ActivityRecord{99bb u0 com.example.notes/.Editor t42}
                        Window #0 Window{11aa u0 com.example.notes/.Editor}:
                          ty=BASE_APPLICATION package=com.example.notes isOnScreen=true isVisible=true
                          Frames: frame=[0,0][$currentW,$currentH]
                    """.trimIndent()
                    ShellCommandDriver.RawCommandResult(0, out.toByteArray(), "")
                }
                script.contains("screencap -p") -> {
                    ShellCommandDriver.RawCommandResult(0, buildSyntheticPngHeaderBytes(currentW, currentH), "")
                }
                else -> ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")
            }

            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long): ShellCommandDriver.PasteResult =
                ShellCommandDriver.PasteResult.SUCCESS
            override fun killActiveCommands(): Int = 0
        }

        val driver = ShizukuDriver(displayScaler = scaler, transportOverride = transport)

        // 1. Capture 1080x2400 with custom `maxLongEdgePx = 640` -> 288x640
        val shot = driver.captureScreenshot(maxLongEdgePx = 640)
        assertEquals(288, shot.viewport.scaledWidth)
        assertEquals(640, shot.viewport.scaledHeight)

        // 2. Subsequent `inspectForegroundWindow()` MUST NOT overwrite cached 288x640 viewport with default 1280!
        val fgAfterShot = driver.inspectForegroundWindow()
        assertEquals(1080, fgAfterShot.logicalWidth)
        assertEquals(2400, fgAfterShot.logicalHeight)
        assertEquals(288, scaler.latestViewport?.scaledWidth)
        assertEquals(640, scaler.latestViewport?.scaledHeight)

        // Center (144, 320) of 288x640 MUST map to (540, 1200) (NOT (270, 600)!)
        val (mappedX, mappedY) = scaler.resolveToPhysicalPoint(
            inputX = 144,
            inputY = 320,
            coordinateSpace = "scaled",
            liveDisplaySize = fgAfterShot.logicalWidth!! to fgAfterShot.logicalHeight!!,
            liveRotationDegrees = fgAfterShot.rotationDegrees,
        )
        assertEquals(540, mappedX)
        assertEquals(1200, mappedY)

        // 3. Device rotates 90 degrees to 2400x1080 -> old portrait coordinates MUST be rejected with STALE_VIEWPORT!
        currentW = 2400
        currentH = 1080
        currentRot = 90
        val rotatedSnap = driver.inspectForegroundWindow()
        try {
            scaler.resolveToPhysicalPoint(
                inputX = 144,
                inputY = 320,
                coordinateSpace = "scaled",
                liveDisplaySize = rotatedSnap.logicalWidth!! to rotatedSnap.logicalHeight!!,
                liveRotationDegrees = rotatedSnap.rotationDegrees,
            )
            fail("Expected DeviceControlException(STALE_VIEWPORT) after screen rotation")
        } catch (e: DeviceControlException) {
            assertEquals("STALE_VIEWPORT", e.errorCode)
        }
        assertNull("Invalidated viewport must be cleared", scaler.latestViewport)
    }

    @Test
    fun `enforces same-package window identity on touch, positive editable focus, fallback paste recheck, and mid-launch revocation`() = runTest {
        val executedScripts = CopyOnWriteArrayList<String>()
        val unicodePastes = CopyOnWriteArrayList<String>()
        var uiTreeMode = "EDITABLE" // EDITABLE | FOCUSED_BUTTON | UNCLASSIFIED_FOCUS | PASSWORD | UNFOCUSED | EMPTY | TIMEOUT | CANCELLED | COROUTINE_CANCEL
        var flagSecureActive = false
        var activePkgOverride: String? = null
        var currentWindowToken = "Window{11aa22 u0 com.example.notes/.Editor}"
        var currentActivityRecord = "ActivityRecord{99bb u0 com.example.notes/.Editor t42}"
        var asciiInputExitCode = 0
        var enterKeyExitCode = 0
        var onAsciiInputAttemptHook: (() -> Unit)? = null
        var onPasteUnicodeHook: (() -> Unit)? = null
        var onResolveActivityHook: (() -> Unit)? = null

        val mockTransport = object : ShellCommandDriver.CommandTransport {
            override suspend fun execute(
                script: String,
                stdinBytes: ByteArray?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): ShellCommandDriver.RawCommandResult {
                executedScripts.add(script)
                return when {
                    script.startsWith("dumpsys window") -> {
                        val activePkg = activePkgOverride ?: "com.example.notes"
                        val winToken = if (activePkgOverride != null && activePkgOverride != "TRIGGER_ON_SCREENCAP") {
                            "Window{88ff00 u0 $activePkg/.MainActivity}"
                        } else {
                            currentWindowToken
                        }
                        val actRec = if (activePkgOverride != null && activePkgOverride != "TRIGGER_ON_SCREENCAP") {
                            "ActivityRecord{77ee u0 $activePkg/.MainActivity t99}"
                        } else {
                            currentActivityRecord
                        }
                        val secureAttrs = if (flagSecureActive) {
                            "\n    mAttrs={(0,0)(fillxfill) fl=FLAG_SECURE}"
                        } else {
                            ""
                        }
                        val winInventoryBlock = if (winToken.startsWith("Window{")) {
                            "\n  Window #0 $winToken:\n    ty=BASE_APPLICATION package=$activePkg isOnScreen=true isVisible=true\n    Frames: frame=[0,0][1080,2400]$secureAttrs"
                        } else {
                            ""
                        }
                        val out = """
                            init=1080x2400 480dpi cur=1080x2400 app=1080x2400
                            mCurrentRotation=ROTATION_0
                            mCurrentFocus=$winToken
                            mFocusedApp=$actRec$winInventoryBlock
                        """.trimIndent()
                        ShellCommandDriver.RawCommandResult(0, out.toByteArray(), "")
                    }

                    script.contains("screencap -p") -> {
                        if (activePkgOverride == "TRIGGER_ON_SCREENCAP") {
                            activePkgOverride = "io.evanescia.agydroid"
                        }
                        ShellCommandDriver.RawCommandResult(0, buildSyntheticPngHeaderBytes(1080, 2400), "")
                    }

                    script.contains("uiautomator dump") -> {
                        when (uiTreeMode) {
                            "TIMEOUT" -> ShellCommandDriver.RawCommandResult(-1, ByteArray(0), "timed out", timedOut = true)
                            "CANCELLED" -> ShellCommandDriver.RawCommandResult(-1, ByteArray(0), "cancelled", timedOut = true, cancelled = true)
                            "COROUTINE_CANCEL" -> throw CancellationException("Simulated coroutine cancellation during UI tree read")
                            "EMPTY" -> ShellCommandDriver.RawCommandResult(0, "ERROR: null root node".toByteArray(), "")
                            "UNFOCUSED" -> {
                                val xml = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0"><node index="0" text="标题" class="android.widget.TextView" package="com.example.notes" clickable="false" focusable="false" focused="false" password="false" bounds="[0,0][1080,200]" /></hierarchy>"""
                                ShellCommandDriver.RawCommandResult(0, xml.toByteArray(StandardCharsets.UTF_8), "")
                            }
                            "FOCUSED_BUTTON" -> {
                                val xml = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0"><node index="0" text="提交按钮" class="android.widget.Button" package="com.example.notes" clickable="true" focusable="true" focused="true" password="false" bounds="[200,800][880,960]" /></hierarchy>"""
                                ShellCommandDriver.RawCommandResult(0, xml.toByteArray(StandardCharsets.UTF_8), "")
                            }
                            "UNCLASSIFIED_FOCUS" -> {
                                val xml = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0"><node index="0" text="未知节点" package="com.example.notes" clickable="true" focusable="true" focused="true" password="false" bounds="[200,800][880,960]" /></hierarchy>"""
                                ShellCommandDriver.RawCommandResult(0, xml.toByteArray(StandardCharsets.UTF_8), "")
                            }
                            else -> {
                                val pwdAttr = if (uiTreeMode == "PASSWORD") "true" else "false"
                                val xml = """
                                    <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
                                    <hierarchy rotation="0">
                                      <node index="0" text="输入框" class="android.widget.EditText" package="com.example.notes" clickable="true" focusable="true" focused="true" enabled="true" password="$pwdAttr" bounds="[100,300][980,420]" />
                                      <node index="1" text="mySecret123" class="android.widget.EditText" package="com.example.notes" clickable="true" focusable="true" focused="false" password="true" bounds="[100,500][980,620]" />
                                    </hierarchy>UI hierchary dumped to: /proc/self/fd/1
                                """.trimIndent()
                                ShellCommandDriver.RawCommandResult(0, xml.toByteArray(StandardCharsets.UTF_8), "")
                            }
                        }
                    }

                    script.contains("input keyboard text") -> {
                        onAsciiInputAttemptHook?.invoke()
                        ShellCommandDriver.RawCommandResult(asciiInputExitCode, ByteArray(0), if (asciiInputExitCode == 0) "" else "input failed")
                    }

                    script.contains("input keyevent") -> {
                        ShellCommandDriver.RawCommandResult(enterKeyExitCode, ByteArray(0), if (enterKeyExitCode == 0) "" else "enter failed")
                    }

                    script.contains("resolve-activity") -> {
                        onResolveActivityHook?.invoke()
                        ShellCommandDriver.RawCommandResult(0, "priority=0\ncom.example.notes/.MainActivity\n".toByteArray(), "")
                    }

                    script.trim() == "id -u" -> {
                        ShellCommandDriver.RawCommandResult(0, "0\n".toByteArray(), "")
                    }

                    else -> ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")
                }
            }

            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long): ShellCommandDriver.PasteResult {
                unicodePastes.add(text)
                onPasteUnicodeHook?.invoke()
                return ShellCommandDriver.PasteResult.SUCCESS
            }

            override fun killActiveCommands(): Int = 0
        }

        val scaler = DisplayScaler(maxLongEdgePx = 1280, transcoder = jvmTestWebpTranscoder)
        val shizukuDriver = ShizukuDriver(displayScaler = scaler, transportOverride = mockTransport)

        // 1. Normal screenshot & UI tree on `Window{11aa22 u0 com.example.notes/.Editor}`
        val shot = shizukuDriver.captureScreenshot()
        assertEquals(576, shot.viewport.scaledWidth)
        assertEquals(1280, shot.viewport.scaledHeight)

        val tree = shizukuDriver.dumpUiTree()
        assertFalse(tree.xml.contains("mySecret123"))
        assertTrue(tree.xml.contains("[REDACTED_PASSWORD]"))
        assertTrue(tree.xml.contains("scaledCenter=\"288,192\""))
        assertTrue(tree.hasFocusedEditableField)

        // 2. Same-package Activity/Window switch (`com.example.notes/.Editor` -> `com.example.notes/.SettingsActivity`
        //    at identical 1080x2400 resolution!) MUST reject `tap` and `swipe` with ZERO touch dispatch!
        executedScripts.clear()
        currentWindowToken = "Window{44dd55 u0 com.example.notes/.SettingsActivity}"
        currentActivityRecord = "ActivityRecord{66ff u0 com.example.notes/.SettingsActivity t42}"
        try {
            shizukuDriver.tap(540, 1200)
            fail("Expected TARGET_WINDOW_CHANGED on same-package window switch before tap")
        } catch (e: DeviceControlException) {
            assertEquals("TARGET_WINDOW_CHANGED", e.errorCode)
        }
        try {
            shizukuDriver.swipe(540, 1800, 540, 600, 300)
            fail("Expected TARGET_WINDOW_CHANGED on same-package window switch before swipe")
        } catch (e: DeviceControlException) {
            assertEquals("TARGET_WINDOW_CHANGED", e.errorCode)
        }
        assertTrue(
            "Same-package window switch must dispatch ZERO `input touchscreen` commands",
            executedScripts.none { it.contains("input touchscreen") },
        )

        // Re-capture on current window to bind `Window{44dd55 u0 com.example.notes/.SettingsActivity}`
        shizukuDriver.captureScreenshot()

        // 3. Mid-capture switch to AgyDroid rejects screenshot delivery!
        activePkgOverride = "TRIGGER_ON_SCREENCAP"
        try {
            shizukuDriver.captureScreenshot()
            fail("Expected WINDOW_CHANGED_DURING_CAPTURE")
        } catch (e: DeviceControlException) {
            assertEquals("WINDOW_CHANGED_DURING_CAPTURE", e.errorCode)
        }
        activePkgOverride = null
        shizukuDriver.captureScreenshot()

        // 4. Chinese & ASCII input succeed when focused editable non-password EditText is verified;
        //    trailing ENTER runs as a separate gated `input keyevent 66` command!
        executedScripts.clear()
        shizukuDriver.inputText("你好，AgyDroid 自动化测试！", pressEnter = true)
        assertEquals(listOf("你好，AgyDroid 自动化测试！"), unicodePastes)
        assertTrue(executedScripts.any { it.contains("input keyevent 66") })

        shizukuDriver.inputText("hello world", pressEnter = false)
        assertTrue(executedScripts.any { it.contains("input keyboard text 'hello%sworld'") })

        // 5. Fail-closed `inputText` checks: timeout, cancelled, empty, unfocused, FOCUSED_BUTTON, UNCLASSIFIED_FOCUS, and PASSWORD
        //    MUST ALL fail closed with ZERO `input keyboard text` and ZERO `pasteUnicodeText`!
        executedScripts.clear()
        unicodePastes.clear()

        for ((mode, expectedCode) in listOf(
            "TIMEOUT" to "COMMAND_TIMEOUT",
            "CANCELLED" to "COMMAND_CANCELLED",
            "EMPTY" to "UI_TREE_UNAVAILABLE",
            "UNFOCUSED" to "NO_FOCUSED_INPUT_FIELD",
            "FOCUSED_BUTTON" to "NO_FOCUSED_INPUT_FIELD",
            "UNCLASSIFIED_FOCUS" to "NO_FOCUSED_INPUT_FIELD",
            "PASSWORD" to "SENSITIVE_PASSWORD_FIELD",
        )) {
            uiTreeMode = mode
            try {
                shizukuDriver.inputText("危险或普通按钮盲打测试", pressEnter = true)
                fail("Expected DeviceControlException($expectedCode) for mode=$mode")
            } catch (e: DeviceControlException) {
                assertEquals("Mode $mode mismatch", expectedCode, e.errorCode)
            }
            assertTrue(
                "Must NOT execute `input keyboard text` when UI tree check fails ($mode)",
                executedScripts.none { it.contains("input keyboard text") },
            )
            assertTrue(
                "Must NOT execute `pasteUnicodeText` when UI tree check fails ($mode)",
                unicodePastes.isEmpty(),
            )
        }

        // 6. ASCII failure -> fallback clipboard paste MUST refresh & re-verify target before pasting!
        uiTreeMode = "EDITABLE"
        asciiInputExitCode = 1
        // 6a. During failed ASCII attempt, focus moves from EditText to a Button -> fallback paste MUST BE BLOCKED!
        onAsciiInputAttemptHook = { uiTreeMode = "FOCUSED_BUTTON" }
        try {
            shizukuDriver.inputText("ascii fallback blocked", pressEnter = false)
            fail("Expected NO_FOCUSED_INPUT_FIELD when focus shifts to button before fallback paste")
        } catch (e: DeviceControlException) {
            assertEquals("NO_FOCUSED_INPUT_FIELD", e.errorCode)
        }
        assertTrue("Fallback paste must NOT run when refreshed focus is a button", unicodePastes.isEmpty())

        // 6b. During failed ASCII attempt, same-package window switches -> fallback paste MUST BE BLOCKED!
        uiTreeMode = "EDITABLE"
        onAsciiInputAttemptHook = {
            currentWindowToken = "Window{77cc88 u0 com.example.notes/.OtherDialog}"
        }
        try {
            shizukuDriver.inputText("ascii fallback window changed", pressEnter = false)
            fail("Expected TARGET_WINDOW_CHANGED when window changes before fallback paste")
        } catch (e: DeviceControlException) {
            assertEquals("TARGET_WINDOW_CHANGED", e.errorCode)
        }
        assertTrue("Fallback paste must NOT run when window changed", unicodePastes.isEmpty())

        // 6c. When refreshed target is STILL the same window and focused EditText, fallback paste + gated ENTER succeeds!
        shizukuDriver.captureScreenshot()
        onAsciiInputAttemptHook = null
        executedScripts.clear()
        shizukuDriver.inputText("ascii fallback ok", pressEnter = true)
        assertEquals(listOf("ascii fallback ok"), unicodePastes)
        assertTrue(executedScripts.any { it.contains("input keyevent 66") })
        asciiInputExitCode = 0
        unicodePastes.clear()

        // 6d. Partial-success guard (Recheck-2 Finding 4):
        //     When `input keyboard text` SUCCEEDS (`exitCode = 0`) and ONLY trailing `ENTER` FAILS (`exitCode = 1`),
        //     `inputText` MUST fail with `ENTER_KEY_FAILED` and MUST NOT re-type or fallback-paste the text a second time!
        executedScripts.clear()
        unicodePastes.clear()
        asciiInputExitCode = 0
        enterKeyExitCode = 1
        try {
            shizukuDriver.inputText("order-9981", pressEnter = true)
            fail("Expected ENTER_KEY_FAILED when trailing ENTER returns non-zero")
        } catch (e: DeviceControlException) {
            assertEquals("ENTER_KEY_FAILED", e.errorCode)
        }
        assertEquals(
            "ASCII text command must execute once and NEVER be retried when only ENTER fails",
            1,
            executedScripts.count { it.contains("input keyboard text") },
        )
        assertTrue(
            "Fallback Unicode paste must NEVER run when ASCII text already succeeded",
            unicodePastes.isEmpty(),
        )

        // Same non-zero trailing ENTER feedback for Unicode paste (`pressEnter = true`):
        try {
            shizukuDriver.inputText("中文订单提交", pressEnter = true)
            fail("Expected ENTER_KEY_FAILED when trailing ENTER after Unicode paste returns non-zero")
        } catch (e: DeviceControlException) {
            assertEquals("ENTER_KEY_FAILED", e.errorCode)
        }
        assertEquals(listOf("中文订单提交"), unicodePastes)
        enterKeyExitCode = 0
        unicodePastes.clear()

        // 6e. Gated trailing ENTER revocation (Recheck-2 Finding 2):
        //     If target window changes or session/turn is revoked right after Unicode paste, trailing ENTER MUST NOT fire!
        executedScripts.clear()
        onPasteUnicodeHook = {
            currentWindowToken = "Window{99dd00 u0 com.example.notes/.ConfirmSubmitDialog}"
        }
        try {
            shizukuDriver.inputText("中文粘贴后切窗", pressEnter = true)
            fail("Expected TARGET_WINDOW_CHANGED before trailing ENTER when window switched during paste")
        } catch (e: DeviceControlException) {
            assertEquals("TARGET_WINDOW_CHANGED", e.errorCode)
        }
        assertTrue(
            "Trailing ENTER (`input keyevent 66`) must NOT execute when window switched after paste",
            executedScripts.none { it.contains("input keyevent 66") },
        )
        onPasteUnicodeHook = null
        unicodePastes.clear()
        shizukuDriver.captureScreenshot()

        // 7. Coroutine CancellationException MUST propagate untouched
        uiTreeMode = "COROUTINE_CANCEL"
        try {
            shizukuDriver.inputText("cancel-check")
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // Expected
        }
        assertTrue(unicodePastes.isEmpty())
        uiTreeMode = "EDITABLE"

        // 8. FLAG_SECURE window blocks screenshot
        flagSecureActive = true
        try {
            shizukuDriver.captureScreenshot()
            fail("Expected FLAG_SECURE_PROTECTED")
        } catch (e: DeviceControlException) {
            assertEquals("FLAG_SECURE_PROTECTED", e.errorCode)
        }
        flagSecureActive = false

        // 9. RootDriver `launchApp` aborts BEFORE `am start` if turn/session is revoked during `resolve-activity`!
        val rootDriver = RootDriver(displayScaler = scaler, transportOverride = mockTransport)
        assertTrue(rootDriver.probeRootAccess())
        executedScripts.clear()
        val turnRevokedDuringResolve = AtomicBoolean(false)
        onResolveActivityHook = { turnRevokedDuringResolve.set(true) }
        try {
            rootDriver.launchApp(
                packageName = "com.example.notes",
                windowVerifier = { _, _ ->
                    if (turnRevokedDuringResolve.get()) {
                        throw DeviceControlException("NO_ACTIVE_TURN", "Turn ended during resolve-activity")
                    }
                },
            )
            fail("Expected NO_ACTIVE_TURN when turn ends during resolve-activity")
        } catch (e: DeviceControlException) {
            assertEquals("NO_ACTIVE_TURN", e.errorCode)
        }
        assertTrue(
            "Must NOT execute `am start` when turn ended during resolve-activity",
            executedScripts.none { it.contains("am start") },
        )

        // Healthy `launchApp` succeeds
        onResolveActivityHook = null
        rootDriver.launchApp("com.example.notes")
        assertTrue(executedScripts.any { it.contains("am start -W") && it.contains("com.example.notes/.MainActivity") })
    }

    @Test
    fun `router passive status never invokes su and active resolution short-circuits su when Shizuku is granted`() = runTest {
        val rootProbeCalls = AtomicInteger(0)

        val passiveRouter = DeviceControlRouter(
            shizukuReadyProbe = { false },
            rootReadyProbe = {
                rootProbeCalls.incrementAndGet()
                true
            },
            accessibilityEnabledProbe = { false },
            sdkIntProvider = { 36 },
        )
        val passiveSnap = passiveRouter.probeBackendStatus(allowInteractiveRootProbe = false)
        assertEquals(0, rootProbeCalls.get())
        assertEquals(DeviceControlRouter.RootProbeState.NOT_PROBED_PASSIVE, passiveSnap.rootProbeState)
        assertEquals(DeviceController.BackendCapability.UNAVAILABLE, passiveSnap.activeBackend)

        val shizukuRouter = DeviceControlRouter(
            shizukuReadyProbe = { true },
            rootReadyProbe = {
                rootProbeCalls.incrementAndGet()
                true
            },
            accessibilityEnabledProbe = { true },
            sdkIntProvider = { 36 },
        )
        val activeShizukuSnap = shizukuRouter.probeBackendStatus(allowInteractiveRootProbe = true)
        assertEquals(DeviceController.BackendCapability.SHIZUKU_FULL, activeShizukuSnap.activeBackend)
        assertEquals(DeviceControlRouter.RootProbeState.SKIPPED_SHIZUKU_READY, activeShizukuSnap.rootProbeState)
        assertNotNull(shizukuRouter.resolveActiveController())
        assertEquals("Root probe must NEVER run when Shizuku is ready", 0, rootProbeCalls.get())

        val explicitRootSnap = passiveRouter.probeBackendStatus(allowInteractiveRootProbe = true)
        assertEquals(1, rootProbeCalls.get())
        assertEquals(DeviceController.BackendCapability.ROOT_FULL, explicitRootSnap.activeBackend)
    }

    @Test
    fun `privileged cancellation failure is reported only after all tracked children are cleaned up`() {
        val first = ProcessBuilder("java", "-version").start()
        val second = ProcessBuilder("java", "-version").start()
        var secondAttempted = false
        val entries = linkedSetOf(
            ShellCommandDriver.TrackedProcessEntry(first) { error("privileged cancellation failed") },
            ShellCommandDriver.TrackedProcessEntry(second) { secondAttempted = true },
        )
        try {
            val failure = runCatching { ShellCommandDriver.killTrackedLocalProcesses(entries) }.exceptionOrNull()
            assertEquals("privileged cancellation failed", failure?.message)
            assertTrue(secondAttempted)
            assertTrue(entries.isEmpty())
        } finally {
            first.destroyForcibly()
            second.destroyForcibly()
        }
    }

    @Test
    fun `shell driver cancels shell, kills descendant process, and closes pipes within 500ms on Linux and Windows`() = runBlocking {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val pidTempDir = Files.createTempDirectory("agydroid_phase5_cancel_test").toFile()
        val descendantPidFile = java.io.File(pidTempDir, "descendant.pid")

        try {
            val testDriver = object : ShellCommandDriver() {
                suspend fun runShellWithDescendantHoldingPipes(): RawCommandResult =
                    executeLocalProcessCommand(
                        command = if (isWindows) {
                            listOf("cmd.exe", "/c", "ping -n 20 127.0.0.1 >NUL")
                        } else {
                            listOf(
                                "/bin/sh",
                                "-c",
                                "sleep 30 & child=\$!; printf '%s\\n' \"\$child\" > '${descendantPidFile.absolutePath}'; wait \"\$child\"",
                            )
                        },
                        timeoutMs = 25_000L,
                    )
            }

            val inflight = async {
                testDriver.runShellWithDescendantHoldingPipes()
            }

            var waited = 0L
            while ((testDriver.activeProcessCount() == 0 || (!isWindows && !descendantPidFile.isFile)) && waited < 2_500L) {
                delay(20L)
                waited += 20L
            }
            assertEquals("Expected tracked shell subprocess to be active", 1, testDriver.activeProcessCount())

            val descendantPid: Long? = if (!isWindows) {
                var readWait = 0L
                while (descendantPidFile.readText(StandardCharsets.UTF_8).trim().isEmpty() && readWait < 500L) {
                    delay(15L)
                    readWait += 15L
                }
                val parsed = descendantPidFile.readText(StandardCharsets.UTF_8).trim().toLongOrNull()
                assertNotNull("Expected forked descendant PID on Linux", parsed)
                assertTrue("Expected descendant sleep process ($parsed) to be alive before cancel", isPidAliveOnHostJvm(parsed!!))
                parsed
            } else {
                null
            }

            // Stage 1: Cancel dispatch latency (`<= 500ms`)
            val cancelElapsedMs = testDriver.cancelActiveOperations()
            assertTrue(
                "Stage 1 (cancel dispatch) must complete in <= 500ms (was ${cancelElapsedMs}ms)",
                cancelElapsedMs <= 500L,
            )

            // Stage 2: Pipe closure & coroutine return (`<= 500ms`)
            val joinStartNs = System.nanoTime()
            val rawResult = inflight.await()
            val pipeAndJoinMs = (System.nanoTime() - joinStartNs) / 1_000_000L
            assertTrue("Expected cancelled flag on RawCommandResult", rawResult.cancelled)
            assertTrue(
                "Stage 2 (pipe closure & task join) must complete in <= 500ms (was ${pipeAndJoinMs}ms)",
                pipeAndJoinMs <= 500L,
            )

            // Stage 3: Descendant process exit verification on Linux (`<= 500ms`)
            if (descendantPid != null) {
                val descStartNs = System.nanoTime()
                while (isPidAliveOnHostJvm(descendantPid) && ((System.nanoTime() - descStartNs) / 1_000_000L) < 500L) {
                    delay(15L)
                }
                val descElapsedMs = (System.nanoTime() - descStartNs) / 1_000_000L
                assertFalse(
                    "Stage 3 (descendant PID $descendantPid exit) must terminate within <= 500ms (waited ${descElapsedMs}ms)",
                    isPidAliveOnHostJvm(descendantPid),
                )
            }

            assertEquals(0, testDriver.activeProcessCount())
        } finally {
            pidTempDir.deleteRecursively()
        }
    }

    @Test
    fun `PrivilegedUiTreeDumper script quotes APK path and fallback delegates cleanly`() = runBlocking {
        val compactScript = io.evanescia.agydroid.core.device.driver.PrivilegedUiTreeDumper.buildAppProcessDumpScript(
            apkPath = "/data/app/~~abc'def==/io.evanescia.agydroid-1/base.apk",
            compact = true,
            expectedPackage = "com.example.notes",
        )
        assertTrue(compactScript.contains("ANDROID_DATA=/data/local/tmp"))
        assertTrue(compactScript.contains("/system/framework/uiautomator.jar:/data/app/~~abc'\\''def==/io.evanescia.agydroid-1/base.apk"))
        assertTrue(compactScript.contains("exec /system/bin/app_process /system/bin io.evanescia.agydroid.core.device.driver.PrivilegedUiTreeDumper --compressed --expected-package=com.example.notes"))

        val verboseScript = io.evanescia.agydroid.core.device.driver.PrivilegedUiTreeDumper.buildAppProcessDumpScript(
            apkPath = "/data/app/base.apk",
            compact = false,
            expectedPackage = null,
        )
        assertFalse(verboseScript.endsWith("--compressed"))
        assertFalse(verboseScript.contains("--expected-package="))

        val recorded = mutableListOf<String>()
        var xmlOwnerPkg = "com.example.demo"
        val mockTransport = object : ShellCommandDriver.CommandTransport {
            override suspend fun execute(
                script: String,
                stdinBytes: ByteArray?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): ShellCommandDriver.RawCommandResult {
                recorded += script
                return if (script.startsWith("dumpsys window")) {
                    ShellCommandDriver.RawCommandResult(
                        exitCode = 0,
                        stdoutBytes = """
                            init=1080x2400 480dpi cur=1080x2400 app=1080x2400
                            mCurrentRotation=ROTATION_0
                            mCurrentFocus=Window{11aa u0 com.example.demo/.MainActivity}
                            mFocusedApp=ActivityRecord{22bb u0 com.example.demo/.MainActivity t5}
                            Window #0 Window{11aa u0 com.example.demo/.MainActivity}:
                              ty=BASE_APPLICATION package=com.example.demo isOnScreen=true isVisible=true
                              Frames: frame=[0,0][1080,2400]
                        """.trimIndent().toByteArray(),
                        stderrText = "",
                    )
                } else {
                    ShellCommandDriver.RawCommandResult(
                        exitCode = 0,
                        stdoutBytes = """<hierarchy rotation="0"><node package="$xmlOwnerPkg" bounds="[0,0][1080,2400]" /></hierarchy>""".toByteArray(),
                        stderrText = "",
                    )
                }
            }

            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long): ShellCommandDriver.PasteResult =
                ShellCommandDriver.PasteResult.SUCCESS

            override fun killActiveCommands(): Int = 0
        }

        val fallbackRes = ShellCommandDriver.executePrivilegedUiTreeDumpWithFallback(
            transport = mockTransport,
            apkPath = null,
            compact = true,
            expectedPackage = "com.example.demo",
            timeoutMs = 5_000L,
            maxStdoutBytes = 65_536,
        )
        assertEquals(0, fallbackRes.exitCode)
        assertEquals(listOf("/system/bin/uiautomator dump --compressed /proc/self/fd/1"), recorded)

        // Driver-level provenance check: if XML owner is App B (`com.example.other`) while foreground is App A (`com.example.demo`),
        // `dumpUiTree` MUST fail with `UI_TREE_UNAVAILABLE` and MUST NOT commit shared viewport or cached window!
        val driver = ShizukuDriver(transportOverride = mockTransport)
        xmlOwnerPkg = "com.example.other"
        try {
            driver.dumpUiTree()
            fail("Expected UI_TREE_UNAVAILABLE when dumped XML belongs to a different window package")
        } catch (e: DeviceControlException) {
            assertEquals("UI_TREE_UNAVAILABLE", e.errorCode)
        }
        assertNull("Mismatched UI tree must NOT update shared viewport", driver.displayScaler.latestViewport)

        // Root `<node>` without `package` attribute MUST NOT inherit a child node's package as `rootPackage`!
        val unownedRootXml = """<hierarchy rotation="0"><node index="0" class="android.widget.FrameLayout" bounds="[0,0][1080,2400]" /><node index="1" package="com.example.demo" bounds="[10,10][200,100]" /></hierarchy>"""
        val unownedParsed = ShellOutputParser.sanitizeUiTreeXml(unownedRootXml)
        assertNull("Root node missing package attribute must yield rootPackage == null", unownedParsed.rootPackage)

        // Non-fallback invariant: when `PrivilegedUiTreeDumper` rejects unverified window focus (`EXIT_UNVERIFIED_WINDOW = 4`),
        // `executePrivilegedUiTreeDumpWithFallback` MUST NOT fall back to `/system/bin/uiautomator dump`!
        val tempApkDir = Files.createTempDirectory("agydroid-dumper-nofallback").toFile()
        try {
            val fakeApk = java.io.File(tempApkDir, "base.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
            val noFallbackRecorded = mutableListOf<String>()
            val unverifiedWinTransport = object : ShellCommandDriver.CommandTransport {
                override suspend fun execute(
                    script: String,
                    stdinBytes: ByteArray?,
                    timeoutMs: Long,
                    maxStdoutBytes: Int,
                ): ShellCommandDriver.RawCommandResult {
                    noFallbackRecorded += script
                    return ShellCommandDriver.RawCommandResult(
                        exitCode = io.evanescia.agydroid.core.device.driver.PrivilegedUiTreeDumper.EXIT_UNVERIFIED_WINDOW,
                        stdoutBytes = ByteArray(0),
                        stderrText = "ERROR: ${io.evanescia.agydroid.core.device.driver.PrivilegedUiTreeDumper.UNVERIFIED_WINDOW_MARKER} no focused window",
                    )
                }

                override suspend fun pasteUnicodeText(text: String, timeoutMs: Long): ShellCommandDriver.PasteResult =
                    ShellCommandDriver.PasteResult.SUCCESS

                override fun killActiveCommands(): Int = 0
            }
            val rejectedRes = ShellCommandDriver.executePrivilegedUiTreeDumpWithFallback(
                transport = unverifiedWinTransport,
                apkPath = fakeApk.absolutePath,
                compact = true,
                expectedPackage = "com.example.demo",
                timeoutMs = 5_000L,
                maxStdoutBytes = 65_536,
                hasFrameworkUiAutomatorJar = true,
            )
            assertEquals(io.evanescia.agydroid.core.device.driver.PrivilegedUiTreeDumper.EXIT_UNVERIFIED_WINDOW, rejectedRes.exitCode)
            assertEquals("Must invoke ONLY PrivilegedUiTreeDumper without falling back to uiautomator dump", 1, noFallbackRecorded.size)
            assertFalse(noFallbackRecorded.single().contains("/system/bin/uiautomator dump"))
        } finally {
            tempApkDir.deleteRecursively()
        }
    }

    @Test
    fun `RootDriver schedules out-of-process label-scoped clipboard scrub when paste process is forcefully killed`() = runBlocking {
        val tempDir = Files.createTempDirectory("agydroid-root-clip-test").toFile()
        val fakeApk = java.io.File(tempDir, "base.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        val scrubbedLabels = java.util.concurrent.CopyOnWriteArrayList<String>()
        val startedLatch = java.util.concurrent.CountDownLatch(1)
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")

        try {
            val blockingTransport = object : ShellCommandDriver.CommandTransport {
                private val active = java.util.Collections.synchronizedSet(mutableSetOf<ShellCommandDriver.TrackedProcessEntry>())

                override suspend fun execute(
                    script: String,
                    stdinBytes: ByteArray?,
                    timeoutMs: Long,
                    maxStdoutBytes: Int,
                ): ShellCommandDriver.RawCommandResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    startedLatch.countDown()
                    val cmd = if (isWindows) {
                        listOf("cmd.exe", "/c", "ping -n 20 127.0.0.1 >NUL")
                    } else {
                        listOf("/bin/sh", "-c", "sleep 20")
                    }
                    ShellCommandDriver.execProcessTracked(
                        processRegistry = active,
                        command = cmd,
                        stdinBytes = stdinBytes,
                        timeoutMs = timeoutMs,
                        maxStdoutBytes = maxStdoutBytes,
                    )
                }

                override suspend fun pasteUnicodeText(text: String, timeoutMs: Long): ShellCommandDriver.PasteResult =
                    ShellCommandDriver.PasteResult.FAILED

                override fun killActiveCommands(): Int = ShellCommandDriver.killTrackedLocalProcesses(active)
            }

            val rootDriver = io.evanescia.agydroid.core.device.driver.RootDriver(
                apkPathProvider = { fakeApk.absolutePath },
                transportOverride = blockingTransport,
            )
            var capturedGeneratedLabel: String? = null
            rootDriver.pasteScriptBuilderOverride = { apk, label, holdMs ->
                capturedGeneratedLabel = label
                io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper.buildPasteAppProcessScript(apk, label, holdMs)
            }
            rootDriver.outOfProcessClipboardScrubber = { _, apk, label ->
                assertEquals(fakeApk.absolutePath, apk)
                scrubbedLabels.add(label)
            }

            val pasteDeferred = async(kotlinx.coroutines.Dispatchers.IO) {
                rootDriver.pasteViaHelper(
                    text = "敏感待清理中文_99",
                    timeoutMs = 15_000L,
                    holdBeforePasteMs = 5_000L,
                )
            }

            assertTrue(startedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
            delay(80L)
            val cancelMs = rootDriver.cancelActiveOperations()
            assertTrue("Cancel must complete in <= 500ms (was ${cancelMs}ms)", cancelMs <= 500L)
            val pasteRes = pasteDeferred.await()
            assertEquals(ShellCommandDriver.PasteResult.CANCELLED, pasteRes)

            assertNotNull("Expected unique agydroid-transient:<uuid> label", capturedGeneratedLabel)
            assertTrue(capturedGeneratedLabel!!.startsWith("agydroid-transient:"))
            assertEquals(
                "Surviving RootDriver must invoke out-of-process label-scoped scrub exactly once for the killed paste",
                listOf(capturedGeneratedLabel!!),
                scrubbedLabels.toList(),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `Shizuku paste cancellation is mutually exclusive with dispatch (zero post-cancel keyevents) and read-failed scrub preserves user clipboard`() = runBlocking {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val tempDir = Files.createTempDirectory("agydroid-shizuku-paste-cancel").toFile()
        try {
            class InMemoryClipboardBackend(
                var allowReads: Boolean = true,
            ) : io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper.ClipboardBackend {
                @Volatile
                var activeLabel: String? = null

                @Volatile
                var activeText: String = ""

                @Volatile
                var activeSensitive: Boolean = false
                val clearCalls = AtomicInteger(0)
                val setCalls = AtomicInteger(0)

                override fun readActiveClipLabel(): Pair<Boolean, String?> {
                    if (!allowReads) return false to null
                    return true to activeLabel
                }

                override fun setPlainTextClip(label: String, text: String, sensitive: Boolean): Boolean {
                    setCalls.incrementAndGet()
                    activeLabel = label
                    activeText = text
                    activeSensitive = sensitive
                    return true
                }

                override fun clearPrimaryClip(): Boolean {
                    clearCalls.incrementAndGet()
                    activeLabel = null
                    activeText = ""
                    activeSensitive = false
                    return true
                }
            }

            val unreadable = InMemoryClipboardBackend(allowReads = false)
            val helper = io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper
            assertEquals(
                io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper.PasteStatus.FAILED,
                helper.pasteUnicodeTextInPrivilegedProcess(
                    "temporary text",
                    pasteCommand = if (isWindows) listOf("cmd.exe", "/c", "exit 0") else listOf("/bin/true"),
                    clipboardBackend = unreadable,
                ),
            )
            assertEquals(0, unreadable.clearCalls.get())

            // Unreadable user clipboard content must never be cleared or overwritten.
            val failReadBackend = InMemoryClipboardBackend(allowReads = true).apply {
                setPlainTextClip("user-personal-note", "用户重要多行文本\n第二行", sensitive = false)
                setCalls.set(0)
                clearCalls.set(0)
                allowReads = false
            }
            val unverifiedScrub = io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper.scrubTransientClipDetailed(
                expectedLabel = "agydroid-transient:9999-unverified",
                clipboardBackend = failReadBackend,
            )
            assertEquals(
                io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper.ScrubResult.UNVERIFIED_READ_FAILED,
                unverifiedScrub,
            )
            assertFalse(
                io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper.scrubTransientClipIfLabelMatches(
                    expectedLabel = "agydroid-transient:9999-unverified",
                    clipboardBackend = failReadBackend,
                ),
            )
            assertEquals("Read failure must execute ZERO clearPrimaryClip calls", 0, failReadBackend.clearCalls.get())
            assertEquals("Read failure must execute ZERO replacement setPlainTextClip calls", 0, failReadBackend.setCalls.get())
            assertEquals("User clipboard text must remain intact", "用户重要多行文本\n第二行", failReadBackend.activeText)

            // 3. P1-1 (Case A): Pre-dispatch Shizuku paste cancellation during `holdBeforePasteMs`
            //    wakes promptly, returns `CANCELLED`, scrubs transient clip, and spawns ZERO keyevent subprocesses!
            val service = io.evanescia.agydroid.core.device.driver.ShizukuShellUserService()
            val shizukuBackend = InMemoryClipboardBackend(allowReads = true)
            val markerA = java.io.File(tempDir, "keyevent_dispatched_A.marker")
            val markerCommandA = if (isWindows) {
                listOf("cmd.exe", "/c", "echo fired > \"${markerA.absolutePath}\"")
            } else {
                listOf("/bin/sh", "-c", "printf fired > '${markerA.absolutePath}'")
            }
            val registeredLatchA = java.util.concurrent.CountDownLatch(1)
            val pasteDeferredA = async(kotlinx.coroutines.Dispatchers.IO) {
                service.executePasteUnicodeOperation(
                    text = "Shizuku急停取消前剪贴文本",
                    requestedLabel = "agydroid-transient:shizuku-hold-a",
                    holdBeforePasteMs = 2_500L,
                    pasteCommand = markerCommandA,
                    clipboardBackend = shizukuBackend,
                    onHandleRegisteredHook = { registeredLatchA.countDown() },
                )
            }
            assertTrue(registeredLatchA.await(2, java.util.concurrent.TimeUnit.SECONDS))
            var waitWriteMs = 0L
            while (shizukuBackend.activeLabel != "agydroid-transient:shizuku-hold-a" && waitWriteMs < 1_000L) {
                delay(15L)
                waitWriteMs += 15L
            }
            assertEquals("agydroid-transient:shizuku-hold-a", shizukuBackend.activeLabel)

            val cancelCountA = service.cancelAllPasteOperationsAndProcesses(shizukuBackend)
            assertTrue("Expected >= 1 cancelled paste operation in Shizuku service", cancelCountA >= 1)
            val statusA = pasteDeferredA.await()
            assertEquals(io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper.PasteStatus.CANCELLED, statusA)
            assertNull("Transient clip must be scrubbed after Shizuku paste cancel", shizukuBackend.activeLabel)
            delay(150L)
            assertFalse("Cancelled pre-dispatch Shizuku paste must spawn ZERO keyevent processes", markerA.exists())

            // 4. P1-1 (Case B): Exact dispatch-boundary cancellation right after hold completes and immediately before process spawn
            val markerB = java.io.File(tempDir, "keyevent_dispatched_B.marker")
            val markerCommandB = if (isWindows) {
                listOf("cmd.exe", "/c", "echo fired > \"${markerB.absolutePath}\"")
            } else {
                listOf("/bin/sh", "-c", "printf fired > '${markerB.absolutePath}'")
            }
            val statusB = service.executePasteUnicodeOperation(
                text = "边界互斥取消测试",
                requestedLabel = "agydroid-transient:shizuku-boundary-b",
                holdBeforePasteMs = 10L,
                pasteCommand = markerCommandB,
                clipboardBackend = shizukuBackend,
                onHandleRegisteredHook = { handle ->
                    handle.onBeforeDispatchHook = {
                        service.cancelAllPasteOperationsAndProcesses(shizukuBackend)
                    }
                },
            )
            assertEquals(io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper.PasteStatus.CANCELLED, statusB)
            assertNull(shizukuBackend.activeLabel)
            assertFalse("Exact-boundary cancel must spawn ZERO keyevent processes", markerB.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `enforces multi-window bounds attribution, blocks co-visible or ambiguous windows, and distinguishes tri-state PID probe`() = runTest {
        // 1. P1-2: Split-screen dumpsys parsing with focused benign window + co-visible blacklisted window
        val splitBlacklistedDumpsys = """
            Display: mDisplayId=0
              init=1080x2400 480dpi cur=1080x2400 app=1080x2400
              mCurrentRotation=ROTATION_0
              mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
              topResumedActivity=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
              mResumedActivity=ActivityRecord{33cc u0 com.eg.android.AlipayGphone/.AlipayLogin t11}
              Window #0 Window{9900 u0 StatusBar}:
                ty=STATUS_BAR isOnScreen=true isVisible=true fl=FLAG_NOT_FOCUSABLE
                Frames: frame=[0,0][1080,84]
              Window #1 Window{11aa u0 com.example.reader/.ArticleActivity}:
                ty=BASE_APPLICATION package=com.example.reader windowingMode=split-screen-primary isOnScreen=true isVisible=true
                Frames: frame=[0,0][1080,1180]
              Window #2 Window{44dd u0 com.eg.android.AlipayGphone/.AlipayLogin}:
                ty=BASE_APPLICATION package=com.eg.android.AlipayGphone windowingMode=split-screen-secondary isOnScreen=true isVisible=true
                Frames: frame=[0,1200][1080,2400]
        """.trimIndent()

        val splitSnap = ShellOutputParser.parseForegroundWindowSnapshot(splitBlacklistedDumpsys)
        assertTrue(splitSnap.isMultiWindowOrSplitScreen)
        assertEquals(DeviceController.WindowBounds(0, 0, 1080, 1180), splitSnap.resolveVerifiedTouchableBounds())
        assertTrue(
            "Co-visible split-screen blacklisted package must be surfaced in allForegroundPackages",
            "com.eg.android.AlipayGphone" in splitSnap.allForegroundPackages,
        )

        // 2. P1-2: Multi-window layout lacking verifiable window frame bounds MUST fail closed (`resolveVerifiedTouchableBounds() == null`)
        val ambiguousMultiWinDumpsys = """
            init=1080x2400 480dpi cur=1080x2400 app=1080x2400
            mCurrentRotation=ROTATION_0
            mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
            topResumedActivity=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
            mResumedActivity=ActivityRecord{33cc u0 com.example.calculator/.CalcActivity t11}
        """.trimIndent()
        val ambiguousSnap = ShellOutputParser.parseForegroundWindowSnapshot(ambiguousMultiWinDumpsys)
        assertTrue(ambiguousSnap.isMultiWindowOrSplitScreen)
        assertNull("Multi-window without verifiable window frames must return null verified bounds", ambiguousSnap.resolveVerifiedTouchableBounds())

        var activeDumpsys = ambiguousMultiWinDumpsys
        val executed = CopyOnWriteArrayList<String>()
        val transport = object : ShellCommandDriver.CommandTransport {
            override suspend fun execute(
                script: String,
                stdinBytes: ByteArray?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): ShellCommandDriver.RawCommandResult {
                executed += script
                return when {
                    script.startsWith("dumpsys window") ->
                        ShellCommandDriver.RawCommandResult(0, activeDumpsys.toByteArray(), "")
                    script.contains("screencap -p") ->
                        ShellCommandDriver.RawCommandResult(0, buildSyntheticPngHeaderBytes(1080, 2400), "")
                    script.contains("uiautomator dump") ->
                        ShellCommandDriver.RawCommandResult(
                            0,
                            """<hierarchy rotation="0"><node index="0" package="com.example.reader" bounds="[0,0][1080,1180]" /></hierarchy>""".toByteArray(),
                            "",
                        )
                    else -> ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")
                }
            }

            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long): ShellCommandDriver.PasteResult =
                ShellCommandDriver.PasteResult.SUCCESS
            override fun killActiveCommands(): Int = 0
        }
        val driver = ShizukuDriver(
            displayScaler = DisplayScaler(maxLongEdgePx = 1280, transcoder = jvmTestWebpTranscoder),
            transportOverride = transport,
        )

        // Ambiguous multi-window -> both `captureScreenshot` and `dumpUiTree` reject with `UNVERIFIED_WINDOW_BOUNDS` and 0 screencaps!
        try {
            driver.captureScreenshot()
            fail("Expected UNVERIFIED_WINDOW_BOUNDS on ambiguous multi-window screenshot")
        } catch (e: DeviceControlException) {
            assertEquals("UNVERIFIED_WINDOW_BOUNDS", e.errorCode)
        }
        assertEquals(0, driver.dispatchedScreencapCommandCount())

        try {
            driver.dumpUiTree()
            fail("Expected UNVERIFIED_WINDOW_BOUNDS on ambiguous multi-window UI tree")
        } catch (e: DeviceControlException) {
            assertEquals("UNVERIFIED_WINDOW_BOUNDS", e.errorCode)
        }

        // Benign split-screen with verified bounds (`[0,0][1080,1180]`) + higher-Z occluder (`[700,800][1040,1100]`):
        activeDumpsys = """
            init=1080x2400 480dpi cur=1080x2400 app=1080x2400
            mCurrentRotation=ROTATION_0
            mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
            topResumedActivity=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
            mResumedActivity=ActivityRecord{33cc u0 com.example.calculator/.CalcActivity t11}
            Window #0 Window{77pip u0 com.example.video/.PipActivity}:
              ty=APPLICATION package=com.example.video windowingMode=pinned isOnScreen=true isVisible=true
              Frames: frame=[700,800][1040,1100]
            Window #1 Window{11aa u0 com.example.reader/.ArticleActivity}:
              ty=BASE_APPLICATION package=com.example.reader windowingMode=split-screen-primary isOnScreen=true isVisible=true
              Frames: frame=[0,0][1080,1180]
            Window #2 Window{44calc u0 com.example.calculator/.CalcActivity}:
              ty=BASE_APPLICATION package=com.example.calculator windowingMode=split-screen-secondary isOnScreen=true isVisible=true
              Frames: frame=[0,1200][1080,2400]
        """.trimIndent()
        val benignSplitFrame = driver.captureScreenshot()
        assertEquals(DeviceController.WindowBounds(0, 0, 1080, 1180), benignSplitFrame.verifiedBounds)

        executed.clear()
        // In-bounds non-occluded tap succeeds
        driver.tap(300, 400)
        assertEquals(1, executed.count { it.contains("input touchscreen tap 300 400") })

        // Out-of-bounds tap into bottom split-screen window `(540, 1800)` -> OUT_OF_WINDOW_BOUNDS, zero input!
        executed.clear()
        try {
            driver.tap(540, 1800)
            fail("Expected OUT_OF_WINDOW_BOUNDS on tap into secondary split-screen window")
        } catch (e: DeviceControlException) {
            assertEquals("OUT_OF_WINDOW_BOUNDS", e.errorCode)
        }
        // Tap inside higher-Z PIP occluder `(850, 950)` -> OUT_OF_WINDOW_BOUNDS, zero input!
        try {
            driver.tap(850, 950)
            fail("Expected OUT_OF_WINDOW_BOUNDS on tap inside higher-Z occluding window")
        } catch (e: DeviceControlException) {
            assertEquals("OUT_OF_WINDOW_BOUNDS", e.errorCode)
        }
        // Swipe crossing from top window `(300, 400)` into bottom window `(300, 1500)` -> OUT_OF_WINDOW_BOUNDS!
        try {
            driver.swipe(300, 400, 300, 1500, 300)
            fail("Expected OUT_OF_WINDOW_BOUNDS on swipe crossing split-screen boundary")
        } catch (e: DeviceControlException) {
            assertEquals("OUT_OF_WINDOW_BOUNDS", e.errorCode)
        }
        // Swipe crossing through higher-Z PIP occluder `(500, 950) -> (1050, 950)` -> OUT_OF_WINDOW_BOUNDS!
        try {
            driver.swipe(500, 950, 1050, 950, 300)
            fail("Expected OUT_OF_WINDOW_BOUNDS on swipe intersecting higher-Z occluder")
        } catch (e: DeviceControlException) {
            assertEquals("OUT_OF_WINDOW_BOUNDS", e.errorCode)
        }
        assertTrue("Rejected out-of-bounds/occluded touches must execute ZERO input commands", executed.none { it.contains("input touchscreen") })

        // 3. P2-4: Wrapper vs leaf gesture executor argv filtering & tri-state `ALIVE` / `DEAD` / `UNKNOWN` PID probe
        val reqTokens = listOf("touchscreen", "swipe")
        assertFalse(
            "su -c wrapper must NOT be classified as gesture executor",
            GestureProcessEvidence.isGestureExecutorArgv(
                listOf("su", "-c", "/system/bin/input touchscreen swipe 300 900 300 200 4500"),
                reqTokens,
            ),
        )
        assertFalse(
            "sh -c wrapper must NOT be classified as gesture executor",
            GestureProcessEvidence.isGestureExecutorArgv(
                listOf("/system/bin/sh", "-c", "/system/bin/input touchscreen swipe 300 900 300 200 4500"),
                reqTokens,
            ),
        )
        assertTrue(
            "Direct /system/bin/input discrete argv must be classified as gesture executor",
            GestureProcessEvidence.isGestureExecutorArgv(
                listOf("/system/bin/input", "touchscreen", "swipe", "300", "900", "300", "200", "4500"),
                reqTokens,
            ),
        )
        assertTrue(
            "app_process Input discrete argv must be classified as gesture executor",
            GestureProcessEvidence.isGestureExecutorArgv(
                listOf("app_process", "/system/bin", "com.android.commands.input.Input", "touchscreen", "swipe", "300", "900", "300", "200", "4500"),
                reqTokens,
            ),
        )

        val scanSample = listOf(
            "PROC_SCAN_OK",
            "ENTRY\t6549\t6549 (su) S 10551 6549 6549 0 -1\tsu\u001F-c\u001F/system/bin/input touchscreen swipe 320 270 320 90 4500",
            "ENTRY\t6550\t6550 (sh) S 6549 6549 6549 0 -1\t/system/bin/sh\u001F/system/bin/input\u001Ftouchscreen\u001Fswipe\u001F320\u001F270\u001F320\u001F90\u001F4500",
            "ENTRY\t6564\t6564 (app_process) R 6550 6549 6549 0 -1\tapp_process\u001F/system/bin\u001Fcom.android.commands.input.Input\u001Ftouchscreen\u001Fswipe\u001F320\u001F270\u001F320\u001F90\u001F4500",
        ).joinToString("\n")
        val parsedObs = GestureProcessEvidence.parseDispatchedGestureObservation(
            rawScanStdout = scanSample,
            trackedRootPids = listOf(6549L),
            requiredTokens = reqTokens,
        )
        assertTrue(parsedObs.probeSucceeded)
        assertEquals("Only actual non-wrapper leaf executor PID 6564 must be in gestureExecutorPids", listOf(6564L), parsedObs.gestureExecutorPids)
        assertEquals(listOf(6550L, 6564L), parsedObs.correlatedDescendantPids)

        // Probe errors, permission denials, empty output, timeouts, and cancellations MUST yield UNKNOWN (NEVER DEAD!)
        assertEquals(
            GestureProcessEvidence.KernelPidState.UNKNOWN,
            GestureProcessEvidence.evaluateKernelPidProbeResult(ShellCommandDriver.RawCommandResult(1, ByteArray(0), "EACCES")),
        )
        assertEquals(
            GestureProcessEvidence.KernelPidState.UNKNOWN,
            GestureProcessEvidence.evaluateKernelPidProbeResult(ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")),
        )
        assertEquals(
            GestureProcessEvidence.KernelPidState.UNKNOWN,
            GestureProcessEvidence.evaluateKernelPidProbeResult(ShellCommandDriver.RawCommandResult(-1, "STATE:DEAD".toByteArray(), "", timedOut = true)),
        )
        assertEquals(
            GestureProcessEvidence.KernelPidState.UNKNOWN,
            GestureProcessEvidence.evaluateKernelPidProbeResult(ShellCommandDriver.RawCommandResult(0, "STATE:UNKNOWN:stat_unreadable\n".toByteArray(), "")),
        )
        assertEquals(
            GestureProcessEvidence.KernelPidState.ALIVE,
            GestureProcessEvidence.evaluateKernelPidProbeResult(ShellCommandDriver.RawCommandResult(0, "STAT_RAW:6564 (app_process) S 6550 6549 6549 0 -1\n".toByteArray(), "")),
        )
        assertEquals(
            GestureProcessEvidence.KernelPidState.DEAD,
            GestureProcessEvidence.evaluateKernelPidProbeResult(ShellCommandDriver.RawCommandResult(0, "STAT_RAW:6564 (app_process) Z 6550 6549 6549 0 -1\n".toByteArray(), "")),
        )
        assertEquals(
            GestureProcessEvidence.KernelPidState.DEAD,
            GestureProcessEvidence.evaluateKernelPidProbeResult(ShellCommandDriver.RawCommandResult(0, "STATE:DEAD\n".toByteArray(), "")),
        )
    }

    @Test
    fun `fails closed on missing Window inventory or failed dumpsys, masks FLAG_NOT_TOUCHABLE overlays, rejects unrelated system gestures, and verifies clipboard write blocking`() = runTest {
        // ==================== 1. P1-2: Summary-only dumpsys lacking `Window #` list MUST fail closed ====================
        val summaryOnlyDumpsys = """
            Display: mDisplayId=0
              init=1080x2400 480dpi cur=1080x2400 app=1080x2400
              mCurrentRotation=ROTATION_0
              mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
              mFocusedApp=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
        """.trimIndent()
        val summarySnap = ShellOutputParser.parseForegroundWindowSnapshot(summaryOnlyDumpsys)
        assertFalse("Summary-only dumpsys without `Window #` entries must report hasWindowInventory=false", summarySnap.hasWindowInventory)
        assertNull("Missing `Window #` inventory must never synthesize full-screen approved bounds", summarySnap.resolveVerifiedTouchableBounds())

        var dumpsysResult = ShellCommandDriver.RawCommandResult(0, summaryOnlyDumpsys.toByteArray(), "")
        var pngToReturn = buildSyntheticPngHeaderBytes(1080, 2400)
        val executedCommands = CopyOnWriteArrayList<String>()

        class RgbRaster(val width: Int, val height: Int, val pixels: IntArray = IntArray(width * height)) {
            fun fillRect(x: Int, y: Int, w: Int, h: Int, rgb: Int) {
                val x0 = x.coerceIn(0, width)
                val y0 = y.coerceIn(0, height)
                val x1 = (x + w).coerceIn(0, width)
                val y1 = (y + h).coerceIn(0, height)
                for (py in y0 until y1) {
                    val rowOffset = py * width
                    for (px in x0 until x1) {
                        pixels[rowOffset + px] = rgb and 0xFFFFFF
                    }
                }
            }

            fun getRgb(x: Int, y: Int): Int = pixels[y * width + x] and 0xFFFFFF

            fun encodeWithPngHeader(): ByteArray {
                val out = ByteArrayOutputStream()
                out.write(buildSyntheticPngHeaderBytes(width, height))
                java.util.zip.DeflaterOutputStream(out).use { def ->
                    val dos = java.io.DataOutputStream(def)
                    for (rgb in pixels) {
                        dos.writeByte((rgb ushr 16) and 0xFF)
                        dos.writeByte((rgb ushr 8) and 0xFF)
                        dos.writeByte(rgb and 0xFF)
                    }
                    dos.flush()
                }
                return out.toByteArray()
            }
        }

        fun decodeRgbRaster(bytes: ByteArray): RgbRaster {
            val (w, h) = DisplayScaler.readPngDimensionsFromHeader(bytes)
                ?: throw DeviceControlException("FLAG_SECURE_PROTECTED", "Missing PNG IHDR")
            val headerLen = 33
            if (bytes.size <= headerLen) {
                return RgbRaster(w, h)
            }
            val raster = RgbRaster(w, h)
            java.util.zip.InflaterInputStream(java.io.ByteArrayInputStream(bytes, headerLen, bytes.size - headerLen)).use { inf ->
                val dis = java.io.DataInputStream(inf)
                for (i in raster.pixels.indices) {
                    val r = dis.readUnsignedByte()
                    val g = dis.readUnsignedByte()
                    val b = dis.readUnsignedByte()
                    raster.pixels[i] = (r shl 16) or (g shl 8) or b
                }
            }
            return raster
        }

        // Pure-memory RGB pixel transcoder exercising `DisplayScaler.computeMaskRectanglesInTargetSpace(...)` on actual pixels!
        val realPixelMaskingTranscoder = object : DisplayScaler.ImageTranscoder {
            override fun transcodeToScaledWebp(
                rawImageBytes: ByteArray,
                targetLongEdgePx: Int,
                webpQuality: Int,
                rotationDegrees: Int,
                viewportComputer: (Int, Int, Int) -> DisplayScaler.ScaleViewport,
            ): DisplayScaler.TranscodedWebpFrame = transcodeToScaledWebpMasked(
                rawImageBytes = rawImageBytes,
                targetLongEdgePx = targetLongEdgePx,
                webpQuality = webpQuality,
                rotationDegrees = rotationDegrees,
                visibleBounds = null,
                occludingBounds = emptyList(),
                viewportComputer = viewportComputer,
            )

            override fun transcodeToScaledWebpMasked(
                rawImageBytes: ByteArray,
                targetLongEdgePx: Int,
                webpQuality: Int,
                rotationDegrees: Int,
                visibleBounds: DeviceController.WindowBounds?,
                occludingBounds: List<DeviceController.WindowBounds>,
                viewportComputer: (Int, Int, Int) -> DisplayScaler.ScaleViewport,
            ): DisplayScaler.TranscodedWebpFrame {
                val srcImg = decodeRgbRaster(rawImageBytes)
                val vp = viewportComputer(srcImg.width, srcImg.height, rotationDegrees)
                val targetImg = RgbRaster(vp.scaledWidth, vp.scaledHeight)
                for (ty in 0 until vp.scaledHeight) {
                    val sy = ((ty * srcImg.height) / vp.scaledHeight).coerceIn(0, srcImg.height - 1)
                    for (tx in 0 until vp.scaledWidth) {
                        val sx = ((tx * srcImg.width) / vp.scaledWidth).coerceIn(0, srcImg.width - 1)
                        targetImg.pixels[ty * vp.scaledWidth + tx] = srcImg.getRgb(sx, sy)
                    }
                }
                val maskRects = DisplayScaler.computeMaskRectanglesInTargetSpace(
                    targetWidth = vp.scaledWidth,
                    targetHeight = vp.scaledHeight,
                    viewport = vp,
                    visibleBounds = visibleBounds,
                    occludingBounds = occludingBounds,
                )
                for (rect in maskRects) {
                    targetImg.fillRect(rect.left, rect.top, rect.right - rect.left, rect.bottom - rect.top, 0x000000)
                }
                return DisplayScaler.TranscodedWebpFrame(
                    webpBytes = targetImg.encodeWithPngHeader(),
                    viewport = vp,
                    appliedVisibleBounds = visibleBounds,
                )
            }
        }

        val transport = object : ShellCommandDriver.CommandTransport {
            override suspend fun execute(
                script: String,
                stdinBytes: ByteArray?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): ShellCommandDriver.RawCommandResult {
                executedCommands += script
                return when {
                    script.startsWith("dumpsys window") -> dumpsysResult
                    script.contains("screencap -p") -> ShellCommandDriver.RawCommandResult(0, pngToReturn, "")
                    script.contains("uiautomator dump") -> ShellCommandDriver.RawCommandResult(
                        0,
                        """<hierarchy rotation="0"><node index="0" package="com.example.reader" bounds="[0,0][1080,2400]" /></hierarchy>""".toByteArray(),
                        "",
                    )
                    else -> ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")
                }
            }

            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long): ShellCommandDriver.PasteResult =
                ShellCommandDriver.PasteResult.SUCCESS

            override fun killActiveCommands(): Int = 0
        }

        val driver = ShizukuDriver(
            displayScaler = DisplayScaler(maxLongEdgePx = 1280, transcoder = realPixelMaskingTranscoder),
            transportOverride = transport,
        )

        // Missing `Window #` list -> screenshot, uiTree, and tap ALL fail closed with UNVERIFIED_WINDOW_BOUNDS, 0 screencaps, 0 input!
        for (op in listOf<suspend () -> Unit>(
            { driver.captureScreenshot(maxLongEdgePx = 640) },
            { driver.dumpUiTree() },
            { driver.tap(540, 1200) },
        )) {
            try {
                op()
                fail("Expected UNVERIFIED_WINDOW_BOUNDS when dumpsys lacks `Window #` inventory")
            } catch (e: DeviceControlException) {
                assertEquals("UNVERIFIED_WINDOW_BOUNDS", e.errorCode)
            }
        }
        assertEquals("Missing `Window #` inventory must execute ZERO screencap commands", 0, driver.dispatchedScreencapCommandCount())
        assertEquals("Missing `Window #` inventory must execute ZERO input commands", 0, driver.dispatchedInputCommandCount())

        // ==================== 2. P1-2: Timed-out / failed / blank `dumpsys window` -> WINDOW_INSPECTION_FAILED ====================
        for (badResult in listOf(
            ShellCommandDriver.RawCommandResult(-1, ByteArray(0), "timeout", timedOut = true),
            ShellCommandDriver.RawCommandResult(1, ByteArray(0), "dumpsys failed"),
            ShellCommandDriver.RawCommandResult(0, "   \n".toByteArray(), ""),
        )) {
            dumpsysResult = badResult
            for (op in listOf<suspend () -> Unit>(
                { driver.captureScreenshot(maxLongEdgePx = 640) },
                { driver.dumpUiTree() },
                { driver.tap(540, 1200) },
            )) {
                try {
                    op()
                    fail("Expected WINDOW_INSPECTION_FAILED on failed/timed-out/blank dumpsys: $badResult")
                } catch (e: DeviceControlException) {
                    assertEquals("WINDOW_INSPECTION_FAILED", e.errorCode)
                }
            }
        }
        assertEquals(0, driver.dispatchedScreencapCommandCount())
        assertEquals(0, driver.dispatchedInputCommandCount())

        // ==================== 3. P1-2: Visible `FLAG_NOT_TOUCHABLE` upper overlay -> pixels masked black! ====================
        // 3a. Unbounded higher-Z visible non-touchable overlay (missing Frames) MUST fail closed!
        val unboundedNotTouchableOverlayDumpsys = """
            init=1080x2400 480dpi cur=1080x2400 app=1080x2400
            mCurrentRotation=ROTATION_0
            mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
            mFocusedApp=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
            Window #0 Window{88ov u0 com.android.systemui/SystemBannerOverlay}:
              ty=SYSTEM_OVERLAY isOnScreen=true isVisible=true
              mAttrs={(0,0)(wrapxwrap) fl=FLAG_NOT_FOCUSABLE FLAG_NOT_TOUCHABLE}
            Window #1 Window{11aa u0 com.example.reader/.ArticleActivity}:
              ty=BASE_APPLICATION package=com.example.reader isOnScreen=true isVisible=true
              Frames: frame=[0,0][1080,2400]
        """.trimIndent()
        val unboundedOverlaySnap = ShellOutputParser.parseForegroundWindowSnapshot(unboundedNotTouchableOverlayDumpsys)
        assertTrue(unboundedOverlaySnap.hasUnverifiedCoVisibleWindow)
        assertNull("Unbounded visible FLAG_NOT_TOUCHABLE overlay must fail closed", unboundedOverlaySnap.resolveVerifiedTouchableBounds())

        // 3b. Bounded higher-Z visible `FLAG_NOT_TOUCHABLE` overlays (both 3P app overlay & SystemUI toast):
        //     output screenshot pixels inside the overlay boxes MUST be masked pure black `RGB(0,0,0)`!
        val notTouchableOverlayDumpsys = """
            init=1080x2400 480dpi cur=1080x2400 app=1080x2400
            mCurrentRotation=ROTATION_0
            mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
            mFocusedApp=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
            Window #0 Window{99st u0 Toast}:
              ty=TOAST package=com.android.systemui isOnScreen=true isVisible=true
              mAttrs={(0,0)(wrapxwrap) fl=FLAG_NOT_FOCUSABLE FLAG_NOT_TOUCHABLE}
              Frames: frame=[150,1800][930,2050]
            Window #1 Window{88ov u0 com.example.hud/.HudOverlay}:
              ty=APPLICATION_OVERLAY package=com.example.hud isOnScreen=true isVisible=true
              mAttrs={(0,0)(wrapxwrap) fl=FLAG_NOT_FOCUSABLE FLAG_NOT_TOUCHABLE}
              Frames: frame=[200,300][880,700]
            Window #2 Window{11aa u0 com.example.reader/.ArticleActivity}:
              ty=BASE_APPLICATION package=com.example.reader isOnScreen=true isVisible=true
              Frames: frame=[0,0][1080,2400]
        """.trimIndent()
        val overlaySnap = ShellOutputParser.parseForegroundWindowSnapshot(notTouchableOverlayDumpsys)
        assertTrue("Non-touchable overlay package must be included in allForegroundPackages", "com.example.hud" in overlaySnap.allForegroundPackages)
        assertTrue("Touchable occludingWindowBounds remains empty for FLAG_NOT_TOUCHABLE overlays", overlaySnap.occludingWindowBounds.isEmpty())
        assertEquals(
            listOf(
                DeviceController.WindowBounds(150, 1800, 930, 2050),
                DeviceController.WindowBounds(200, 300, 880, 700),
            ),
            overlaySnap.visualOccludingWindowBounds,
        )

        // Render synthetic 1080x2400 screen: green app background `0x14DC3C` + bright red sensitive pixels `0xF00F0F` inside both overlays!
        val greenAppRgb = (20 shl 16) or (220 shl 8) or 60
        val redOverlayRgb = (240 shl 16) or (15 shl 8) or 15
        pngToReturn = RgbRaster(1080, 2400).apply {
            fillRect(0, 0, 1080, 2400, greenAppRgb)
            fillRect(200, 300, 680, 400, redOverlayRgb)
            fillRect(150, 1800, 780, 250, redOverlayRgb)
        }.encodeWithPngHeader()
        dumpsysResult = ShellCommandDriver.RawCommandResult(0, notTouchableOverlayDumpsys.toByteArray(), "")

        val overlayShot = driver.captureScreenshot(maxLongEdgePx = 640)
        val decodedShot = decodeRgbRaster(overlayShot.webpBytes)
        assertEquals(288, decodedShot.width)
        assertEquals(640, decodedShot.height)

        // Scaled coordinates for 1080x2400 -> 288x640:
        // Overlay 1 `[200,300][880,700]` -> `[53,80][235,187]`; center `(144, 133)` & boundary `(53, 80)`, `(234, 186)` MUST be pure black!
        // Overlay 2 `[150,1800][930,2050]` -> `[40,480][248,547]`; center `(144, 512)` MUST be pure black!
        assertEquals("FLAG_NOT_TOUCHABLE 3P overlay center must be masked black", 0x000000, decodedShot.getRgb(144, 133))
        assertEquals("FLAG_NOT_TOUCHABLE 3P overlay top-left boundary must be masked black", 0x000000, decodedShot.getRgb(53, 80))
        assertEquals("FLAG_NOT_TOUCHABLE 3P overlay bottom-right boundary must be masked black", 0x000000, decodedShot.getRgb(234, 186))
        assertEquals("FLAG_NOT_TOUCHABLE SystemUI toast center must be masked black", 0x000000, decodedShot.getRgb(144, 512))
        // Unoccluded app pixels `(144, 40)` and `(144, 320)` retain green `0x14DC3C`!
        assertEquals(greenAppRgb, decodedShot.getRgb(144, 40))
        assertEquals(greenAppRgb, decodedShot.getRgb(144, 320))

        // ==================== 4. P2-4: Negative & Positive Dispatch-ID Correlation ====================
        val swipeTokens = listOf("touchscreen", "swipe", "4500")
        val unrelatedOnlyScan = listOf(
            "PROC_SCAN_OK",
            "ENTRY\t7001\t7001 (su) S 4100 7001 7001 0 -1\tsu\u001F-c\u001FAGY_GESTURE_DISPATCH_ID='agydroid-gesture-mine' exec /system/bin/input touchscreen swipe 320 900 320 200 4500\t",
            // Unrelated system-wide gesture process with IDENTICAL argv tokens (`touchscreen`, `swipe`, `4500`) under PPID 2000:
            "ENTRY\t8888\t8888 (app_process) R 2000 8888 8888 0 -1\tapp_process\u001F/system/bin\u001Fcom.android.commands.input.Input\u001Ftouchscreen\u001Fswipe\u001F320\u001F900\u001F320\u001F200\u001F4500\t",
            // Another unrelated gesture process carrying a DIFFERENT dispatch ID:
            "ENTRY\t8889\t8889 (app_process) R 2000 8889 8889 0 -1\tapp_process\u001F/system/bin\u001Fcom.android.commands.input.Input\u001Ftouchscreen\u001Fswipe\u001F320\u001F900\u001F320\u001F200\u001F4500\tagydroid-gesture-other",
        ).joinToString("\n")
        val unrelatedObs = GestureProcessEvidence.parseDispatchedGestureObservation(
            rawScanStdout = unrelatedOnlyScan,
            trackedRootPids = listOf(7001L),
            requiredTokens = swipeTokens,
            expectedDispatchId = "agydroid-gesture-mine",
        )
        assertTrue(unrelatedObs.probeSucceeded)
        assertTrue(
            "Unrelated system-wide gesture processes with identical argv tokens MUST NOT be attributed to driver's dispatch",
            unrelatedObs.gestureExecutorPids.isEmpty(),
        )
        assertFalse("isSameDispatchProven must be false when only unrelated gestures exist", unrelatedObs.isSameDispatchProven)
        assertEquals(listOf(8888L, 8889L), unrelatedObs.unattributedSameArgvPids)

        // Even when `trackedRootPids` is empty (e.g. Shizuku remote Binder), unrelated processes without matching dispatch ID MUST NOT match!
        val emptyRootUnrelatedObs = GestureProcessEvidence.parseDispatchedGestureObservation(
            rawScanStdout = unrelatedOnlyScan,
            trackedRootPids = emptyList(),
            requiredTokens = swipeTokens,
            expectedDispatchId = "agydroid-gesture-mine",
        )
        assertTrue(emptyRootUnrelatedObs.gestureExecutorPids.isEmpty())
        assertFalse(emptyRootUnrelatedObs.isSameDispatchProven)

        // Positive reparented-daemon-child case: PID 7015 has PPID 600 (`magiskd`, NOT under 7001),
        // AND carries `AGY_GESTURE_DISPATCH_ID=agydroid-gesture-mine` in `/proc/7015/environ`!
        val reparentedMatchScan = unrelatedOnlyScan + "\n" +
            "ENTRY\t7015\t7015 (app_process) R 600 7015 7015 0 -1\tapp_process\u001F/system/bin\u001Fcom.android.commands.input.Input\u001Ftouchscreen\u001Fswipe\u001F320\u001F900\u001F320\u001F200\u001F4500\tagydroid-gesture-mine"
        val reparentedObs = GestureProcessEvidence.parseDispatchedGestureObservation(
            rawScanStdout = reparentedMatchScan,
            trackedRootPids = listOf(7001L),
            requiredTokens = swipeTokens,
            expectedDispatchId = "agydroid-gesture-mine",
        )
        assertEquals(
            "Only the reparented child carrying matching AGY_GESTURE_DISPATCH_ID (7015) must be attributed",
            listOf(7015L),
            reparentedObs.gestureExecutorPids,
        )
        assertTrue(reparentedObs.isSameDispatchProven)
        assertEquals(listOf(8888L, 8889L), reparentedObs.unattributedSameArgvPids)

        // Verify `driver.swipe(...)` injects `AGY_GESTURE_DISPATCH_ID=` into shell script and clears active dispatch ID afterward
        executedCommands.clear()
        driver.swipe(540, 1600, 540, 900, 400)
        val dispatchedSwipeScript = executedCommands.single { it.contains("input touchscreen swipe") }
        assertTrue(
            "Swipe script must inject AGY_GESTURE_DISPATCH_ID marker: $dispatchedSwipeScript",
            dispatchedSwipeScript.contains("AGY_GESTURE_DISPATCH_ID='agydroid-gesture-") &&
                dispatchedSwipeScript.contains("exec /system/bin/input touchscreen swipe 540 1600 540 900 400"),
        )
        assertNull("Active dispatch ID must be cleared once swipe returns", driver.activeGestureDispatchId())

        // ==================== 5. P2-5: Structural Clipboard Write-Lock & Restore Read-Back Verification ====================
        driver.clipboardMutationBlocked = true
        try {
            try {
                driver.pasteViaHelper("禁止粘贴", holdBeforePasteMs = 0L)
                fail("Expected CLIPBOARD_MUTATION_FORBIDDEN on pasteViaHelper")
            } catch (e: DeviceControlException) {
                assertEquals("CLIPBOARD_MUTATION_FORBIDDEN", e.errorCode)
            }
        } finally {
            driver.clipboardMutationBlocked = false
        }
    }

    @Test
    fun collapsedZeroHeightInputMethodDoesNotInvalidateTargetWhileUnboundedOverlayStillFailsClosed() {
        val collapsedImeDumpsys = """
            mCurrentFocus=Window{1101b u0 com.example.newsdemo/com.example.newsdemo.MainActivity}
            mFocusedApp=ActivityRecord{68185166 u0 com.example.newsdemo/.MainActivity t88}
            cur=1920x1080 app=1920x1080 mCurrentRotation=1
              Window #3 Window{10a5d68 u0 StatusBar}:
                package=com.android.systemui ty=STATUS_BAR
                mViewVisibility=0x0 mHaveFrame=true
                Frames: frame=[0,0][1920,42]
                isOnScreen=true isVisible=true
              Window #5 Window{4711c24 u0 InputMethod}:
                package=com.sohu.inputmethod.sogou.chuizi ty=INPUT_METHOD
                fl=NOT_FOCUSABLE LAYOUT_IN_SCREEN SPLIT_TOUCH
                Requested w=1920 h=0
                mViewVisibility=0x0 mHaveFrame=true
                touchable region=SkRegion()
                mHasSurface=true
                Frames: parent=[0,42][1920,1080] display=[0,42][1920,1080] frame=[0,1080][1920,1080]
                 surface=[0,0][0,0]
                isOnScreen=true
                isVisible=true
              Window #6 Window{1101b u0 com.example.newsdemo/com.example.newsdemo.MainActivity}:
                package=com.example.newsdemo ty=BASE_APPLICATION
                mViewVisibility=0x0 mHaveFrame=true
                Frames: frame=[0,0][1920,1080]
                isOnScreen=true isVisible=true
        """.trimIndent()

        val collapsedSnap = ShellOutputParser.parseForegroundWindowSnapshot(collapsedImeDumpsys)
        assertTrue(collapsedSnap.hasWindowInventory)
        assertFalse("Collapsed 0px-height IME must not mark window unverified", collapsedSnap.hasUnverifiedCoVisibleWindow)
        assertEquals(DeviceController.WindowBounds(0, 0, 1920, 1080), collapsedSnap.resolveVerifiedTouchableBounds())
        assertFalse("Collapsed IME must not pollute coVisiblePackages", "com.sohu.inputmethod.sogou.chuizi" in collapsedSnap.coVisiblePackages)

        // Expanded non-zero IME MUST still be kept and treated as an occluding upper window!
        val expandedImeDumpsys = collapsedImeDumpsys
            .replace("frame=[0,1080][1920,1080]", "frame=[0,600][1920,1080]")
            .replace("surface=[0,0][0,0]", "surface=[0,0][1920,480]")
            .replace("touchable region=SkRegion()", "touchable region=SkRegion((0,600,1920,1080))")
        val expandedSnap = ShellOutputParser.parseForegroundWindowSnapshot(expandedImeDumpsys)
        assertTrue(expandedSnap.hasWindowInventory)
        assertFalse(expandedSnap.hasUnverifiedCoVisibleWindow)
        assertTrue(DeviceController.WindowBounds(0, 600, 1920, 1080) in expandedSnap.occludingWindowBounds)
        assertTrue(DeviceController.WindowBounds(0, 600, 1920, 1080) in expandedSnap.visualOccludingWindowBounds)

        // Missing-frame InputMethod MUST STILL fail closed (`hasUnverifiedCoVisibleWindow == true`)!
        val missingFrameImeDumpsys = collapsedImeDumpsys.replace("frame=[0,1080][1920,1080]", "")
        val missingFrameSnap = ShellOutputParser.parseForegroundWindowSnapshot(missingFrameImeDumpsys)
        assertTrue(missingFrameSnap.hasUnverifiedCoVisibleWindow)
        assertEquals(null, missingFrameSnap.resolveVerifiedTouchableBounds())

        // Zero-frame APPLICATION_OVERLAY MUST STILL fail closed!
        val zeroOverlayDumpsys = collapsedImeDumpsys.replace("ty=INPUT_METHOD", "ty=APPLICATION_OVERLAY")
        val zeroOverlaySnap = ShellOutputParser.parseForegroundWindowSnapshot(zeroOverlayDumpsys)
        assertTrue(zeroOverlaySnap.hasUnverifiedCoVisibleWindow)
        assertEquals(null, zeroOverlaySnap.resolveVerifiedTouchableBounds())
    }
}
