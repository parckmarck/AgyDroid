package io.evanescia.agydroid.core.mcp

import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.DisplayScaler
import io.evanescia.agydroid.core.device.driver.ShellCommandDriver
import io.evanescia.agydroid.core.device.driver.ShizukuDriver
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class Phase5LocalMcpServerAndGuardTest {
    private fun LocalMcpServer.RunningMcpEndpoint.openAuthenticatedConnection() =
        (URL(url).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
            setRequestProperty("Authorization", authorizationHeader)
        }

    private val json = Json { ignoreUnknownKeys = true }

    private class Harness(
        maxStepsPerTurn: Int = 30,
    ) {
        val foregroundPkgRef = AtomicReference("com.example.reader")
        val windowDescRef = AtomicReference("Window{aa11 u0 com.example.reader/.MainActivity}")
        val activityRecordRef = AtomicReference("ActivityRecord{cc22 u0 com.example.reader/.MainActivity t10}")
        val displaySizeRef = AtomicReference(1080 to 2400)
        val rotationRef = AtomicReference(0)
        val customDumpsysOutputRef = AtomicReference<String?>(null)
        val dumpsysFailureModeRef = AtomicReference<String?>(null)
        val lastTranscodedVisibleBoundsRef = AtomicReference<io.evanescia.agydroid.core.device.DeviceController.WindowBounds?>(null)
        val lastTranscodedOccludingBoundsRef =
            AtomicReference<List<io.evanescia.agydroid.core.device.DeviceController.WindowBounds>>(emptyList())

        /** Optional hooks to simulate mid-flight mutations or blocking operations. */
        val midCaptureMutationHook = AtomicReference<(() -> Unit)?>(null)
        val onDumpsysInspectHook = AtomicReference<(() -> Unit)?>(null)
        val blockingScreencapHook = AtomicReference<(suspend () -> Unit)?>(null)
        val blockingUiTreeHook = AtomicReference<(suspend () -> Unit)?>(null)
        val blockingResolveActivityHook = AtomicReference<(suspend () -> Unit)?>(null)
        val blockingSwipeHook = AtomicReference<(suspend (String) -> Unit)?>(null)
        val onPasteUnicodeHook = AtomicReference<(suspend () -> Unit)?>(null)
        val onKillActiveCommandsHook = AtomicReference<(() -> Unit)?>(null)
        val currentlyRunningSwipeTagRef = AtomicReference<String?>(null)
        val killedSwipeTags = CopyOnWriteArrayList<String>()

        val uiTreeFocusedWidgetClassRef = AtomicReference("android.widget.EditText")
        val uiTreeNodeBoundsRef = AtomicReference("[100,300][980,500]")
        val uiTreeExtraNodeXmlRef = AtomicReference("")
        val uiTreeFailureModeRef = AtomicReference<String?>(null)
        val uiTreeRootPkgOverrideRef = AtomicReference<String?>(null)

        val tappedPoints = CopyOnWriteArrayList<Pair<Int, Int>>()
        val swipedSegments = CopyOnWriteArrayList<String>()
        val unicodeInputs = CopyOnWriteArrayList<String>()
        val pressedKeyCodes = CopyOnWriteArrayList<Int>()
        val launchedPackages = CopyOnWriteArrayList<String>()
        val executedRawCommands = CopyOnWriteArrayList<String>()
        val driverKillCount = AtomicInteger(0)
        val backendProbes = AtomicInteger(0)

        fun setForegroundWindow(pkg: String, activityShortName: String = ".MainActivity", windowHash: String = "aa11") {
            foregroundPkgRef.set(pkg)
            windowDescRef.set("Window{$windowHash u0 $pkg/$activityShortName}")
            activityRecordRef.set("ActivityRecord{cc22 u0 $pkg/$activityShortName t10}")
        }

        val transport = object : ShellCommandDriver.CommandTransport {
            override suspend fun execute(
                script: String,
                stdinBytes: ByteArray?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): ShellCommandDriver.RawCommandResult {
                executedRawCommands.add(script)
                return when {
                    script.startsWith("dumpsys window") -> {
                        onDumpsysInspectHook.get()?.invoke()
                        when (dumpsysFailureModeRef.get()) {
                            "TIMEOUT" -> return ShellCommandDriver.RawCommandResult(-1, ByteArray(0), "timeout", timedOut = true)
                            "ERROR" -> return ShellCommandDriver.RawCommandResult(1, ByteArray(0), "dumpsys failed")
                        }
                        val customOut = customDumpsysOutputRef.get()
                        if (customOut != null) {
                            return ShellCommandDriver.RawCommandResult(0, customOut.toByteArray(), "")
                        }
                        val (w, h) = displaySizeRef.get()
                        val rot = rotationRef.get()
                        val pkg = foregroundPkgRef.get()
                        val win = windowDescRef.get()
                        val act = activityRecordRef.get()
                        val out = if (pkg.isEmpty()) {
                            "init=${w}x${h} 480dpi cur=${w}x${h} app=${w}x${h}\nmCurrentRotation=ROTATION_$rot\n"
                        } else {
                            """
                                init=${w}x${h} 480dpi cur=${w}x${h} app=${w}x${h}
                                mCurrentRotation=ROTATION_$rot
                                mCurrentFocus=$win
                                mFocusedApp=$act
                                Window #0 $win:
                                  ty=BASE_APPLICATION package=$pkg isOnScreen=true isVisible=true
                                  Frames: frame=[0,0][$w,$h]
                            """.trimIndent()
                        }
                        ShellCommandDriver.RawCommandResult(0, out.toByteArray(), "")
                    }

                    script.contains("screencap -p") -> {
                        blockingScreencapHook.get()?.invoke()
                        val (w, h) = displaySizeRef.get()
                        midCaptureMutationHook.getAndSet(null)?.invoke()
                        ShellCommandDriver.RawCommandResult(
                            0,
                            ByteArrayOutputStream().apply {
                                write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
                                write(byteArrayOf(0, 0, 0, 13))
                                write("IHDR".toByteArray())
                                write(byteArrayOf(((w ushr 24) and 0xFF).toByte(), ((w ushr 16) and 0xFF).toByte(), ((w ushr 8) and 0xFF).toByte(), (w and 0xFF).toByte()))
                                write(byteArrayOf(((h ushr 24) and 0xFF).toByte(), ((h ushr 16) and 0xFF).toByte(), ((h ushr 8) and 0xFF).toByte(), (h and 0xFF).toByte()))
                                write(byteArrayOf(8, 6, 0, 0, 0, 0, 0, 0, 0))
                            }.toByteArray(),
                            "",
                        )
                    }

                    script.contains("uiautomator dump") -> {
                        // Pause the explicit (compact) observation, not a screenshot's field checks.
                        if ("--compressed" in script) blockingUiTreeHook.get()?.invoke()
                        val failMode = uiTreeFailureModeRef.get()
                        if (failMode == "TIMEOUT") {
                            return ShellCommandDriver.RawCommandResult(-1, ByteArray(0), "timeout", timedOut = true)
                        }
                        if (failMode == "EMPTY") {
                            return ShellCommandDriver.RawCommandResult(0, "ERROR: null root".toByteArray(), "")
                        }
                        val pkg = uiTreeRootPkgOverrideRef.get()
                            ?: foregroundPkgRef.get().ifEmpty { "com.example.reader" }
                        val widgetCls = uiTreeFocusedWidgetClassRef.get()
                        val bounds = uiTreeNodeBoundsRef.get()
                        val extraNode = uiTreeExtraNodeXmlRef.get()
                        midCaptureMutationHook.getAndSet(null)?.invoke()
                        val xml = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0"><node index="0" text="控件" class="$widgetCls" package="$pkg" clickable="true" focusable="true" focused="true" enabled="true" password="false" bounds="$bounds" />$extraNode</hierarchy>"""
                        ShellCommandDriver.RawCommandResult(0, xml.toByteArray(), "")
                    }

                    script.contains("input touchscreen tap") -> {
                        val parts = script.trim().split(' ')
                        val x = parts[parts.size - 2].toInt()
                        val y = parts[parts.size - 1].toInt()
                        tappedPoints.add(x to y)
                        ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")
                    }

                    script.contains("input touchscreen swipe") -> {
                        val parts = script.trim().split(' ')
                        val n = parts.size
                        val durTag = "swipe_${parts[n - 1]}"
                        currentlyRunningSwipeTagRef.set(durTag)
                        try {
                            blockingSwipeHook.get()?.invoke(durTag)
                            swipedSegments.add("${parts[n - 5]},${parts[n - 4]}->${parts[n - 3]},${parts[n - 2]}@${parts[n - 1]}")
                            ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")
                        } finally {
                            currentlyRunningSwipeTagRef.compareAndSet(durTag, null)
                        }
                    }

                    script.contains("input keyevent") -> {
                        val code = script.trim().substringAfterLast(' ').toIntOrNull() ?: -1
                        pressedKeyCodes.add(code)
                        ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")
                    }

                    script.contains("resolve-activity") -> {
                        blockingResolveActivityHook.get()?.invoke()
                        val targetPkg = script.substringAfterLast(' ').trim()
                        ShellCommandDriver.RawCommandResult(0, "$targetPkg/.MainActivity\n".toByteArray(), "")
                    }

                    script.contains("am start") -> {
                        val comp = script.substringAfter("-n '").substringBefore("'")
                        launchedPackages.add(comp.substringBefore('/'))
                        ShellCommandDriver.RawCommandResult(0, "Status: ok\n".toByteArray(), "")
                    }

                    else -> ShellCommandDriver.RawCommandResult(0, ByteArray(0), "")
                }
            }

            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long): ShellCommandDriver.PasteResult {
                unicodeInputs.add(text)
                onPasteUnicodeHook.get()?.invoke()
                return ShellCommandDriver.PasteResult.SUCCESS
            }

            override fun killActiveCommands(): Int {
                currentlyRunningSwipeTagRef.get()?.let { killedSwipeTags.add(it) }
                onKillActiveCommandsHook.get()?.invoke()
                currentlyRunningSwipeTagRef.get()?.let { tagAfterDelay ->
                    if (tagAfterDelay !in killedSwipeTags) {
                        killedSwipeTags.add(tagAfterDelay)
                    }
                }
                return driverKillCount.incrementAndGet()
            }
        }

        val scaler = DisplayScaler(
            maxLongEdgePx = 1280,
            transcoder = object : DisplayScaler.ImageTranscoder {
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
                    visibleBounds: io.evanescia.agydroid.core.device.DeviceController.WindowBounds?,
                    occludingBounds: List<io.evanescia.agydroid.core.device.DeviceController.WindowBounds>,
                    viewportComputer: (Int, Int, Int) -> DisplayScaler.ScaleViewport,
                ): DisplayScaler.TranscodedWebpFrame {
                    lastTranscodedVisibleBoundsRef.set(visibleBounds)
                    lastTranscodedOccludingBoundsRef.set(occludingBounds)
                    val (w, h) = DisplayScaler.readPngDimensionsFromHeader(rawImageBytes)!!
                    val vp = viewportComputer(w, h, rotationDegrees)
                    return DisplayScaler.TranscodedWebpFrame(
                        webpBytes = "WEBP_${vp.scaledWidth}x${vp.scaledHeight}".toByteArray(StandardCharsets.US_ASCII),
                        viewport = vp,
                        appliedVisibleBounds = visibleBounds,
                    )
                }
            },
        )
        val driver = ShizukuDriver(displayScaler = scaler, transportOverride = transport)
        val router = DeviceControlRouter(
            displayScaler = scaler,
            shizukuDriverOverride = driver,
            shizukuReadyProbe = { backendProbes.incrementAndGet(); true },
            rootReadyProbe = { false },
            accessibilityEnabledProbe = { false },
            sdkIntProvider = { 36 },
        )
        val guard = HostSecurityGuard(maxStepsPerTurn = maxStepsPerTurn)
        val server = LocalMcpServer(securityGuard = guard, deviceRouter = router)
    }

    @Test
    fun `queued writes and in-flight launches expire on authorization or blacklist round trip`() = testApplication {
        val h = Harness()
        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        h.guard.beginPromptTurn()
        application { h.server.installMcpStreamableHttpRoutes(this) }
        suspend fun post(body: String, sid: String? = null) = client.post("/mcp/${h.server.secretPathToken}") {
            header(HttpHeaders.Host, "127.0.0.1")
            header(HttpHeaders.Authorization, h.server.authorizationHeader)
            if (sid != null) header(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val init = post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""")
        val sid = requireNotNull(init.headers[LocalMcpServer.HEADER_MCP_SESSION_ID])
        suspend fun launch(id: Int) = post(
            """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"device_launch_app","arguments":{"packageName":"com.example.app$id"}}}""",
            sid,
        ).bodyAsText()
        withContext(Dispatchers.Default) {
            for (changeMode in listOf(true, false)) {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                h.blockingResolveActivityHook.set { entered.complete(Unit); release.await() }
                val first = async { launch(2) }
                try {
                    withTimeout(5000) { entered.await() }
                    val probes = h.backendProbes.get()
                    val queued = async { launch(3) }
                    withTimeout(5000) { while (h.guard.pendingQueueDepth < 2) delay(1) }
                    if (changeMode) {
                        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY)
                        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
                    } else {
                        h.guard.updateUserBlockedPackages(setOf("com.example.app3"))
                        h.guard.updateUserBlockedPackages(emptySet())
                    }
                    release.complete(Unit)
                    assertTrue(first.await().contains("AUTH_STATE_CHANGED"))
                    assertTrue(queued.await().contains("AUTH_STATE_CHANGED"))
                    assertEquals(probes, h.backendProbes.get())
                    assertFalse(h.executedRawCommands.any { it.contains("com.example.app3") })
                    assertTrue(h.launchedPackages.isEmpty())
                } finally {
                    release.complete(Unit)
                    h.blockingResolveActivityHook.set(null)
                }
            }
        }
        assertTrue(launch(4).contains("launchedPackage"))
        h.server.onAfterSerializeBeforeCommitHook = {
            h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY)
            h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        }
        val lateReply = post(
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}}""",
            sid,
        ).bodyAsText()
        assertTrue(lateReply, lateReply.contains("AUTH_STATE_CHANGED"))
        assertFalse(lateReply.contains(""""type":"image""""))
    }

    @Test
    fun `enforces mandatory Mcp-Session-Id (400 missing, 404 terminated) and anti-rebinding headers`() = testApplication {
        val h = Harness()
        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        h.guard.beginPromptTurn()

        application {
            h.server.installMcpStreamableHttpRoutes(this)
        }

        val validPath = "/mcp/${h.server.secretPathToken}"
        val authenticated = createClient {
            install(io.ktor.client.plugins.DefaultRequest) {
                headers.append(HttpHeaders.Authorization, h.server.authorizationHeader)
            }
        }

        for (credential in listOf(null, "Bearer ${h.server.secretPathToken}")) {
            assertEquals(HttpStatusCode.Unauthorized, client.post(validPath) {
                header(HttpHeaders.Host, "127.0.0.1")
                if (credential != null) header(HttpHeaders.Authorization, credential)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
            }.status)
        }

        assertEquals(
            HttpStatusCode.Unauthorized,
            authenticated.post("/mcp/forged") {
                header(HttpHeaders.Host, "127.0.0.1")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            authenticated.post(validPath) {
                header(HttpHeaders.Host, "evil.rebind.example")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            authenticated.post(validPath) {
                header(HttpHeaders.Host, "127.0.0.1")
                header(HttpHeaders.Origin, "https://evil.example")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.MethodNotAllowed,
            authenticated.get(validPath) { header(HttpHeaders.Host, "127.0.0.1") }.status,
        )

        val missingSidToolCall = authenticated.post(validPath) {
            header(HttpHeaders.Host, "127.0.0.1")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":10,"y":10}}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, missingSidToolCall.status)
        assertTrue("Missing session ID must never touch driver", h.executedRawCommands.isEmpty())

        assertEquals(
            HttpStatusCode.BadRequest,
            authenticated.delete(validPath) { header(HttpHeaders.Host, "127.0.0.1") }.status,
        )

        val initResp = authenticated.post(validPath) {
            header(HttpHeaders.Host, "127.0.0.1")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""")
        }
        assertEquals(HttpStatusCode.OK, initResp.status)
        val sid = initResp.headers[LocalMcpServer.HEADER_MCP_SESSION_ID]
        assertNotNull(sid)

        val notifResp = authenticated.post(validPath) {
            header(HttpHeaders.Host, "127.0.0.1")
            header(LocalMcpServer.HEADER_MCP_SESSION_ID, sid!!)
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        }
        assertEquals(HttpStatusCode.Accepted, notifResp.status)

        val delResp = authenticated.delete(validPath) {
            header(HttpHeaders.Host, "127.0.0.1")
            header(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
        }
        assertEquals(HttpStatusCode.NoContent, delResp.status)

        val terminatedToolCall = authenticated.post(validPath) {
            header(HttpHeaders.Host, "127.0.0.1")
            header(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}}""")
        }
        assertEquals(HttpStatusCode.NotFound, terminatedToolCall.status)
        assertTrue(h.executedRawCommands.isEmpty())
    }

    @Test
    fun `blocks idle and ended turns, mid-capture races, same-package window switches, and rotation stale taps`() = runBlocking {
        val h = Harness(maxStepsPerTurn = 30)
        val running = h.server.ensureStarted(requestedPort = 0)
        try {
            fun openMcpSession(): String {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use {
                    it.write("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""".toByteArray())
                }
                assertEquals(200, conn.responseCode)
                return conn.getHeaderField(LocalMcpServer.HEADER_MCP_SESSION_ID)!!
            }

            fun postToolCall(sid: String?, reqId: Int, toolName: String, argsJson: String = "{}"): Pair<Int, JsonObject?> {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    if (sid != null) {
                        setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                    }
                }
                val body = """{"jsonrpc":"2.0","id":$reqId,"method":"tools/call","params":{"name":"$toolName","arguments":$argsJson}}"""
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.readText().orEmpty()
                val parsed = if (raw.startsWith("{")) json.parseToJsonElement(raw).jsonObject else null
                return code to parsed
            }

            val sid = openMcpSession()

            // 1. V2 DISABLED -> UNAUTHORIZED; IDLE -> NO_ACTIVE_TURN
            val (_, disabledBody) = postToolCall(sid, 10, "device_screenshot")
            assertTrue(disabledBody!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertTrue(disabledBody["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("UNAUTHORIZED"))

            h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
            val (_, idleBody) = postToolCall(sid, 11, "device_screenshot")
            assertTrue(idleBody!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertTrue(idleBody["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("NO_ACTIVE_TURN"))
            assertTrue(h.executedRawCommands.isEmpty())

            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            assertEquals(400, postToolCall(null, 12, "device_screenshot").first)

            // 2. Mid-capture switch to host (`io.evanescia.agydroid`) or permission dialog -> rejected without frame/XML!
            h.setForegroundWindow("com.example.reader", ".ArticleListActivity", "7766")
            h.midCaptureMutationHook.set {
                h.setForegroundWindow("io.evanescia.agydroid", "io.evanescia.agydroid.app.MainActivity", "1234")
            }
            val (_, racedHostShot) = postToolCall(sid, 13, "device_screenshot")
            val racedHostRes = racedHostShot!!["result"]!!.jsonObject
            assertTrue(racedHostRes["isError"]!!.jsonPrimitive.boolean)
            assertTrue(racedHostRes["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("BLOCKED_PACKAGE"))

            h.setForegroundWindow("com.example.reader", ".ArticleListActivity", "7766")
            h.uiTreeExtraNodeXmlRef.set("""<node index="1" text="允许" class="android.widget.Button" package="com.android.permissioncontroller" clickable="true" bounds="[100,900][980,1080]" />""")
            val (_, racedPermTree) = postToolCall(sid, 14, "device_ui_tree")
            assertTrue(racedPermTree!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            h.uiTreeExtraNodeXmlRef.set("")

            // Without valid observation lease, tap fails with OBSERVATION_REQUIRED
            val (_, unleasedTap) = postToolCall(sid, 15, "device_tap", """{"x":144,"y":320}""")
            assertTrue(unleasedTap!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertTrue(unleasedTap["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("OBSERVATION_REQUIRED"))

            // 3. Valid custom `maxLongEdgePx = 640` screenshot (`288x640`) + tap + swipe + editable text input
            val (_, customShot) = postToolCall(sid, 16, "device_screenshot", """{"maxLongEdgePx":640}""")
            val customShotRes = customShot!!["result"]!!.jsonObject
            assertFalse(customShotRes["isError"]!!.jsonPrimitive.boolean)
            val meta = json.parseToJsonElement(customShotRes["content"]!!.jsonArray[1].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
            assertEquals(288, meta["scaledWidth"]!!.jsonPrimitive.int)
            assertEquals(640, meta["scaledHeight"]!!.jsonPrimitive.int)

            assertFalse(postToolCall(sid, 17, "device_tap", """{"x":144,"y":320}""").second!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertEquals(listOf(540 to 1200), h.tappedPoints)

            assertFalse(postToolCall(sid, 18, "device_swipe", """{"startX":144,"startY":480,"endX":144,"endY":160,"durationMs":300}""").second!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertEquals(listOf("540,1800->540,600@300"), h.swipedSegments)

            val (_, okUiInput) = postToolCall(sid, 20, "device_input_text", """{"text":"中文精准输入验证"}""")
            assertFalse(okUiInput!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertEquals(listOf("中文精准输入验证"), h.unicodeInputs)

            // 4. SAME-PACKAGE Activity/Window switch (`com.example.reader/.ArticleListActivity` -> `com.example.reader/.ArticleDetailActivity`
            //    at identical `1080x2400` resolution!) MUST block tap, swipe, input_text, and press_key with ZERO input dispatched!
            h.tappedPoints.clear()
            h.swipedSegments.clear()
            h.unicodeInputs.clear()
            h.pressedKeyCodes.clear()

            for ((idx, callSpec) in listOf(
                ("device_tap" to """{"x":144,"y":320}"""),
                ("device_swipe" to """{"startX":144,"startY":480,"endX":144,"endY":160}"""),
                ("device_input_text" to """{"text":"不应输入"}"""),
                ("device_press_key" to """{"key":"ENTER"}"""),
            ).withIndex()) {
                h.setForegroundWindow("com.example.reader", ".ArticleListActivity", "7766")
                assertFalse(postToolCall(sid, 200 + idx * 2, "device_screenshot", """{"maxLongEdgePx":640}""").second!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)

                // Switch Activity/Window within the SAME package & SAME 1080x2400 resolution!
                h.setForegroundWindow("com.example.reader", ".ArticleDetailActivity", "8899")
                val (_, errObj) = postToolCall(sid, 201 + idx * 2, callSpec.first, callSpec.second)
                val res = errObj!!["result"]!!.jsonObject
                assertTrue("Expected ${callSpec.first} to fail on same-package window switch", res["isError"]!!.jsonPrimitive.boolean)
                assertTrue(
                    "Expected TARGET_WINDOW_CHANGED for ${callSpec.first}, got: $res",
                    res["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("TARGET_WINDOW_CHANGED"),
                )
            }
            // Also verify that after lease invalidation, retrying without re-observing is rejected with OBSERVATION_REQUIRED
            val (_, retryWithoutObserve) = postToolCall(sid, 220, "device_tap", """{"x":144,"y":320}""")
            assertTrue(retryWithoutObserve!!["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("OBSERVATION_REQUIRED"))

            assertTrue("Same-package window switch must produce ZERO taps", h.tappedPoints.isEmpty())
            assertTrue("Same-package window switch must produce ZERO swipes", h.swipedSegments.isEmpty())
            assertTrue("Same-package window switch must produce ZERO text pastes", h.unicodeInputs.isEmpty())
            assertTrue("Same-package window switch must produce ZERO keyevents", h.pressedKeyCodes.isEmpty())

            // 5. Mid-dispatch same-package race (entrySnap matches lease, but window switches right before driver.tap's pre-dispatch check!)
            assertFalse(postToolCall(sid, 25, "device_screenshot", """{"maxLongEdgePx":640}""").second!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            val dumpsysCountDuringTap = AtomicInteger(0)
            h.onDumpsysInspectHook.set {
                // 1st inspect is LocalMcpServer entrySnap (still matches `8899`), 2nd inspect is ShellCommandDriver.tap pre-dispatch check!
                if (dumpsysCountDuringTap.incrementAndGet() == 2) {
                    h.setForegroundWindow("com.example.reader", ".InAppConfirmDialog", "99aa")
                }
            }
            val (_, racedTap) = postToolCall(sid, 26, "device_tap", """{"x":144,"y":320}""")
            h.onDumpsysInspectHook.set(null)
            assertTrue(racedTap!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertTrue(racedTap["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("TARGET_WINDOW_CHANGED"))
            assertTrue("Driver-level pre-dispatch check must prevent tap when window switched mid-call", h.tappedPoints.isEmpty())

            // 6. Re-observe and rotate screen -> STALE_VIEWPORT
            assertFalse(postToolCall(sid, 27, "device_screenshot", """{"maxLongEdgePx":640}""").second!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            h.displaySizeRef.set(2400 to 1080)
            h.rotationRef.set(90)
            val (_, rotatedTap) = postToolCall(sid, 28, "device_tap", """{"x":144,"y":320}""")
            assertTrue(rotatedTap!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertTrue(rotatedTap["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("STALE_VIEWPORT"))
            assertTrue(h.tappedPoints.isEmpty())
        } finally {
            h.server.stop()
        }
    }

    @Test
    fun `isolates dual-session interleaved UI tree viewports (640 vs 1280 on 1080x2400) and blocks focused non-editable button text input`() = runBlocking {
        val h = Harness(maxStepsPerTurn = 30)
        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        h.guard.beginPromptTurn()
        h.server.onTurnBoundary()

        // Configure exact fixture from recheck report: 1080x2400 screen with full-screen ordinary Button (physical center 540, 1200)
        h.displaySizeRef.set(1080 to 2400)
        h.rotationRef.set(0)
        h.setForegroundWindow("com.example.reader", ".ButtonPageActivity", "5566")
        h.uiTreeFocusedWidgetClassRef.set("android.widget.Button")
        h.uiTreeNodeBoundsRef.set("[0,0][1080,2400]")

        val running = h.server.ensureStarted(requestedPort = 0)
        try {
            fun openMcpSession(): String {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use {
                    it.write("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""".toByteArray())
                }
                assertEquals(200, conn.responseCode)
                return conn.getHeaderField(LocalMcpServer.HEADER_MCP_SESSION_ID)!!
            }

            fun callTool(sid: String, reqId: Int, toolName: String, argsJson: String = "{}"): JsonObject {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                val body = """{"jsonrpc":"2.0","id":$reqId,"method":"tools/call","params":{"name":"$toolName","arguments":$argsJson}}"""
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                assertEquals(200, conn.responseCode)
                val raw = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
                return json.parseToJsonElement(raw).jsonObject["result"]!!.jsonObject
            }

            val sidA = openMcpSession()
            val sidB = openMcpSession()
            val sidC = openMcpSession()

            // 1. Session A captures screenshot with `maxLongEdgePx = 640` (`288x640`)
            val shotA = callTool(sidA, 101, "device_screenshot", """{"maxLongEdgePx":640}""")
            assertFalse(shotA["isError"]!!.jsonPrimitive.boolean)

            // 2. Session B captures screenshot with `maxLongEdgePx = 1280` (`576x1280`), overwriting driver's shared latestViewport
            val shotB = callTool(sidB, 102, "device_screenshot", """{"maxLongEdgePx":1280}""")
            assertFalse(shotB["isError"]!!.jsonPrimitive.boolean)

            // 3. Session A queries `device_ui_tree` -> XML MUST use Session A's `288x640` viewport (`scaledCenter="144,320"`, NOT `"288,640"`)!
            val treeA = callTool(sidA, 103, "device_ui_tree")
            assertFalse(treeA["isError"]!!.jsonPrimitive.boolean)
            val xmlA = treeA["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            assertTrue("Session A XML must declare scaledViewport=288x640: $xmlA", xmlA.contains("""scaledViewport="288x640""""))
            assertTrue("Session A XML center must be 144,320: $xmlA", xmlA.contains("""scaledCenter="144,320""""))

            // 4. Session B queries `device_ui_tree` -> XML MUST use Session B's `576x1280` viewport (`scaledCenter="288,640"`)!
            val treeB = callTool(sidB, 104, "device_ui_tree")
            assertFalse(treeB["isError"]!!.jsonPrimitive.boolean)
            val xmlB = treeB["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            assertTrue("Session B XML must declare scaledViewport=576x1280: $xmlB", xmlB.contains("""scaledViewport="576x1280""""))
            assertTrue("Session B XML center must be 288,640: $xmlB", xmlB.contains("""scaledCenter="288,640""""))

            // 5. Session A taps its XML `scaledCenter` (144, 320) -> MUST map to physical center (540, 1200), NOT (1079, 2399)!
            h.tappedPoints.clear()
            assertFalse(callTool(sidA, 105, "device_tap", """{"x":144,"y":320}""")["isError"]!!.jsonPrimitive.boolean)
            assertEquals(listOf(540 to 1200), h.tappedPoints)

            // 6. Session B taps its XML `scaledCenter` (288, 640) -> MUST ALSO map to physical center (540, 1200)!
            h.tappedPoints.clear()
            assertFalse(callTool(sidB, 106, "device_tap", """{"x":288,"y":640}""")["isError"]!!.jsonPrimitive.boolean)
            assertEquals(listOf(540 to 1200), h.tappedPoints)

            // 7. Session C (which never called `device_screenshot`, even after Session A re-captures 640) gets clean default 576x1280
            assertFalse(callTool(sidA, 107, "device_screenshot", """{"maxLongEdgePx":640}""")["isError"]!!.jsonPrimitive.boolean)
            val treeC = callTool(sidC, 108, "device_ui_tree")
            val xmlC = treeC["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(xmlC.contains("""scaledViewport="576x1280""""))
            h.tappedPoints.clear()
            assertFalse(callTool(sidC, 109, "device_tap", """{"x":288,"y":640}""")["isError"]!!.jsonPrimitive.boolean)
            assertEquals(listOf(540 to 1200), h.tappedPoints)

            // 8. Because the focused widget on this page is `android.widget.Button` (`focused="true"`, non-editable),
            //    `device_input_text` MUST reject with `NO_FOCUSED_INPUT_FIELD` and zero pastes!
            val rejectedBtnInput = callTool(sidA, 110, "device_input_text", """{"text":"不应向按钮输入文本"}""")
            assertTrue(rejectedBtnInput["isError"]!!.jsonPrimitive.boolean)
            assertTrue(rejectedBtnInput["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("NO_FOCUSED_INPUT_FIELD"))
            assertTrue(h.unicodeInputs.isEmpty())
        } finally {
            h.server.stop()
        }
    }

    @Test
    fun `revokes in-flight reads and pending app launches on mid-request session DELETE or turn end, and scopes notifications_cancelled per session and request`() = runBlocking {
        val h = Harness(maxStepsPerTurn = 40)
        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        h.guard.beginPromptTurn()
        h.server.onTurnBoundary()

        val running = h.server.ensureStarted(requestedPort = 0)
        try {
            fun openMcpSession(): String {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use {
                    it.write("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""".toByteArray())
                }
                assertEquals(200, conn.responseCode)
                return conn.getHeaderField(LocalMcpServer.HEADER_MCP_SESSION_ID)!!
            }

            fun postToolCall(sid: String, reqId: Int, toolName: String, argsJson: String = "{}"): JsonObject {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                val body = """{"jsonrpc":"2.0","id":$reqId,"method":"tools/call","params":{"name":"$toolName","arguments":$argsJson}}"""
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                assertEquals(200, conn.responseCode)
                val raw = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
                return json.parseToJsonElement(raw).jsonObject["result"]!!.jsonObject
            }

            fun sendDeleteSession(sid: String): Int {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "DELETE"
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                return conn.responseCode
            }

            fun sendCancelNotification(sid: String, targetRequestId: Int): Int {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                val body = """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$targetRequestId,"reason":"client cancel"}}"""
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                return conn.responseCode
            }

            // ==================== A. Mid-Request Session DELETE (Same Active Turn!) ====================
            // A1. In-flight `device_screenshot` MUST NOT deliver image bytes if session is deleted mid-flight!
            val sidDelRead = openMcpSession()
            val enteredScreencap = CountDownLatch(1)
            val allowScreencapContinue = CountDownLatch(1)
            h.blockingScreencapHook.set {
                enteredScreencap.countDown()
                runInterruptible { allowScreencapContinue.await(3, TimeUnit.SECONDS) }
            }
            val inflightShot = async(Dispatchers.IO) {
                postToolCall(sidDelRead, 201, "device_screenshot")
            }
            assertTrue(enteredScreencap.await(3, TimeUnit.SECONDS))
            assertEquals(204, sendDeleteSession(sidDelRead))
            allowScreencapContinue.countDown()
            val deletedShotRes = inflightShot.await()
            h.blockingScreencapHook.set(null)
            assertTrue("Deleted session must NOT receive screenshot success", deletedShotRes["isError"]!!.jsonPrimitive.boolean)
            val deletedShotContentStr = deletedShotRes.toString()
            assertFalse("Deleted session must NOT receive image content", deletedShotContentStr.contains(""""type":"image""""))
            assertTrue(deletedShotContentStr.contains("SESSION_TERMINATED"))

            // A2. In-flight `device_launch_app` MUST NOT execute `am start` if session is deleted during `resolve-activity`!
            h.launchedPackages.clear()
            val sidDelLaunch = openMcpSession()
            val enteredResolve1 = CountDownLatch(1)
            val allowResolve1 = CountDownLatch(1)
            h.blockingResolveActivityHook.set {
                enteredResolve1.countDown()
                allowResolve1.await(3, TimeUnit.SECONDS)
            }
            val inflightLaunchDel = async(Dispatchers.IO) {
                postToolCall(sidDelLaunch, 202, "device_launch_app", """{"packageName":"com.example.notes"}""")
            }
            assertTrue(enteredResolve1.await(3, TimeUnit.SECONDS))
            assertEquals(204, sendDeleteSession(sidDelLaunch))
            allowResolve1.countDown()
            val deletedLaunchRes = inflightLaunchDel.await()
            h.blockingResolveActivityHook.set(null)
            assertTrue(deletedLaunchRes["isError"]!!.jsonPrimitive.boolean)
            assertTrue(deletedLaunchRes.toString().contains("SESSION_TERMINATED"))
            assertTrue("Must NOT execute `am start` after session deletion", h.launchedPackages.isEmpty())

            // ==================== B. Mid-Request Prompt Turn End / Cancellation ====================
            // B1. In-flight `device_ui_tree` MUST NOT deliver XML when prompt turn ends mid-dump!
            val sidTurn = openMcpSession()
            val enteredUiDump = CountDownLatch(1)
            val allowUiDump = CountDownLatch(1)
            h.blockingUiTreeHook.set {
                enteredUiDump.countDown()
                allowUiDump.await(3, TimeUnit.SECONDS)
            }
            val inflightTree = async(Dispatchers.IO) {
                postToolCall(sidTurn, 301, "device_ui_tree")
            }
            assertTrue(enteredUiDump.await(3, TimeUnit.SECONDS))
            h.guard.endPromptTurn()
            h.server.onTurnBoundary()
            allowUiDump.countDown()
            val endedTurnTreeRes = inflightTree.await()
            h.blockingUiTreeHook.set(null)
            assertTrue("Ended turn must NOT receive UI tree XML", endedTurnTreeRes["isError"]!!.jsonPrimitive.boolean)
            assertFalse(endedTurnTreeRes.toString().contains("<hierarchy"))
            assertTrue(endedTurnTreeRes.toString().contains("NO_ACTIVE_TURN"))

            // B2. In-flight `device_launch_app` MUST NOT execute `am start` when prompt turn ends during `resolve-activity`!
            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            h.launchedPackages.clear()
            val enteredResolve2 = CountDownLatch(1)
            val allowResolve2 = CountDownLatch(1)
            h.blockingResolveActivityHook.set {
                enteredResolve2.countDown()
                allowResolve2.await(3, TimeUnit.SECONDS)
            }
            val inflightLaunchTurnEnd = async(Dispatchers.IO) {
                postToolCall(sidTurn, 302, "device_launch_app", """{"packageName":"com.example.notes"}""")
            }
            assertTrue(enteredResolve2.await(3, TimeUnit.SECONDS))
            h.guard.endPromptTurn()
            h.server.onTurnBoundary()
            allowResolve2.countDown()
            val endedTurnLaunchRes = inflightLaunchTurnEnd.await()
            h.blockingResolveActivityHook.set(null)
            assertTrue(endedTurnLaunchRes["isError"]!!.jsonPrimitive.boolean)
            assertTrue(endedTurnLaunchRes.toString().contains("NO_ACTIVE_TURN"))
            assertTrue("Must NOT execute `am start` when turn ended during resolution", h.launchedPackages.isEmpty())

            // ==================== C. Scoped `notifications/cancelled` Isolation ====================
            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            h.driverKillCount.set(0)
            h.swipedSegments.clear()
            h.tappedPoints.clear()

            val sidA = openMcpSession()
            val sidB = openMcpSession()
            // Establish observation leases on both sessions
            assertFalse(postToolCall(sidA, 401, "device_screenshot")["isError"]!!.jsonPrimitive.boolean)
            assertFalse(postToolCall(sidB, 402, "device_screenshot")["isError"]!!.jsonPrimitive.boolean)

            val swipeEntered = CountDownLatch(1)
            val releaseSwipe = CountDownLatch(1)
            h.blockingSwipeHook.set { _ ->
                swipeEntered.countDown()
                releaseSwipe.await(3, TimeUnit.SECONDS)
            }

            // Session A starts active driver operation `id = 501`
            val activeSwipeA = async(Dispatchers.IO) {
                postToolCall(sidA, 501, "device_swipe", """{"startX":288,"startY":900,"endX":288,"endY":300,"durationMs":800}""")
            }
            assertTrue(swipeEntered.await(3, TimeUnit.SECONDS))

            // 1. Session B sends `notifications/cancelled` with `requestId = 501` (wrong session!) -> MUST NOT kill Session A's driver op!
            assertEquals(202, sendCancelNotification(sidB, 501))
            // 2. Session A sends `notifications/cancelled` with `requestId = 999` (stale/unrelated ID!) -> MUST NOT kill Session A's driver op!
            assertEquals(202, sendCancelNotification(sidA, 999))
            assertEquals("Unrelated or cross-session cancel notifications must NOT trigger driver kill", 0, h.driverKillCount.get())

            // 3. Session B queues `id = 602` behind Session A, then cancels its OWN queued `602` -> cancels `602` in queue WITHOUT killing Session A's driver op!
            val queuedTapB = async(Dispatchers.IO) {
                postToolCall(sidB, 602, "device_tap", """{"x":288,"y":640}""")
            }
            delay(60L)
            assertEquals(202, sendCancelNotification(sidB, 602))
            val cancelledQueuedB = queuedTapB.await()
            assertTrue(cancelledQueuedB["isError"]!!.jsonPrimitive.boolean)
            assertTrue(cancelledQueuedB.toString().contains("REQUEST_CANCELLED"))
            assertEquals("Cancelling queued Session B request must NOT kill Session A's active driver op", 0, h.driverKillCount.get())

            // Let Session A's `501` finish cleanly!
            releaseSwipe.countDown()
            val completedSwipeA = activeSwipeA.await()
            assertFalse("Session A's active swipe must succeed undisturbed: $completedSwipeA", completedSwipeA["isError"]!!.jsonPrimitive.boolean)
            assertEquals(1, h.swipedSegments.size)

            // 4. Matching `(sidA, 502)` cancellation + concurrent next owner `(sidB, 603)` handoff (Recheck-2 Finding 3):
            //    `killActiveCommands()` deliberately takes 60ms; `toolExecutionMutex` MUST NOT hand off ownership to
            //    queued `(sidB, 603)` until `(sidA, 502)`'s driver teardown has completely finished!
            h.swipedSegments.clear()
            h.killedSwipeTags.clear()
            h.driverKillCount.set(0)
            val swipe2Entered = CountDownLatch(1)
            val releaseSwipe2 = CountDownLatch(1)
            val swipeBEntered = CountDownLatch(1)
            h.onKillActiveCommandsHook.set {
                // Widen teardown window so any premature lock handoff would overlap with `swipe_450`!
                Thread.sleep(60L)
                releaseSwipe2.countDown()
            }
            h.blockingSwipeHook.set { tag ->
                if (tag == "swipe_800") {
                    swipe2Entered.countDown()
                    runInterruptible { releaseSwipe2.await(3, TimeUnit.SECONDS) }
                } else if (tag == "swipe_450") {
                    swipeBEntered.countDown()
                }
            }

            val activeSwipeA2 = async(Dispatchers.IO) {
                postToolCall(sidA, 502, "device_swipe", """{"startX":288,"startY":900,"endX":288,"endY":300,"durationMs":800}""")
            }
            assertTrue(swipe2Entered.await(3, TimeUnit.SECONDS))

            // Queue Session B's `603` (`durationMs = 450` -> tag `swipe_450`) immediately behind `502`!
            val nextOwnerSwipeB = async(Dispatchers.IO) {
                postToolCall(sidB, 603, "device_swipe", """{"startX":288,"startY":800,"endX":288,"endY":400,"durationMs":450}""")
            }
            delay(40L)

            // Cancel `(sidA, 502)` while `(sidB, 603)` is queued ready to take over!
            assertEquals(202, sendCancelNotification(sidA, 502))
            val cancelledSwipeA2 = activeSwipeA2.await()
            val succeededNextOwnerB = nextOwnerSwipeB.await()
            h.blockingSwipeHook.set(null)
            h.onKillActiveCommandsHook.set(null)

            assertTrue(cancelledSwipeA2["isError"]!!.jsonPrimitive.boolean)
            assertTrue(cancelledSwipeA2.toString().contains("REQUEST_CANCELLED"))
            assertTrue(swipeBEntered.await(1, TimeUnit.SECONDS))
            assertFalse("Next queued owner `(sidB, 603)` must succeed without teardown overlap: $succeededNextOwnerB", succeededNextOwnerB["isError"]!!.jsonPrimitive.boolean)
            assertEquals("Exactly 1 driver kill must execute for `502`", 1, h.driverKillCount.get())
            assertFalse(
                "Driver teardown from `502` must NEVER overlap with next owner `swipe_450` (saw ${h.killedSwipeTags})",
                "swipe_450" in h.killedSwipeTags,
            )
            assertEquals(1, h.swipedSegments.size)
        } finally {
            h.server.stop()
        }
    }

    @Test
    fun `suppresses cached batch replies on mid-batch session DELETE or turn end, and revokes trailing ENTER after Chinese paste`() = runBlocking {
        val h = Harness(maxStepsPerTurn = 40)
        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        h.guard.beginPromptTurn()
        h.server.onTurnBoundary()

        val running = h.server.ensureStarted(requestedPort = 0)
        try {
            fun openMcpSession(): String {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use {
                    it.write("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""".toByteArray())
                }
                assertEquals(200, conn.responseCode)
                val sid = conn.getHeaderField(LocalMcpServer.HEADER_MCP_SESSION_ID)!!
                conn.inputStream.close()
                conn.disconnect()
                return sid
            }

            fun postBatchRaw(sid: String, batchBodyJson: String): kotlinx.serialization.json.JsonArray {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                conn.outputStream.use { it.write(batchBodyJson.toByteArray(StandardCharsets.UTF_8)) }
                assertEquals(200, conn.responseCode)
                val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                conn.disconnect()
                return json.parseToJsonElement(text).jsonArray
            }

            fun postSingleTool(sid: String, reqId: Int, toolName: String, argsJson: String = "{}"): JsonObject {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                val body = """{"jsonrpc":"2.0","id":$reqId,"method":"tools/call","params":{"name":"$toolName","arguments":$argsJson}}"""
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                assertEquals(200, conn.responseCode)
                val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                conn.disconnect()
                return json.parseToJsonElement(text).jsonObject["result"]!!.jsonObject
            }

            fun deleteSession(sid: String): Int {
                val conn = running.openAuthenticatedConnection().apply {
                    requestMethod = "DELETE"
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                val rc = conn.responseCode
                runCatching { conn.inputStream?.close() }
                conn.disconnect()
                return rc
            }

            // ==================== 1. Batch HTTP Commit Adjudication on Mid-Batch Session DELETE ====================
            val sidBatchDel = openMcpSession()
            val enteredBatchTree1 = CountDownLatch(1)
            val releaseBatchTree1 = CountDownLatch(1)
            h.blockingUiTreeHook.set {
                // Item 1 (`device_screenshot`) has ALREADY completed and cached its WebP image in `preparedReplies[0]`!
                enteredBatchTree1.countDown()
                runInterruptible { releaseBatchTree1.await(3, TimeUnit.SECONDS) }
            }

            val batchDelDeferred = async(Dispatchers.IO) {
                postBatchRaw(
                    sidBatchDel,
                    """
                    [
                      {"jsonrpc":"2.0","id":701,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}},
                      {"jsonrpc":"2.0","id":702,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}}
                    ]
                    """.trimIndent(),
                )
            }
            assertTrue(enteredBatchTree1.await(3, TimeUnit.SECONDS))
            assertEquals(204, deleteSession(sidBatchDel))
            releaseBatchTree1.countDown()
            val batchDelArr = batchDelDeferred.await()
            h.blockingUiTreeHook.set(null)

            assertEquals(2, batchDelArr.size)
            val batchDelStr = batchDelArr.toString()
            assertFalse("Mid-batch deleted session must NOT receive cached screenshot image: $batchDelStr", batchDelStr.contains(""""type":"image""""))
            assertFalse("Mid-batch deleted session must NOT receive UI tree XML: $batchDelStr", batchDelStr.contains("<hierarchy"))
            for (elem in batchDelArr) {
                val res = elem.jsonObject["result"]!!.jsonObject
                assertTrue(res["isError"]!!.jsonPrimitive.boolean)
                assertTrue(res.toString().contains("SESSION_TERMINATED"))
            }

            // ==================== 2. Batch HTTP Commit Adjudication on Mid-Batch Turn End / New Turn ====================
            val sidBatchTurn = openMcpSession()
            val enteredBatchTree2 = CountDownLatch(1)
            val releaseBatchTree2 = CountDownLatch(1)
            h.blockingUiTreeHook.set {
                enteredBatchTree2.countDown()
                releaseBatchTree2.await(3, TimeUnit.SECONDS)
            }

            val batchTurnDeferred = async(Dispatchers.IO) {
                postBatchRaw(
                    sidBatchTurn,
                    """
                    [
                      {"jsonrpc":"2.0","id":711,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}},
                      {"jsonrpc":"2.0","id":712,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}}
                    ]
                    """.trimIndent(),
                )
            }
            assertTrue(enteredBatchTree2.await(3, TimeUnit.SECONDS))
            // End original turn AND immediately start a new turn — Item 1 from the ended turn MUST STILL be suppressed!
            h.guard.endPromptTurn()
            h.server.onTurnBoundary()
            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            releaseBatchTree2.countDown()
            val batchTurnArr = batchTurnDeferred.await()
            h.blockingUiTreeHook.set(null)

            assertEquals(2, batchTurnArr.size)
            val batchTurnStr = batchTurnArr.toString()
            assertFalse("Ended turn must NOT leak cached batch screenshot even if a new turn started: $batchTurnStr", batchTurnStr.contains(""""type":"image""""))
            assertFalse("Ended turn must NOT leak UI tree XML: $batchTurnStr", batchTurnStr.contains("<hierarchy"))
            for (elem in batchTurnArr) {
                val res = elem.jsonObject["result"]!!.jsonObject
                assertTrue(res["isError"]!!.jsonPrimitive.boolean)
                assertTrue(res.toString().contains("NO_ACTIVE_TURN"))
            }

            // ==================== 3. Chinese Paste Trailing ENTER Revocation on Session DELETE & Turn End ====================
            h.unicodeInputs.clear()
            h.pressedKeyCodes.clear()

            // 3a. Session deleted right after Chinese paste -> trailing ENTER (`keyCode = 66`) MUST NOT fire!
            val sidPasteDel = openMcpSession()
            assertFalse(postSingleTool(sidPasteDel, 801, "device_screenshot")["isError"]!!.jsonPrimitive.boolean)
            val pasteEntered1 = CountDownLatch(1)
            val releasePaste1 = CountDownLatch(1)
            h.onPasteUnicodeHook.set {
                pasteEntered1.countDown()
                releasePaste1.await(3, TimeUnit.SECONDS)
            }
            val pasteDelDeferred = async(Dispatchers.IO) {
                postSingleTool(sidPasteDel, 802, "device_input_text", """{"text":"中文粘贴后删会话","pressEnter":true}""")
            }
            assertTrue(pasteEntered1.await(3, TimeUnit.SECONDS))
            assertEquals(204, deleteSession(sidPasteDel))
            releasePaste1.countDown()
            val pasteDelRes = pasteDelDeferred.await()
            h.onPasteUnicodeHook.set(null)

            assertTrue(pasteDelRes["isError"]!!.jsonPrimitive.boolean)
            assertTrue(pasteDelRes.toString().contains("SESSION_TERMINATED"))
            assertEquals(listOf("中文粘贴后删会话"), h.unicodeInputs)
            assertTrue("Trailing ENTER (`keyevent 66`) must NOT execute after session deletion", h.pressedKeyCodes.isEmpty())

            // 3b. Prompt turn ended right after Chinese paste -> trailing ENTER (`keyCode = 66`) MUST NOT fire!
            h.unicodeInputs.clear()
            h.pressedKeyCodes.clear()
            val sidPasteTurn = openMcpSession()
            assertFalse(postSingleTool(sidPasteTurn, 811, "device_screenshot")["isError"]!!.jsonPrimitive.boolean)
            val pasteEntered2 = CountDownLatch(1)
            val releasePaste2 = CountDownLatch(1)
            h.onPasteUnicodeHook.set {
                pasteEntered2.countDown()
                releasePaste2.await(3, TimeUnit.SECONDS)
            }
            val pasteTurnDeferred = async(Dispatchers.IO) {
                postSingleTool(sidPasteTurn, 812, "device_input_text", """{"text":"中文粘贴后结束轮次","pressEnter":true}""")
            }
            assertTrue(pasteEntered2.await(3, TimeUnit.SECONDS))
            h.guard.endPromptTurn()
            h.server.onTurnBoundary()
            releasePaste2.countDown()
            val pasteTurnRes = pasteTurnDeferred.await()
            h.onPasteUnicodeHook.set(null)

            assertTrue(pasteTurnRes["isError"]!!.jsonPrimitive.boolean)
            assertTrue(pasteTurnRes.toString().contains("NO_ACTIVE_TURN"))
            assertEquals(listOf("中文粘贴后结束轮次"), h.unicodeInputs)
            assertTrue("Trailing ENTER (`keyevent 66`) must NOT execute after turn ends", h.pressedKeyCodes.isEmpty())
        } finally {
            h.server.stop()
        }
    }

    @Test
    fun `batch pins initial turn denying unstarted tail on turn rollover, linearizes JSON+SSE commit, and rejects mismatched UI tree`() = runBlocking {
        val h = Harness()
        val endpoint = h.server.ensureStarted(requestedPort = 0)
        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        h.guard.beginPromptTurn()
        h.server.onTurnBoundary()
        h.setForegroundWindow("com.example.reader", ".ArticleActivity", "aa99")

        try {
            fun openMcpSession(): String {
                val conn = endpoint.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use {
                    it.write("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""".toByteArray())
                }
                assertEquals(200, conn.responseCode)
                val sid = conn.getHeaderField(LocalMcpServer.HEADER_MCP_SESSION_ID)!!
                conn.inputStream.close()
                conn.disconnect()
                return sid
            }

            fun postRawWithAccept(sid: String, rawBody: String, acceptHeader: String = "application/json"): Pair<String, String> {
                val conn = endpoint.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", acceptHeader)
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                conn.outputStream.use { it.write(rawBody.toByteArray(StandardCharsets.UTF_8)) }
                assertEquals(200, conn.responseCode)
                val contentType = conn.contentType.orEmpty()
                val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                conn.disconnect()
                return contentType to text
            }

            // ==================== 1. Unstarted Batch Members Cannot Borrow Newly Started Turn ====================
            // Same persistent MCP session stays open across turns (`RuntimeEnvManager` behavior).
            val persistentSid = openMcpSession()
            val enteredItem2 = CountDownLatch(1)
            val releaseItem2 = CountDownLatch(1)
            h.blockingUiTreeHook.set {
                enteredItem2.countDown()
                releaseItem2.await(3, TimeUnit.SECONDS)
            }

            // 4-item batch started in Turn 1:
            //   901: screenshot (completes in Turn 1)
            //   902: ui_tree (in-flight when Turn 1 ends and Turn 2 starts)
            //   903: launch_app("com.example.weather") (NOT YET STARTED when Turn 2 starts!)
            //   904: tap(200, 300) (NOT YET STARTED when Turn 2 starts!)
            val staleBatchDeferred = async(Dispatchers.IO) {
                postRawWithAccept(
                    persistentSid,
                    """
                    [
                      {"jsonrpc":"2.0","id":901,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}},
                      {"jsonrpc":"2.0","id":902,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}},
                      {"jsonrpc":"2.0","id":903,"method":"tools/call","params":{"name":"device_launch_app","arguments":{"packageName":"com.example.weather"}}},
                      {"jsonrpc":"2.0","id":904,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":200,"y":300}}}
                    ]
                    """.trimIndent(),
                )
            }

            assertTrue(enteredItem2.await(3, TimeUnit.SECONDS))
            // End Turn 1 AND start Turn 2 while item 902 is in flight (before 903 & 904 have even begun!)
            h.guard.endPromptTurn()
            h.server.onTurnBoundary()
            val turn2Id = h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            assertTrue(turn2Id > 1L)

            // Clear driver command/action logs right after Turn 2 starts so ANY driver call by 903 or 904 is caught!
            h.executedRawCommands.clear()
            h.launchedPackages.clear()
            h.tappedPoints.clear()
            releaseItem2.countDown()

            val (_, staleBatchBody) = staleBatchDeferred.await()
            h.blockingUiTreeHook.set(null)

            val staleBatchArr = json.parseToJsonElement(staleBatchBody).jsonArray
            assertEquals(4, staleBatchArr.size)
            assertFalse("Completed Turn-1 screenshot must be scrubbed: $staleBatchBody", staleBatchBody.contains(""""type":"image""""))
            for (elem in staleBatchArr) {
                val res = elem.jsonObject["result"]!!.jsonObject
                assertTrue(res["isError"]!!.jsonPrimitive.boolean)
                assertTrue("Every batch item must fail with NO_ACTIVE_TURN: $res", res.toString().contains("NO_ACTIVE_TURN"))
            }
            assertTrue("Unstarted batch tail (903, 904) must execute ZERO driver shell commands in Turn 2, got: ${h.executedRawCommands}", h.executedRawCommands.isEmpty())
            assertTrue("Unstarted batch item 903 must NOT launch app in Turn 2", h.launchedPackages.isEmpty())
            assertTrue("Unstarted batch item 904 must NOT tap in Turn 2", h.tappedPoints.isEmpty())
            assertEquals("Stale batch tail must consume ZERO step budget from Turn 2", 0, h.guard.currentTurnStepCount)

            // Confirm the persistent MCP session itself STILL works cleanly for genuine Turn-2 requests!
            val (_, freshTurn2Body) = postRawWithAccept(
                persistentSid,
                """{"jsonrpc":"2.0","id":905,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}}""",
            )
            assertTrue("Genuine Turn-2 request on persistent session must succeed", freshTurn2Body.contains(""""type":"image""""))

            // 1b. Stale batch `notifications/cancelled` from Turn 2 MUST NOT cancel a fresh Turn-3 request reusing the same ID!
            val enteredBatch906 = CountDownLatch(1)
            val releaseBatch906 = CountDownLatch(1)
            h.blockingUiTreeHook.set {
                enteredBatch906.countDown()
                releaseBatch906.await(3, TimeUnit.SECONDS)
            }
            val staleCancelBatchDeferred = async(Dispatchers.IO) {
                postRawWithAccept(
                    persistentSid,
                    """
                    [
                      {"jsonrpc":"2.0","id":906,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}},
                      {"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":998,"reason":"stale batch cancel"}}
                    ]
                    """.trimIndent(),
                )
            }
            assertTrue(enteredBatch906.await(3, TimeUnit.SECONDS))
            // Roll over from Turn 2 -> Turn 3 while `906` is running
            h.guard.endPromptTurn()
            h.server.onTurnBoundary()
            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            h.blockingUiTreeHook.set(null)

            // Start a genuine Turn-3 request with `id = 998` on `persistentSid` and hold it until the stale batch finishes!
            assertFalse(
                json.parseToJsonElement(
                    postRawWithAccept(
                        persistentSid,
                        """{"jsonrpc":"2.0","id":997,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}}""",
                    ).second,
                ).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean,
            )
            val turn3SwipeEntered = CountDownLatch(1)
            val releaseTurn3Swipe = CountDownLatch(1)
            h.blockingSwipeHook.set { _ ->
                turn3SwipeEntered.countDown()
                releaseTurn3Swipe.await(3, TimeUnit.SECONDS)
            }
            val turn3Req998 = async(Dispatchers.IO) {
                postRawWithAccept(
                    persistentSid,
                    """{"jsonrpc":"2.0","id":998,"method":"tools/call","params":{"name":"device_swipe","arguments":{"startX":200,"startY":800,"endX":200,"endY":300,"durationMs":300}}}""",
                )
            }
            assertTrue(turn3SwipeEntered.await(3, TimeUnit.SECONDS))
            // Release `906` so the stale Turn-2 batch reaches `notifications/cancelled(requestId=998)`!
            releaseBatch906.countDown()
            staleCancelBatchDeferred.await()
            // Now let Turn-3's `998` finish — it MUST NOT have been cancelled by the stale Turn-2 batch!
            releaseTurn3Swipe.countDown()
            val (_, turn3Req998Body) = turn3Req998.await()
            h.blockingSwipeHook.set(null)
            val turn3Req998Res = json.parseToJsonElement(turn3Req998Body).jsonObject["result"]!!.jsonObject
            assertFalse(
                "Stale batch notifications/cancelled must NOT cancel fresh Turn-3 request reusing id=998: $turn3Req998Body",
                turn3Req998Res["isError"]!!.jsonPrimitive.boolean,
            )

            // ==================== 2. Linearized Commit Gate During Serialization (Both JSON and SSE) ====================
            // 2a. JSON batch revoked AFTER full Base64 screenshot serialization completed, right before commit lock!
            h.server.onAfterSerializeBeforeCommitHook = {
                h.server.onAfterSerializeBeforeCommitHook = null
                h.guard.endPromptTurn()
                h.server.onTurnBoundary()
            }
            val (jsonCt, jsonRevokedBody) = postRawWithAccept(
                persistentSid,
                """
                [
                  {"jsonrpc":"2.0","id":911,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}},
                  {"jsonrpc":"2.0","id":912,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}}
                ]
                """.trimIndent(),
                acceptHeader = "application/json",
            )
            assertTrue(jsonCt.lowercase().contains("application/json"))
            assertFalse("Post-serialize JSON revocation must scrub Base64 image: $jsonRevokedBody", jsonRevokedBody.contains(""""type":"image""""))
            assertFalse("Post-serialize JSON revocation must scrub UI tree XML: $jsonRevokedBody", jsonRevokedBody.contains("<hierarchy"))
            val jsonRevokedArr = json.parseToJsonElement(jsonRevokedBody).jsonArray
            assertEquals(2, jsonRevokedArr.size)
            assertTrue(jsonRevokedArr[0].toString().contains("NO_ACTIVE_TURN"))
            assertTrue(jsonRevokedArr[1].toString().contains("NO_ACTIVE_TURN"))

            // 2b. SSE (`Accept: text/event-stream`) single & batch revoked AFTER serialization right before commit lock!
            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            h.server.onAfterSerializeBeforeCommitHook = {
                h.server.onAfterSerializeBeforeCommitHook = null
                h.guard.triggerEmergencyHalt()
                Unit
            }
            val (sseCt, sseRevokedBody) = postRawWithAccept(
                persistentSid,
                """
                [
                  {"jsonrpc":"2.0","id":921,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}},
                  {"jsonrpc":"2.0","id":922,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}}
                ]
                """.trimIndent(),
                acceptHeader = "text/event-stream",
            )
            assertTrue("Expected text/event-stream content type, got $sseCt", sseCt.lowercase().contains("text/event-stream"))
            assertTrue("Expected SSE framing (`event: message`), got: $sseRevokedBody", sseRevokedBody.startsWith("event: message\ndata: "))
            assertFalse("Post-serialize SSE halt must scrub Base64 image: $sseRevokedBody", sseRevokedBody.contains(""""type":"image""""))
            assertFalse("Post-serialize SSE halt must scrub UI tree XML: $sseRevokedBody", sseRevokedBody.contains("<hierarchy"))
            val sseDataLine = sseRevokedBody.lineSequence().first { it.startsWith("data: ") }.removePrefix("data: ")
            val sseRevokedArr = json.parseToJsonElement(sseDataLine).jsonArray
            assertEquals(2, sseRevokedArr.size)
            assertTrue(sseRevokedArr[0].toString().contains("HALTED"))
            assertTrue(sseRevokedArr[1].toString().contains("HALTED"))

            // 2c. Scoped `notifications/cancelled` arriving DURING Base64 screenshot serialization (before commit lock)
            //     for BOTH JSON and SSE MUST find retained `inFlightRecord` and scrub `923` / `924` to `REQUEST_CANCELLED`!
            h.guard.resetEmergencyHalt()
            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            fun sendHttpCancel(sid: String, targetId: Int): Int {
                val conn = endpoint.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                val cancelJson = """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$targetId}}"""
                conn.outputStream.use { it.write(cancelJson.toByteArray(StandardCharsets.UTF_8)) }
                val rc = conn.responseCode
                runCatching { conn.inputStream?.close() }
                conn.disconnect()
                return rc
            }
            h.server.onAfterSerializeBeforeCommitHook = {
                h.server.onAfterSerializeBeforeCommitHook = null
                assertEquals(202, sendHttpCancel(persistentSid, 923))
            }
            val (_, jsonCancelDuringSerialize) = postRawWithAccept(
                persistentSid,
                """{"jsonrpc":"2.0","id":923,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}}""",
                acceptHeader = "application/json",
            )
            assertFalse("JSON screenshot cancelled during serialization must NOT leak Base64 image: $jsonCancelDuringSerialize", jsonCancelDuringSerialize.contains(""""type":"image""""))
            assertTrue(jsonCancelDuringSerialize.contains("REQUEST_CANCELLED"))

            h.server.onAfterSerializeBeforeCommitHook = {
                h.server.onAfterSerializeBeforeCommitHook = null
                assertEquals(202, sendHttpCancel(persistentSid, 924))
            }
            val (sseCancelCt, sseCancelDuringSerialize) = postRawWithAccept(
                persistentSid,
                """{"jsonrpc":"2.0","id":924,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}}""",
                acceptHeader = "text/event-stream",
            )
            assertTrue(sseCancelCt.lowercase().contains("text/event-stream"))
            assertFalse("SSE screenshot cancelled during serialization must NOT leak Base64 image: $sseCancelDuringSerialize", sseCancelDuringSerialize.contains(""""type":"image""""))
            assertTrue(sseCancelDuringSerialize.contains("REQUEST_CANCELLED"))

            // 2d. Downgrading `FULL_CONTROL -> OBSERVE_ONLY` during serialization of a mutating tool (`device_tap`)
            //     scrubs the uncommitted mutating response to `READ_ONLY_MODE`!
            assertFalse(
                json.parseToJsonElement(
                    postRawWithAccept(
                        persistentSid,
                        """{"jsonrpc":"2.0","id":925,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}}""",
                    ).second,
                ).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean,
            )
            h.server.onAfterSerializeBeforeCommitHook = {
                h.server.onAfterSerializeBeforeCommitHook = null
                h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY)
            }
            val (_, downgradedTapBody) = postRawWithAccept(
                persistentSid,
                """{"jsonrpc":"2.0","id":926,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":200,"y":300}}}""",
            )
            assertTrue("Downgraded mutating tool reply must be scrubbed to READ_ONLY_MODE: $downgradedTapBody", downgradedTapBody.contains("READ_ONLY_MODE"))
            h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)

            // ==================== 3. Mismatched UI Tree Owner Rejected Without Issuing Input Lease ====================
            h.guard.resetEmergencyHalt()
            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            val sidMismatch = openMcpSession()
            h.setForegroundWindow("com.example.reader", ".ArticleActivity", "bb11")
            // Simulate split-screen/fallback returning ordinary App B (`com.example.calculator`) while foreground is App A (`com.example.reader`)
            h.uiTreeRootPkgOverrideRef.set("com.example.calculator")

            val (_, mismatchTreeBody) = postRawWithAccept(
                sidMismatch,
                """{"jsonrpc":"2.0","id":931,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}}""",
            )
            h.uiTreeRootPkgOverrideRef.set(null)
            val mismatchRes = json.parseToJsonElement(mismatchTreeBody).jsonObject["result"]!!.jsonObject
            assertTrue(mismatchRes["isError"]!!.jsonPrimitive.boolean)
            assertTrue("Expected UI_TREE_UNAVAILABLE on mismatched window tree: $mismatchRes", mismatchRes.toString().contains("UI_TREE_UNAVAILABLE"))
            assertFalse("Mismatched tree XML must NOT be returned: $mismatchTreeBody", mismatchTreeBody.contains("<hierarchy"))

            // Confirm NO observation lease was issued (`device_tap` must fail with `OBSERVATION_REQUIRED`)!
            h.tappedPoints.clear()
            val (_, postMismatchTapBody) = postRawWithAccept(
                sidMismatch,
                """{"jsonrpc":"2.0","id":932,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":200,"y":200}}}""",
            )
            val postMismatchTapRes = json.parseToJsonElement(postMismatchTapBody).jsonObject["result"]!!.jsonObject
            assertTrue(postMismatchTapRes["isError"]!!.jsonPrimitive.boolean)
            assertTrue("Expected OBSERVATION_REQUIRED after rejected UI tree: $postMismatchTapRes", postMismatchTapRes.toString().contains("OBSERVATION_REQUIRED"))
            assertTrue(h.tappedPoints.isEmpty())
        } finally {
            h.server.onAfterSerializeBeforeCommitHook = null
            h.server.stop()
        }
    }

    @Test
    fun `enforces split-screen zero-image and out-of-bounds blocking, dynamic launch blacklist recheck, stale batch same-ID cancel preservation, and partial mixed-batch commit`() = runBlocking {
        val h = Harness(maxStepsPerTurn = 50)
        val endpoint = h.server.ensureStarted(requestedPort = 0)
        h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        h.guard.beginPromptTurn()
        h.server.onTurnBoundary()

        try {
            fun openMcpSession(): String {
                val conn = endpoint.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use {
                    it.write("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""".toByteArray())
                }
                assertEquals(200, conn.responseCode)
                val sid = conn.getHeaderField(LocalMcpServer.HEADER_MCP_SESSION_ID)!!
                conn.inputStream.close()
                conn.disconnect()
                return sid
            }

            fun postRaw(sid: String, rawBody: String, acceptHeader: String = "application/json"): Pair<String, String> {
                val conn = endpoint.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", acceptHeader)
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                conn.outputStream.use { it.write(rawBody.toByteArray(StandardCharsets.UTF_8)) }
                assertEquals(200, conn.responseCode)
                val ct = conn.contentType.orEmpty()
                val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                conn.disconnect()
                return ct to text
            }

            fun sendHttpCancel(sid: String, targetId: Int): Int {
                val conn = endpoint.openAuthenticatedConnection().apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty(LocalMcpServer.HEADER_MCP_SESSION_ID, sid)
                }
                val cancelJson = """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$targetId}}"""
                conn.outputStream.use { it.write(cancelJson.toByteArray(StandardCharsets.UTF_8)) }
                val rc = conn.responseCode
                runCatching { conn.inputStream?.close() }
                conn.disconnect()
                return rc
            }

            val sid = openMcpSession()

            // ==================== 1. P1-2: Split-Screen with Co-Visible Blacklisted Window -> ZERO Image & ZERO Input ====================
            // First obtain a normal full-screen lease on `com.example.reader`, then enter split-screen with blacklisted `io.evanescia.agydroid`
            h.setForegroundWindow("com.example.reader", ".ArticleActivity", "11aa")
            val (_, initialFullShot) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1001,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
            )
            assertTrue(initialFullShot.contains(""""type":"image""""))

            h.customDumpsysOutputRef.set(
                """
                init=1080x2400 480dpi cur=1080x2400 app=1080x2400
                mCurrentRotation=ROTATION_0
                mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
                topResumedActivity=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
                mResumedActivity=ActivityRecord{33cc u0 io.evanescia.agydroid/io.evanescia.agydroid.app.MainActivity t11}
                Window #0 Window{11aa u0 com.example.reader/.ArticleActivity}:
                  ty=BASE_APPLICATION package=com.example.reader windowingMode=split-screen-primary isOnScreen=true isVisible=true
                  Frames: frame=[0,0][1080,1180]
                Window #1 Window{44ag u0 io.evanescia.agydroid/io.evanescia.agydroid.app.MainActivity}:
                  ty=BASE_APPLICATION package=io.evanescia.agydroid windowingMode=split-screen-secondary isOnScreen=true isVisible=true
                  Frames: frame=[0,1200][1080,2400]
                """.trimIndent(),
            )
            val screencapBeforeSplitBlocked = h.driver.dispatchedScreencapCommandCount()
            h.tappedPoints.clear()
            h.swipedSegments.clear()

            val (_, splitBlockedShotBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1002,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
            )
            assertFalse("Split-screen with co-visible blacklisted window must return ZERO image: $splitBlockedShotBody", splitBlockedShotBody.contains(""""type":"image""""))
            assertTrue(splitBlockedShotBody.contains("BLOCKED_PACKAGE"))
            assertEquals("Must execute ZERO screencap commands when co-visible window is blacklisted", 0, h.driver.dispatchedScreencapCommandCount() - screencapBeforeSplitBlocked)

            val (_, splitBlockedTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1003,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":150}}}""",
            )
            assertTrue(splitBlockedTapBody.contains("BLOCKED_PACKAGE"))
            assertTrue("Must dispatch ZERO taps when co-visible window is blacklisted", h.tappedPoints.isEmpty())

            // ==================== 2. P1-2: Benign Split-Screen -> Masking Bounds Bound to Lease & ZERO Out-Of-Bounds Input ====================
            h.customDumpsysOutputRef.set(
                """
                init=1080x2400 480dpi cur=1080x2400 app=1080x2400
                mCurrentRotation=ROTATION_0
                mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
                topResumedActivity=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
                mResumedActivity=ActivityRecord{55ca u0 com.example.calculator/.CalcActivity t12}
                Window #0 Window{11aa u0 com.example.reader/.ArticleActivity}:
                  ty=BASE_APPLICATION package=com.example.reader windowingMode=split-screen-primary isOnScreen=true isVisible=true
                  Frames: frame=[0,0][1080,1180]
                Window #1 Window{66ca u0 com.example.calculator/.CalcActivity}:
                  ty=BASE_APPLICATION package=com.example.calculator windowingMode=split-screen-secondary isOnScreen=true isVisible=true
                  Frames: frame=[0,1200][1080,2400]
                """.trimIndent(),
            )
            val (_, benignSplitShotBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1004,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
            )
            assertTrue(benignSplitShotBody.contains(""""type":"image""""))
            assertTrue("Screenshot metadata must bind approvedBounds=[0,0][1080,1180]: $benignSplitShotBody", benignSplitShotBody.contains("[0,0][1080,1180]"))
            assertEquals(
                io.evanescia.agydroid.core.device.DeviceController.WindowBounds(0, 0, 1080, 1180),
                h.lastTranscodedVisibleBoundsRef.get(),
            )

            // Scaled viewport for 1080x2400 @ maxLongEdgePx=640 is 288x640; y=150 -> physY=563 (inside [0,1180)), y=480 -> physY=1800 (outside [0,1180)!)
            h.tappedPoints.clear()
            val (_, inBoundsTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1005,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":150}}}""",
            )
            assertFalse(json.parseToJsonElement(inBoundsTapBody).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertEquals(1, h.tappedPoints.size)

            h.tappedPoints.clear()
            h.swipedSegments.clear()
            // Out-of-bounds tap into secondary split-screen window `(144, 480)` -> OUT_OF_WINDOW_BOUNDS, zero tap!
            val (_, outOfBoundsSplitTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1006,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":480}}}""",
            )
            assertTrue(outOfBoundsSplitTapBody.contains("OUT_OF_WINDOW_BOUNDS"))

            // Negative / beyond-viewport tap `(-10, 100)` and `(500, 100)` -> OUT_OF_WINDOW_BOUNDS, zero tap!
            val (_, negTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1007,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":-10,"y":100}}}""",
            )
            assertTrue(negTapBody.contains("OUT_OF_WINDOW_BOUNDS"))
            val (_, overTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1008,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":500,"y":100}}}""",
            )
            assertTrue(overTapBody.contains("OUT_OF_WINDOW_BOUNDS"))

            // Boundary-crossing swipe `(144, 150) -> (144, 480)` -> OUT_OF_WINDOW_BOUNDS, zero swipe!
            val (_, crossSplitSwipeBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1009,"method":"tools/call","params":{"name":"device_swipe","arguments":{"startX":144,"startY":150,"endX":144,"endY":480,"durationMs":300}}}""",
            )
            assertTrue(crossSplitSwipeBody.contains("OUT_OF_WINDOW_BOUNDS"))
            assertTrue("Out-of-bounds split-screen taps must dispatch ZERO taps", h.tappedPoints.isEmpty())
            assertTrue("Boundary-crossing split-screen swipes must dispatch ZERO swipes", h.swipedSegments.isEmpty())

            // ==================== 2B. P1-2 Recheck: Missing `Window #` Inventory, Failed `dumpsys`, & `FLAG_NOT_TOUCHABLE` Overlay ====================
            // `sid` currently holds a valid lease from id=1004 above!
            // Summary-only `dumpsys window` without `Window #` list MUST fail closed on BOTH `device_tap` (holding prior lease)
            // AND `device_screenshot`, returning zero image, zero screencap, zero input, and invalidating the lease!
            h.customDumpsysOutputRef.set(
                """
                init=1080x2400 480dpi cur=1080x2400 app=1080x2400
                mCurrentRotation=ROTATION_0
                mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
                mFocusedApp=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
                """.trimIndent(),
            )
            val screencapBeforeMissingInv = h.driver.dispatchedScreencapCommandCount()
            h.tappedPoints.clear()
            val (_, missingInvDirectTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1010,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":150}}}""",
            )
            assertTrue(
                "Expected UNVERIFIED_WINDOW_BOUNDS on tap when dumpsys lacks `Window #`: $missingInvDirectTapBody",
                missingInvDirectTapBody.contains("UNVERIFIED_WINDOW_BOUNDS"),
            )
            val (_, missingInvShotBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1011,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
            )
            assertFalse("Missing `Window #` inventory must return ZERO image: $missingInvShotBody", missingInvShotBody.contains(""""type":"image""""))
            assertTrue(missingInvShotBody.contains("UNVERIFIED_WINDOW_BOUNDS"))
            assertEquals(0, h.driver.dispatchedScreencapCommandCount() - screencapBeforeMissingInv)

            val (_, missingInvPostLeaseTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1012,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":150}}}""",
            )
            assertTrue(
                "Invalidated lease must reject subsequent tap with OBSERVATION_REQUIRED: $missingInvPostLeaseTapBody",
                missingInvPostLeaseTapBody.contains("OBSERVATION_REQUIRED"),
            )
            assertTrue("Missing `Window #` inventory must execute ZERO taps", h.tappedPoints.isEmpty())

            // Re-establish valid lease, then simulate timed-out `dumpsys window`:
            // MUST fail closed on BOTH `device_tap` and `device_screenshot` with `WINDOW_INSPECTION_FAILED`, zero image, zero screencap, zero input!
            h.customDumpsysOutputRef.set(null)
            h.setForegroundWindow("com.example.reader", ".ArticleActivity", "11aa")
            assertTrue(
                postRaw(
                    sid,
                    """{"jsonrpc":"2.0","id":1013,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
                ).second.contains(""""type":"image""""),
            )
            h.dumpsysFailureModeRef.set("TIMEOUT")
            val screencapBeforeTimeout = h.driver.dispatchedScreencapCommandCount()
            val (_, timeoutDirectTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1014,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":150}}}""",
            )
            assertTrue(
                "Expected WINDOW_INSPECTION_FAILED on tap when dumpsys times out: $timeoutDirectTapBody",
                timeoutDirectTapBody.contains("WINDOW_INSPECTION_FAILED"),
            )
            val (_, timeoutDumpsysShotBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1015,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
            )
            assertFalse("Timed-out dumpsys must return ZERO image: $timeoutDumpsysShotBody", timeoutDumpsysShotBody.contains(""""type":"image""""))
            assertTrue(timeoutDumpsysShotBody.contains("WINDOW_INSPECTION_FAILED"))
            assertEquals(0, h.driver.dispatchedScreencapCommandCount() - screencapBeforeTimeout)
            // Recover `dumpsys window` and verify that the prior lease was invalidated by `WINDOW_INSPECTION_FAILED`!
            h.dumpsysFailureModeRef.set(null)
            val (_, timeoutPostLeaseTapBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1016,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":150}}}""",
            )
            assertTrue(
                "Expected OBSERVATION_REQUIRED after WINDOW_INSPECTION_FAILED invalidated lease: $timeoutPostLeaseTapBody",
                timeoutPostLeaseTapBody.contains("OBSERVATION_REQUIRED"),
            )
            assertTrue(h.tappedPoints.isEmpty())

            // Visible `FLAG_NOT_TOUCHABLE` upper overlay MUST pass its frame in `occludingBounds` to screenshot masking,
            // AND if the `FLAG_NOT_TOUCHABLE` overlay belongs to a blacklisted package, `device_screenshot` MUST reject before `screencap`!
            h.customDumpsysOutputRef.set(
                """
                init=1080x2400 480dpi cur=1080x2400 app=1080x2400
                mCurrentRotation=ROTATION_0
                mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
                mFocusedApp=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
                Window #0 Window{88ov u0 com.example.hud/.HudOverlay}:
                  ty=APPLICATION_OVERLAY package=com.example.hud isOnScreen=true isVisible=true
                  mAttrs={(0,0)(wrapxwrap) fl=FLAG_NOT_FOCUSABLE FLAG_NOT_TOUCHABLE}
                  Frames: frame=[200,300][880,700]
                Window #1 Window{11aa u0 com.example.reader/.ArticleActivity}:
                  ty=BASE_APPLICATION package=com.example.reader isOnScreen=true isVisible=true
                  Frames: frame=[0,0][1080,2400]
                """.trimIndent(),
            )
            val (_, benignOverlayShotBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1017,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
            )
            assertTrue(benignOverlayShotBody.contains(""""type":"image""""))
            assertEquals(
                listOf(io.evanescia.agydroid.core.device.DeviceController.WindowBounds(200, 300, 880, 700)),
                h.lastTranscodedOccludingBoundsRef.get(),
            )

            h.customDumpsysOutputRef.set(
                """
                init=1080x2400 480dpi cur=1080x2400 app=1080x2400
                mCurrentRotation=ROTATION_0
                mCurrentFocus=Window{11aa u0 com.example.reader/.ArticleActivity}
                mFocusedApp=ActivityRecord{22bb u0 com.example.reader/.ArticleActivity t10}
                Window #0 Window{89ov u0 io.evanescia.agydroid/io.evanescia.agydroid.overlay.StopHud}:
                  ty=APPLICATION_OVERLAY package=io.evanescia.agydroid isOnScreen=true isVisible=true
                  mAttrs={(0,0)(wrapxwrap) fl=FLAG_NOT_FOCUSABLE FLAG_NOT_TOUCHABLE}
                  Frames: frame=[200,300][880,700]
                Window #1 Window{11aa u0 com.example.reader/.ArticleActivity}:
                  ty=BASE_APPLICATION package=com.example.reader isOnScreen=true isVisible=true
                  Frames: frame=[0,0][1080,2400]
                """.trimIndent(),
            )
            val screencapBeforeBlacklistedOverlay = h.driver.dispatchedScreencapCommandCount()
            val (_, blacklistedOverlayShotBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1018,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
            )
            assertFalse(blacklistedOverlayShotBody.contains(""""type":"image""""))
            assertTrue(blacklistedOverlayShotBody.contains("BLOCKED_PACKAGE"))
            assertEquals(0, h.driver.dispatchedScreencapCommandCount() - screencapBeforeBlacklistedOverlay)

            h.customDumpsysOutputRef.set(null)
            h.setForegroundWindow("com.example.reader", ".ArticleActivity", "11aa")

            // ==================== 3. P1-4: Dynamic User Blacklist Addition During `device_launch_app` Resolution ====================
            h.launchedPackages.clear()
            val resolveEntered = CountDownLatch(1)
            val releaseResolve = CountDownLatch(1)
            h.blockingResolveActivityHook.set {
                resolveEntered.countDown()
                releaseResolve.await(3, TimeUnit.SECONDS)
            }
            val dynamicBlockLaunchDeferred = async(Dispatchers.IO) {
                postRaw(
                    sid,
                    """{"jsonrpc":"2.0","id":1010,"method":"tools/call","params":{"name":"device_launch_app","arguments":{"packageName":"com.example.newlyblocked"}}}""",
                )
            }
            assertTrue(resolveEntered.await(3, TimeUnit.SECONDS))
            // User adds `com.example.newlyblocked` to blacklist AFTER entry check passed, BEFORE `am start`!
            h.guard.updateUserBlockedPackages(setOf("com.example.newlyblocked"))
            releaseResolve.countDown()
            val (_, dynamicBlockLaunchBody) = dynamicBlockLaunchDeferred.await()
            h.blockingResolveActivityHook.set(null)
            h.guard.updateUserBlockedPackages(emptySet())

            val dynamicBlockRes = json.parseToJsonElement(dynamicBlockLaunchBody).jsonObject["result"]!!.jsonObject
            assertTrue(dynamicBlockRes["isError"]!!.jsonPrimitive.boolean)
            assertTrue("Expected BLOCKED_PACKAGE on mid-resolution blacklist update: $dynamicBlockLaunchBody", dynamicBlockLaunchBody.contains("BLOCKED_PACKAGE"))
            assertTrue("Mid-resolution blacklisted target MUST execute ZERO `am start` launches", h.launchedPackages.isEmpty())

            // ==================== 4. P2-1: Stale Batch Tail Reusing Same Request ID as Active New-Turn Request ====================
            // Start Turn-A batch `[{"id": 1101, ui_tree}, {"id": 1199, tap}]` on `sid`, pause inside `1101`
            val enteredStale1101 = CountDownLatch(1)
            val releaseStale1101 = CountDownLatch(1)
            h.blockingUiTreeHook.set {
                enteredStale1101.countDown()
                releaseStale1101.await(3, TimeUnit.SECONDS)
            }
            val staleSameIdBatchDeferred = async(Dispatchers.IO) {
                postRaw(
                    sid,
                    """
                    [
                      {"jsonrpc":"2.0","id":1101,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}},
                      {"jsonrpc":"2.0","id":1199,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":200}}}
                    ]
                    """.trimIndent(),
                )
            }
            assertTrue(enteredStale1101.await(3, TimeUnit.SECONDS))

            // Roll over to Turn-B while `1101` is paused (`1199` has NOT started yet!)
            h.guard.endPromptTurn()
            h.server.onTurnBoundary()
            h.guard.beginPromptTurn()
            h.server.onTurnBoundary()
            h.blockingUiTreeHook.set(null)

            // Establish observation lease in Turn-B, then start an active Turn-B request reusing `id = 1199`!
            assertTrue(
                postRaw(
                    sid,
                    """{"jsonrpc":"2.0","id":1198,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":640}}}""",
                ).second.contains(""""type":"image""""),
            )
            val turnBSwipeEntered = CountDownLatch(1)
            val turnBSwipeRelease = CountDownLatch(1)
            h.blockingSwipeHook.set { _ ->
                turnBSwipeEntered.countDown()
                runInterruptible { turnBSwipeRelease.await(3, TimeUnit.SECONDS) }
            }
            val activeTurnB1199 = async(Dispatchers.IO) {
                postRaw(
                    sid,
                    """{"jsonrpc":"2.0","id":1199,"method":"tools/call","params":{"name":"device_swipe","arguments":{"startX":144,"startY":450,"endX":144,"endY":150,"durationMs":400}}}""",
                )
            }
            assertTrue(turnBSwipeEntered.await(3, TimeUnit.SECONDS))

            // Also verify duplicate concurrent ID `1199` in the SAME active Turn-B is rejected with `-32600` without clobbering `1199`!
            val (_, dupIdBody) = postRaw(
                sid,
                """{"jsonrpc":"2.0","id":1199,"method":"tools/call","params":{"name":"device_tap","arguments":{"x":144,"y":200}}}""",
            )
            assertTrue("Duplicate active request ID must return JSON-RPC -32600 error: $dupIdBody", dupIdBody.contains("-32600"))

            // Now let the stale Turn-A batch resume through its tail item `{"id": 1199, tap}` and commit!
            releaseStale1101.countDown()
            val (_, staleSameIdBatchResp) = staleSameIdBatchDeferred.await()
            val staleSameIdArr = json.parseToJsonElement(staleSameIdBatchResp).jsonArray
            assertEquals(2, staleSameIdArr.size)
            assertTrue(staleSameIdArr[1].toString().contains("NO_ACTIVE_TURN"))

            // CRITICAL P2-1 ASSERTION: After the stale batch's `id=1199` ran AND committed, Turn-B's active `id=1199`
            // MUST STILL have its cancellation registration intact!
            val killBefore1199 = h.driverKillCount.get()
            assertEquals(202, sendHttpCancel(sid, 1199))
            turnBSwipeRelease.countDown()
            val (_, cancelledTurnB1199Body) = activeTurnB1199.await()
            h.blockingSwipeHook.set(null)
            assertTrue(
                "Active Turn-B request id=1199 must retain its cancellation registration after stale batch tail id=1199 commits: $cancelledTurnB1199Body",
                cancelledTurnB1199Body.contains("REQUEST_CANCELLED"),
            )
            assertEquals("Cancelling Turn-B id=1199 must abort the active driver operation", 1, h.driverKillCount.get() - killBefore1199)

            // ==================== 5. P2-3: Partial Revocation in Mixed Screenshot Batch (JSON & SSE) ====================
            for (acceptMode in listOf("application/json", "text/event-stream")) {
                val cancelId = if (acceptMode == "application/json") 1202 else 1212
                val keepShotId = cancelId - 1
                var lockProbeMs = -1L
                h.server.onAfterSerializeBeforeCommitHook = {
                    h.server.onAfterSerializeBeforeCommitHook = null
                    // Cancel ONLY item 2 (`ui_tree`), leaving item 1 (`device_screenshot`) valid!
                    assertEquals(202, sendHttpCancel(sid, cancelId))
                    val t0 = System.nanoTime()
                    h.guard.withStateTransitionLock { /* verify state lock is uncontended */ }
                    lockProbeMs = (System.nanoTime() - t0) / 1_000_000L
                }
                val (mixedCt, mixedRaw) = postRaw(
                    sid,
                    """
                    [
                      {"jsonrpc":"2.0","id":$keepShotId,"method":"tools/call","params":{"name":"device_screenshot","arguments":{"maxLongEdgePx":1280}}},
                      {"jsonrpc":"2.0","id":$cancelId,"method":"tools/call","params":{"name":"device_ui_tree","arguments":{}}}
                    ]
                    """.trimIndent(),
                    acceptHeader = acceptMode,
                )
                assertTrue(lockProbeMs in 0L..50L)
                val jsonPayloadText = if (acceptMode == "text/event-stream") {
                    assertTrue(mixedCt.lowercase().contains("text/event-stream"))
                    mixedRaw.lineSequence().first { it.startsWith("data: ") }.removePrefix("data: ")
                } else {
                    assertTrue(mixedCt.lowercase().contains("application/json"))
                    mixedRaw
                }
                val mixedArr = json.parseToJsonElement(jsonPayloadText).jsonArray
                assertEquals(2, mixedArr.size)
                val keptShotRes = mixedArr[0].jsonObject["result"]!!.jsonObject
                val cancelledTreeRes = mixedArr[1].jsonObject["result"]!!.jsonObject
                assertFalse("Unrevoked screenshot item in partially cancelled batch must succeed ($acceptMode)", keptShotRes["isError"]!!.jsonPrimitive.boolean)
                assertTrue("Unrevoked screenshot item must preserve image payload ($acceptMode)", keptShotRes.toString().contains(""""type":"image""""))
                assertTrue("Cancelled item in mixed batch must be scrubbed to REQUEST_CANCELLED ($acceptMode)", cancelledTreeRes["isError"]!!.jsonPrimitive.boolean)
                assertTrue(cancelledTreeRes.toString().contains("REQUEST_CANCELLED"))
                assertFalse("Cancelled UI tree item must NOT leak XML ($acceptMode)", cancelledTreeRes.toString().contains("<hierarchy"))
            }
        } finally {
            h.customDumpsysOutputRef.set(null)
            h.dumpsysFailureModeRef.set(null)
            h.server.onAfterSerializeBeforeCommitHook = null
            h.server.stop()
        }
    }
}
