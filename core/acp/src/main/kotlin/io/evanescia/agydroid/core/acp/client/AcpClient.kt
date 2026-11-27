package io.evanescia.agydroid.core.acp.client

import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import io.evanescia.agydroid.core.acp.protocol.AuthenticateParams
import io.evanescia.agydroid.core.acp.protocol.ContentBlock
import io.evanescia.agydroid.core.acp.protocol.InitializeHandshakeValidator
import io.evanescia.agydroid.core.acp.protocol.InitializeParams
import io.evanescia.agydroid.core.acp.protocol.InitializeResult
import io.evanescia.agydroid.core.acp.protocol.ListSessionsParams
import io.evanescia.agydroid.core.acp.protocol.ListSessionsResult
import io.evanescia.agydroid.core.acp.protocol.LoadSessionParams
import io.evanescia.agydroid.core.acp.protocol.McpHttpServerEndpoint
import io.evanescia.agydroid.core.acp.protocol.NewSessionParams
import io.evanescia.agydroid.core.acp.protocol.NewSessionResult
import io.evanescia.agydroid.core.acp.protocol.SessionCancelParams
import io.evanescia.agydroid.core.acp.protocol.SessionConfigOption
import io.evanescia.agydroid.core.acp.protocol.SessionConfigParser
import io.evanescia.agydroid.core.acp.protocol.SessionPromptParams
import io.evanescia.agydroid.core.acp.protocol.SessionPromptResult
import io.evanescia.agydroid.core.acp.protocol.SetConfigOptionParams
import io.evanescia.agydroid.core.acp.protocol.SetModelParams
import io.evanescia.agydroid.core.acp.transport.JsonRpcConnection
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class IncompatibleAcpProtocolException(
    val agentProtocolVersion: Int,
    val expectedVersion: Int = AcpMethods.SUPPORTED_PROTOCOL_VERSION,
) : IllegalStateException(
    "当前 agy ACP 协议版本 ($agentProtocolVersion) 与客户端支持版本 ($expectedVersion) 不兼容，请升级应用或回滚至上一版 agy.bak",
)

/**
 * High-level suspending ACP client facade (`initialize`, `authenticate`, `logout`, `newSession`,
 * `loadSession`, `resumeSession`, `listSessions`, `prompt`, `cancel`).
 */
