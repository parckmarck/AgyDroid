package io.evanescia.agydroid.core.acp.protocol

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException

/**
 * Single authoritative validator and decoder for ACP `initialize` responses, shared between
 * live chat sessions (`AcpClient.initialize`) and binary health / rollback guards (`AgyBinaryManager`).
 */
object InitializeHandshakeValidator {

    private val STRICT_INTEGER_PATTERN = Regex("^-?(0|[1-9][0-9]*)$")

    /**
     * Decodes a raw `result` [JsonElement] into [InitializeResult] using [AcpJson], verifying
     * strict integer `protocolVersion` formatting. Does NOT enforce version compatibility so
     * `AcpClient` can throw `IncompatibleAcpProtocolException` with the reported version.
     */
    fun decodeInitializeResultStrict(rawResult: JsonElement): InitializeResult {
        val resObj = rawResult as? JsonObject
            ?: throw IOException("ACP initialize 响应缺少对象类型的 result 字段")
        val protoElem = resObj["protocolVersion"] as? JsonPrimitive
            ?: throw IOException("ACP initialize result 缺少 protocolVersion 字段")
        if (protoElem.isString || !STRICT_INTEGER_PATTERN.matches(protoElem.content)) {
            throw IOException("ACP initialize result.protocolVersion 必须为整数类型，实际为：$protoElem")
        }
        return AcpJson.decodeFromJsonElement(InitializeResult.serializer(), resObj)
    }

    /**
     * Parses a single NDJSON stdout line from `agy acp --stdio` and validates that:
     * 1. It is a syntactically valid JSON-RPC 2.0 object without duplicate keys in any object scope;
     * 2. If `id` is absent or does not match [expectedRequestId] as a strict JSON integer, returns `null`;
     * 3. For the matching [expectedRequestId], `jsonrpc == "2.0"`, `method` is absent, `error` is
     *    absent or `null`, `result` decodes cleanly via [InitializeResult.serializer], and
     *    `protocolVersion == expectedProtocolVersion`. Any violation on the matching ID throws [IOException].
     */
    fun parseStrictInitializeResponseLine(
        rawLine: String,
        expectedRequestId: Long = 1L,
    ): InitializeResult? {
        val trimmed = rawLine.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        val root = runCatching { AcpJson.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject ?: return null
        if (hasDuplicateJsonObjectKeys(trimmed)) {
            throw IOException("ACP initialize 响应包含非法的重复 JSON 对象键")
        }

        val idElem = root["id"] as? JsonPrimitive ?: return null
        if (idElem.isString || !STRICT_INTEGER_PATTERN.matches(idElem.content)) return null
        val responseId = idElem.content.toLongOrNull() ?: return null
        if (responseId != expectedRequestId) return null

        val verElem = root["jsonrpc"] as? JsonPrimitive
        if (verElem == null || !verElem.isString || verElem.content != "2.0") {
            throw IOException("ACP initialize 响应缺少有效的 jsonrpc == \"2.0\" 字段")
        }
        if ("method" in root) {
            throw IOException("ACP initialize 响应非法包含请求/通知专用的 method 字段")
        }
        val errElem = root["error"]
        if (errElem != null && errElem !is JsonNull) {
            throw IOException("ACP initialize 返回错误：$errElem")
        }
        val rawResult = root["result"]
            ?: throw IOException("ACP initialize 响应缺少 result 字段")
        return try {
            decodeInitializeResultStrict(rawResult)
        } catch (err: Throwable) {
            if (err is IOException) throw err
            throw IOException("ACP initialize result 无法解码为 InitializeResult：${err.message}", err)
        }
    }

    internal fun hasDuplicateJsonObjectKeys(validJson: String): Boolean {
        data class Scope(val isObject: Boolean, val keys: HashSet<String> = HashSet())
        val stack = ArrayDeque<Scope>()
        var i = 0
        val n = validJson.length
        while (i < n) {
            when (validJson[i]) {
                '{' -> {
                    stack.addLast(Scope(isObject = true))
                    i++
                }
                '[' -> {
                    stack.addLast(Scope(isObject = false))
                    i++
                }
                '}', ']' -> {
                    if (stack.isNotEmpty()) stack.removeLast()
                    i++
                }
                '"' -> {
                    val decodedKey = StringBuilder()
                    i++
                    while (i < n) {
                        val ch = validJson[i]
                        if (ch == '"') {
                            i++
                            break
                        }
                        if (ch == '\\' && i + 1 < n) {
                            val esc = validJson[i + 1]
                            if (esc == 'u' && i + 5 < n) {
                                val hex = validJson.substring(i + 2, i + 6)
                                val code = hex.toIntOrNull(16)
                                if (code != null) {
                                    decodedKey.append(code.toChar())
                                    i += 6
                                    continue
                                }
                            }
                            when (esc) {
                                '"', '\\', '/' -> decodedKey.append(esc)
                                'b' -> decodedKey.append('\b')
                                'f' -> decodedKey.append('\u000C')
                                'n' -> decodedKey.append('\n')
                                'r' -> decodedKey.append('\r')
                                't' -> decodedKey.append('\t')
                                else -> decodedKey.append(ch).append(esc)
                            }
                            i += 2
                        } else {
                            decodedKey.append(ch)
                            i++
                        }
                    }
                    while (i < n && validJson[i].isWhitespace()) i++
                    if (i < n && validJson[i] == ':' && stack.lastOrNull()?.isObject == true) {
                        if (!stack.last().keys.add(decodedKey.toString())) {
                            return true
                        }
                        i++
                    }
                }
                else -> i++
            }
        }
        return false
    }
}
