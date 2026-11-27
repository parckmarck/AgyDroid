package io.evanescia.agydroid.core.acp

import io.evanescia.agydroid.core.acp.client.AcpClient
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.ContentBlock
import io.evanescia.agydroid.core.acp.transport.AcpProcessTransport
import io.evanescia.agydroid.core.acp.transport.JsonRpcConnection
import io.evanescia.agydroid.core.acp.transport.TransportClosedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransportDisconnectOrderingTest {

    @Test
    fun `transport EOF during STREAMING notifies disconnect before prompt waiter wakes and preserves interrupted banner`() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agentStdoutIn = PipedInputStream()
        val agentStdoutOut = PipedOutputStream(agentStdoutIn)
        val agentStdinIn = PipedInputStream()
        val agentStdinOut = PipedOutputStream(agentStdinIn)
        val agentStderrIn = PipedInputStream()
        val agentStderrOut = PipedOutputStream(agentStderrIn)

        val repo = SessionRepository(throttleIntervalMs = 0L)
        repo.onSessionActivated(sessionId = "s-stream", workspacePath = "/ws", clearTimeline = true)

        val transport = AcpProcessTransport()
        val duplex = transport.attachStreams(
            stdout = agentStdoutIn,
            stdin = agentStdinOut,
            stderr = agentStderrIn,
        )
        val rpc = JsonRpcConnection()
        rpc.notificationListener = JsonRpcConnection.NotificationListener { method, params ->
            repo.onRawNotification(method, params)
        }
        rpc.disconnectListener = JsonRpcConnection.DisconnectListener { unexpected, _, _ ->
            if (unexpected) {
                repo.handleUnexpectedProcessExit(
                    circuitTripped = false,
                    diagnosticMessage = "ACP 进程意外退出",
                    canRollbackBinary = true,
                )
            }
        }
        rpc.attach(duplex, ioScope)
        val client = AcpClient(rpc)

        val serverThread = Thread {
            val reader = agentStdinIn.bufferedReader(StandardCharsets.UTF_8)
            val line = reader.readLine()
            val req = AcpJson.parseToJsonElement(line).jsonObject
            assertEquals("session/prompt", req["method"]?.jsonPrimitive?.content)

            val updates = listOf(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-stream","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"正在修改文件..."}}}}""",
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-stream","update":{"sessionUpdate":"tool_call","toolCallId":"tc-1","title":"edit_file","kind":"edit","status":"in_progress"}}}""",
            )
            for (u in updates) {
                agentStdoutOut.write((u + "\n").toByteArray(StandardCharsets.UTF_8))
                agentStdoutOut.flush()
            }
            agentStdoutOut.close()
            agentStderrOut.close()
        }.apply { isDaemon = true; start() }

        repo.beginUserPromptTurn("修改配置")
        var caught: Throwable? = null
        try {
            client.prompt(sessionId = "s-stream", contentBlocks = listOf(ContentBlock.text("修改配置")))
        } catch (err: Throwable) {
            caught = err
            if (repo.currentSnapshot().turnPhase != SessionRepository.TurnPhase.IDLE) {
                repo.completePromptTurn("error")
            }
        }

        assertTrue(caught is TransportClosedException)
        val snap = repo.currentSnapshot()
        assertEquals(SessionRepository.TurnPhase.IDLE, snap.turnPhase)
        val toolCard = snap.timeline.filterIsInstance<SessionRepository.TimelineEntry.ToolCallCard>().single()
        assertEquals("interrupted", toolCard.status)

        val banners = snap.timeline.filterIsInstance<SessionRepository.TimelineEntry.SystemBanner>()
        assertTrue(
            "Expected [已中断 - 工具执行结果待确认] banner in timeline: $banners",
            banners.any { it.text.contains(SessionRepository.INTERRUPTED_CONFIRMATION_MARKER) },
        )

        serverThread.join(2_000L)
        rpc.close()
        ioScope.cancel()
    }

    @Test
    fun `transport EOF during WAITING_APPROVAL records interrupted confirmation notice before cancelling prompt`() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agentStdoutIn = PipedInputStream()
        val agentStdoutOut = PipedOutputStream(agentStdoutIn)
        val agentStdinIn = PipedInputStream()
        val agentStdinOut = PipedOutputStream(agentStdinIn)
        val agentStderrIn = PipedInputStream()
        val agentStderrOut = PipedOutputStream(agentStderrIn)

        val repo = SessionRepository(throttleIntervalMs = 0L)
        repo.onSessionActivated(sessionId = "s-perm", workspacePath = "/ws", clearTimeline = true)

        val approvalEntered = CompletableDeferred<Unit>()
        val transport = AcpProcessTransport()
        val duplex = transport.attachStreams(
            stdout = agentStdoutIn,
            stdin = agentStdinOut,
            stderr = agentStderrIn,
        )
        val rpc = JsonRpcConnection()
        rpc.permissionRequestHandler = JsonRpcConnection.PermissionRequestHandler { reqId, permParams ->
            val watcher = ioScope.launch {
                while (repo.currentSnapshot().turnPhase != SessionRepository.TurnPhase.WAITING_APPROVAL) {
                    delay(5L)
                }
                approvalEntered.complete(Unit)
            }
            try {
                repo.awaitUserPermissionDecision(reqId, permParams)
            } finally {
                watcher.cancel()
            }
        }
        rpc.disconnectListener = JsonRpcConnection.DisconnectListener { unexpected, _, _ ->
            if (unexpected) {
                repo.handleUnexpectedProcessExit(
                    circuitTripped = false,
                    diagnosticMessage = "审批期间进程意外退出",
                    canRollbackBinary = false,
                )
            }
        }
        rpc.attach(duplex, ioScope)
        val client = AcpClient(rpc)

        val triggerEofLatch = CountDownLatch(1)
        val serverThread = Thread {
            val reader = agentStdinIn.bufferedReader(StandardCharsets.UTF_8)
            reader.readLine()
            val permReq = """{"jsonrpc":"2.0","id":77,"method":"session/request_permission","params":{"sessionId":"s-perm","toolCall":{"toolCallId":"tc-rm","title":"rm -rf build","kind":"execute"},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"}]}}"""
            agentStdoutOut.write((permReq + "\n").toByteArray(StandardCharsets.UTF_8))
            agentStdoutOut.flush()
            triggerEofLatch.await(5, TimeUnit.SECONDS)
            agentStdoutOut.close()
            agentStderrOut.close()
        }.apply { isDaemon = true; start() }

        repo.beginUserPromptTurn("清理构建产物")
        val promptJob = ioScope.launch {
            try {
                client.prompt("s-perm", listOf(ContentBlock.text("清理构建产物")))
            } catch (_: Throwable) {
                if (repo.currentSnapshot().turnPhase != SessionRepository.TurnPhase.IDLE) {
                    repo.completePromptTurn("error")
                }
            }
        }

        withTimeout(5_000L) {
            approvalEntered.await()
        }
        assertEquals(SessionRepository.TurnPhase.WAITING_APPROVAL, repo.currentSnapshot().turnPhase)

        triggerEofLatch.countDown()
        withTimeout(5_000L) {
            promptJob.join()
        }

        val snap = repo.currentSnapshot()
        assertEquals(SessionRepository.TurnPhase.IDLE, snap.turnPhase)
        assertNull(snap.pendingPermission)
        val banners = snap.timeline.filterIsInstance<SessionRepository.TimelineEntry.SystemBanner>()
        assertTrue(
            "Expected [已中断 - 工具执行结果待确认] banner after WAITING_APPROVAL EOF: $banners",
            banners.any { it.text.contains(SessionRepository.INTERRUPTED_CONFIRMATION_MARKER) },
        )

        serverThread.join(2_000L)
        rpc.close()
        ioScope.cancel()
    }
}
