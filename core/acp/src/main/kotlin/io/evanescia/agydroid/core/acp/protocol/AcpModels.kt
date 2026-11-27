package io.evanescia.agydroid.core.acp.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalSerializationApi::class)
val AcpJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
}

// ==================== JSON-RPC 2.0 Framing ====================

@Serializable
data class JsonRpcRequest(
    val jsonrpc: String = "2.0",
    val id: Long,
    val method: String,
    val params: JsonElement? = null,
)

@Serializable
data class JsonRpcNotification(
    val jsonrpc: String = "2.0",
    val method: String,
    val params: JsonElement? = null,
)

@Serializable
data class JsonRpcResponse(
    val jsonrpc: String = "2.0",
    val id: Long? = null,
    val result: JsonElement? = null,
    val error: JsonRpcError? = null,
)

@Serializable
data class JsonRpcDynamicResponse(
    val jsonrpc: String = "2.0",
    val id: JsonElement,
    val result: JsonElement? = null,
    val error: JsonRpcError? = null,
)

@Serializable
data class JsonRpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

// ==================== Initialize & Capabilities ====================

@Serializable
data class FsCapabilities(
    val readTextFile: Boolean = false,
    val writeTextFile: Boolean = false,
)

@Serializable
data class ClientCapabilities(
    val fs: FsCapabilities = FsCapabilities(),
    val terminal: Boolean = false,
)

@Serializable
data class ClientInfo(
    val name: String = "AgyDroid",
    val version: String = "0.1.0",
)

@Serializable
data class InitializeParams(
    val protocolVersion: Int = AcpMethods.SUPPORTED_PROTOCOL_VERSION,
    val clientCapabilities: ClientCapabilities = ClientCapabilities(),
    val clientInfo: ClientInfo = ClientInfo(),
)

@Serializable
data class PromptCapabilities(
    val image: Boolean = false,
    val audio: Boolean = false,
    val embeddedContext: Boolean = false,
)

@Serializable
data class SessionCapabilities(
    val load: JsonElement? = null,
    val resume: JsonElement? = null,
    val list: JsonElement? = null,
    val close: JsonElement? = null,
    val additionalDirectories: JsonElement? = null,
)

@Serializable
data class McpCapabilities(
    val http: Boolean = false,
    val sse: Boolean = false,
)

@Serializable
data class AgentCapabilities(
    val loadSession: Boolean = false,
    val promptCapabilities: PromptCapabilities = PromptCapabilities(),
    val sessionCapabilities: SessionCapabilities = SessionCapabilities(),
    val mcpCapabilities: McpCapabilities = McpCapabilities(),
) {
    val supportsSessionLoad: Boolean
        get() = loadSession || sessionCapabilities.load != null

    val supportsSessionResume: Boolean
        get() = sessionCapabilities.resume != null

    val supportsSessionList: Boolean
        get() = sessionCapabilities.list != null

    val supportsSessionClose: Boolean
        get() = sessionCapabilities.close != null
}

@Serializable
data class AgentInfo(
    val name: String = "",
    val version: String = "",
)

@Serializable
data class AuthMethodDescriptor(
    val id: String,
    val name: String = "",
    val description: String? = null,
)

@Serializable
data class InitializeResult(
    val protocolVersion: Int,
    val agentCapabilities: AgentCapabilities = AgentCapabilities(),
    val agentInfo: AgentInfo = AgentInfo(),
    val authMethods: List<AuthMethodDescriptor> = emptyList(),
)

// ==================== MCP & Session Setup / List ====================

@Serializable
data class McpHttpHeader(
    val name: String,
    val value: String,
)

@Serializable
data class McpHttpServerEndpoint(
    val name: String,
    val type: String = "http",
    val url: String,
    val headers: List<McpHttpHeader> = emptyList(),
)

@Serializable
data class AuthenticateParams(
    val methodId: String,
)

@Serializable
data class SessionConfigSelectItem(
    val value: String,
    val name: String,
    val description: String? = null,
    val groupName: String? = null,
)

@Serializable
data class SessionConfigOption(
    val id: String,
    val name: String,
    val description: String? = null,
    val category: String? = null,
    val type: String = "select",
    val currentValue: String = "",
    val options: List<SessionConfigSelectItem> = emptyList(),
)

