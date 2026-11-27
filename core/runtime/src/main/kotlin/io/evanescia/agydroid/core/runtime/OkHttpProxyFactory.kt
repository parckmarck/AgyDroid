package io.evanescia.agydroid.core.runtime

import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Builds host [OkHttpClient] instances honoring optional app-scoped HTTP/SOCKS5 proxy settings
 * while strictly bypassing proxies for `127.0.0.1` / `localhost` / `::1` loopback endpoints.
 */
object OkHttpProxyFactory {
    data class ParsedProxyConfig(
        val rawUrl: String,
        val proxyType: Proxy.Type,
        val host: String,
        val port: Int,
        val username: String? = null,
        val password: String? = null,
    ) {
        val sanitizedDisplayUrl: String
            get() = SensitiveLogSanitizer.redact(rawUrl)
    }

    fun parseProxyUrlOrNull(rawProxyUrl: String?): ParsedProxyConfig? {
        val trimmed = rawProxyUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return parseProxyUrlOrThrow(trimmed)
    }

    fun parseProxyUrlOrThrow(rawProxyUrl: String): ParsedProxyConfig {
        val normalizedInput = if ("://" in rawProxyUrl.trim()) {
            rawProxyUrl.trim()
        } else {
            "http://${rawProxyUrl.trim()}"
        }
        val uri = try {
            URI(normalizedInput)
        } catch (e: Exception) {
            throw IllegalArgumentException("代理地址格式无效：${SensitiveLogSanitizer.redact(rawProxyUrl)}", e)
        }

        val scheme = uri.scheme?.lowercase().orEmpty()
        val proxyType = when (scheme) {
            "http", "https" -> Proxy.Type.HTTP
            "socks", "socks5", "socks5h" -> Proxy.Type.SOCKS
            else -> throw IllegalArgumentException("不支持的代理协议 '$scheme'（支持 http:// 或 socks5://）")
        }

        val host = uri.host?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("代理地址缺少主机名（例如 http://127.0.0.1:7890）")
        val port = uri.port
        if (port !in 1..65535) {
            throw IllegalArgumentException("代理地址必须包含有效端口 (1-65535)，例如 http://127.0.0.1:7890")
        }

        var username: String? = null
        var password: String? = null
        val rawUserInfo = uri.rawUserInfo
        if (!rawUserInfo.isNullOrEmpty()) {
            val colonIdx = rawUserInfo.indexOf(':')
            if (colonIdx >= 0) {
                username = URLDecoder.decode(rawUserInfo.substring(0, colonIdx), StandardCharsets.UTF_8.name())
                password = URLDecoder.decode(rawUserInfo.substring(colonIdx + 1), StandardCharsets.UTF_8.name())
            } else {
                username = URLDecoder.decode(rawUserInfo, StandardCharsets.UTF_8.name())
                password = ""
            }
        }

        return ParsedProxyConfig(
            rawUrl = normalizedInput,
            proxyType = proxyType,
            host = host,
            port = port,
            username = username,
            password = password,
        )
    }

    fun isLoopbackHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val normalized = host.trim().lowercase().removeSurrounding("[", "]")
        return normalized == "127.0.0.1" || normalized == "localhost" || normalized == "::1"
    }

    fun buildExternalClient(
        httpProxyUrl: String? = null,
        connectTimeoutSeconds: Long = 15L,
        readTimeoutSeconds: Long = 30L,
    ): OkHttpClient {
        val parsedProxy = parseProxyUrlOrNull(httpProxyUrl)
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(15L, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        if (parsedProxy != null) {
            val configuredProxy = Proxy(
                parsedProxy.proxyType,
                InetSocketAddress.createUnresolved(parsedProxy.host, parsedProxy.port),
            )
            val resolvedProxy = Proxy(
                parsedProxy.proxyType,
                InetSocketAddress(parsedProxy.host, parsedProxy.port),
            )
            builder.proxySelector(
                object : ProxySelector() {
                    override fun select(uri: URI?): List<Proxy> {
                        if (uri == null || isLoopbackHost(uri.host)) {
                            return listOf(Proxy.NO_PROXY)
                        }
                        return listOf(if ( resolvedProxy.address() != null ) resolvedProxy else configuredProxy)
                    }

                    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
                },
            )
            if (!parsedProxy.username.isNullOrEmpty()) {
                val credential = Credentials.basic(
                    parsedProxy.username,
                    parsedProxy.password.orEmpty(),
                    StandardCharsets.UTF_8,
                )
                builder.proxyAuthenticator(
                    Authenticator { _, response ->
                        if (response.request.header("Proxy-Authorization") != null) {
                            null
                        } else {
                            response.request.newBuilder()
                                .header("Proxy-Authorization", credential)
                                .build()
                        }
                    },
                )
            }
        }
        return builder.build()
    }

    fun buildLoopbackDirectClient(timeoutSeconds: Long = 10L): OkHttpClient =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
}
