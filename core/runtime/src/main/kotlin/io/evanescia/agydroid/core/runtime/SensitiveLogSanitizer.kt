package io.evanescia.agydroid.core.runtime

/**
 * Redacts sensitive tokens, OAuth authorization codes, Gemini API keys, bridge tokens,
 * and proxy credentials before writing diagnostics or displaying logs in UI.
 */
object SensitiveLogSanitizer {
    private val bearerRegex = Regex("""(?i)\b(Bearer\s+)[A-Za-z0-9._\-~+/]+=*""")
    private val proxyUserInfoRegex = Regex("""(?i)\b((?:https?|socks5h?|socks4a?)://)([^/\s:@]+:[^/\s@]+)@""")
    private val kvQueryOrEnvRegex = Regex(
        """(?i)\b(code|access_token|refresh_token|id_token|client_secret|api_key|apiKey|key|GEMINI_API_KEY|GOOGLE_API_KEY|THIRD_PARTY_API_KEY|AGY_OAUTH_BRIDGE_TOKEN)=([^&\s"'`]+)""",
    )
    private val jsonSecretFieldRegex = Regex(
        """(?i)"(code|access_token|refresh_token|id_token|client_secret|api_key|apiKey|geminiApiKey|thirdPartyApiKey|bridgeToken)"\s*:\s*"([^"]+)"""",
    )
    private val headerTokenRegex = Regex("""(?i)(X-Agy-Bridge-Token\s*:\s*|x-goog-api-key\s*:\s*)([^\r\n]+)""")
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
