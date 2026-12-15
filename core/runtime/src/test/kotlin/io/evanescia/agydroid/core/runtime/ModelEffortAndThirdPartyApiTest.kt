package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class ModelEffortAndThirdPartyApiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `bridge rejects invalid or overflowing chunk lengths before allocation`() {
        val chunked = mapOf("transfer-encoding" to "chunked")
        fun decode(body: String) = ThirdPartyOpenAiBridgeServer.readHttpBody(body.byteInputStream().buffered(), chunked)
        assertEquals("a", decode("1\r\na\r\n0\r\n\r\n").decodeToString())
        for (body in listOf("-1\r\n", "1\r\na\r\n7fffffff\r\n", "1\r\naX\r\n0\r\n")) {
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { decode(body) }
        }
    }

    private fun locateRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            if (File(dir, "app/src/main/assets/shims/agy").isFile) {
                return dir
            }
            dir = dir.parentFile ?: return@repeat
        }
        error("Unable to locate repository root containing app/src/main/assets/shims/agy")
    }

    @Test
    fun `local OpenAI bridge translates Gemini stream thoughts tools and retries on unsupported reasoning_effort`() = runTest {
        val mockUpstream = MockWebServer()
        mockUpstream.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        val bridge = ThirdPartyOpenAiBridgeServer()

        try {
            val baseUrl = "http://127.0.0.1:${mockUpstream.port}/v1"
            var activeCfg = ThirdPartyApiConfig(
                presetId = "DEEPSEEK",
                protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
                baseUrl = baseUrl,
                modelId = "deepseek-ai/DeepSeek-R1",
                displayLabel = "SiliconFlow R1",
                supportsImages = true,
                supportsThinking = true,
            )
            var activeEffort = ReasoningEffortLevel.XHIGH

            val ep = bridge.ensureStarted(
                configProvider = { activeCfg },
                apiKeyProvider = { "sk-secret-third-party-key-9999" },
                effortProvider = { activeEffort },
                httpProxyProvider = { null },
            )

            val directClient = OkHttpProxyFactory.buildLoopbackDirectClient(timeoutSeconds = 10L)

            // 1. Unauthenticated request must be rejected with 401
            val unauthReq = Request.Builder()
                .url("${ep.baseUrl}/v1beta/models/gemini-2.5-pro:generateContent")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .header("x-goog-api-key", "wrong-token")
                .build()
            directClient.newCall(unauthReq).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            // 2. Upstream rejects `reasoning_effort` on first attempt -> bridge retries automatically without it and streams SSE
            mockUpstream.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"Unknown parameter: 'reasoning_effort'"}}"""),
            )
            val sseStreamBody = buildString {
                appendLine("""data: {"choices":[{"index":0,"delta":{"reasoning_content":"先分析目录结构"}}]}""")
                appendLine()
                appendLine("""data: {"choices":[{"index":0,"delta":{"content":"准备调用读取工具"}}]}""")
                appendLine()
                appendLine("""data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_42","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"README"}}]}}]}""")
                appendLine()
                appendLine("""data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":".md\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":20,"completion_tokens":15,"total_tokens":35}}""")
                appendLine()
                appendLine("data: [DONE]")
                appendLine()
            }
            mockUpstream.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(sseStreamBody),
            )

            val geminiReqJson = """
                {
                  "systemInstruction": {
                    "parts": [{ "text": "You are a helpful coding agent." }]
                  },
                  "contents": [
                    {
                      "role": "user",
                      "parts": [{ "text": "Read README.md" }]
                    }
                  ],
                  "tools": [
                    {
                      "functionDeclarations": [
                        {
                          "name": "read_file",
                          "description": "Reads a file",
                          "parameters": {
                            "type": "OBJECT",
                            "propertyOrdering": ["path"],
                            "properties": {
                              "path": { "type": "STRING", "nullable": false }
                            },
                            "required": ["path"]
                          }
                        }
                      ]
                    }
                  ]
                }
            """.trimIndent()

            val streamReq = Request.Builder()
                .url("${ep.baseUrl}/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse")
                .post(geminiReqJson.toRequestBody("application/json".toMediaType()))
                .header("x-goog-api-key", ep.bridgeToken)
                .build()

            val sseLines = directClient.newCall(streamReq).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body!!.string().lines().filter { it.startsWith("data: ") }
            }

            // Verify both upstream requests arrived with Bearer auth & sanitized lowercase JSON schema
            val firstRecorded = mockUpstream.takeRequest()
            assertEquals("Bearer sk-secret-third-party-key-9999", firstRecorded.getHeader("Authorization"))
            val firstJson = json.parseToJsonElement(firstRecorded.body.readUtf8()).jsonObject
            assertEquals("deepseek-ai/DeepSeek-R1", firstJson["model"]?.jsonPrimitive?.content)
            assertEquals("high", firstJson["reasoning_effort"]?.jsonPrimitive?.content)
            val toolParams = firstJson["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject
            assertEquals("object", toolParams["type"]?.jsonPrimitive?.content)
            assertFalse("propertyOrdering" in toolParams)

            val secondRecorded = mockUpstream.takeRequest()
            val secondJson = json.parseToJsonElement(secondRecorded.body.readUtf8()).jsonObject
            assertNull(secondJson["reasoning_effort"])

            // Verify translated Gemini SSE chunks contain thought, text, and reconstructed functionCall
            assertEquals(3, sseLines.size)
            val chunk0Parts = json.parseToJsonElement(sseLines[0].removePrefix("data: ")).jsonObject["candidates"]!!
                .jsonArray[0].jsonObject["content"]!!.jsonObject["parts"]!!.jsonArray
            assertEquals(true, chunk0Parts[0].jsonObject["thought"]?.jsonPrimitive?.content?.toBoolean())
            assertEquals("先分析目录结构", chunk0Parts[0].jsonObject["text"]?.jsonPrimitive?.content)

            val chunk1Parts = json.parseToJsonElement(sseLines[1].removePrefix("data: ")).jsonObject["candidates"]!!
                .jsonArray[0].jsonObject["content"]!!.jsonObject["parts"]!!.jsonArray
            assertEquals("准备调用读取工具", chunk1Parts[0].jsonObject["text"]?.jsonPrimitive?.content)

            val chunk2Obj = json.parseToJsonElement(sseLines[2].removePrefix("data: ")).jsonObject
            val fnCall = chunk2Obj["candidates"]!!.jsonArray[0].jsonObject["content"]!!.jsonObject["parts"]!!
                .jsonArray[0].jsonObject["functionCall"]!!.jsonObject
            assertEquals("call_42", fnCall["id"]?.jsonPrimitive?.content)
            assertEquals("read_file", fnCall["name"]?.jsonPrimitive?.content)
            assertEquals("README.md", fnCall["args"]!!.jsonObject["path"]?.jsonPrimitive?.content)
            assertEquals(35, chunk2Obj["usageMetadata"]!!.jsonObject["totalTokenCount"]?.jsonPrimitive?.content?.toInt())
        } finally {
            bridge.stop()
            mockUpstream.shutdown()
        }
    }

    @Test
    fun `syncs settings json customModelsConfig logout cleanup and redacts sk keys`() = runTest {
        val appDataDir = tempFolder.newFolder("agydroid-data")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        val store = InMemoryRuntimeSecretStore()
        val authManager = AgyAuthManager(paths = paths, secretStore = store)

        try {
            // Configure Gemini-compatible third-party relay (offline mode)
            val geminiRelayCfg = ThirdPartyApiConfig(
                presetId = "CUSTOM_GEMINI",
                protocol = ThirdPartyProtocol.GEMINI_COMPATIBLE,
                baseUrl = "https://relay.example.com",
                modelId = "gemini-2.5-pro",
                displayLabel = "Relay Gemini Pro",
            )
            val status1 = authManager.configureThirdPartyApi(
                config = geminiRelayCfg,
                rawApiKey = "sk-relay-secret-abcdef123456",
                verifyConnectivity = false,
            )
            assertEquals(AgyAuthManager.AuthMode.THIRD_PARTY_API, status1.mode)
            assertTrue(status1.isAuthenticated)

            val settingsJson1 = json.parseToJsonElement(paths.cliSettingsFile.readText()).jsonObject
            assertEquals("gemini", settingsJson1["modelProvider"]?.jsonPrimitive?.content)
            assertEquals("Relay Gemini Pro", settingsJson1["model"]?.jsonPrimitive?.content)
            val customModelEntry = settingsJson1["customModelsConfig"]!!.jsonObject["customModels"]!!
                .jsonObject["Relay Gemini Pro"]!!.jsonObject
            assertEquals(
                "gemini-api://relay.example.com/v1beta/models/gemini-2.5-pro",
                customModelEntry["modelName"]?.jsonPrimitive?.content,
            )

            // Switch to OpenAI-compatible third-party API and verify real sk- key is NOT written into agy-cli.env
            val openAiCfg = ThirdPartyApiConfig(
                presetId = "DEEPSEEK",
                protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
                baseUrl = "https://api.deepseek.com/v1",
                modelId = "deepseek-chat",
                displayLabel = "DeepSeek Chat",
            )
            store.selectedEffortLevel = "xhigh"
            authManager.configureThirdPartyApi(
                config = openAiCfg,
                rawApiKey = "sk-deepseek-real-secret-88888888",
                verifyConnectivity = false,
            )
            val envFileText = paths.agyDynamicCliEnvFile.readText(StandardCharsets.UTF_8)
            assertFalse("Real OpenAI key must never be written to agy-cli.env", envFileText.contains("sk-deepseek-real-secret"))
            assertTrue(envFileText.contains("AGY_PREFERRED_EFFORT='xhigh'"))
            assertTrue(envFileText.contains("GOOGLE_GEMINI_BASE_URL='http://127.0.0.1:"))

            // Redaction check
            val leaked = "Error calling API with key sk-deepseek-real-secret-88888888 and token agydroid-bridge-0123456789abcdef0123"
            val redacted = SensitiveLogSanitizer.redact(leaked)
            assertFalse(redacted.contains("88888888"))
            assertFalse(redacted.contains("0123456789abcdef"))

            // Logout must clean up customModelsConfig, stop bridge, and delete agy-cli.env
            authManager.logout()
            assertFalse(paths.agyDynamicCliEnvFile.exists())
            assertNull(authManager.thirdPartyBridgeServer.currentEndpoint())
            val afterLogoutSettings = json.parseToJsonElement(paths.cliSettingsFile.readText()).jsonObject
            assertFalse("customModelsConfig" in afterLogoutSettings)
            assertFalse("modelProvider" in afterLogoutSettings)
        } finally {
            authManager.thirdPartyBridgeServer.stop()
        }
    }

    @Test
    fun `shims agy injects preferred model and effort only for top-level interactive or prompt runs`() {
        val appFiles = tempFolder.newFolder("files")
        val binDir = File(appFiles, "bin").apply { mkdirs() }
        val runDir = File(appFiles, "run").apply { mkdirs() }
        val shimsDir = File(appFiles, "shims").apply { mkdirs() }

        val workspaceShim = File(locateRepoRoot(), "app/src/main/assets/shims/agy")
        assertTrue("Expected app/src/main/assets/shims/agy in repo", workspaceShim.isFile)
        val deployedShim = File(shimsDir, "agy")
        workspaceShim.copyTo(deployedShim, overwrite = true)
        deployedShim.setExecutable(true)

        // Stub `bin/agy` printing received args
        val stubAgy = File(binDir, "agy")
        stubAgy.writeText("#!/bin/sh\nprintf '%s\\n' \"$@\"\n")
        stubAgy.setExecutable(true)

        File(runDir, "agy-cli.env").writeText(
            """
            export AGY_PREFERRED_MODEL='Gemini 4 Neon'
            export AGY_PREFERRED_EFFORT='xhigh'
            """.trimIndent() + "\n",
        )

        fun runShim(vararg args: String): List<String> {
            val pb = ProcessBuilder(listOf("/bin/sh", deployedShim.absolutePath) + args)
            pb.environment()["AGY_APP_FILES_DIR"] = appFiles.absolutePath
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readLines()
            assertEquals(0, p.waitFor())
            return out
        }

        // 1. Plain `agy -p hello` gets `--model` and `--effort`
        assertEquals(
            listOf("--model", "Gemini 4 Neon", "--effort", "xhigh", "-p", "hello"),
            runShim("-p", "hello"),
        )

        // 2. Explicit `--model custom` keeps user's `--model` while still injecting `--effort`
        assertEquals(
            listOf("--effort", "xhigh", "--model", "custom", "-p", "hi"),
            runShim("--model", "custom", "-p", "hi"),
        )

        // 3. Subcommands `acp` and `models` do NOT get `--model` / `--effort` injected
        assertEquals(listOf("acp", "--stdio"), runShim("acp", "--stdio"))
        assertEquals(listOf("models"), runShim("models"))
        assertEquals(listOf("--version"), runShim("--version"))
    }
}
