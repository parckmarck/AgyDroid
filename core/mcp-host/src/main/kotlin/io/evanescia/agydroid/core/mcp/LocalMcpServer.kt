package io.evanescia.agydroid.core.mcp

import java.security.SecureRandom

/**
 * Host-resident MCP 2025-03-26 Streamable HTTP server bound strictly to `127.0.0.1`
 * at `/mcp/<secret-token>`, injected dynamically via ACP `session/new` / `session/load`.
 */
class LocalMcpServer(
    val securityGuard: HostSecurityGuard = HostSecurityGuard(),
) {
    val secretPathToken: String = generateSecretToken()

    fun buildEndpointUrl(port: Int): String = "http://127.0.0.1:$port/mcp/$secretPathToken"

    private fun generateSecretToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
