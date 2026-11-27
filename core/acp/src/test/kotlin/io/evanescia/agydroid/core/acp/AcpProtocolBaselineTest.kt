package io.evanescia.agydroid.core.acp

import io.evanescia.agydroid.core.acp.client.AcpClient
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.InitializeResult
import io.evanescia.agydroid.core.acp.transport.AcpProcessTransport
import io.evanescia.agydroid.core.acp.transport.FrameTooLargeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

class AcpProtocolBaselineTest {
    @Test
    fun `decodes agy 1_5_17 initialize payload with unknown future fields`() {
        val rawResult = """
            {
              "protocolVersion": 1,
              "agentCapabilities": {
                "promptCapabilities": { "image": true, "futureAudio": true },
                "sessionCapabilities": { "load": {} },
                "unknownCapabilityBlock": { "enabled": true }
              },
              "authMethods": [
                { "id": "google-oauth", "name": "Google OAuth", "extraMeta": 42 }
              ]
            }
        """.trimIndent()

        val decoded = AcpJson.decodeFromString(InitializeResult.serializer(), rawResult)
        assertTrue(AcpClient().isCompatibleProtocol(decoded))
        assertTrue(decoded.agentCapabilities.promptCapabilities.image)
        assertEquals(1, decoded.authMethods.size)
    }

    @Test
    fun `bounded line reader rejects oversized frames without OOM`() {
        val transport = AcpProcessTransport(maxFrameBytes = 64)
        val okInput = ByteArrayInputStream("{\"jsonrpc\":\"2.0\"}\r\n".toByteArray())
        assertEquals("{\"jsonrpc\":\"2.0\"}", transport.readBoundedLine(okInput))

        val oversized = ByteArrayInputStream(("x".repeat(128) + "\n").toByteArray())
        try {
            transport.readBoundedLine(oversized)
            fail("Expected FrameTooLargeException")
        } catch (_: FrameTooLargeException) {
            // Expected
        }
    }

    @Test
    fun `crash during streaming marks turn pending confirmation instead of replaying`() {
        val repo = SessionRepository()
        val idleDecision = repo.onProcessUnexpectedExit(SessionRepository.TurnPhase.IDLE)
        assertTrue(idleDecision.autoResumeSilently)
        assertFalse(idleDecision.appendInterruptedPendingConfirmationNotice)

        val streamDecision = repo.onProcessUnexpectedExit(SessionRepository.TurnPhase.STREAMING)
        assertFalse(streamDecision.autoResumeSilently)
        assertTrue(streamDecision.appendInterruptedPendingConfirmationNotice)
        assertEquals(SessionRepository.INTERRUPTED_CONFIRMATION_MARKER, streamDecision.statusBanner)
    }
}
