package io.evanescia.agydroid.core.runtime

/**
 * Redacts sensitive tokens, OAuth authorization codes, Gemini API keys, bridge tokens,
 * V2 MCP Streamable HTTP secret path/session tokens, and proxy credentials before writing
 * diagnostics or displaying logs in UI.
 */
object SensitiveLogSanitizer {
    private val bearerRegex = Regex("""(?i)\b(Bearer\s+)[A-Za-z0-9._\-~+/]+=*""")
    private val proxyUserInfoRegex = Regex("""(?i)\b((?:https?|socks(?:5h?|4a?)?)://)[^/\s?#@]*@""")
    private val mcpSecretPathRegex = Regex("""(?i)(/mcp/)[0-9a-f]{16,}\b""")
    private val kvQueryOrEnvRegex = Regex(
        """(?i)\b(code|token|secret|password|access_token|refresh_token|id_token|client_secret|api_key|apiKey|key|GEMINI_API_KEY|GOOGLE_API_KEY|THIRD_PARTY_API_KEY|AGY_OAUTH_BRIDGE_TOKEN)=([^&\s"'`]+)""",
    )
    // Possessive repetition keeps long values off the call stack. A log line can end mid-string.
    private val jsonSecretFieldRegex = Regex(
        """(?i)"(token|key|secret|password|authorization|code|access_?token|refresh_?token|id_?token|client_?secret|api_key|apiKey|geminiApiKey|thirdPartyApiKey|bridgeToken|secretPathToken|bearerToken)"\s*:\s*"(?:\\[^\r\n]|[^"\\\r\n])*+"?""",
    )
    private val headerTokenRegex = Regex(
        """(?i)\b((?:X-Agy-Bridge-Token|x-goog-api-key|X-API-Key|Mcp-Session-Id|Authorization|Proxy-Authorization)[ \t]*:[ \t]*)[^\r\n]+""",
    )
    private val googleApiKeyLiteralRegex = Regex("""\bAIza[0-9A-Za-z\-_]{16,}\b""")
    private val openAiLikeKeyRegex = Regex("""\bsk-[A-Za-z0-9_\-]{12,}\b""")
    private val localBridgeTokenRegex = Regex("""\bagydroid-bridge-[0-9a-f]{16,}\b""")
    private val googleAccessTokenRegex = Regex("""\bya29\.[0-9A-Za-z\-_.]+\b""")
    private val googleRefreshTokenRegex = Regex("""1//[0-9A-Za-z\-_]{16,}""")

    fun redact(raw: String): String {
        if (raw.isEmpty()) return raw
        var result = raw
        result = bearerRegex.replace(result, "$1[REDACTED]")
        result = proxyUserInfoRegex.replace(result, "$1[REDACTED]@")
        result = mcpSecretPathRegex.replace(result, "$1[REDACTED]")
        result = kvQueryOrEnvRegex.replace(result, "$1=[REDACTED]")
        result = jsonSecretFieldRegex.replace(result, "\"$1\":\"[REDACTED]\"")
        result = headerTokenRegex.replace(result, "$1[REDACTED]")
        result = googleApiKeyLiteralRegex.replace(result, "AIza[REDACTED]")
        result = openAiLikeKeyRegex.replace(result, "sk-[REDACTED]")
        result = localBridgeTokenRegex.replace(result, "agydroid-bridge-[REDACTED]")
        result = googleAccessTokenRegex.replace(result, "ya29.[REDACTED]")
        result = googleRefreshTokenRegex.replace(result, "1//[REDACTED]")
        return result
    }
}
