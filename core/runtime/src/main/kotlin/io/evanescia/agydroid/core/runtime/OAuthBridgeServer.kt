package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Loopback `127.0.0.1` OAuth bridge authenticated by a single-use CSPRNG token (`X-Agy-Bridge-Token`)
 * and manual `http://127.0.0.1:<port>/callback?...` direct loopback replay capability.
 *
 * Security invariants:
 * 1. Binds strictly to `127.0.0.1` on an ephemeral OS-assigned port (`0`);
 * 2. Requires constant-time verification of `X-Agy-Bridge-Token` and consumes the token on first valid URL report;
 * 3. Manual callback URL replay strictly permits `http://127.0.0.1` or `http://localhost` with valid OAuth query params,
 *    preventing SSRF against external hosts or mismatched ports.
 */
class OAuthBridgeServer(
    private val loopbackClient: OkHttpClient = OkHttpProxyFactory.buildLoopbackDirectClient(timeoutSeconds = 10L),
    private val allowHttpAuthUrlForTesting: Boolean = false,
) {
    data class OAuthUrlPayload(
        val authUrl: String,
        val expectedCallbackPort: Int?,
        val expectedState: String?,
        val usesRemoteCodeCallback: Boolean = false,
    )

    data class BridgeSession(
        val port: Int,
        val token: String,
        internal val tokenConsumed: AtomicBoolean = AtomicBoolean(false),
        internal val latestPayload: AtomicReference<OAuthUrlPayload?> = AtomicReference(null),
    ) {
        fun isTokenConsumed(): Boolean = tokenConsumed.get()
        fun reportedPayload(): OAuthUrlPayload? = latestPayload.get()
    }

    data class ValidatedCallbackUrl(
        val normalizedLoopbackUrl: String,
        val port: Int,
        val hasAuthCode: Boolean,
        val hasAuthError: Boolean,
    )

    data class CallbackReplayResult(
        val success: Boolean,
        val httpStatusCode: Int,
        val message: String,
    )

    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var activeSession: BridgeSession? = null
    private var acceptThread: Thread? = null

    fun currentSession(): BridgeSession? = synchronized(lock) { activeSession }

    fun generateSingleUseToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun verifyToken(expectedToken: String, providedToken: String?): Boolean {
        if (expectedToken.isBlank() || providedToken.isNullOrBlank()) return false
        if (expectedToken.length != providedToken.length) return false
        var diff = 0
        for (i in expectedToken.indices) {
            diff = diff or (expectedToken[i].code xor providedToken[i].code)
        }
        return diff == 0
    }

    fun startSession(
        onAuthUrlReceived: ((OAuthUrlPayload) -> Unit)? = null,
    ): BridgeSession = synchronized(lock) {
        stopInternal()
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val token = generateSingleUseToken()
        val session = BridgeSession(
            port = socket.localPort,
            token = token,
        )
        serverSocket = socket
        activeSession = session

        val worker = Thread(
            {
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: IOException) {
                        continue
                    }
                    Thread(
                        { handleClientConnection(client, session, onAuthUrlReceived) },
                        "agydroid-oauth-bridge-conn",
                    ).apply { isDaemon = true; start() }
                }
            },
            "agydroid-oauth-bridge-accept-${session.port}",
        ).apply {
            isDaemon = true
            start()
        }
        acceptThread = worker
        session
    }

    fun stop() = synchronized(lock) {
        stopInternal()
    }

    private fun stopInternal() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeSession = null
        acceptThread = null
    }

    /**
     * Validates a user-pasted `http://127.0.0.1:<port>/callback?...` URL before replaying it locally.
     */
    fun validateManualCallbackUrl(
        rawUrl: String,
        activeBridgePort: Int? = currentSession()?.port,
        expectedCallbackPort: Int? = currentSession()?.reportedPayload()?.expectedCallbackPort,
    ): ValidatedCallbackUrl {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "请粘贴浏览器地址栏中完整的 http://127.0.0.1:... 回调链接" }

        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("回调链接格式无法解析，请确认复制完整链接", e)
        }

        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http") {
            throw SecurityException("本地 OAuth 回调重放仅允许 http://127.0.0.1 或 http://localhost 链接")
        }

        val host = uri.host?.lowercase().orEmpty()
        if (host != "127.0.0.1" && host != "localhost") {
            throw SecurityException("已拦截非本地回环主机 ($host)：仅允许访问 127.0.0.1 / localhost")
        }

        val port = uri.port
        if (port !in 1024..65535) {
            throw IllegalArgumentException("回调链接缺少有效本地监听端口 (1024-65535)")
        }
        if (activeBridgePort != null && port == activeBridgePort) {
            throw IllegalArgumentException("端口 $port 为内部 URL 桥接端口而非 OAuth 回调端口，请粘贴浏览器跳转后的回调地址")
        }
        if (expectedCallbackPort != null && port != expectedCallbackPort) {
            throw IllegalArgumentException(
                "粘贴的回调端口 ($port) 与当前登录会话监听端口 ($expectedCallbackPort) 不匹配，可能是已失效的旧链接",
            )
        }

        val rawQuery = uri.rawQuery.orEmpty()
        val params = parseQueryMap(rawQuery)
        val hasCode = !params["code"].isNullOrBlank()
        val hasError = !params["error"].isNullOrBlank()
        if (!hasCode && !hasError) {
            throw IllegalArgumentException("回调链接缺少 OAuth 授权参数 (code=...)")
        }

        val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val normalizedUrl = "http://127.0.0.1:$port$rawPath?$rawQuery"
        return ValidatedCallbackUrl(
            normalizedLoopbackUrl = normalizedUrl,
            port = port,
            hasAuthCode = hasCode,
            hasAuthError = hasError,
        )
    }

    /**
     * Replays the validated callback URL directly against `127.0.0.1:<port>` bypassing all proxies.
     */
    suspend fun replayManualCallbackUrl(
        rawCallbackUrl: String,
        expectedCallbackPort: Int? = currentSession()?.reportedPayload()?.expectedCallbackPort,
    ): CallbackReplayResult = withContext(Dispatchers.IO) {
        val validated = validateManualCallbackUrl(
            rawUrl = rawCallbackUrl,
            activeBridgePort = currentSession()?.port,
            expectedCallbackPort = expectedCallbackPort,
        )

        val request = Request.Builder()
            .url(validated.normalizedLoopbackUrl)
            .get()
            .header("User-Agent", "AgyDroid-LoopbackReplay/1.0")
            .build()

        runCatching {
            loopbackClient.newCall(request).execute().use { resp ->
                val code = resp.code
                val ok = code in 200..399
                CallbackReplayResult(
                    success = ok,
                    httpStatusCode = code,
                    message = if (ok) {
                        "本地回调重放已送达 (HTTP $code)，正在等待 agy 完成凭据落盘..."
                    } else {
                        "本地回调返回 HTTP $code，请确认登录会话尚未超时退出。"
                    },
                )
            }
        }.getOrElse { err ->
            CallbackReplayResult(
                success = false,
                httpStatusCode = -1,
                message = "连接本地登录监听端口 (127.0.0.1:${validated.port}) 失败：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}",
            )
        }
    }

    private fun handleClientConnection(
        socket: Socket,
        session: BridgeSession,
        onAuthUrlReceived: ((OAuthUrlPayload) -> Unit)?,
    ) {
        socket.use { client ->
            client.soTimeout = 5_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()

            val requestLine = readAsciiHeaderLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeHttpResponse(output, 400, "Bad Request", "malformed request line")
                return
            }
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiHeaderLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (method == "GET" && path == "/healthz") {
                writeHttpResponse(output, 200, "OK", "ok")
                return
            }

            if (method != "POST" || path != "/open-url") {
                writeHttpResponse(output, 404, "Not Found", "not found")
                return
            }

            val providedToken = headers[HEADER_BRIDGE_TOKEN.lowercase()]
            if (!verifyToken(session.token, providedToken)) {
                writeHttpResponse(output, 401, "Unauthorized", "invalid bridge token")
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength <= 0 || contentLength > MAX_URL_BODY_BYTES) {
                writeHttpResponse(output, 400, "Bad Request", "invalid content-length")
                return
            }

            val bodyBytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val n = input.read(bodyBytes, offset, contentLength - offset)
                if (n < 0) break
                offset += n
            }
            if (offset != contentLength) {
                writeHttpResponse(output, 400, "Bad Request", "truncated body")
                return
            }

            val targetUrl = String(bodyBytes, StandardCharsets.UTF_8).trim()
            val payload = runCatching { parseAndValidateOutboundAuthUrl(targetUrl) }.getOrElse { err ->
                writeHttpResponse(output, 400, "Bad Request", err.message ?: "invalid url")
                return
            }

            // Enforce single-use token consumption ONLY once a valid outbound URL is accepted
            if (!session.tokenConsumed.compareAndSet(false, true)) {
                writeHttpResponse(output, 403, "Forbidden", "single-use bridge token already consumed")
                return
            }

            session.latestPayload.set(payload)
            writeHttpResponse(output, 200, "OK", "accepted")
            onAuthUrlReceived?.invoke(payload)
        }
    }

    internal fun parseAndValidateOutboundAuthUrl(rawUrl: String): OAuthUrlPayload {
        val uri = URI(rawUrl.trim())
        val scheme = uri.scheme?.lowercase().orEmpty()
        val allowedHttpTest = allowHttpAuthUrlForTesting &&
            scheme == "http" &&
            OkHttpProxyFactory.isLoopbackHost(uri.host)
        if (scheme != "https" && !allowedHttpTest) {
            throw SecurityException("Rejected non-HTTPS OAuth authorization URL")
        }

        val queryParams = parseQueryMap(uri.rawQuery.orEmpty())
        val redirectUriRaw = queryParams["redirect_uri"]
        var remoteCodeCallback = false
        val expectedCallbackPort = redirectUriRaw?.let { redir ->
            runCatching {
                val rUri = URI(redir)
                if (OkHttpProxyFactory.isLoopbackHost(rUri.host) && rUri.port in 1024..65535) {
                    rUri.port
                } else {
                    if (rUri.scheme.equals("https", ignoreCase = true)) {
                        remoteCodeCallback = true
                    }
                    null
                }
            }.getOrNull()
        }
        val state = queryParams["state"]
        return OAuthUrlPayload(
            authUrl = rawUrl.trim(),
            expectedCallbackPort = expectedCallbackPort,
            expectedState = state,
            usesRemoteCodeCallback = remoteCodeCallback,
        )
    }

    companion object {
        const val HEADER_BRIDGE_TOKEN = "X-Agy-Bridge-Token"
        private const val MAX_URL_BODY_BYTES = 8192
        private const val MAX_HEADER_LINE_BYTES = 4096

        internal fun parseQueryMap(rawQuery: String): Map<String, String> {
            if (rawQuery.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq >= 0) {
                    val k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8.name())
                    val v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                    out[k] = v
                } else {
                    val k = URLDecoder.decode(pair, StandardCharsets.UTF_8.name())
                    out[k] = ""
                }
            }
            return out
        }

        private fun readAsciiHeaderLine(input: BufferedInputStream): String? {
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

        private fun writeHttpResponse(
            output: java.io.OutputStream,
            statusCode: Int,
            reason: String,
            bodyText: String,
        ) {
            val bodyBytes = bodyText.toByteArray(StandardCharsets.UTF_8)
            val header = buildString {
                append("HTTP/1.1 $statusCode $reason\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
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