class AcpClient(
    val connection: JsonRpcConnection = JsonRpcConnection(),
) {
    @Volatile
    var negotiatedInitResult: InitializeResult? = null
        private set

    fun buildDefaultInitializeParams(): InitializeParams = InitializeParams()

    fun isCompatibleProtocol(result: InitializeResult): Boolean =
        result.protocolVersion == AcpMethods.SUPPORTED_PROTOCOL_VERSION

    suspend fun initialize(
        params: InitializeParams = buildDefaultInitializeParams(),
    ): InitializeResult {
        val rawResult = connection.sendRequest(
            method = AcpMethods.INITIALIZE,
            params = AcpJson.encodeToJsonElement(InitializeParams.serializer(), params),
        ) ?: throw IllegalStateException("ACP initialize 响应缺少 result 字段")

        val decoded = InitializeHandshakeValidator.decodeInitializeResultStrict(rawResult)
        if (!isCompatibleProtocol(decoded)) {
            throw IncompatibleAcpProtocolException(agentProtocolVersion = decoded.protocolVersion)
        }
        negotiatedInitResult = decoded
        return decoded
    }

    suspend fun authenticate(methodId: String) {
        val params = AuthenticateParams(methodId = methodId)
        connection.sendRequest(
            method = AcpMethods.AUTHENTICATE,
            params = AcpJson.encodeToJsonElement(AuthenticateParams.serializer(), params),
        )
    }

    suspend fun logout() {
        connection.sendRequest(
            method = AcpMethods.LOGOUT,
            params = JsonObject(emptyMap()),
        )
    }

    suspend fun newSession(
        cwd: String,
        mcpServers: List<McpHttpServerEndpoint> = emptyList(),
        additionalDirectories: List<String>? = null,
    ): NewSessionResult {
        val params = NewSessionParams(
            cwd = cwd,
            mcpServers = mcpServers,
            additionalDirectories = additionalDirectories?.takeIf {
                it.isNotEmpty() && negotiatedInitResult?.agentCapabilities?.sessionCapabilities?.additionalDirectories != null
            },
        )
        val raw = connection.sendRequest(
            method = AcpMethods.SESSION_NEW,
            params = AcpJson.encodeToJsonElement(NewSessionParams.serializer(), params),
        ) ?: throw IllegalStateException("ACP session/new 响应为空")
        val sessionId = raw.jsonObject["sessionId"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("ACP session/new 响应缺少 sessionId")
        val configOptions = SessionConfigParser.parseFromSessionResult(raw)
        return NewSessionResult(
            sessionId = sessionId,
            configOptions = configOptions,
        )
    }

    suspend fun loadSession(
        sessionId: String,
        cwd: String,
        mcpServers: List<McpHttpServerEndpoint> = emptyList(),
    ): List<SessionConfigOption> {
        val caps = negotiatedInitResult?.agentCapabilities
        check(caps == null || caps.supportsSessionLoad) {
            "当前 agy 版本不支持 session/load 历史会话恢复能力"
        }
        val params = LoadSessionParams(
            sessionId = sessionId,
            cwd = cwd,
            mcpServers = mcpServers,
        )
        val raw = connection.sendRequest(
            method = AcpMethods.SESSION_LOAD,
            params = AcpJson.encodeToJsonElement(LoadSessionParams.serializer(), params),
            timeoutMs = 60_000L,
        )
        return SessionConfigParser.parseFromSessionResult(raw)
    }

    suspend fun resumeSession(
        sessionId: String,
        cwd: String,
        mcpServers: List<McpHttpServerEndpoint> = emptyList(),
    ): List<SessionConfigOption> {
        val caps = negotiatedInitResult?.agentCapabilities
        check(caps != null && caps.supportsSessionResume) {
            "当前 agy 版本未声明 sessionCapabilities.resume"
        }
        val params = LoadSessionParams(
            sessionId = sessionId,
            cwd = cwd,
            mcpServers = mcpServers,
        )
        val raw = connection.sendRequest(
            method = AcpMethods.SESSION_RESUME,
            params = AcpJson.encodeToJsonElement(LoadSessionParams.serializer(), params),
        )
        return SessionConfigParser.parseFromSessionResult(raw)
    }

    suspend fun setConfigOption(
        sessionId: String,
        configId: String,
        value: String,
    ): List<SessionConfigOption> {
        if (configId == SessionConfigParser.LEGACY_MODEL_CONFIG_ID) {
            val params = SetModelParams(sessionId = sessionId, modelId = value)
            val raw = connection.sendRequest(
                method = AcpMethods.SESSION_SET_MODEL,
                params = AcpJson.encodeToJsonElement(SetModelParams.serializer(), params),
            )
            return SessionConfigParser.parseFromSessionResult(raw)
        }
        val params = SetConfigOptionParams(
            sessionId = sessionId,
            configId = configId,
            value = value,
        )
        val raw = connection.sendRequest(
            method = AcpMethods.SESSION_SET_CONFIG_OPTION,
            params = AcpJson.encodeToJsonElement(SetConfigOptionParams.serializer(), params),
        )
        return SessionConfigParser.parseFromSessionResult(raw)
    }

    suspend fun listSessions(
        cwd: String? = null,
        cursor: String? = null,
    ): ListSessionsResult {
        val caps = negotiatedInitResult?.agentCapabilities
        if (caps != null && !caps.supportsSessionList) {
            return ListSessionsResult(sessions = emptyList())
        }
        val params = ListSessionsParams(cwd = cwd, cursor = cursor)
        val raw = connection.sendRequest(
            method = AcpMethods.SESSION_LIST,
            params = AcpJson.encodeToJsonElement(ListSessionsParams.serializer(), params),
        ) ?: return ListSessionsResult(sessions = emptyList())
        return AcpJson.decodeFromJsonElement(ListSessionsResult.serializer(), raw)
    }

    suspend fun prompt(
        sessionId: String,
        contentBlocks: List<ContentBlock>,
    ): SessionPromptResult {
        require(contentBlocks.isNotEmpty()) { "发送内容不能为空" }
        val caps = negotiatedInitResult?.agentCapabilities
        if (caps != null && !caps.promptCapabilities.image && contentBlocks.any { it.type == "image" }) {
            throw IllegalArgumentException("当前 agy 版本不支持图片输入 (promptCapabilities.image == false)")
        }

        val params = SessionPromptParams(
            sessionId = sessionId,
            prompt = contentBlocks,
        )
        val raw = connection.sendStreamingPromptRequest(
            params = AcpJson.encodeToJsonElement(SessionPromptParams.serializer(), params),
        ) ?: return SessionPromptResult()
        return AcpJson.decodeFromJsonElement(SessionPromptResult.serializer(), raw)
    }

    suspend fun cancel(sessionId: String) {
        // Per ACP v1 Cancellation spec: respond cancelled to all pending permission requests immediately
        connection.cancelAllPendingPermissions()
        val params = SessionCancelParams(sessionId = sessionId)
        connection.sendNotification(
            method = AcpMethods.SESSION_CANCEL,
            params = AcpJson.encodeToJsonElement(SessionCancelParams.serializer(), params),
        )
    }
}
