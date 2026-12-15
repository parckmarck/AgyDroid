package io.evanescia.agydroid.core.mcp

import io.evanescia.agydroid.core.device.*
import io.evanescia.agydroid.core.device.DeviceController.ForegroundWindowSnapshot as Window
import io.evanescia.agydroid.core.device.driver.AccessibilityBridge
import io.evanescia.agydroid.core.device.driver.AccessibilityDriver
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class Phase6AccessibilityMcpIntegrationTest {
    private fun exercise(api: Int) = testApplication {
        val entered = CompletableDeferred<Unit>()
        val segments = AtomicInteger()
        val launches = mutableListOf<String>()
        var onResolve: (String) -> String = { "$it/.Reader" }
        var protectedNode = """<node password="true" focused="true" bounds="[100,100][200,200]" text="private"/>"""
        var frameMasks = emptyList<DeviceController.WindowBounds>()
        var window = Window("com.example.reader", windowDescriptor = "window:1", logicalWidth = 600, logicalHeight = 900,
            hasWindowInventory = true, focusedWindowBounds = DeviceController.WindowBounds(0,0,600,900))
        val bridge = object : AccessibilityBridge {
            override fun inspect() = window
            override suspend fun tree(window: Window) = """<hierarchy><node package="com.example.reader">$protectedNode</node></hierarchy>"""
            override suspend fun screenshot() = AccessibilityBridge.Screenshot { window, scaler, _ ->
                frameMasks = window.visualOccludingWindowBounds
                DisplayScaler.TranscodedWebpFrame(byteArrayOf(1,2,3), scaler.computeViewport(600,900), window.focusedWindowBounds)
            }
            override fun newGesture() = AccessibilityBridge.Gesture { _, check ->
                check(); segments.incrementAndGet(); entered.complete(Unit); awaitCancellation()
            }
            override fun edit(window: Window, text: String, beforeDispatch: () -> Unit) = error("unexpected")
            override fun key(window: Window, code: Int, beforeDispatch: () -> Unit) = error("unexpected")
            override fun resolveLaunchComponent(pkg: String) = onResolve(pkg)
            override fun launch(component: String) { launches += component }
        }
        val driver = AccessibilityDriver(api, bridge = bridge)
        val router = DeviceControlRouter(driver.displayScaler, accessibilityDriverOverride = driver,
            shizukuReadyProbe = { false }, rootReadyProbe = { false }, accessibilityEnabledProbe = { true },
            sdkIntProvider = { api }, accessibilityConnectedProbe = { true })
        val guard = HostSecurityGuard().apply { setDeviceControlAuthorized(true); beginPromptTurn() }
        val server = LocalMcpServer(securityGuard = guard, deviceRouter = router)
        application { server.installMcpStreamableHttpRoutes(this) }
        val path = "/mcp/${server.secretPathToken}"
        val sid = client.post(path) {
            header(HttpHeaders.Authorization, server.authorizationHeader)
            header(HttpHeaders.Host, "127.0.0.1")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""")
        }.headers[LocalMcpServer.HEADER_MCP_SESSION_ID]!!
        suspend fun call(id: Int, tool: String, args: String = "{}"): JsonObject {
            val reply = client.post(path) {
                header(HttpHeaders.Authorization, server.authorizationHeader)
                header(HttpHeaders.Host,"127.0.0.1")
                header(LocalMcpServer.HEADER_MCP_SESSION_ID,sid)
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$tool","arguments":$args}}""")
            }
            return Json.parseToJsonElement(reply.bodyAsText()).jsonObject
        }
        val reader = window
        window = reader.copy(coVisiblePackages = listOf("io.evanescia.agydroid"))
        assertTrue(call(6, "device_ui_tree").toString().contains("BLOCKED_PACKAGE"))
        window = reader.copy(focusedWindowPackage = "io.evanescia.agydroid", windowDescriptor = "MainActivity")
        assertTrue(call(7, "device_tap", """{"x":10,"y":10}""").toString().contains("BLOCKED_PACKAGE"))
        window = window.copy(isFlagSecure = true, hasWindowInventory = false)
        val launchArgs = """{"packageName":"com.example.reader"}"""
        val leaveHost = call(8, "device_launch_app", launchArgs).getValue("result").jsonObject
        assertFalse(leaveHost.toString(), leaveHost.getValue("isError").jsonPrimitive.boolean)
        onResolve = { "io.evanescia.agydroid/.MainActivity" }
        assertTrue(call(9, "device_launch_app", launchArgs).toString().contains("BLOCKED_PACKAGE"))
        onResolve = {
            window = reader.copy(visibleWindows = listOf(DeviceController.VisibleWindowInfo("shade",
                "com.android.systemui", "NotificationShade", reader.focusedWindowBounds)))
            "$it/.Reader"
        }
        assertTrue(call(10, "device_launch_app", launchArgs).toString().contains("BLOCKED_SYSTEM_WINDOW"))
        assertEquals(listOf("com.example.reader/.Reader"), launches)
        window = reader
        val shot = call(2, "device_screenshot").getValue("result").jsonObject
        assertEquals(api < 30, shot.getValue("isError").jsonPrimitive.boolean)
        assertTrue(shot.toString().contains(if (api < 30) "SCREENSHOT_UNSUPPORTED_API28" else "image/webp"))
        if (api >= 30) assertEquals(listOf(DeviceController.WindowBounds(100,100,200,200)), frameMasks)
        val tree = call(3, "device_ui_tree").getValue("result").jsonObject
        assertFalse(tree.getValue("isError").jsonPrimitive.boolean)
        assertTrue(tree.toString().contains("com.example.reader"))
        assertFalse(tree.toString().contains("private"))
        for ((tool, args) in listOf(
            "device_tap" to """{"x":150,"y":150}""",
            "device_swipe" to """{"startX":50,"startY":150,"endX":250,"endY":150}""",
            "device_press_key" to """{"key":"ENTER"}""",
            "device_input_text" to """{"text":"denied"}""",
        )) {
            call(11, "device_ui_tree")
            assertTrue(call(12, tool, args).toString().contains("SENSITIVE_PASSWORD_FIELD"))
        }
        protectedNode = """<node password="true"/>"""
        call(13, "device_ui_tree")
        assertTrue(call(14, "device_tap", """{"x":1,"y":1}""").toString().contains("SENSITIVE_PASSWORD_FIELD"))
        protectedNode = ""
        call(15, "device_ui_tree")
        coroutineScope {
            val task = async { call(4, "device_swipe", """{"startX":10,"startY":20,"endX":300,"endY":40,"durationMs":5000}""") }
            withTimeout(3000) { entered.await() }
            guard.triggerEmergencyHalt()
            server.onTurnBoundary()
            withTimeout(1000) {
                val reply = task.await()
                assertFalse(reply["result"]?.jsonObject?.get("isError")?.jsonPrimitive?.booleanOrNull == false)
            }
        }
        assertTrue(call(5, "device_ui_tree").toString().contains("HALTED"))
        assertEquals(1, segments.get())
    }

    @Test fun api28() = exercise(28)
    @Test fun api29() = exercise(29)
    @Test fun api30() = exercise(30)
}
