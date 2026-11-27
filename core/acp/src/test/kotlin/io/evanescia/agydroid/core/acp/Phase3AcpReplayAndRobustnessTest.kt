package io.evanescia.agydroid.core.acp

import io.evanescia.agydroid.core.acp.client.AcpClient
import io.evanescia.agydroid.core.acp.client.CrashCircuitBreaker
import io.evanescia.agydroid.core.acp.client.IncompatibleAcpProtocolException
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import io.evanescia.agydroid.core.acp.protocol.ContentBlock
import io.evanescia.agydroid.core.acp.protocol.McpHttpHeader
import io.evanescia.agydroid.core.acp.protocol.McpHttpServerEndpoint
import io.evanescia.agydroid.core.acp.transport.AcpProcessTransport
import io.evanescia.agydroid.core.acp.transport.JsonRpcConnection
import io.evanescia.agydroid.core.acp.transport.JsonRpcTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class Phase3AcpReplayAndRobustnessTest {

    @Test
    fun `replays recorded agy 1_5_18 initialize, multimodal prompt, 40ms throttled chunks, tool permission, and history load`() = runBlocking {
        val agentToClientIn = PipedInputStream(65536)
        val agentStdoutWriter = PipedOutputStream(agentToClientIn)

        val clientToAgentIn = PipedInputStream(65536)
        val clientStdinWriter = PipedOutputStream(clientToAgentIn)

        val stderrIn = PipedInputStream(8192)
        val agentStderrWriter = PipedOutputStream(stderrIn)

        val transport = AcpProcessTransport()
        val duplex = transport.attachStreams(
            stdout = agentToClientIn,
            stdin = clientStdinWriter,
            stderr = stderrIn,
        )

        val rpc = JsonRpcConnection(
            defaultRequestTimeoutMs = 5_000L,
            promptIdleTimeoutMs = 5_000L,
            permissionApprovalTimeoutMs = 5_000L,
        )
        val repository = SessionRepository(throttleIntervalMs = 40L)
        val turnActiveFlag = AtomicBoolean(false)
        repository.onActiveTurnStateChanged = { turnActiveFlag.set(it) }

        rpc.notificationListener = JsonRpcConnection.NotificationListener { method, params ->
            repository.onRawNotification(method, params)
        }
        rpc.permissionRequestHandler = JsonRpcConnection.PermissionRequestHandler { reqId, permParams ->
            repository.awaitUserPermissionDecision(reqId, permParams, timeoutMs = 5_000L)
        }

        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        rpc.attach(duplex, testScope)
        val client = AcpClient(rpc)

        // Simulated `agy 1.5.18 acp --stdio` server thread replaying real recorded packets
        val serverThread = Thread {
            val reader = clientToAgentIn.bufferedReader(StandardCharsets.UTF_8)
            // Emit real non-JSON Android timezone initialization log onto stderr to verify isolation
            agentStderrWriter.write(
                "ERROR: logging before google.Init: I1126 18:03:40.165630 1 server_zerog.go:46] Initialized Android local timezone to Asia/Shanghai\n"
                    .toByteArray(StandardCharsets.UTF_8),
            )
            agentStderrWriter.flush()

            fun sendToClient(jsonLine: String) {
                agentStdoutWriter.write((jsonLine + "\n").toByteArray(StandardCharsets.UTF_8))
                agentStdoutWriter.flush()
            }

            while (true) {
                val raw = reader.readLine() ?: break
                val obj = AcpJson.parseToJsonElement(raw).jsonObject
                val id = obj["id"]?.jsonPrimitive?.longOrNull
                val method = obj["method"]?.jsonPrimitive?.contentOrNull

                when (method) {
                    AcpMethods.INITIALIZE -> {
                        // Exact recorded initialize response from OnePlus 12 agy 1.5.18
                        sendToClient(
                            """{"jsonrpc":"2.0","result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"load_session":true,"promptCapabilities":{"image":true,"audio":false,"embeddedContext":true},"sessionCapabilities":{"resume":{},"close":{},"load":{},"list":{},"additionalDirectories":{}},"auth":{"logout":{}}},"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.18"},"authMethods":[{"id":"oauth-personal","name":"Log in with Google"},{"id":"gemini-api-key","name":"Gemini API key"}]},"id":$id}""",
                        )
                    }

                    AcpMethods.SESSION_NEW -> {
                        val params = obj["params"]!!.jsonObject
                        val mcpArr = params["mcpServers"]!!.jsonArray
                        if (mcpArr.isNotEmpty()) {
                            // Verify required `headers` field exists on HTTP MCP server entries
                            assertNotNull(mcpArr[0].jsonObject["headers"])
                        }
                        sendToClient("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"sess_real_01"}}""")
                    }

                    AcpMethods.SESSION_PROMPT -> {
                        val promptBlocks = obj["params"]!!.jsonObject["prompt"]!!.jsonArray
                        assertEquals(2, promptBlocks.size)
                        assertEquals("image", promptBlocks[0].jsonObject["type"]?.jsonPrimitive?.contentOrNull)
                        assertEquals("text", promptBlocks[1].jsonObject["type"]?.jsonPrimitive?.contentOrNull)

                        // 1. Plan update + unknown future update variant (must NOT crash!)
                        sendToClient(
                            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_real_01","update":{"sessionUpdate":"plan","entries":[{"content":"检查代码结构","priority":"high","status":"in_progress"}]}}}""",
                        )
                        sendToClient(
                            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_real_01","update":{"sessionUpdate":"future_experimental_telemetry","tokensPerSec":98.4}}}""",
                        )

                        // 2. Thought + 15 rapid streaming message chunks (testing 40ms conflation without data loss)
                        sendToClient(
                            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_real_01","update":{"sessionUpdate":"agent_thought_chunk","messageId":"m1","content":{"type":"text","text":"先检查目录..."}}}}""",
                        )
                        for (idx in 1..15) {
                            sendToClient(
                                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_real_01","update":{"sessionUpdate":"agent_message_chunk","messageId":"m1","content":{"type":"text","text":"块$idx-"}}}}""",
                            )
                        }

                        // 3. Tool call + bidirectional `session/request_permission`
                        sendToClient(
                            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_real_01","update":{"sessionUpdate":"tool_call","toolCallId":"tc_1","title":"执行单元测试","name":"run_command","kind":"execute","status":"pending","locations":[{"path":"/workspace/build.gradle.kts","line":10}]}}}""",
                        )
                        sendToClient(
                            """{"jsonrpc":"2.0","id":9001,"method":"session/request_permission","params":{"sessionId":"sess_real_01","toolCall":{"toolCallId":"tc_1","title":"执行单元测试","name":"run_command","kind":"execute","rawInput":{"command":"./gradlew test"}},"options":[{"optionId":"allow-once","name":"允许一次","kind":"allow_once"},{"optionId":"reject-once","name":"拒绝","kind":"reject_once"}]}}""",
                        )

                        // Read client's permission decision response
                        val permReplyRaw = reader.readLine() ?: break
                        val permReply = AcpJson.parseToJsonElement(permReplyRaw).jsonObject
                        val outcomeObj = permReply["result"]!!.jsonObject["outcome"]!!.jsonObject
                        assertEquals("selected", outcomeObj["outcome"]?.jsonPrimitive?.contentOrNull)
                        assertEquals("allow-once", outcomeObj["optionId"]?.jsonPrimitive?.contentOrNull)

                        // 4. Tool completed + final chunk + end_turn
                        sendToClient(
                            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_real_01","update":{"sessionUpdate":"tool_call_update","toolCallId":"tc_1","status":"completed","content":[{"type":"content","content":{"type":"text","text":"BUILD SUCCESSFUL"}}]}}}""",
                        )
                        sendToClient(
                            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_real_01","update":{"sessionUpdate":"agent_message_chunk","messageId":"m2","content":{"type":"text","text":"测试已通过！"}}}}""",
                        )
                        sendToClient("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                    }

                    AcpMethods.SESSION_LOAD -> {
                        sendToClient(
                            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_hist_99","update":{"sessionUpdate":"user_message_chunk","messageId":"hu1","content":{"type":"text","text":"历史问题"}}}}""",
                        )
                        sendToClient(
                            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess_hist_99","update":{"sessionUpdate":"agent_message_chunk","messageId":"ha1","content":{"type":"text","text":"历史回答"}}}}""",
                        )
                        sendToClient("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val initRes = client.initialize()
            repository.onInitialized(initRes, "/workspace", canRollbackBinary = true)
            assertTrue(repository.uiState.value.supportsImageInput)
            assertTrue(repository.uiState.value.supportsHistoryLoad)

            val newSess = client.newSession(
                cwd = "/workspace",
                mcpServers = listOf(
                    McpHttpServerEndpoint(
                        name = "agydroid-device",
                        url = "http://127.0.0.1:19000/mcp/tok",
                        headers = listOf(McpHttpHeader("X-Test", "1")),
                    ),
                ),
            )
            repository.onSessionActivated(newSess.sessionId, "/workspace", clearTimeline = true)

            val imgPreview = SessionRepository.ImageAttachmentPreview(
                fileName = "screen.jpg",
                mimeType = "image/jpeg",
                width = 1080,
                height = 1536,
                compressedBytes = 85_000,
                base64Data = "dGVzdF9pbWFnZQ==",
            )
            repository.beginUserPromptTurn("请检查附图并运行测试", listOf(imgPreview))
            assertTrue(turnActiveFlag.get())

            val promptDeferred = async {
                client.prompt(
                    sessionId = newSess.sessionId,
                    contentBlocks = listOf(
                        ContentBlock.image(imgPreview.base64Data, imgPreview.mimeType),
                        ContentBlock.text("请检查附图并运行测试"),
                    ),
                )
            }

            // Wait for permission prompt to surface on UI state, then approve `allow-once`
            var waited = 0
            while (waited < 60 && repository.uiState.value.pendingPermission == null) {
                delay(25L)
                waited++
            }
            val pendingPerm = repository.uiState.value.pendingPermission
            assertNotNull("Expected pending permission prompt", pendingPerm)
            assertEquals("execute", pendingPerm!!.kind)
            assertTrue(repository.submitPermissionOption(pendingPerm.requestKey, "allow-once"))

            val promptRes = promptDeferred.await()
            repository.completePromptTurn(promptRes.stopReason)
            assertFalse(turnActiveFlag.get())
            assertEquals("end_turn", promptRes.stopReason)

            // Wait > 40ms so any trailing throttled UI state flushes
            delay(80L)
            val finalState = repository.uiState.value
            assertEquals(1, finalState.unknownUpdatesCount)

            val agentMessages = finalState.timeline.filterIsInstance<SessionRepository.TimelineEntry.AgentMessage>()
            assertEquals(2, agentMessages.size)
            val expectedFirstBubble = (1..15).joinToString("") { "块$it-" }
            assertEquals("Zero characters may be dropped by 40ms throttling", expectedFirstBubble, agentMessages[0].text)
            assertEquals("先检查目录...", agentMessages[0].thoughtText)
            assertEquals("测试已通过！", agentMessages[1].text)
            assertFalse(agentMessages[1].isStreaming)

            val toolCard = finalState.timeline.filterIsInstance<SessionRepository.TimelineEntry.ToolCallCard>().single()
            assertEquals("completed", toolCard.status)

            // Also verify `session/load` history replay
            repository.onSessionActivated("sess_hist_99", "/workspace", clearTimeline = true)
            client.loadSession("sess_hist_99", "/workspace")
            delay(60L)
            val loadedTimeline = repository.uiState.value.timeline
            assertEquals(2, loadedTimeline.size)

            // Verify stderr stayed isolated from stdout and was captured in ring buffer
            assertTrue(duplex.recentStderrSummary().contains("Asia/Shanghai"))
        } finally {
            rpc.close()
            runCatching { agentStdoutWriter.close() }
            runCatching { agentStderrWriter.close() }
            serverThread.join(1000L)
        }
    }

    @Test
    fun `permission approval timeout and turn cancellation automatically return cancelled outcome`() = runBlocking {
        val agentToClientIn = PipedInputStream(16384)
        val agentStdoutWriter = PipedOutputStream(agentToClientIn)
        val clientToAgentIn = PipedInputStream(16384)
        val clientStdinWriter = PipedOutputStream(clientToAgentIn)

        val duplex = AcpProcessTransport().attachStreams(agentToClientIn, clientStdinWriter)
        val rpc = JsonRpcConnection(
            defaultRequestTimeoutMs = 300L,
            permissionApprovalTimeoutMs = 120L, // Fast timeout for unit test
        )
        val repository = SessionRepository(throttleIntervalMs = 0L)
        rpc.permissionRequestHandler = JsonRpcConnection.PermissionRequestHandler { reqId, params ->
            repository.awaitUserPermissionDecision(reqId, params, timeoutMs = 120L)
        }
        rpc.attach(duplex, CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val client = AcpClient(rpc)

        try {
            val agentReader = clientToAgentIn.bufferedReader(StandardCharsets.UTF_8)

            // 1. Agent sends `session/request_permission` with string ID `"perm_timeout_1"` and user never clicks
            agentStdoutWriter.write(
                """{"jsonrpc":"2.0","id":"perm_timeout_1","method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"toolCallId":"t1","title":"rm -rf build"},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"}]}}"""
                    .plus("\n").toByteArray(),
            )
            agentStdoutWriter.flush()

            val timeoutReplyLine = agentReader.readLine()
            val timeoutReply = AcpJson.parseToJsonElement(timeoutReplyLine).jsonObject
            assertEquals("perm_timeout_1", timeoutReply["id"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "cancelled",
                timeoutReply["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]?.jsonPrimitive?.contentOrNull,
            )

            // 2. Request timeout on unresponsive RPC method
            try {
                rpc.sendRequest("session/new", JsonObject(emptyMap()), timeoutMs = 100L)
                fail("Expected JsonRpcTimeoutException")
            } catch (_: JsonRpcTimeoutException) {
                // Expected
            }

            // 3. Incompatible protocolVersion != 1 must throw IncompatibleAcpProtocolException
            Thread {
                runCatching {
                    val reqLine = agentReader.readLine() // consume timed-out session/new
                    assertNotNull(reqLine)
                    val initLine = agentReader.readLine()
                    val initId = AcpJson.parseToJsonElement(initLine).jsonObject["id"]?.jsonPrimitive?.longOrNull
                    agentStdoutWriter.write(
                        """{"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":2}}""".plus("\n").toByteArray(),
                    )
                    agentStdoutWriter.flush()
                }
            }.apply { isDaemon = true; start() }

            try {
                client.initialize()
                fail("Expected IncompatibleAcpProtocolException for protocolVersion=2")
            } catch (e: IncompatibleAcpProtocolException) {
                assertEquals(2, e.agentProtocolVersion)
            }
        } finally {
            rpc.close()
            runCatching { agentStdoutWriter.close() }
        }
    }

    @Test
    fun `unexpected crash mid-turn marks interrupted pending confirmation without replaying and trips 60s 3-crash circuit breaker`() {
        val fakeNow = AtomicLong(1_000_000L)
        val breaker = CrashCircuitBreaker(
            windowMs = 60_000L,
            tripThreshold = 3,
            clockMs = { fakeNow.get() },
        )
        val repo = SessionRepository(throttleIntervalMs = 0L, clockMs = { fakeNow.get() })
        repo.onSessionActivated("sess_1", "/workspace", clearTimeline = true)
        repo.beginUserPromptTurn("帮我部署脚本")
        repo.onRawNotification(
            AcpMethods.SESSION_UPDATE,
            AcpJson.parseToJsonElement(
                """{"sessionId":"sess_1","update":{"sessionUpdate":"tool_call","toolCallId":"tc_deploy","title":"执行 deploy.sh","kind":"execute","status":"in_progress"}}""",
            ),
        )

        // Crash #1 at t=0s during STREAMING
        val tripped1 = breaker.recordUnexpectedExit()
        assertFalse(tripped1)
        val decision = repo.handleUnexpectedProcessExit(
            circuitTripped = tripped1,
            diagnosticMessage = "进程异常退出 #1",
        )
        assertFalse("NEVER silently auto-replay an interrupted streaming turn", decision.autoResumeSilently)
        assertTrue(decision.appendInterruptedPendingConfirmationNotice)

        val snap = repo.currentSnapshot()
        assertEquals(SessionRepository.TurnPhase.IDLE, snap.turnPhase)
        val toolCard = snap.timeline.filterIsInstance<SessionRepository.TimelineEntry.ToolCallCard>().single()
        assertEquals("interrupted", toolCard.status)
        val banner = snap.timeline.filterIsInstance<SessionRepository.TimelineEntry.SystemBanner>().single()
        assertTrue(banner.text.contains(SessionRepository.INTERRUPTED_CONFIRMATION_MARKER))

        // Crash #2 at t=+25s -> still < 3 crashes
        fakeNow.addAndGet(25_000L)
        assertFalse(breaker.recordUnexpectedExit())

        // Crash #3 at t=+50s (3 crashes within 60s window!) -> trips circuit breaker!
        fakeNow.addAndGet(25_000L)
        assertTrue("3rd crash inside 60s window MUST open circuit breaker", breaker.recordUnexpectedExit())
        assertTrue(breaker.isOpen)

        // Manual reset clears circuit breaker; spaced-apart crashes (>60s apart) do not trip
        breaker.reset()
        assertFalse(breaker.isOpen)
        assertFalse(breaker.recordUnexpectedExit())
        fakeNow.addAndGet(40_000L)
        assertFalse(breaker.recordUnexpectedExit())
        fakeNow.addAndGet(30_000L) // t=+70s from first crash -> first crash pruned!
        assertFalse("Crashes outside 60s sliding window must be pruned", breaker.recordUnexpectedExit())
    }
}
