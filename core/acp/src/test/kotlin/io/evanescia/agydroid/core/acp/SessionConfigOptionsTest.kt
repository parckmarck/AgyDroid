package io.evanescia.agydroid.core.acp

import io.evanescia.agydroid.core.acp.client.AcpClient
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import io.evanescia.agydroid.core.acp.protocol.ParsedSessionUpdate
import io.evanescia.agydroid.core.acp.protocol.SessionConfigParser
import io.evanescia.agydroid.core.acp.protocol.SessionUpdateParser
import io.evanescia.agydroid.core.acp.transport.AcpProcessTransport
import io.evanescia.agydroid.core.acp.transport.JsonRpcConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SessionConfigOptionsTest {

    @Test
    fun `parses flat and grouped ACP configOptions plus config_option_update notifications`() {
        val rawSessionResult = AcpJson.parseToJsonElement(
            """
            {
              "sessionId": "sess-001",
              "configOptions": [
                {
                  "id": "model",
                  "name": "Model",
                  "category": "model",
                  "type": "select",
                  "currentValue": "Gemini 4 Neon",
                  "options": [
                    {
                      "group": "google",
                      "name": "Google",
                      "options": [
                        { "value": "Gemini 4 Neon", "name": "Gemini 4 Neon", "description": "Frontier coding" },
                        { "value": "Gemini 3.8 Flash", "name": "Gemini 3.8 Flash" }
                      ]
                    },
                    {
                      "group": "anthropic",
                      "name": "Anthropic",
                      "options": [
                        { "value": "Claude Sonnet 5.5", "name": "Claude Sonnet 5.5" }
                      ]
                    }
                  ]
                },
                {
                  "id": "thought_level",
                  "name": "Thinking Effort",
                  "category": "thought_level",
                  "type": "select",
                  "currentValue": "medium",
                  "options": [
                    { "value": "low", "name": "Low" },
                    { "value": "medium", "name": "Medium" },
                    { "value": "high", "name": "High" },
                    { "value": "xhigh", "name": "Extra" },
                    { "value": "max", "name": "Max" }
                  ]
                }
              ]
            }
            """.trimIndent(),
        )

        val options = SessionConfigParser.parseFromSessionResult(rawSessionResult)
        assertEquals(2, options.size)
        val modelOpt = options[0]
        assertEquals("Gemini 4 Neon", modelOpt.currentValue)
        assertEquals(3, modelOpt.options.size)
        assertEquals("Google", modelOpt.options[0].groupName)
        assertEquals("Claude Sonnet 5.5", modelOpt.options[2].value)

        val repo = SessionRepository(throttleIntervalMs = 0L)
        repo.onSessionActivated(
            sessionId = "sess-001",
            workspacePath = "/workspace",
            clearTimeline = true,
            configOptions = options,
        )
        assertEquals("Gemini 4 Neon", repo.currentSnapshot().modelConfigOption?.currentValue)
        assertEquals("medium", repo.currentSnapshot().thoughtLevelConfigOption?.currentValue)

        val updateNotification = AcpJson.parseToJsonElement(
            """
            {
              "sessionId": "sess-001",
              "update": {
                "sessionUpdate": "config_option_update",
                "configOptions": [
                  {
                    "id": "thought_level",
                    "name": "Thinking Effort",
                    "category": "thought_level",
                    "type": "select",
                    "currentValue": "xhigh",
                    "options": [
                      { "value": "xhigh", "name": "Extra" }
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val parsed = SessionUpdateParser.parse(updateNotification)
        assertTrue(parsed is ParsedSessionUpdate.ConfigOptionsUpdated)
        repo.applySessionUpdate(parsed!!)
        assertEquals("xhigh", repo.currentSnapshot().thoughtLevelConfigOption?.currentValue)
    }

    @Test
    fun `sends session set_config_option RPC and parses updated options`() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agentToClientIn = PipedInputStream()
        val agentToClientOut = PipedOutputStream(agentToClientIn)
        val clientToAgentIn = PipedInputStream()
        val clientToAgentOut = PipedOutputStream(clientToAgentIn)
        val dummyErrIn = PipedInputStream()
        val dummyErrOut = PipedOutputStream(dummyErrIn)
        val doneLatch = CountDownLatch(1)

        val serverThread = Thread {
            val reader = clientToAgentIn.bufferedReader(StandardCharsets.UTF_8)
            val line = reader.readLine()
            val req = AcpJson.parseToJsonElement(line).jsonObject
            assertEquals(AcpMethods.SESSION_SET_CONFIG_OPTION, req["method"]?.jsonPrimitive?.content)
            val params = req["params"]!!.jsonObject
            assertEquals("sess-abc", params["sessionId"]?.jsonPrimitive?.content)
            assertEquals("model", params["configId"]?.jsonPrimitive?.content)
            assertEquals("Claude Opus 5.5", params["value"]?.jsonPrimitive?.content)
            val id = req["id"]!!.jsonPrimitive.content
            val resp = """{"jsonrpc":"2.0","id":$id,"result":{"configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"Claude Opus 5.5","options":[{"value":"Claude Opus 5.5","name":"Claude Opus 5.5"}]}]}}""" + "\n"
            agentToClientOut.write(resp.toByteArray(StandardCharsets.UTF_8))
            agentToClientOut.flush()
            doneLatch.await(5, TimeUnit.SECONDS)
        }.apply { isDaemon = true; start() }

        val transport = AcpProcessTransport()
        val duplex = transport.attachStreams(
            stdout = agentToClientIn,
            stdin = clientToAgentOut,
            stderr = dummyErrIn,
        )
        val rpc = JsonRpcConnection()
        rpc.attach(duplex, ioScope)
        val client = AcpClient(rpc)

        val updated = client.setConfigOption(
            sessionId = "sess-abc",
            configId = "model",
            value = "Claude Opus 5.5",
        )
        assertEquals(1, updated.size)
        assertEquals("Claude Opus 5.5", updated.first().currentValue)

        val legacyParsed = SessionConfigParser.parseFromSessionResult(
            AcpJson.parseToJsonElement(
                """{"sessionId":"s2","models":{"currentModelId":"gemini-2.5-pro","availableModels":[{"modelId":"gemini-2.5-pro","name":"Gemini 2.5 Pro"}]}}""",
            ),
        )
        assertNotNull(legacyParsed.firstOrNull())
        assertEquals(SessionConfigParser.LEGACY_MODEL_CONFIG_ID, legacyParsed.first().id)

        doneLatch.countDown()
        serverThread.join(2_000L)
        dummyErrOut.close()
        rpc.close()
        ioScope.cancel()
    }
}
