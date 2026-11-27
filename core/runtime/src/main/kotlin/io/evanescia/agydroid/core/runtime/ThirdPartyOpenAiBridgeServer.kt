package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

/**
 * Local `127.0.0.1` loopback bridge translating Google Gemini REST requests
 * (`:generateContent`, `:streamGenerateContent`, `:countTokens`, `/v1beta/models`)
 * from `agy` into standard OpenAI-compatible `/chat/completions` requests
 * (DeepSeek, SiliconFlow, OpenRouter, Aliyun Bailian, Moonshot Kimi, Ollama, etc.).
 *
 * Security invariants:
 * 1. Binds strictly to `127.0.0.1:0` and authenticates local callers via constant-time
 *    verification of an ephemeral CSPRNG `bridgeToken` (`x-goog-api-key` or `?key=`).
 * 2. Real third-party API keys (`sk-...`) stay exclusively inside the Android host JVM
 *    and are never written to `settings.json` or exported into `proot` environment variables.
 */
class ThirdPartyOpenAiBridgeServer(
    private val clientFactory: (String?) -> OkHttpClient = { proxy ->
        OkHttpProxyFactory.buildExternalClient(
            httpProxyUrl = proxy,
            connectTimeoutSeconds = 20L,
            readTimeoutSeconds = 180L,
        )
    },
) {
    data class BridgeEndpoint(
        val port: Int,
        val baseUrl: String,
        val bridgeToken: String,
    )

    private data class AccumulatedToolCall(
        var id: String = "",
        var name: String = "",
        val arguments: StringBuilder = StringBuilder(),
    )

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private var serverSocket: ServerSocket? = null
    private var activeEndpoint: BridgeEndpoint? = null

    @Volatile
    private var configProvider: () -> ThirdPartyApiConfig? = { null }

    @Volatile
    private var apiKeyProvider: () -> String? = { null }

    @Volatile
    private var effortProvider: () -> ReasoningEffortLevel = { ReasoningEffortLevel.DEFAULT }

    @Volatile
    private var httpProxyProvider: () -> String? = { null }

    fun currentEndpoint(): BridgeEndpoint? = synchronized(lock) { activeEndpoint }

    fun ensureStarted(
        configProvider: () -> ThirdPartyApiConfig?,
        apiKeyProvider: () -> String?,
        effortProvider: () -> ReasoningEffortLevel,
        httpProxyProvider: () -> String?,
    ): BridgeEndpoint = synchronized(lock) {
        this.configProvider = configProvider
        this.apiKeyProvider = apiKeyProvider
        this.effortProvider = effortProvider
        this.httpProxyProvider = httpProxyProvider

        val existing = activeEndpoint
        val existingSocket = serverSocket
        if (existing != null && existingSocket != null && !existingSocket.isClosed) {
            return@synchronized existing
        }

        stopInternal()
        val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val token = generateBridgeToken()
        val endpoint = BridgeEndpoint(
            port = socket.localPort,
            baseUrl = "http://127.0.0.1:${socket.localPort}",
            bridgeToken = token,
        )
        serverSocket = socket
        activeEndpoint = endpoint

        Thread(
            {
                while (!socket.isClosed) {
                    val clientSocket = try {
                        socket.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: IOException) {
                        continue
                    }
                    Thread(
                        { handleConnection(clientSocket, endpoint.bridgeToken) },
                        "agydroid-tp-bridge-conn",
                    ).apply {
                        isDaemon = true
                        start()
                    }
                }
            },
            "agydroid-tp-bridge-accept-${endpoint.port}",
        ).apply {
            isDaemon = true
            start()
        }

        endpoint
    }

    fun stop() = synchronized(lock) {
        stopInternal()
    }

    private fun stopInternal() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeEndpoint = null
    }

    /**
     * Validates connectivity & credentials against either an OpenAI-compatible or Gemini-compatible endpoint.
     */
    suspend fun verifyConnectivity(
        config: ThirdPartyApiConfig,
        apiKey: String,
        httpProxyUrl: String?,
    ) = withContext(Dispatchers.IO) {
        val cleanBase = normalizeBaseUrl(config.baseUrl)
        val client = OkHttpProxyFactory.buildExternalClient(
            httpProxyUrl = httpProxyUrl,
            connectTimeoutSeconds = 12L,
            readTimeoutSeconds = 20L,
        )

        if (config.protocol == ThirdPartyProtocol.GEMINI_COMPATIBLE) {
            val modelsUrl = buildGeminiVerifyModelsUrl(cleanBase)
            val req = Request.Builder()
                .url(modelsUrl)
                .get()
                .header("x-goog-api-key", apiKey)
                .header("Accept", "application/json")
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) return@withContext
                    if (resp.code in listOf(401, 403)) {
                        throw ApiKeyValidationException("第三方 Gemini 密钥验证被拒绝 (HTTP ${resp.code})")
                    }
                    throw ApiKeyValidationException("第三方 Gemini 端点返回异常状态 (HTTP ${resp.code})")
                }
            } catch (e: ApiKeyValidationException) {
                throw e
            } catch (ioe: IOException) {
                throw ApiKeyValidationException(
                    "无法连接第三方 Gemini 端点（${SensitiveLogSanitizer.redact(ioe.message ?: "网络不可达")}）",
                    ioe,
                )
            }
        } else {
            val modelsUrl = resolveOpenAiModelsUrl(cleanBase)
            val getReq = Request.Builder()
                .url(modelsUrl)
                .get()
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .build()
            try {
                val getCode = client.newCall(getReq).execute().use { resp ->
                    if (resp.isSuccessful) return@withContext
                    if (resp.code in listOf(401, 403)) {
                        throw ApiKeyValidationException("第三方 API 密钥鉴权失败 (HTTP ${resp.code})，请检查 API Key")
                    }
                    resp.code
                }
                // Some custom OpenAI relays only expose POST /chat/completions and return 404/405 on GET /models
                if (getCode in listOf(400, 404, 405)) {
                    val chatUrl = resolveOpenAiChatCompletionsUrl(cleanBase)
                    val pingPayload = buildJsonObject {
                        put("model", JsonPrimitive(config.modelId.trim()))
                        put(
                            "messages",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("role", JsonPrimitive("user"))
                                        put("content", JsonPrimitive("ping"))
                                    },
                                )
                            },
                        )
                        put("max_tokens", JsonPrimitive(1))
                    }.toString()
                    val postReq = Request.Builder()
                        .url(chatUrl)
                        .post(pingPayload.toRequestBody(JSON_MEDIA_TYPE))
                        .header("Authorization", "Bearer $apiKey")
                        .header("Accept", "application/json")
                        .build()
                    client.newCall(postReq).execute().use { postResp ->
                        if (postResp.isSuccessful) return@withContext
                        val errSnippet = SensitiveLogSanitizer.redact(postResp.body?.string().orEmpty().take(180))
                        throw ApiKeyValidationException(
                            "第三方接口校验未通过 (HTTP ${postResp.code})${if (errSnippet.isNotBlank()) "：$errSnippet" else ""}",
                        )
                    }
                }
                throw ApiKeyValidationException("第三方 API 服务返回异常状态 (HTTP $getCode)")
            } catch (e: ApiKeyValidationException) {
                throw e
            } catch (ioe: IOException) {
                throw ApiKeyValidationException(
                    "无法连接第三方 API 地址（${SensitiveLogSanitizer.redact(ioe.message ?: "网络不可达")}）",
                    ioe,
                )
            }
        }
    }

    private fun handleConnection(socket: Socket, expectedBridgeToken: String) {
        socket.use { client ->
            client.soTimeout = 180_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()

            val requestLine = readHeaderLine(input) ?: return
            val lineParts = requestLine.split(' ')
            if (lineParts.size < 2) {
                writeJsonResponse(output, 400, "Bad Request", geminiErrorJson(400, "Malformed HTTP request line"))
                return
            }
            val method = lineParts[0].uppercase()
            val fullTarget = lineParts[1]
            val pathOnly = fullTarget.substringBefore('?')
            val rawQuery = fullTarget.substringAfter('?', "")
            val queryParams = OAuthBridgeServer.parseQueryMap(rawQuery)

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val hLine = readHeaderLine(input) ?: break
                if (hLine.isEmpty()) break
                val colon = hLine.indexOf(':')
                if (colon > 0) {
                    val k = hLine.substring(0, colon).trim().lowercase()
                    val v = hLine.substring(colon + 1).trim()
                    headers[k] = v
                }
            }

            if (method == "GET" && pathOnly == "/healthz") {
                writeJsonResponse(output, 200, "OK", """{"status":"ok"}""")
                return
            }

            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
            }

            val providedToken = headers["x-goog-api-key"]
                ?: queryParams["key"]
                ?: headers["authorization"]?.removePrefix("Bearer ")?.removePrefix("bearer ")?.trim()

            if (!constantTimeEquals(expectedBridgeToken, providedToken)) {
                writeJsonResponse(output, 401, "Unauthorized", geminiErrorJson(401, "Invalid local AgyDroid bridge token"))
                return
            }

            val bodyBytes = try {
                readHttpBody(input, headers)
            } catch (ioe: IOException) {
                writeJsonResponse(output, 400, "Bad Request", geminiErrorJson(400, "Failed reading request body: ${ioe.message}"))
                return
            }

            if (method == "GET" && (pathOnly.endsWith("/models") || pathOnly.contains("/models/"))) {
                val cfg = configProvider()
                val modelJson = buildModelsListJson(cfg)
                writeJsonResponse(output, 200, "OK", modelJson)
                return
            }

            if (method == "POST" && pathOnly.endsWith(":countTokens")) {
                val approxTokens = (bodyBytes.size / 4).coerceAtLeast(1)
                writeJsonResponse(output, 200, "OK", """{"totalTokens":$approxTokens}""")
                return
            }

            val isStream = method == "POST" && pathOnly.endsWith(":streamGenerateContent")
            val isNonStream = method == "POST" && pathOnly.endsWith(":generateContent")
            if (!isStream && !isNonStream) {
                writeJsonResponse(output, 404, "Not Found", geminiErrorJson(404, "Unsupported bridge endpoint: $method $pathOnly"))
                return
            }

            val config = configProvider()
            val apiKey = apiKeyProvider()
            if (config == null || apiKey.isNullOrBlank()) {
                writeJsonResponse(
                    output,
                    401,
                    "Unauthorized",
                    geminiErrorJson(401, "尚未配置有效的第三方 API 模型或密钥，请前往设置页检查配置。"),
                )
                return
            }

            val geminiRequestObj = runCatching {
                json.parseToJsonElement(String(bodyBytes, StandardCharsets.UTF_8)).jsonObject
            }.getOrElse { err ->
                writeJsonResponse(output, 400, "Bad Request", geminiErrorJson(400, "Invalid Gemini JSON payload: ${err.message}"))
                return
            }

            val effort = effortProvider()
            val includeReasoningEffort = config.supportsThinking && effort.toOpenAiReasoningEffort() != null
            val upstreamUrl = resolveOpenAiChatCompletionsUrl(normalizeBaseUrl(config.baseUrl))
            val httpClient = clientFactory(httpProxyProvider())

            try {
                val firstPayload = translateGeminiToOpenAiRequest(
                    geminiReq = geminiRequestObj,
                    config = config,
                    stream = isStream,
                    effortLevel = if (includeReasoningEffort) effort else ReasoningEffortLevel.DEFAULT,
                )
                var upstreamResp = executeOpenAiPost(httpClient, upstreamUrl, apiKey, firstPayload)

                // Automatic fallback: if upstream provider rejects `reasoning_effort` as unsupported, retry cleanly without it
                if (!upstreamResp.isSuccessful && includeReasoningEffort && upstreamResp.code in listOf(400, 422)) {
                    val errText = upstreamResp.body?.string().orEmpty()
                    upstreamResp.close()
                    if (looksLikeUnsupportedReasoningEffort(errText)) {
                        val fallbackPayload = translateGeminiToOpenAiRequest(
                            geminiReq = geminiRequestObj,
                            config = config,
                            stream = isStream,
                            effortLevel = ReasoningEffortLevel.DEFAULT,
                        )
                        upstreamResp = executeOpenAiPost(httpClient, upstreamUrl, apiKey, fallbackPayload)
                    } else {
                        val safeMsg = SensitiveLogSanitizer.redact(extractOpenAiErrorMessage(errText).ifBlank { "HTTP ${upstreamResp.code}" })
                        writeJsonResponse(output, upstreamResp.code, "Bad Request", geminiErrorJson(upstreamResp.code, safeMsg))
                        return
                    }
                }

                upstreamResp.use { resp ->
                    if (!resp.isSuccessful) {
                        val rawErr = resp.body?.string().orEmpty()
                        val safeMsg = SensitiveLogSanitizer.redact(
                            extractOpenAiErrorMessage(rawErr).ifBlank { "第三方接口返回 HTTP ${resp.code}" },
                        )
                        writeJsonResponse(output, resp.code, "Upstream Error", geminiErrorJson(resp.code, safeMsg))
                        return
                    }

                    if (!isStream) {
                        val rawBody = resp.body?.string().orEmpty()
                        val geminiResp = translateOpenAiNonStreamResponse(rawBody)
                        writeJsonResponse(output, 200, "OK", geminiResp)
                    } else {
                        val wantsSse = queryParams["alt"]?.equals("sse", ignoreCase = true) == true ||
                            headers["accept"]?.contains("text/event-stream", ignoreCase = true) == true
                        streamOpenAiToGemini(resp, output, wantsSse = wantsSse)
                    }
                }
            } catch (ioe: IOException) {
                val safeMsg = SensitiveLogSanitizer.redact(ioe.message ?: "网络请求中断")
                runCatching {
                    writeJsonResponse(output, 502, "Bad Gateway", geminiErrorJson(502, "连接第三方 API 失败：$safeMsg"))
                }
            }
        }
    }

    private fun executeOpenAiPost(
        client: OkHttpClient,
        url: String,
        apiKey: String,
        jsonBody: String,
    ): okhttp3.Response {
        val req = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "text/event-stream, application/json")
            .build()
        return client.newCall(req).execute()
    }

    internal fun translateGeminiToOpenAiRequest(
        geminiReq: JsonObject,
        config: ThirdPartyApiConfig,
        stream: Boolean,
        effortLevel: ReasoningEffortLevel,
    ): String {
        val messages = ArrayList<JsonObject>()

        // 1. System Instruction
        val sysText = extractSystemInstructionText(geminiReq["systemInstruction"] ?: geminiReq["system_instruction"])
        if (sysText.isNotBlank()) {
            messages.add(
                buildJsonObject {
                    put("role", JsonPrimitive("system"))
                    put("content", JsonPrimitive(sysText))
                },
            )
        }

        // 2. Conversation turns (`contents`), pairing `functionCall` <-> `functionResponse` tool_call_ids
        val pendingIdsByFunctionName = LinkedHashMap<String, ArrayDeque<String>>()
        var syntheticCallCounter = 1
        val contentsArr = geminiReq["contents"] as? JsonArray ?: JsonArray(emptyList())
        val includeReasoningContentField = config.baseUrl.contains("deepseek", ignoreCase = true) ||
            config.modelId.contains("reasoner", ignoreCase = true)

        for (contentElem in contentsArr) {
            val contentObj = contentElem as? JsonObject ?: continue
            val rawRole = contentObj["role"]?.jsonPrimitive?.contentOrNull ?: "user"
            val parts = contentObj["parts"] as? JsonArray ?: continue

            if (rawRole == "model" || rawRole == "assistant") {
                val textBuilder = StringBuilder()
                val thoughtBuilder = StringBuilder()
                val toolCalls = ArrayList<JsonObject>()

                for (partElem in parts) {
                    val part = partElem as? JsonObject ?: continue
                    val isThought = part["thought"]?.jsonPrimitive?.booleanOrNull == true
                    val textVal = part["text"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    if (!textVal.isNullOrEmpty()) {
                        if (isThought) thoughtBuilder.append(textVal) else textBuilder.append(textVal)
                    }

                    val fnCall = (part["functionCall"] ?: part["function_call"]) as? JsonObject
                    if (fnCall != null) {
                        val fnName = fnCall["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                        val callId = fnCall["id"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                            ?: "call_agy_${syntheticCallCounter++}"
                        pendingIdsByFunctionName.getOrPut(fnName) { ArrayDeque() }.addLast(callId)
                        val argsStr = (fnCall["args"] as? JsonObject)?.toString() ?: "{}"
                        toolCalls.add(
                            buildJsonObject {
                                put("id", JsonPrimitive(callId))
                                put("type", JsonPrimitive("function"))
                                put(
                                    "function",
                                    buildJsonObject {
                                        put("name", JsonPrimitive(fnName))
                                        put("arguments", JsonPrimitive(argsStr))
                                    },
                                )
                            },
                        )
                    }
                }

                if (textBuilder.isNotEmpty() || toolCalls.isNotEmpty() || thoughtBuilder.isNotEmpty()) {
                    messages.add(
                        buildJsonObject {
                            put("role", JsonPrimitive("assistant"))
                            if (textBuilder.isNotEmpty() || toolCalls.isEmpty()) {
                                put("content", JsonPrimitive(textBuilder.toString()))
                            } else {
                                put("content", JsonNull)
                            }
                            if (includeReasoningContentField) {
                                put("reasoning_content", JsonPrimitive(thoughtBuilder.toString()))
                            }
                            if (toolCalls.isNotEmpty()) {
                                put("tool_calls", JsonArray(toolCalls))
                            }
                        },
                    )
                }
            } else {
                // "user" or "function" / "tool": emit `functionResponse` parts as `role = "tool"` first, then user content
                val userContentItems = ArrayList<JsonObject>()
                val plainTexts = ArrayList<String>()
                var hasInlineImage = false

                for (partElem in parts) {
                    val part = partElem as? JsonObject ?: continue
                    val fnResp = (part["functionResponse"] ?: part["function_response"]) as? JsonObject
                    if (fnResp != null) {
                        val fnName = fnResp["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val explicitId = fnResp["id"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                        val matchedId = explicitId
                            ?: pendingIdsByFunctionName[fnName]?.removeFirstOrNull()
                            ?: "call_agy_${syntheticCallCounter++}"
                        val respPayload = fnResp["response"]?.toString() ?: "{}"
                        messages.add(
                            buildJsonObject {
                                put("role", JsonPrimitive("tool"))
                                put("tool_call_id", JsonPrimitive(matchedId))
                                put("content", JsonPrimitive(respPayload))
                            },
                        )
                        continue
                    }

                    val textVal = part["text"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    if (!textVal.isNullOrEmpty()) {
                        plainTexts.add(textVal)
                        userContentItems.add(
                            buildJsonObject {
                                put("type", JsonPrimitive("text"))
                                put("text", JsonPrimitive(textVal))
                            },
                        )
                    }

                    val inlineData = (part["inlineData"] ?: part["inline_data"]) as? JsonObject
                    if (inlineData != null && config.supportsImages) {
                        val mime = inlineData["mimeType"]?.jsonPrimitive?.contentOrNull
                            ?: inlineData["mime_type"]?.jsonPrimitive?.contentOrNull
                            ?: "image/jpeg"
                        val b64 = inlineData["data"]?.jsonPrimitive?.contentOrNull
                        if (!b64.isNullOrBlank() && mime.startsWith("image/", ignoreCase = true)) {
                            hasInlineImage = true
                            userContentItems.add(
                                buildJsonObject {
                                    put("type", JsonPrimitive("image_url"))
                                    put(
                                        "image_url",
                                        buildJsonObject {
                                            put("url", JsonPrimitive("data:$mime;base64,$b64"))
                                        },
                                    )
                                },
                            )
                        }
                    }
                }

                if (hasInlineImage && userContentItems.isNotEmpty()) {
                    messages.add(
                        buildJsonObject {
                            put("role", JsonPrimitive("user"))
                            put("content", JsonArray(userContentItems))
                        },
                    )
                } else if (plainTexts.isNotEmpty()) {
                    messages.add(
                        buildJsonObject {
                            put("role", JsonPrimitive("user"))
                            put("content", JsonPrimitive(plainTexts.joinToString("\n")))
                        },
                    )
                }
            }
        }

        // 3. Function declarations -> OpenAI `tools`
        val openAiTools = translateGeminiToolsToOpenAi(geminiReq["tools"])
        val genCfg = (geminiReq["generationConfig"] ?: geminiReq["generation_config"]) as? JsonObject

        val openAiReq = buildJsonObject {
            put("model", JsonPrimitive(config.modelId.trim()))
            put("messages", JsonArray(messages))
            put("stream", JsonPrimitive(stream))
            if (openAiTools.isNotEmpty()) {
                put("tools", JsonArray(openAiTools))
            }
            genCfg?.get("temperature")?.jsonPrimitive?.doubleOrNull?.let { temp ->
                put("temperature", JsonPrimitive(temp))
            }
            genCfg?.get("topP")?.jsonPrimitive?.doubleOrNull?.let { topP ->
                put("top_p", JsonPrimitive(topP))
            }
            genCfg?.get("maxOutputTokens")?.jsonPrimitive?.intOrNull?.let { maxOut ->
                put("max_tokens", JsonPrimitive(maxOut.coerceAtMost(32_768)))
            }
            effortLevel.toOpenAiReasoningEffort()?.let { rEffort ->
                put("reasoning_effort", JsonPrimitive(rEffort))
            }
        }
        return openAiReq.toString()
    }

    internal fun translateOpenAiNonStreamResponse(rawJson: String): String {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val choice = (root["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
        val msg = choice?.get("message") as? JsonObject
        val finishReason = mapFinishReason(choice?.get("finish_reason")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull)

        val parts = ArrayList<JsonObject>()
        val reasoning = (msg?.get("reasoning_content") ?: msg?.get("reasoning"))
            ?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        if (!reasoning.isNullOrEmpty()) {
            parts.add(
                buildJsonObject {
                    put("thought", JsonPrimitive(true))
                    put("text", JsonPrimitive(reasoning))
                },
            )
        }
        val text = msg?.get("content")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        if (!text.isNullOrEmpty()) {
            parts.add(
                buildJsonObject {
                    put("text", JsonPrimitive(text))
                },
            )
        }
        val toolCalls = msg?.get("tool_calls") as? JsonArray
        toolCalls?.forEach { tcElem ->
            val tc = tcElem as? JsonObject ?: return@forEach
            val tcId = tc["id"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
            val fn = tc["function"] as? JsonObject ?: return@forEach
            val fnName = fn["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@forEach
            val rawArgs = fn["arguments"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull.orEmpty()
            val argsObj = parseToolArgumentsObject(rawArgs)
            parts.add(
                buildJsonObject {
                    put(
                        "functionCall",
                        buildJsonObject {
                            if (!tcId.isNullOrBlank()) put("id", JsonPrimitive(tcId))
                            put("name", JsonPrimitive(fnName))
                            put("args", argsObj)
                        },
                    )
                },
            )
        }
        if (parts.isEmpty()) {
            parts.add(buildJsonObject { put("text", JsonPrimitive("")) })
        }

        val usageObj = translateUsageMetadata(root["usage"] as? JsonObject)
        return buildGeminiResponseChunk(parts = parts, finishReason = finishReason ?: "STOP", usage = usageObj)
    }

    private fun streamOpenAiToGemini(
        upstreamResp: okhttp3.Response,
        output: OutputStream,
        wantsSse: Boolean,
    ) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            if (wantsSse) {
                append("Content-Type: text/event-stream; charset=utf-8\r\n")
                append("Cache-Control: no-cache\r\n")
            } else {
                append("Content-Type: application/json; charset=utf-8\r\n")
            }
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (!wantsSse) {
            output.write("[\n".toByteArray(StandardCharsets.UTF_8))
        }
        output.flush()

        var emittedChunkCount = 0
        val toolCallAccumulators = LinkedHashMap<Int, AccumulatedToolCall>()
        var lastUsage: JsonObject? = null
        var sawFinishReason: String? = null

        fun emitGeminiChunk(chunkJson: String) {
            if (wantsSse) {
                val frame = "data: $chunkJson\r\n\r\n"
                output.write(frame.toByteArray(StandardCharsets.UTF_8))
            } else {
                val prefix = if (emittedChunkCount == 0) "" else ",\n"
                output.write((prefix + chunkJson).toByteArray(StandardCharsets.UTF_8))
            }
            output.flush()
            emittedChunkCount++
        }

        val reader = upstreamResp.body?.charStream()?.buffered()
        reader?.forEachLine { rawLine ->
            val line = rawLine.trim()
            if (!line.startsWith("data:")) return@forEachLine
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") return@forEachLine

            val chunkObj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return@forEachLine
            (chunkObj["usage"] as? JsonObject)?.let { u ->
                lastUsage = translateUsageMetadata(u)
            }

            val choice = (chunkObj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return@forEachLine
            val delta = choice["delta"] as? JsonObject
            val finishRaw = choice["finish_reason"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
            if (finishRaw != null) {
                sawFinishReason = mapFinishReason(finishRaw)
            }

            val immediateParts = ArrayList<JsonObject>()
            val reasoningDelta = (delta?.get("reasoning_content") ?: delta?.get("reasoning"))
                ?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
            if (!reasoningDelta.isNullOrEmpty()) {
                immediateParts.add(
                    buildJsonObject {
                        put("thought", JsonPrimitive(true))
                        put("text", JsonPrimitive(reasoningDelta))
                    },
                )
            }

            val contentDelta = delta?.get("content")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
            if (!contentDelta.isNullOrEmpty()) {
                immediateParts.add(
                    buildJsonObject {
                        put("text", JsonPrimitive(contentDelta))
                    },
                )
            }

            val tcDeltas = delta?.get("tool_calls") as? JsonArray
            tcDeltas?.forEachIndexed { fallbackIdx, elem ->
                val tc = elem as? JsonObject ?: return@forEachIndexed
                val idx = tc["index"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull ?: fallbackIdx
                val acc = toolCallAccumulators.getOrPut(idx) { AccumulatedToolCall() }
                tc["id"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                    acc.id = it
                }
                val fn = tc["function"] as? JsonObject
                fn?.get("name")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                    acc.name = it
                }
                fn?.get("arguments")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull?.let { argPart ->
                    acc.arguments.append(argPart)
                }
            }

            if (immediateParts.isNotEmpty()) {
                val finishNow = if (finishRaw != null && toolCallAccumulators.isEmpty()) sawFinishReason else null
                emitGeminiChunk(
                    buildGeminiResponseChunk(
                        parts = immediateParts,
                        finishReason = finishNow,
                        usage = if (finishNow != null) lastUsage else null,
                    ),
                )
            }
        }

        if (toolCallAccumulators.isNotEmpty()) {
            val fnParts = toolCallAccumulators.values.mapNotNull { acc ->
                if (acc.name.isBlank()) return@mapNotNull null
                val argsObj = parseToolArgumentsObject(acc.arguments.toString())
                buildJsonObject {
                    put(
                        "functionCall",
                        buildJsonObject {
                            if (acc.id.isNotBlank()) put("id", JsonPrimitive(acc.id))
                            put("name", JsonPrimitive(acc.name))
                            put("args", argsObj)
                        },
                    )
                }
            }
            if (fnParts.isNotEmpty()) {
                emitGeminiChunk(
                    buildGeminiResponseChunk(
                        parts = fnParts,
                        finishReason = sawFinishReason ?: "STOP",
                        usage = lastUsage,
                    ),
                )
            }
        } else if (emittedChunkCount == 0) {
            emitGeminiChunk(
                buildGeminiResponseChunk(
                    parts = listOf(buildJsonObject { put("text", JsonPrimitive("")) }),
                    finishReason = sawFinishReason ?: "STOP",
                    usage = lastUsage,
                ),
            )
        } else if (sawFinishReason != null) {
            emitGeminiChunk(
                buildGeminiResponseChunk(
                    parts = emptyList(),
                    finishReason = sawFinishReason,
                    usage = lastUsage,
                ),
            )
        }

        if (!wantsSse) {
            output.write("\n]".toByteArray(StandardCharsets.UTF_8))
            output.flush()
        }
    }

    private fun extractSystemInstructionText(elem: JsonElement?): String {
        val obj = elem as? JsonObject ?: return ""
        val parts = obj["parts"] as? JsonArray ?: return ""
        return parts.mapNotNull { p ->
            (p as? JsonObject)?.get("text")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        }.filter { it.isNotBlank() }.joinToString("\n")
    }

    private fun translateGeminiToolsToOpenAi(toolsElem: JsonElement?): List<JsonObject> {
        val arr = toolsElem as? JsonArray ?: return emptyList()
        val out = ArrayList<JsonObject>()
        for (toolGroup in arr) {
            val grpObj = toolGroup as? JsonObject ?: continue
            val decls = (grpObj["functionDeclarations"] ?: grpObj["function_declarations"]) as? JsonArray ?: continue
            for (declElem in decls) {
                val decl = declElem as? JsonObject ?: continue
                val name = decl["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                val desc = decl["description"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull.orEmpty()
                val rawSchema = decl["parametersJsonSchema"] ?: decl["parameters"]
                val cleanSchema = sanitizeSchemaForOpenAi(rawSchema)
                out.add(
                    buildJsonObject {
                        put("type", JsonPrimitive("function"))
                        put(
                            "function",
                            buildJsonObject {
                                put("name", JsonPrimitive(name))
                                if (desc.isNotBlank()) put("description", JsonPrimitive(desc))
                                put("parameters", cleanSchema)
                            },
                        )
                    },
                )
            }
        }
        return out
    }

    private fun sanitizeSchemaForOpenAi(schemaElem: JsonElement?): JsonObject {
        val obj = schemaElem as? JsonObject ?: return buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("properties", JsonObject(emptyMap()))
        }
        return sanitizeSchemaElement(obj) as? JsonObject ?: buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("properties", JsonObject(emptyMap()))
        }
    }

    private fun sanitizeSchemaElement(elem: JsonElement): JsonElement = when (elem) {
        is JsonObject -> {
            val mapped = LinkedHashMap<String, JsonElement>()
            for ((k, v) in elem) {
                if (k == "propertyOrdering" || k == "nullable") continue
                if (k == "type" && v is JsonPrimitive && v.isString) {
                    mapped[k] = JsonPrimitive(v.content.lowercase())
                } else {
                    mapped[k] = sanitizeSchemaElement(v)
                }
            }
            if ("properties" in mapped && "type" !in mapped) {
                mapped["type"] = JsonPrimitive("object")
            }
            JsonObject(mapped)
        }
        is JsonArray -> JsonArray(elem.map { sanitizeSchemaElement(it) })
        else -> elem
    }

    private fun parseToolArgumentsObject(rawArgs: String): JsonObject {
        val trimmed = rawArgs.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return runCatching {
            json.parseToJsonElement(trimmed) as? JsonObject ?: buildJsonObject {
                put("value", JsonPrimitive(trimmed))
            }
        }.getOrElse {
            buildJsonObject {
                put("_raw", JsonPrimitive(trimmed))
            }
        }
    }

    private fun translateUsageMetadata(openAiUsage: JsonObject?): JsonObject? {
        if (openAiUsage == null) return null
        val prompt = openAiUsage["prompt_tokens"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull ?: 0
        val completion = openAiUsage["completion_tokens"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull ?: 0
        val total = openAiUsage["total_tokens"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull ?: (prompt + completion)
        return buildJsonObject {
            put("promptTokenCount", JsonPrimitive(prompt))
            put("candidatesTokenCount", JsonPrimitive(completion))
            put("totalTokenCount", JsonPrimitive(total))
        }
    }

    private fun buildGeminiResponseChunk(
        parts: List<JsonObject>,
        finishReason: String?,
        usage: JsonObject?,
    ): String = buildJsonObject {
        put(
            "candidates",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put(
                            "content",
                            buildJsonObject {
                                put("role", JsonPrimitive("model"))
                                put("parts", JsonArray(parts))
                            },
                        )
                        if (finishReason != null) {
                            put("finishReason", JsonPrimitive(finishReason))
                        }
                        put("index", JsonPrimitive(0))
                    },
                )
            },
        )
        if (usage != null) {
            put("usageMetadata", usage)
        }
    }.toString()

    private fun buildModelsListJson(cfg: ThirdPartyApiConfig?): String {
        val customId = cfg?.modelId?.trim().orEmpty()
        return buildJsonObject {
            put(
                "models",
                buildJsonArray {
                    val names = linkedSetOf("gemini-2.5-pro", "gemini-2.5-flash").apply {
                        if (customId.isNotEmpty() && "/" !in customId) add(customId)
                    }
                    names.forEach { m ->
                        add(
                            buildJsonObject {
                                put("name", JsonPrimitive("models/$m"))
                                put("displayName", JsonPrimitive(cfg?.effectiveLabel ?: m))
                                put("inputTokenLimit", JsonPrimitive(cfg?.maxTokens ?: 128_000))
                                put("outputTokenLimit", JsonPrimitive(16_384))
                                put(
                                    "supportedGenerationMethods",
                                    buildJsonArray {
                                        add(JsonPrimitive("generateContent"))
                                        add(JsonPrimitive("streamGenerateContent"))
                                        add(JsonPrimitive("countTokens"))
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    private fun extractOpenAiErrorMessage(rawErr: String): String =
        runCatching {
            val obj = json.parseToJsonElement(rawErr).jsonObject
            (obj["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                ?: obj["message"]?.jsonPrimitive?.contentOrNull
                ?: rawErr.take(240)
        }.getOrDefault(rawErr.take(240))

    private fun looksLikeUnsupportedReasoningEffort(rawErr: String): Boolean {
        val lower = rawErr.lowercase()
        return lower.contains("reasoning_effort") ||
            (lower.contains("reasoning") && (lower.contains("unknown") || lower.contains("unsupported") || lower.contains("extra_forbidden")))
    }

    private fun mapFinishReason(openAiReason: String?): String? = when (openAiReason?.lowercase()) {
        null -> null
        "stop", "tool_calls", "function_call" -> "STOP"
        "length" -> "MAX_TOKENS"
        "content_filter" -> "SAFETY"
        else -> "STOP"
    }

    private fun geminiErrorJson(httpCode: Int, message: String): String = buildJsonObject {
        put(
            "error",
            buildJsonObject {
                put("code", JsonPrimitive(httpCode))
                put("message", JsonPrimitive(message))
                put("status", JsonPrimitive(if (httpCode == 401 || httpCode == 403) "UNAUTHENTICATED" else "INVALID_ARGUMENT"))
            },
        )
    }.toString()

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_REQUEST_BODY_BYTES = 32 * 1024 * 1024 // 32 MB for multimodal payloads
        private const val MAX_HEADER_LINE_BYTES = 8192

        fun normalizeBaseUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            require(trimmed.isNotEmpty()) { "请输入第三方 API Base URL" }
            val uri = try {
                URI(trimmed)
            } catch (e: Exception) {
                throw IllegalArgumentException("第三方 Base URL 格式无效", e)
            }
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme != "https" && scheme != "http") {
                throw IllegalArgumentException("第三方 Base URL 必须以 https:// 或 http:// 开头")
            }
            if (uri.rawUserInfo != null) {
                throw IllegalArgumentException("安全限制：Base URL 不允许内嵌用户名或密码凭据，请通过独立加密的 API Key 字段填写密钥")
            }
            if (uri.rawQuery != null || uri.rawFragment != null) {
                throw IllegalArgumentException("安全限制：Base URL 不允许包含查询参数 (?...) 或片段 (#...)，仅允许协议、主机、端口与基础路径")
            }
            val host = uri.host?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("第三方 Base URL 缺少有效主机名")
            val cleanPath = uri.rawPath?.trimEnd('/').orEmpty()
            return URI(scheme, null, host, uri.port, cleanPath.ifEmpty { null }, null, null)
                .toString()
                .trimEnd('/')
        }

        fun sanitizePersistableEndpointOrNull(rawUrl: String?): String? {
            if (rawUrl.isNullOrBlank()) return null
            return runCatching {
                val u = URI(rawUrl.trim())
                val scheme = u.scheme?.lowercase()?.takeIf { it == "https" || it == "http" } ?: return@runCatching null
                val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
                val cleanPath = u.rawPath?.trimEnd('/').orEmpty()
                URI(scheme, null, host, u.port, cleanPath.ifEmpty { null }, null, null)
                    .toString()
                    .trimEnd('/')
            }.getOrNull()
        }

        fun resolveOpenAiChatCompletionsUrl(normalizedBaseUrl: String): String {
            if (normalizedBaseUrl.endsWith("/chat/completions", ignoreCase = true)) {
                return normalizedBaseUrl
            }
            val uri = URI(normalizedBaseUrl)
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return if (path.isEmpty()) {
                "$normalizedBaseUrl/v1/chat/completions"
            } else {
                "$normalizedBaseUrl/chat/completions"
            }
        }

        fun resolveOpenAiModelsUrl(normalizedBaseUrl: String): String {
            val base = normalizedBaseUrl.removeSuffix("/chat/completions").trimEnd('/')
            val uri = URI(base)
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return if (path.isEmpty()) {
                "$base/v1/models"
            } else {
                "$base/models"
            }
        }

        fun buildGeminiVerifyModelsUrl(normalizedBaseUrl: String): String {
            val base = normalizedBaseUrl.trimEnd('/')
            return if (base.endsWith("/v1beta") || base.endsWith("/v1")) {
                "$base/models?pageSize=1"
            } else {
                "$base/v1beta/models?pageSize=1"
            }
        }

        fun stripSchemeForGeminiCustomModelUri(normalizedBaseUrl: String): String {
            val withoutScheme = normalizedBaseUrl
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
            return if (withoutScheme.endsWith("/v1beta") || withoutScheme.endsWith("/v1")) {
                withoutScheme
            } else {
                "$withoutScheme/v1beta"
            }
        }

        private fun generateBridgeToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return "agydroid-bridge-" + bytes.joinToString("") { "%02x".format(it) }
        }

        private fun constantTimeEquals(expected: String, provided: String?): Boolean {
            if (expected.isEmpty() || provided.isNullOrEmpty()) return false
            if (expected.length != provided.length) return false
            var diff = 0
            for (i in expected.indices) {
                diff = diff or (expected[i].code xor provided[i].code)
            }
            return diff == 0
        }

        private fun readHeaderLine(input: BufferedInputStream): String? {
            val sb = StringBuilder(128)
            var sawAny = false
            while (sb.length < MAX_HEADER_LINE_BYTES) {
                val b = input.read()
                if (b < 0) return if (sawAny) sb.toString() else null
                sawAny = true
                if (b == '\n'.code) {
                    if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                        sb.setLength(sb.length - 1)
                    }
                    return sb.toString()
                }
                sb.append(b.toChar())
            }
            return sb.toString()
        }

        private fun readHttpBody(input: BufferedInputStream, headers: Map<String, String>): ByteArray {
            val transferEncoding = headers["transfer-encoding"].orEmpty().lowercase()
            if ("chunked" in transferEncoding) {
                val out = ByteArrayOutputStream()
                while (true) {
                    val sizeLine = readHeaderLine(input)?.substringBefore(';')?.trim()
                        ?: throw IOException("Unexpected EOF in chunked body")
                    val chunkSize = sizeLine.toIntOrNull(16)
                        ?: throw IOException("Invalid chunk size: $sizeLine")
                    if (chunkSize == 0) {
                        // Consume trailing CRLF / trailer headers
                        while (true) {
                            val trailer = readHeaderLine(input) ?: break
                            if (trailer.isEmpty()) break
                        }
                        break
                    }
                    if (out.size() + chunkSize > MAX_REQUEST_BODY_BYTES) {
                        throw IOException("Request body exceeds ${MAX_REQUEST_BODY_BYTES}B limit")
                    }
                    val buf = ByteArray(chunkSize)
                    var readTotal = 0
                    while (readTotal < chunkSize) {
                        val n = input.read(buf, readTotal, chunkSize - readTotal)
                        if (n < 0) throw IOException("Truncated chunk payload")
                        readTotal += n
                    }
                    out.write(buf)
                    // Consume chunk trailing CRLF
                    readHeaderLine(input)
                }
                return out.toByteArray()
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength <= 0) return ByteArray(0)
            if (contentLength > MAX_REQUEST_BODY_BYTES) {
                throw IOException("Content-Length ($contentLength) exceeds limit")
            }
            val body = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val n = input.read(body, offset, contentLength - offset)
                if (n < 0) throw IOException("Truncated request body ($offset/$contentLength)")
                offset += n
            }
            return body
        }

        private fun writeJsonResponse(
            output: OutputStream,
            statusCode: Int,
            reason: String,
            jsonBody: String,
        ) {
            val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
            val header = buildString {
                append("HTTP/1.1 $statusCode $reason\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${bodyBytes.size}\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }
            output.write(header.toByteArray(StandardCharsets.US_ASCII))
            output.write(bodyBytes)
            output.flush()
        }
    }
}
