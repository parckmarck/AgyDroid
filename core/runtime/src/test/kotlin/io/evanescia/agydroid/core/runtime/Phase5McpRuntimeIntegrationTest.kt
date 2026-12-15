package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.McpHttpHeader
import io.evanescia.agydroid.core.acp.protocol.McpHttpServerEndpoint
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class Phase5McpRuntimeIntegrationTest {

    @Test
    fun `sanitizes MCP secret path tokens and Mcp-Session-Id headers from logs`() {
        val raw = """
            Connecting to http://127.0.0.1:41923/mcp/a1b2c3d4e5f60718293a4b5c6d7e8f901122334455667788
            Mcp-Session-Id: 99887766554433221100aabbccddeeff
            {"secretPathToken":"a1b2c3d4e5f60718293a4b5c6d7e8f901122334455667788"}
            Authorization: Bearer sample-bearer-value
            socks://token-as-username@127.0.0.1:1080
            {"refreshToken":"secret\"escaped-tail"}
        """.trimIndent()

        val redacted = SensitiveLogSanitizer.redact(raw)
        assertFalse(redacted.contains("a1b2c3d4e5f60718293a4b5c6d7e8f901122334455667788"))
        assertFalse(redacted.contains("99887766554433221100aabbccddeeff"))
        for (secret in listOf("sample-bearer-value", "token-as-username", "escaped-tail")) {
            assertFalse(redacted.contains(secret))
        }
        assertTrue(redacted.contains("http://127.0.0.1:41923/mcp/[REDACTED]"))
        assertTrue(redacted.contains("Mcp-Session-Id: [REDACTED]"))
    }

    @Test
    fun `opens turn lease only during active ACP prompt and revokes quota on completion and cancellation`() = runBlocking {
        val tempDir = Files.createTempDirectory("agydroid_phase5_acp_mcp_test").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(tempDir, "/system/lib64")
            paths.agyBinary.parentFile?.mkdirs()
            paths.agyBinary.writeText("#!/bin/sh\nexit 0\n")
            paths.agyBinary.setExecutable(true)

            val store = InMemoryRuntimeSecretStore(
                preferredAuthMode = AgyAuthManager.AuthMode.GEMINI_API_KEY,
                geminiApiKey = "AIzaPhase5TestKey1234567890",
            )
            val binaryManager = AgyBinaryManager(paths = paths, secretStore = store, smokeTester = scriptSmokeTester(paths))
            val guard = HostSecurityGuard(maxStepsPerTurn = 5)
            guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)

            // Before any prompt turn: guard MUST deny active-turn-required calls!
            assertFalse(guard.isPromptTurnActive)
            assertTrue(
                guard.evaluateToolInvocation(
                    toolName = "device_screenshot",
                    foregroundPackages = listOf("com.android.chrome"),
                    requireActiveTurn = true,
                ) is HostSecurityGuard.GateVerdict.Denied,
            )

            val capturedNewSessionMcpArrays = CopyOnWriteArrayList<JsonArray>()
            val alive = AtomicBoolean(true)
            val promptEnteredLatch = CountDownLatch(1)
            val releaseSecondPromptLatch = CountDownLatch(1)
            var promptCount = 0
            var wasTurnActiveInsideFirstPrompt = false

            val stdinPipeIn = PipedInputStream(65536)
            val stdinPipeOut = PipedOutputStream(stdinPipeIn)
            val stdoutPipeIn = PipedInputStream(65536)
            val stdoutPipeOut = PipedOutputStream(stdoutPipeIn)

            val fakeAgentThread = Thread {
                val reader = stdinPipeIn.bufferedReader(StandardCharsets.UTF_8)
                while (alive.get()) {
                    val line = runCatching { reader.readLine() }.getOrNull() ?: break
                    val obj = AcpJson.parseToJsonElement(line).jsonObject
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    val method = obj["method"]?.jsonPrimitive?.contentOrNull
                    when (method) {
                        "initialize" -> {
                            val reply = """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"mcpCapabilities":{"http":true}},"authMethods":[]}}""" + "\n"
                            stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                            stdoutPipeOut.flush()
                        }
                        "session/new" -> {
                            val mcpArr = obj["params"]!!.jsonObject["mcpServers"]!!.jsonArray
                            capturedNewSessionMcpArrays.add(mcpArr)
                            val reply = """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"sess_v2_1"}}""" + "\n"
                            stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                            stdoutPipeOut.flush()
                        }
                        "session/list" -> {
                            val reply = """{"jsonrpc":"2.0","id":$id,"result":{"sessions":[]}}""" + "\n"
                            stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                            stdoutPipeOut.flush()
                        }
                        "session/prompt" -> {
                            promptCount += 1
                            if (promptCount == 1) {
                                wasTurnActiveInsideFirstPrompt = guard.isPromptTurnActive &&
                                    guard.evaluateToolInvocation(
                                        toolName = "device_screenshot",
                                        foregroundPackages = listOf("com.android.chrome"),
                                        requireActiveTurn = true,
                                    ) == HostSecurityGuard.GateVerdict.Allowed
                                val reply = """{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""" + "\n"
                                stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                stdoutPipeOut.flush()
                            } else {
                                promptEnteredLatch.countDown()
                                releaseSecondPromptLatch.await(3, TimeUnit.SECONDS)
                                val reply = """{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"cancelled"}}""" + "\n"
                                stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                stdoutPipeOut.flush()
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val fakeProcess = object : Process() {
                override fun getOutputStream(): OutputStream = stdinPipeOut
                override fun getInputStream() = stdoutPipeIn
                override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
                override fun waitFor(): Int = 0
                override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0
                override fun destroy() {
                    alive.set(false)
                    runCatching { stdinPipeOut.close() }
                    runCatching { stdoutPipeOut.close() }
                }
            }

            val expectedUrl = "http://127.0.0.1:45678/mcp/00112233445566778899aabbccddeeff0011223344556677"
            val controller = AcpSessionController(
                paths = paths,
                commandBuilder = ProotCommandBuilder(paths),
                secretStore = store,
                binaryManager = binaryManager,
                mcpEndpointsProvider = {
                    listOf(McpHttpServerEndpoint(name = "agydroid-device", type = "http", url = expectedUrl,
                        headers = listOf(McpHttpHeader("Authorization", "Bearer fixture"))))
                },
                onTurnLeaseAcquireHook = { guard.beginPromptTurn() },
                onTurnLeaseReleaseHook = { guard.endPromptTurn(it) },
                primaryAbiProvider = { "arm64-v8a" },
                processGroupStarter = {
                    ProcessGroupLauncher.ManagedProcessGroup(
                        process = fakeProcess,
                        pid = null,
                        dedicatedProcessGroup = false,
                    )
                },
            )

            try {
                // 1. Completed turn: active DURING prompt, immediately revoked AFTER prompt finishes!
                val prompt1 = controller.sendPrompt("查看当前屏幕")
                assertTrue("Expected prompt1 success: ${prompt1.exceptionOrNull()}", prompt1.isSuccess)
                assertTrue("Guard must allow MCP tool invocation while prompt1 is active", wasTurnActiveInsideFirstPrompt)
                assertFalse("Turn lease must be closed immediately upon prompt completion", guard.isPromptTurnActive)
                assertEquals("Remaining step quota must be revoked upon completion", 5, guard.currentTurnStepCount)
                assertTrue(
                    guard.evaluateToolInvocation(
                        toolName = "device_screenshot",
                        foregroundPackages = listOf("com.android.chrome"),
                        requireActiveTurn = true,
                    ) is HostSecurityGuard.GateVerdict.Denied,
                )

                // 2. Cancelled turn: calling `cancelActiveTurn()` immediately revokes turn lease BEFORE agent even finishes!
                val prompt2Deferred = async(Dispatchers.IO) { controller.sendPrompt("长耗时任务") }
                assertTrue(promptEnteredLatch.await(3, TimeUnit.SECONDS))
                assertTrue(guard.isPromptTurnActive)

                controller.cancelActiveTurn()
                assertFalse("cancelActiveTurn() must revoke turn lease immediately", guard.isPromptTurnActive)
                assertTrue(
                    guard.evaluateToolInvocation(
                        toolName = "device_screenshot",
                        foregroundPackages = listOf("com.android.chrome"),
                        requireActiveTurn = true,
                    ) is HostSecurityGuard.GateVerdict.Denied,
                )

                releaseSecondPromptLatch.countDown()
                prompt2Deferred.await()
                delay(50L)

                // 3. Single-source-of-truth MCP endpoint injection verified (no global mcp_config.json written)
                assertEquals(1, capturedNewSessionMcpArrays.size)
                val firstSrv: JsonObject = capturedNewSessionMcpArrays[0][0].jsonObject
                assertEquals("agydroid-device", firstSrv["name"]!!.jsonPrimitive.content)
                assertEquals("http", firstSrv["type"]!!.jsonPrimitive.content)
                assertEquals(expectedUrl, firstSrv["url"]!!.jsonPrimitive.content)
                val header = firstSrv.getValue("headers").jsonArray.single().jsonObject
                assertEquals("Authorization", header.getValue("name").jsonPrimitive.content)
                assertEquals("Bearer fixture", header.getValue("value").jsonPrimitive.content)
                val globalMcpConfig = java.io.File(paths.geminiDir, "config/mcp_config.json")
                assertFalse(globalMcpConfig.exists())
            } finally {
                controller.stopSessionAndProcessGroup()
                alive.set(false)
                releaseSecondPromptLatch.countDown()
                fakeAgentThread.join(500L)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `enforces single-flight ACP prompt ownership across slow connects, overlapping submits, and late turn callbacks`() = runBlocking {
        val tempDir = Files.createTempDirectory("agydroid_phase5_single_owner_test").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(tempDir, "/system/lib64")
            paths.agyBinary.parentFile?.mkdirs()
            paths.agyBinary.writeText("#!/bin/sh\nexit 0\n")
            paths.agyBinary.setExecutable(true)

            val store = InMemoryRuntimeSecretStore(
                preferredAuthMode = AgyAuthManager.AuthMode.GEMINI_API_KEY,
                geminiApiKey = "AIzaPhase5SingleOwnerKey123456",
            )
            val binaryManager = AgyBinaryManager(paths = paths, secretStore = store, smokeTester = scriptSmokeTester(paths))
            val guard = HostSecurityGuard(maxStepsPerTurn = 10)
            guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)

            val connectEnteredLatch = CountDownLatch(1)
            val releaseConnectLatch = CountDownLatch(1)
            val prompt1EnteredLatch = CountDownLatch(1)
            val releasePrompt1Latch = CountDownLatch(1)
            val prompt2EnteredLatch = CountDownLatch(1)
            val releasePrompt2Latch = CountDownLatch(1)
            val aliveConnections = CopyOnWriteArrayList<AtomicBoolean>()
            val processLaunchCounter = java.util.concurrent.atomic.AtomicInteger(0)

            fun spawnMockAcpProcess(invocationIdx: Int): Process {
                val alive = AtomicBoolean(true)
                aliveConnections += alive
                val stdinPipeIn = PipedInputStream(65536)
                val stdinPipeOut = PipedOutputStream(stdinPipeIn)
                val stdoutPipeIn = PipedInputStream(65536)
                val stdoutPipeOut = PipedOutputStream(stdoutPipeIn)

                Thread {
                    val reader = stdinPipeIn.bufferedReader(StandardCharsets.UTF_8)
                    while (alive.get()) {
                        val line = runCatching { reader.readLine() }.getOrNull() ?: break
                        val obj = AcpJson.parseToJsonElement(line).jsonObject
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> {
                                if (invocationIdx == 1) {
                                    connectEnteredLatch.countDown()
                                    releaseConnectLatch.await(3, TimeUnit.SECONDS)
                                }
                                val reply = """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"mcpCapabilities":{"http":true}},"authMethods":[]}}""" + "\n"
                                runCatching {
                                    stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    stdoutPipeOut.flush()
                                }
                            }
                            "session/new", "session/load" -> {
                                val reply = if (method == "session/new") {
                                    """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"sess_owner_$invocationIdx"}}""" + "\n"
                                } else {
                                    """{"jsonrpc":"2.0","id":$id,"result":{}}""" + "\n"
                                }
                                runCatching {
                                    stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    stdoutPipeOut.flush()
                                }
                            }
                            "session/list" -> {
                                val reply = """{"jsonrpc":"2.0","id":$id,"result":{"sessions":[]}}""" + "\n"
                                runCatching {
                                    stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    stdoutPipeOut.flush()
                                }
                            }
                            "session/prompt" -> {
                                if (invocationIdx == 1) {
                                    prompt1EnteredLatch.countDown()
                                    releasePrompt1Latch.await(3, TimeUnit.SECONDS)
                                } else {
                                    prompt2EnteredLatch.countDown()
                                    releasePrompt2Latch.await(3, TimeUnit.SECONDS)
                                }
                                val reply = """{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""" + "\n"
                                runCatching {
                                    stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    stdoutPipeOut.flush()
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }

                return object : Process() {
                    override fun getOutputStream(): OutputStream = stdinPipeOut
                    override fun getInputStream() = stdoutPipeIn
                    override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
                    override fun waitFor(): Int = 0
                    override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0
                    override fun destroy() {
                        alive.set(false)
                        runCatching { stdinPipeOut.close() }
                        runCatching { stdoutPipeOut.close() }
                    }
                }
            }

            val controller = AcpSessionController(
                paths = paths,
                commandBuilder = ProotCommandBuilder(paths),
                secretStore = store,
                binaryManager = binaryManager,
                primaryAbiProvider = { "arm64-v8a" },
                processGroupStarter = {
                    val idx = processLaunchCounter.incrementAndGet()
                    ProcessGroupLauncher.ManagedProcessGroup(
                        process = spawnMockAcpProcess(idx),
                        pid = null,
                        dedicatedProcessGroup = false,
                    )
                },
                onTurnLeaseAcquireHook = { guard.beginPromptTurn() },
                onTurnLeaseReleaseHook = { expectedTurnId -> guard.endPromptTurn(expectedTurnId) },
            )

            try {
                // 1. Submit Prompt 1 while connection is slow (`initialize` paused on `releaseConnectLatch`)
                val submitErrors = CopyOnWriteArrayList<Throwable>()
                assertTrue(controller.submitPrompt("第一个慢连接提问", onError = { submitErrors += it }))

                // Immediately on caller thread (before `initialize` even completes!), UI `turnPhase` MUST NOT be IDLE!
                assertEquals(
                    "UI turnPhase must transition out of IDLE immediately upon prompt claim before slow connection finishes",
                    io.evanescia.agydroid.core.acp.client.SessionRepository.TurnPhase.STREAMING,
                    controller.repository.currentSnapshot().turnPhase,
                )
                assertTrue(connectEnteredLatch.await(3, TimeUnit.SECONDS))

                // Concurrent `submitPrompt` and `sendPrompt` during slow connection MUST fail immediately with PromptTurnBusyException!
                val overlappingSubmitErr = CopyOnWriteArrayList<Throwable>()
                assertFalse(controller.submitPrompt("慢连接期间的并发点击", onError = { overlappingSubmitErr += it }))
                assertEquals(1, overlappingSubmitErr.size)
                assertTrue(overlappingSubmitErr[0] is PromptTurnBusyException)

                val overlappingSendDuringConnect = controller.sendPrompt("慢连接期间的并发 sendPrompt")
                assertTrue(overlappingSendDuringConnect.isFailure)
                assertTrue(overlappingSendDuringConnect.exceptionOrNull() is PromptTurnBusyException)

                // Release slow connection so Prompt 1 enters `session/prompt` and opens Turn 1
                releaseConnectLatch.countDown()
                assertTrue(prompt1EnteredLatch.await(3, TimeUnit.SECONDS))
                assertTrue(guard.isPromptTurnActive)
                val turn1Id = guard.activeTurnId

                // Consume 2 device tool steps in Turn 1
                repeat(2) {
                    assertEquals(
                        HostSecurityGuard.GateVerdict.Allowed,
                        guard.evaluateToolInvocation(
                            toolName = "device_screenshot",
                            foregroundPackages = listOf("com.android.chrome"),
                            requireActiveTurn = true,
                            expectedTurnId = turn1Id,
                        ),
                    )
                }
                assertEquals(2, guard.currentTurnStepCount)

                // Overlapping `sendPrompt` while Prompt 1 is actively streaming MUST be rejected WITHOUT opening a new turn or resetting step count!
                val overlappingDuringStream = controller.sendPrompt("执行期间并发提问")
                assertTrue(overlappingDuringStream.isFailure)
                assertTrue(overlappingDuringStream.exceptionOrNull() is PromptTurnBusyException)
                assertEquals("Turn ID must NOT change on rejected concurrent prompt", turn1Id, guard.activeTurnId)
                assertEquals("Step budget must NOT reset on rejected concurrent prompt", 2, guard.currentTurnStepCount)

                // 2. Late turn-release token isolation:
                //    Force-stop Session 1 (evicting Prompt 1's ownership), immediately start Prompt 2 on Session 2 (opening Turn 2),
                //    and verify that stale `guard.endPromptTurn(turn1Id)` / Prompt 1 unwinding NEVER closes Turn 2!
                controller.stopSessionAndProcessGroup(reason = "停止旧会话切入新轮次")
                releasePrompt1Latch.countDown()

                val prompt2Deferred = async(Dispatchers.IO) {
                    controller.sendPrompt("全新会话第二轮提问")
                }
                assertTrue(prompt2EnteredLatch.await(3, TimeUnit.SECONDS))
                assertTrue("Turn 2 must be active", guard.isPromptTurnActive)
                val turn2Id = guard.activeTurnId
                assertTrue("Turn 2 ID ($turn2Id) must be strictly greater than Turn 1 ID ($turn1Id)", turn2Id > turn1Id)

                assertEquals(
                    HostSecurityGuard.GateVerdict.Allowed,
                    guard.evaluateToolInvocation(
                        toolName = "device_screenshot",
                        foregroundPackages = listOf("com.android.chrome"),
                        requireActiveTurn = true,
                        expectedTurnId = turn2Id,
                    ),
                )
                assertEquals(1, guard.currentTurnStepCount)

                // Simulate late callback attempting to close stale `turn1Id`: MUST return false and leave Turn 2 intact!
                assertFalse("Stale turn token must NOT close newer active turn", guard.endPromptTurn(expectedTurnId = turn1Id))
                assertTrue("Turn 2 must remain active after stale endPromptTurn", guard.isPromptTurnActive)
                assertEquals(turn2Id, guard.activeTurnId)
                assertEquals(1, guard.currentTurnStepCount)
                assertEquals(
                    io.evanescia.agydroid.core.acp.client.SessionRepository.TurnPhase.STREAMING,
                    controller.repository.currentSnapshot().turnPhase,
                )

                // Complete Prompt 2 cleanly -> Turn 2 closes normally!
                releasePrompt2Latch.countDown()
                val prompt2Res = prompt2Deferred.await()
                assertTrue("Expected Prompt 2 to complete cleanly: ${prompt2Res.exceptionOrNull()}", prompt2Res.isSuccess)
                assertFalse("Turn 2 must close when its owner completes", guard.isPromptTurnActive)
                assertEquals(
                    io.evanescia.agydroid.core.acp.client.SessionRepository.TurnPhase.IDLE,
                    controller.repository.currentSnapshot().turnPhase,
                )
            } finally {
                releaseConnectLatch.countDown()
                releasePrompt1Latch.countDown()
                releasePrompt2Latch.countDown()
                controller.stopSessionAndProcessGroup()
                aliveConnections.forEach { it.set(false) }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `prevents evicted prompt late lease-open race from overwriting or closing newer prompt turn`() = runBlocking {
        val tempDir = Files.createTempDirectory("agydroid_phase5_late_open_race_test").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(tempDir, "/system/lib64")
            paths.agyBinary.parentFile?.mkdirs()
            paths.agyBinary.writeText("#!/bin/sh\nexit 0\n")
            paths.agyBinary.setExecutable(true)

            val store = InMemoryRuntimeSecretStore(
                preferredAuthMode = AgyAuthManager.AuthMode.GEMINI_API_KEY,
                geminiApiKey = "AIzaPhase5LateOpenRaceKey123456",
            )
            val binaryManager = AgyBinaryManager(paths = paths, secretStore = store, smokeTester = scriptSmokeTester(paths))
            val guard = HostSecurityGuard(maxStepsPerTurn = 6)
            guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)

            val promptAReadyToOpenLatch = CountDownLatch(1)
            val releasePromptALateOpenLatch = CountDownLatch(1)
            val promptBEnteredLatch = CountDownLatch(1)
            val releasePromptBLatch = CountDownLatch(1)
            val aliveConnections = CopyOnWriteArrayList<AtomicBoolean>()
            val processLaunchCounter = java.util.concurrent.atomic.AtomicInteger(0)

            fun spawnMockAcpProcess(invocationIdx: Int): Process {
                val alive = AtomicBoolean(true)
                aliveConnections += alive
                val stdinPipeIn = PipedInputStream(65536)
                val stdinPipeOut = PipedOutputStream(stdinPipeIn)
                val stdoutPipeIn = PipedInputStream(65536)
                val stdoutPipeOut = PipedOutputStream(stdoutPipeIn)

                Thread {
                    val reader = stdinPipeIn.bufferedReader(StandardCharsets.UTF_8)
                    while (alive.get()) {
                        val line = runCatching { reader.readLine() }.getOrNull() ?: break
                        val obj = AcpJson.parseToJsonElement(line).jsonObject
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> {
                                val reply = """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"mcpCapabilities":{"http":true}},"authMethods":[]}}""" + "\n"
                                runCatching {
                                    stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    stdoutPipeOut.flush()
                                }
                            }
                            "session/new", "session/load" -> {
                                val reply = if (method == "session/new") {
                                    """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"sess_race_$invocationIdx"}}""" + "\n"
                                } else {
                                    """{"jsonrpc":"2.0","id":$id,"result":{}}""" + "\n"
                                }
                                runCatching {
                                    stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    stdoutPipeOut.flush()
                                }
                            }
                            "session/list" -> {
                                val reply = """{"jsonrpc":"2.0","id":$id,"result":{"sessions":[]}}""" + "\n"
                                runCatching {
                                    stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    stdoutPipeOut.flush()
                                }
                            }
                            "session/prompt" -> {
                                if (invocationIdx >= 2) {
                                    promptBEnteredLatch.countDown()
                                    releasePromptBLatch.await(3, TimeUnit.SECONDS)
                                }
                                val reply = """{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""" + "\n"
                                runCatching {
                                    stdoutPipeOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    stdoutPipeOut.flush()
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }

                return object : Process() {
                    override fun getOutputStream(): OutputStream = stdinPipeOut
                    override fun getInputStream() = stdoutPipeIn
                    override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
                    override fun waitFor(): Int = 0
                    override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0
                    override fun destroy() {
                        alive.set(false)
                        runCatching { stdinPipeOut.close() }
                        runCatching { stdoutPipeOut.close() }
                    }
                }
            }

            val controller = AcpSessionController(
                paths = paths,
                commandBuilder = ProotCommandBuilder(paths),
                secretStore = store,
                binaryManager = binaryManager,
                primaryAbiProvider = { "arm64-v8a" },
                processGroupStarter = {
                    val idx = processLaunchCounter.incrementAndGet()
                    ProcessGroupLauncher.ManagedProcessGroup(
                        process = spawnMockAcpProcess(idx),
                        pid = null,
                        dedicatedProcessGroup = false,
                    )
                },
                onTurnLeaseAcquireHook = { guard.beginPromptTurn() },
                onTurnLeaseReleaseHook = { expectedTurnId -> guard.endPromptTurn(expectedTurnId) },
            )

            // Pause ONLY the first prompt (`ownerToken == 1L`) right after `ensureConnectedInternal()` completes
            // and immediately BEFORE `openHostTurnForOwner(ownerToken)` runs!
            controller.onBeforeOpenHostTurnHook = { ownerToken ->
                if (ownerToken == 1L) {
                    promptAReadyToOpenLatch.countDown()
                    releasePromptALateOpenLatch.await(3, TimeUnit.SECONDS)
                }
            }

            val independentPromptAScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
            try {
                val promptAResRef = java.util.concurrent.atomic.AtomicReference<Result<io.evanescia.agydroid.core.acp.protocol.SessionPromptResult>?>(null)
                val promptAJob = independentPromptAScope.launch {
                    promptAResRef.set(controller.sendPrompt("将被中途驱逐并迟到尝试开启租约的旧提问"))
                }
                assertTrue(promptAReadyToOpenLatch.await(3, TimeUnit.SECONDS))
                assertFalse("Prompt A has not opened a host turn yet", guard.isPromptTurnActive)

                // 1. Evict Prompt A via `stopSessionAndProcessGroup`, then start Prompt B (`ownerToken == 2L`),
                //    which connects, opens Turn B, and consumes 2 MCP tool steps!
                controller.stopSessionAndProcessGroup(reason = "用户主动停止旧会话并立刻发起新提问")

                val promptBDeferred = async(Dispatchers.IO) {
                    controller.sendPrompt("已接管所有权并正在执行的新提问")
                }
                assertTrue(promptBEnteredLatch.await(3, TimeUnit.SECONDS))
                assertTrue("Prompt B's turn lease must be active", guard.isPromptTurnActive)
                val turnBId = guard.activeTurnId
                assertTrue(turnBId > 0L)

                repeat(2) {
                    assertEquals(
                        HostSecurityGuard.GateVerdict.Allowed,
                        guard.evaluateToolInvocation(
                            toolName = "device_screenshot",
                            foregroundPackages = listOf("com.android.chrome"),
                            requireActiveTurn = true,
                            expectedTurnId = turnBId,
                        ),
                    )
                }
                assertEquals(2, guard.currentTurnStepCount)

                // 2. Now release evicted Prompt A's late thread so it executes `openHostTurnForOwner(1L)`
                //    AND unwinds through `releasePromptOwnershipAndTurn(1L)` while Prompt B is actively streaming!
                releasePromptALateOpenLatch.countDown()
                promptAJob.join()
                val promptARes = promptAResRef.get()
                org.junit.Assert.assertNotNull("Evicted Prompt A must complete openHostTurnForOwner(1L) and return failure", promptARes)
                assertTrue("Evicted Prompt A must fail cleanly without running session/prompt", promptARes!!.isFailure)

                // CRITICAL P1-3 ASSERTIONS:
                // - Evicted Prompt A MUST NEVER call `onTurnLeaseAcquireHook` (`beginPromptTurn`), so `turnBId` and step count `2` remain untouched!
                // - Evicted Prompt A's `finally` MUST NEVER close `turnBId` or reset UI `turnPhase` to `IDLE`!
                assertTrue("Prompt B's turn lease must remain active after late Prompt A unwinds", guard.isPromptTurnActive)
                assertEquals("Prompt B's turn lease ID must NOT be overwritten by late Prompt A", turnBId, guard.activeTurnId)
                assertEquals("Prompt B's consumed step quota (2/6) must NOT be reset or revoked by late Prompt A", 2, guard.currentTurnStepCount)
                assertEquals(
                    io.evanescia.agydroid.core.acp.client.SessionRepository.TurnPhase.STREAMING,
                    controller.repository.currentSnapshot().turnPhase,
                )

                // Prompt B can continue consuming step 3 under `turnBId` and then finish cleanly!
                assertEquals(
                    HostSecurityGuard.GateVerdict.Allowed,
                    guard.evaluateToolInvocation(
                        toolName = "device_screenshot",
                        foregroundPackages = listOf("com.android.chrome"),
                        requireActiveTurn = true,
                        expectedTurnId = turnBId,
                    ),
                )
                assertEquals(3, guard.currentTurnStepCount)

                releasePromptBLatch.countDown()
                val promptBRes = promptBDeferred.await()
                assertTrue("Expected Prompt B to finish cleanly: ${promptBRes.exceptionOrNull()}", promptBRes.isSuccess)
                assertFalse("Prompt B's turn lease must close upon Prompt B completion", guard.isPromptTurnActive)
                assertEquals(6, guard.currentTurnStepCount)
                assertEquals(
                    io.evanescia.agydroid.core.acp.client.SessionRepository.TurnPhase.IDLE,
                    controller.repository.currentSnapshot().turnPhase,
                )
            } finally {
                controller.onBeforeOpenHostTurnHook = null
                releasePromptALateOpenLatch.countDown()
                releasePromptBLatch.countDown()
                controller.stopSessionAndProcessGroup()
                aliveConnections.forEach { it.set(false) }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