@Serializable
data class SetConfigOptionParams(
    val sessionId: String,
    val configId: String,
    val value: String,
)

@Serializable
data class SetModelParams(
    val sessionId: String,
    val modelId: String,
)

object SessionConfigParser {
    const val LEGACY_MODEL_CONFIG_ID = "__acp_legacy_model__"

    fun parseFromSessionResult(resultElem: JsonElement?): List<SessionConfigOption> {
        val obj = resultElem as? JsonObject ?: return emptyList()
        val parsed = parseConfigOptions(obj["configOptions"]).toMutableList()
        val hasModelOption = parsed.any { opt ->
            opt.category == "model" || opt.id.equals("model", ignoreCase = true)
        }
        if (!hasModelOption) {
            parseLegacyModelsBlock(obj["models"])?.let { parsed.add(0, it) }
        }
        return parsed
    }

    fun parseConfigOptions(arrayElem: JsonElement?): List<SessionConfigOption> {
        val arr = arrayElem as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { id } ?: id
            val description = obj["description"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
            val category = obj["category"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
            val type = obj["type"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull ?: "select"
            val currentValue = when (val cur = obj["currentValue"]) {
                is JsonPrimitive -> cur.contentOrNull.orEmpty()
                else -> ""
            }
            val selectItems = parseSelectOptions(obj["options"])
            SessionConfigOption(
                id = id,
                name = name,
                description = description,
                category = category,
                type = type,
                currentValue = currentValue,
                options = selectItems,
            )
        }
    }

    private fun parseSelectOptions(optionsElem: JsonElement?): List<SessionConfigSelectItem> {
        val arr = optionsElem as? JsonArray ?: return emptyList()
        val result = ArrayList<SessionConfigSelectItem>()
        for (elem in arr) {
            val obj = elem as? JsonObject ?: continue
            val nestedGroupOptions = obj["options"] as? JsonArray
            if (nestedGroupOptions != null) {
                val grpLabel = obj["name"]?.jsonPrimitive?.contentOrNull
                    ?: obj["group"]?.jsonPrimitive?.contentOrNull
                for (sub in nestedGroupOptions) {
                    val subObj = sub as? JsonObject ?: continue
                    val v = subObj["value"]?.jsonPrimitive?.contentOrNull ?: continue
                    val n = subObj["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { v } ?: v
                    val d = subObj["description"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    result.add(
                        SessionConfigSelectItem(
                            value = v,
                            name = n,
                            description = d,
                            groupName = grpLabel,
                        ),
                    )
                }
            } else {
                val v = obj["value"]?.jsonPrimitive?.contentOrNull ?: continue
                val n = obj["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { v } ?: v
                val d = obj["description"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                result.add(
                    SessionConfigSelectItem(
                        value = v,
                        name = n,
                        description = d,
                    ),
                )
            }
        }
        return result
    }

    private fun parseLegacyModelsBlock(modelsElem: JsonElement?): SessionConfigOption? {
        val obj = modelsElem as? JsonObject ?: return null
        val currentId = obj["currentModelId"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull.orEmpty()
        val availArr = obj["availableModels"] as? JsonArray ?: JsonArray(emptyList())
        val items = availArr.mapNotNull { item ->
            val m = item as? JsonObject ?: return@mapNotNull null
            val id = m["modelId"]?.jsonPrimitive?.contentOrNull
                ?: m["id"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            val name = m["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { id } ?: id
            val desc = m["description"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
            SessionConfigSelectItem(value = id, name = name, description = desc)
        }
        if (currentId.isBlank() && items.isEmpty()) return null
        return SessionConfigOption(
            id = LEGACY_MODEL_CONFIG_ID,
            name = "模型",
            category = "model",
            type = "select",
            currentValue = currentId,
            options = items,
        )
    }
}

@Serializable
data class NewSessionParams(
    val cwd: String,
    val mcpServers: List<McpHttpServerEndpoint> = emptyList(),
    val additionalDirectories: List<String>? = null,
)

@Serializable
data class NewSessionResult(
    val sessionId: String,
    val configOptions: List<SessionConfigOption> = emptyList(),
)

@Serializable
data class LoadSessionParams(
    val sessionId: String,
    val cwd: String,
    val mcpServers: List<McpHttpServerEndpoint> = emptyList(),
    val additionalDirectories: List<String>? = null,
)

@Serializable
data class ListSessionsParams(
    val cwd: String? = null,
    val cursor: String? = null,
)

@Serializable
data class SessionInfoItem(
    val sessionId: String,
    val cwd: String = "",
    val title: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class ListSessionsResult(
    val sessions: List<SessionInfoItem> = emptyList(),
    val nextCursor: String? = null,
)

@Serializable
data class SessionCancelParams(
    val sessionId: String,
)

// ==================== Content Blocks & Prompt ====================

@Serializable
data class ContentBlock(
    val type: String,
    val text: String? = null,
    val mimeType: String? = null,
    val data: String? = null,
    val uri: String? = null,
    val name: String? = null,
) {
    companion object {
        fun text(text: String): ContentBlock = ContentBlock(
            type = "text",
            text = text,
        )

        fun image(base64Data: String, mimeType: String = "image/jpeg"): ContentBlock = ContentBlock(
            type = "image",
            mimeType = mimeType,
            data = base64Data,
        )
    }
}

@Serializable
data class SessionPromptParams(
    val sessionId: String,
    val prompt: List<ContentBlock>,
)

@Serializable
data class SessionPromptResult(
    val stopReason: String = STOP_END_TURN,
) {
    companion object {
        const val STOP_END_TURN = "end_turn"
        const val STOP_MAX_TOKENS = "max_tokens"
        const val STOP_MAX_TURN_REQUESTS = "max_turn_requests"
        const val STOP_REFUSAL = "refusal"
        const val STOP_CANCELLED = "cancelled"
    }
}

// ==================== Tool Calls & Permission Requests ====================

@Serializable
data class ToolCallLocation(
    val path: String,
    val line: Int? = null,
)

@Serializable
data class PermissionOption(
    val optionId: String,
    val name: String,
    val kind: String = "other",
)

@Serializable
data class PermissionToolCallDescriptor(
    val toolCallId: String,
    val title: String? = null,
    val name: String? = null,
    val kind: String? = null,
    val status: String? = null,
    val locations: List<ToolCallLocation> = emptyList(),
    val rawInput: JsonElement? = null,
    val content: JsonArray? = null,
)

@Serializable
data class RequestPermissionParams(
    val sessionId: String,
    val toolCall: PermissionToolCallDescriptor,
    val options: List<PermissionOption> = emptyList(),
)

@Serializable
data class PermissionOutcomePayload(
    val outcome: String,
    val optionId: String? = null,
)

@Serializable
data class RequestPermissionResult(
    val outcome: PermissionOutcomePayload,
) {
    companion object {
        fun selected(optionId: String): RequestPermissionResult =
            RequestPermissionResult(
                outcome = PermissionOutcomePayload(outcome = "selected", optionId = optionId),
            )

        fun cancelled(): RequestPermissionResult =
            RequestPermissionResult(
                outcome = PermissionOutcomePayload(outcome = "cancelled"),
            )
    }
}

// ==================== Fault-Tolerant SessionUpdate Parser ====================

@Serializable
data class PlanEntryItem(
    val content: String,
    val priority: String = "medium",
    val status: String = "pending",
)

/**
 * Fault-tolerant parsed representation of `session/update` notifications.
 * Unknown `sessionUpdate` subtypes are safely captured as [Unknown] without ever crashing.
 */
sealed interface ParsedSessionUpdate {
    val sessionId: String

    data class UserMessageChunk(
        override val sessionId: String,
        val messageId: String?,
        val content: ContentBlock,
    ) : ParsedSessionUpdate

    data class AgentMessageChunk(
        override val sessionId: String,
        val messageId: String?,
        val content: ContentBlock,
    ) : ParsedSessionUpdate

    data class AgentThoughtChunk(
        override val sessionId: String,
        val messageId: String?,
        val text: String,
    ) : ParsedSessionUpdate

    data class ToolCallCreated(
        override val sessionId: String,
        val toolCallId: String,
        val title: String,
        val name: String?,
        val kind: String,
        val status: String,
        val locations: List<ToolCallLocation>,
        val detailText: String?,
    ) : ParsedSessionUpdate

    data class ToolCallUpdated(
        override val sessionId: String,
        val toolCallId: String,
        val title: String?,
        val name: String?,
        val kind: String?,
        val status: String?,
        val locations: List<ToolCallLocation>?,
        val detailText: String?,
    ) : ParsedSessionUpdate

    data class PlanUpdated(
        override val sessionId: String,
        val entries: List<PlanEntryItem>,
    ) : ParsedSessionUpdate

    data class SessionInfoUpdated(
        override val sessionId: String,
        val title: String?,
        val updatedAt: String?,
    ) : ParsedSessionUpdate

    data class NoticeEmitted(
        override val sessionId: String,
        val severity: String,
        val title: String,
        val description: String?,
    ) : ParsedSessionUpdate

    data class ConfigOptionsUpdated(
        override val sessionId: String,
        val configOptions: List<SessionConfigOption>,
    ) : ParsedSessionUpdate

    data class Unknown(
        override val sessionId: String,
        val variantName: String,
        val rawUpdate: JsonObject,
    ) : ParsedSessionUpdate
}

object SessionUpdateParser {
    fun parse(paramsElement: JsonElement?): ParsedSessionUpdate? {
        val paramsObj = paramsElement as? JsonObject ?: return null
        val sessionId = paramsObj["sessionId"]?.jsonPrimitive?.contentOrNull ?: return null
        val updateObj = paramsObj["update"] as? JsonObject ?: return null
        val variant = updateObj["sessionUpdate"]?.jsonPrimitive?.contentOrNull ?: "unknown"

        return runCatching {
            when (variant) {
                "user_message_chunk" -> {
                    val contentElem = updateObj["content"] ?: return@runCatching null
                    val block = AcpJson.decodeFromJsonElement(ContentBlock.serializer(), contentElem)
                    ParsedSessionUpdate.UserMessageChunk(
                        sessionId = sessionId,
                        messageId = updateObj["messageId"]?.jsonPrimitive?.contentOrNull,
                        content = block,
                    )
                }

                "agent_message_chunk" -> {
                    val contentElem = updateObj["content"] ?: return@runCatching null
                    val block = AcpJson.decodeFromJsonElement(ContentBlock.serializer(), contentElem)
                    ParsedSessionUpdate.AgentMessageChunk(
                        sessionId = sessionId,
                        messageId = updateObj["messageId"]?.jsonPrimitive?.contentOrNull,
                        content = block,
                    )
                }

                "agent_thought_chunk" -> {
                    val text = extractChunkText(updateObj["content"]) ?: updateObj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    ParsedSessionUpdate.AgentThoughtChunk(
                        sessionId = sessionId,
                        messageId = updateObj["messageId"]?.jsonPrimitive?.contentOrNull,
                        text = text,
                    )
                }

                "tool_call" -> {
                    val toolCallId = updateObj["toolCallId"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                    val title = updateObj["title"]?.jsonPrimitive?.contentOrNull ?: toolCallId
                    val name = updateObj["name"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    val kind = updateObj["kind"]?.jsonPrimitive?.contentOrNull ?: "other"
                    val status = updateObj["status"]?.jsonPrimitive?.contentOrNull ?: "pending"
                    val locations = parseLocations(updateObj["locations"]) ?: emptyList()
                    val detail = extractToolDetailText(updateObj["content"], updateObj["rawInput"], updateObj["rawOutput"])
                    ParsedSessionUpdate.ToolCallCreated(
                        sessionId = sessionId,
                        toolCallId = toolCallId,
                        title = title,
                        name = name,
                        kind = kind,
                        status = status,
                        locations = locations,
                        detailText = detail,
                    )
                }

                "tool_call_update" -> {
                    val toolCallId = updateObj["toolCallId"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                    val title = updateObj["title"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    val name = updateObj["name"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    val kind = updateObj["kind"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    val status = updateObj["status"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    val locations = parseLocations(updateObj["locations"])
                    val detail = extractToolDetailText(updateObj["content"], updateObj["rawInput"], updateObj["rawOutput"])
                    ParsedSessionUpdate.ToolCallUpdated(
                        sessionId = sessionId,
                        toolCallId = toolCallId,
                        title = title,
                        name = name,
                        kind = kind,
                        status = status,
                        locations = locations,
                        detailText = detail,
                    )
                }

                "plan" -> {
                    val entriesArr = updateObj["entries"] as? JsonArray ?: JsonArray(emptyList())
                    val entries = entriesArr.mapNotNull { elem ->
                        runCatching { AcpJson.decodeFromJsonElement(PlanEntryItem.serializer(), elem) }.getOrNull()
                    }
                    ParsedSessionUpdate.PlanUpdated(sessionId = sessionId, entries = entries)
                }

                "session_info_update" -> {
                    ParsedSessionUpdate.SessionInfoUpdated(
                        sessionId = sessionId,
                        title = updateObj["title"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull,
                        updatedAt = updateObj["updatedAt"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull,
                    )
                }

                "notice" -> {
                    ParsedSessionUpdate.NoticeEmitted(
                        sessionId = sessionId,
                        severity = updateObj["severity"]?.jsonPrimitive?.contentOrNull ?: "info",
                        title = updateObj["title"]?.jsonPrimitive?.contentOrNull ?: "提示",
                        description = updateObj["description"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull,
                    )
                }

                "config_option_update", "config_options_update" -> {
                    val options = SessionConfigParser.parseConfigOptions(updateObj["configOptions"])
                    ParsedSessionUpdate.ConfigOptionsUpdated(
                        sessionId = sessionId,
                        configOptions = options,
                    )
                }

                else -> ParsedSessionUpdate.Unknown(
                    sessionId = sessionId,
                    variantName = variant,
                    rawUpdate = updateObj,
                )
            }
        }.getOrElse {
            ParsedSessionUpdate.Unknown(
                sessionId = sessionId,
                variantName = variant,
                rawUpdate = updateObj,
            )
        } ?: ParsedSessionUpdate.Unknown(
            sessionId = sessionId,
            variantName = variant,
            rawUpdate = updateObj,
        )
    }

    private fun extractChunkText(contentElem: JsonElement?): String? {
        val obj = contentElem as? JsonObject ?: return (contentElem as? JsonPrimitive)?.contentOrNull
        return obj["text"]?.jsonPrimitive?.contentOrNull
    }

    private fun parseLocations(locationsElem: JsonElement?): List<ToolCallLocation>? {
        val arr = locationsElem as? JsonArray ?: return null
        return arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val path = o["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val line = o["line"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull
            ToolCallLocation(path = path, line = line)
        }
    }

    fun extractToolDetailText(
        contentElem: JsonElement?,
        rawInputElem: JsonElement? = null,
        rawOutputElem: JsonElement? = null,
    ): String? {
        val parts = ArrayList<String>()
        if (rawInputElem != null && rawInputElem !is JsonNull) {
            val rawStr = formatCompactJsonPreview(rawInputElem)
            if (rawStr.isNotBlank()) parts.add("参数: $rawStr")
        }
        val contentArr = contentElem as? JsonArray
        if (contentArr != null) {
            for (item in contentArr) {
                val obj = item as? JsonObject ?: continue
                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "content" -> {
                        val innerText = (obj["content"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
                        if (!innerText.isNullOrBlank()) parts.add(innerText.trim())
                    }
                    "diff" -> {
                        val path = obj["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val newText = obj["newText"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        parts.add("文件变更: $path (${newText.lines().size} 行)")
                    }
                    "terminal" -> {
                        val termId = obj["terminalId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (termId.isNotBlank()) parts.add("终端任务: $termId")
                    }
                }
            }
        }
        if (parts.isEmpty() && rawOutputElem != null && rawOutputElem !is JsonNull) {
            val outStr = formatCompactJsonPreview(rawOutputElem)
            if (outStr.isNotBlank()) parts.add(outStr)
        }
        return parts.joinToString("\n").takeIf { it.isNotBlank() }?.take(1200)
    }

    fun formatCompactJsonPreview(elem: JsonElement): String =
        when (elem) {
            is JsonPrimitive -> elem.contentOrNull.orEmpty()
            is JsonObject -> {
                elem["command"]?.jsonPrimitive?.contentOrNull
                    ?: elem["CommandLine"]?.jsonPrimitive?.contentOrNull
                    ?: elem["path"]?.jsonPrimitive?.contentOrNull
                    ?: elem.toString().take(400)
            }
            else -> elem.toString().take(400)
        }

    fun isTruthyCapability(elem: JsonElement?): Boolean =
        when (elem) {
            null, is JsonNull -> false
            is JsonPrimitive -> elem.booleanOrNull ?: true
            else -> true
        }
}
