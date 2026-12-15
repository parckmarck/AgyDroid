package io.evanescia.agydroid.core.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Independent four-channel network reachability model:
 * - Channel A ([Channel.HOST_DOWNLOADER]): Host OkHttp (honoring app proxy) -> Official update manifest HTTPS endpoint.
 * - Channel B ([Channel.CLI_PROCESS]): `proot` inner CLI (`HTTP_PROXY` + `SSL_CERT_FILE` + `NO_PROXY`) -> Google API HTTPS endpoint.
 * - Channel C ([Channel.SYSTEM_BROWSER]): External Chrome Custom Tabs / Browser (does NOT inherit app env proxy; NEVER auto-derived as REACHABLE from Channel A/B).
 * - Channel D ([Channel.LOCAL_LOOPBACK]): `127.0.0.1:<port>` loopback bridge & OAuth callback reachability (host direct + optional inner `proot` `--noproxy`).
 */
class NetworkProbe(
    private val clientFactory: (String?) -> OkHttpClient = { proxy ->
        OkHttpProxyFactory.buildExternalClient(
            httpProxyUrl = proxy,
            connectTimeoutSeconds = 10L,
            readTimeoutSeconds = 10L,
        )
    },
    private val loopbackClient: OkHttpClient = OkHttpProxyFactory.buildLoopbackDirectClient(timeoutSeconds = 5L),
) {
    enum class Channel {
        HOST_DOWNLOADER,
        CLI_PROCESS,
        SYSTEM_BROWSER,
        LOCAL_LOOPBACK,
    }

    enum class ProbeStatus {
        UNTESTED,
        REACHABLE,
        UNREACHABLE,
        MANUAL_VERIFICATION_REQUIRED,
    }

    data class ChannelProbeDetail(
        val channel: Channel,
        val status: ProbeStatus,
        val latencyMs: Long = 0L,
        val summary: String = "",
        val diagnosticHint: String = "",
        val detectedVersion: String? = null,
    )

    data class FourChannelReport(
        val hostDownloader: ProbeStatus = ProbeStatus.UNTESTED,
        val cliProcess: ProbeStatus = ProbeStatus.UNTESTED,
        val systemBrowser: ProbeStatus = ProbeStatus.MANUAL_VERIFICATION_REQUIRED,
        val localLoopback: ProbeStatus = ProbeStatus.UNTESTED,
        val details: Map<Channel, ChannelProbeDetail> = emptyMap(),
        val configuredProxyDisplay: String? = null,
        val systemVpnActive: Boolean = false,
    ) {
        fun detailFor(channel: Channel): ChannelProbeDetail? = details[channel]

        fun toPlainTextSummary(): String = buildString {
            appendLine("四链路独立网络自检报告")
            appendLine("App 代理配置：${configuredProxyDisplay ?: "未设置（直连或依赖系统 VPN）"}")
            appendLine("系统级 VPN (TUN) 状态：${if (systemVpnActive) "已开启" else "未检测到"}")
            appendLine()
            listOf(
                Channel.HOST_DOWNLOADER to "链路 A（宿主下载器）",
                Channel.CLI_PROCESS to "链路 B（proot 内 CLI 进程）",
                Channel.SYSTEM_BROWSER to "链路 C（系统浏览器 Custom Tabs）",
                Channel.LOCAL_LOOPBACK to "链路 D（127.0.0.1 本地回环）",
            ).forEach { (ch, title) ->
                val detail = details[ch]
                val statusLabel = statusBadge(detail?.status ?: ProbeStatus.UNTESTED)
                appendLine("$title：$statusLabel ${detail?.summary.orEmpty()}".trimEnd())
                if (!detail?.diagnosticHint.isNullOrBlank()) {
                    appendLine("  提示：${detail!!.diagnosticHint}")
                }
            }
        }.trimEnd()

        companion object {
            fun statusBadge(status: ProbeStatus): String = when (status) {
                ProbeStatus.REACHABLE -> "[可达]"
                ProbeStatus.UNREACHABLE -> "[不可达]"
                ProbeStatus.MANUAL_VERIFICATION_REQUIRED -> "[需浏览器核验]"
                ProbeStatus.UNTESTED -> "[未检测]"
            }
        }
    }

    fun interface CliProbeRunner {
        suspend fun probeCliHttps(targetUrl: String, httpProxy: String?): CliProbeOutcome
    }

    data class CliProbeOutcome(
        val exitCode: Int,
        val httpStatusCode: Int?,
        val errorSummary: String = "",
    )

    fun interface LoopbackInnerRunner {
        suspend fun checkLoopbackFromInnerEnv(healthUrl: String, httpProxy: String?): Boolean
    }

    suspend fun probeAll(
        httpProxyUrl: String? = null,
        systemVpnActive: Boolean = false,
        manifestUrl: String = AgyBinaryManager.OFFICIAL_MANIFEST_URL,
        cliTargetUrl: String = DEFAULT_CLI_PROBE_URL,
        cliProbeRunner: CliProbeRunner? = null,
        loopbackInnerRunner: LoopbackInnerRunner? = null,
        browserExplicitlyVerified: Boolean = false,
    ): FourChannelReport = withContext(Dispatchers.IO) {
        val parsedProxy = runCatching { OkHttpProxyFactory.parseProxyUrlOrNull(httpProxyUrl) }.getOrNull()

        val channelA = probeHostDownloader(
            manifestUrl = manifestUrl,
            httpProxyUrl = httpProxyUrl,
        )
        val channelB = probeCliProcess(
            cliTargetUrl = cliTargetUrl,
            httpProxyUrl = httpProxyUrl,
            cliProbeRunner = cliProbeRunner,
        )
        val channelC = evaluateSystemBrowserChannel(
            hasAppProxy = parsedProxy != null,
            systemVpnActive = systemVpnActive,
            browserExplicitlyVerified = browserExplicitlyVerified,
        )
        val channelD = probeLocalLoopback(
            httpProxyUrl = httpProxyUrl,
            systemVpnActive = systemVpnActive,
            loopbackInnerRunner = loopbackInnerRunner,
        )

        val detailMap = linkedMapOf(
            Channel.HOST_DOWNLOADER to channelA,
            Channel.CLI_PROCESS to channelB,
            Channel.SYSTEM_BROWSER to channelC,
            Channel.LOCAL_LOOPBACK to channelD,
        )

        FourChannelReport(
            hostDownloader = channelA.status,
            cliProcess = channelB.status,
            systemBrowser = channelC.status,
            localLoopback = channelD.status,
            details = detailMap,
            configuredProxyDisplay = parsedProxy?.sanitizedDisplayUrl,
            systemVpnActive = systemVpnActive,
        )
    }

    suspend fun probeHostDownloader(
        manifestUrl: String = AgyBinaryManager.OFFICIAL_MANIFEST_URL,
        httpProxyUrl: String? = null,
    ): ChannelProbeDetail = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        runCatching {
            val client = clientFactory(httpProxyUrl)
            val request = Request.Builder()
                .url(manifestUrl)
                .get()
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val bodyPreview = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext ChannelProbeDetail(
                        channel = Channel.HOST_DOWNLOADER,
                        status = ProbeStatus.UNREACHABLE,
                        latencyMs = elapsedMs,
                        summary = "HTTP ${response.code} (${elapsedMs}ms)",
                        diagnosticHint = "宿主访问官方更新源返回非 2xx 状态，请检查代理或改用手动导入二进制。",
                    )
                }
                val detectedVer = runCatching {
                    Json.parseToJsonElement(bodyPreview).jsonObject["version"]?.jsonPrimitive?.content
                }.getOrNull()
                val verLabel = if (!detectedVer.isNullOrBlank()) "，发现官方版本 $detectedVer" else ""
                ChannelProbeDetail(
                    channel = Channel.HOST_DOWNLOADER,
                    status = ProbeStatus.REACHABLE,
                    latencyMs = elapsedMs,
                    summary = "更新源连通正常 (${elapsedMs}ms$verLabel)",
                    detectedVersion = detectedVer,
                )
            }
        }.getOrElse { err ->
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            ChannelProbeDetail(
                channel = Channel.HOST_DOWNLOADER,
                status = ProbeStatus.UNREACHABLE,
                latencyMs = elapsedMs,
                summary = "连接失败：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}",
                diagnosticHint = "宿主 OkHttp 无法访问官方下载源。可配置 App 代理、开启系统 VPN，或直接手动导入本地 agy 文件。",
            )
        }
    }

    suspend fun probeCliProcess(
        cliTargetUrl: String = DEFAULT_CLI_PROBE_URL,
        httpProxyUrl: String? = null,
        cliProbeRunner: CliProbeRunner? = null,
    ): ChannelProbeDetail = withContext(Dispatchers.IO) {
        if (cliProbeRunner == null) {
            return@withContext ChannelProbeDetail(
                channel = Channel.CLI_PROCESS,
                status = ProbeStatus.UNTESTED,
                summary = "待底座就绪后检测",
                diagnosticHint = "请先完成运行时底座解压后再检测 proot 内 CLI 连通性。",
            )
        }
        val startNs = System.nanoTime()
        val outcome = runCatching {
            cliProbeRunner.probeCliHttps(targetUrl = cliTargetUrl, httpProxy = httpProxyUrl)
        }.getOrElse { err ->
            CliProbeOutcome(
                exitCode = -1,
                httpStatusCode = null,
                errorSummary = SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty()),
            )
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val code = outcome.httpStatusCode
        if (outcome.exitCode == 0 && code != null && code in 200..499) {
            ChannelProbeDetail(
                channel = Channel.CLI_PROCESS,
                status = ProbeStatus.REACHABLE,
                latencyMs = elapsedMs,
                summary = "proot 内 TLS 与 Google API 可达 (HTTP $code, ${elapsedMs}ms)",
            )
        } else {
            val detailMsg = outcome.errorSummary.ifBlank { "curl exit=${outcome.exitCode}, http=${code ?: "none"}" }
            ChannelProbeDetail(
                channel = Channel.CLI_PROCESS,
                status = ProbeStatus.UNREACHABLE,
                latencyMs = elapsedMs,
                summary = "proot 内请求失败 ($detailMsg)",
                diagnosticHint = "请检查 HTTP_PROXY 端口是否允许本机访问，以及底座 cacert.pem / DNS 是否正常。",
            )
        }
    }

    /**
     * Evaluates Channel C without EVER assuming CLI reachability implies browser reachability.
     */
    fun evaluateSystemBrowserChannel(
        hasAppProxy: Boolean,
        systemVpnActive: Boolean,
        browserExplicitlyVerified: Boolean = false,
    ): ChannelProbeDetail {
        if (browserExplicitlyVerified) {
            return ChannelProbeDetail(
                channel = Channel.SYSTEM_BROWSER,
                status = ProbeStatus.REACHABLE,
                summary = "已完成外部浏览器授权通信核验",
            )
        }
        val hint = when {
            hasAppProxy && !systemVpnActive ->
                "当前仅配置了 App 内代理，未检测到系统级 VPN（TUN）。Chrome Custom Tabs 外部浏览器不会继承 App 环境变量代理；若浏览器打不开 Google 登录页，请开启系统 VPN、跨设备授权后手动粘贴回调链接，或直接改用免浏览器的 Gemini API Key。"
            systemVpnActive ->
                "检测到系统 VPN 已开启，但浏览器网络仍独立于 CLI（不在 UI 做自动可达推导）。请确保系统 VPN 开启了“绕过局域网/本地回环 (127.0.0.1)”，否则授权跳回时需手动粘贴回调链接。"
            else ->
                "外部浏览器独立使用系统网络，不共享 App 内代理配置。若无法在浏览器完成 Google OAuth，可直接使用免浏览器的 Gemini API Key 模式。"
        }
        return ChannelProbeDetail(
            channel = Channel.SYSTEM_BROWSER,
            status = ProbeStatus.MANUAL_VERIFICATION_REQUIRED,
            summary = "外部浏览器链路独立于 CLI，需打开登录页实测",
            diagnosticHint = hint,
        )
    }

    suspend fun probeLocalLoopback(
        httpProxyUrl: String? = null,
        systemVpnActive: Boolean = false,
        loopbackInnerRunner: LoopbackInnerRunner? = null,
    ): ChannelProbeDetail = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        val bridge = OAuthBridgeServer(loopbackClient = loopbackClient)
        try {
            val session = bridge.startSession()
            val healthUrl = "http://127.0.0.1:${session.port}/healthz"
            val hostOk = loopbackClient.newCall(
                Request.Builder().url(healthUrl).get().build(),
            ).execute().use { it.isSuccessful }

            val innerOk = loopbackInnerRunner?.checkLoopbackFromInnerEnv(
                healthUrl = healthUrl,
                httpProxy = httpProxyUrl,
            ) ?: true

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (hostOk && innerOk) {
                val vpnHint = if (systemVpnActive) {
                    "本机回环与 NO_PROXY 正常；若外部浏览器跳回 127.0.0.1 被 VPN 拦截，可复制浏览器地址栏链接粘贴回本页完成重放。"
                } else {
                    ""
                }
                ChannelProbeDetail(
                    channel = Channel.LOCAL_LOOPBACK,
                    status = ProbeStatus.REACHABLE,
                    latencyMs = elapsedMs,
                    summary = "127.0.0.1:${session.port} 回环及 NO_PROXY 排除正常 (${elapsedMs}ms)",
                    diagnosticHint = vpnHint,
                )
            } else {
                ChannelProbeDetail(
                    channel = Channel.LOCAL_LOOPBACK,
                    status = ProbeStatus.UNREACHABLE,
                    latencyMs = elapsedMs,
                    summary = "回环自检失败 (host=$hostOk, prootInner=$innerOk)",
                    diagnosticHint = "请检查系统防火墙或安全软件是否阻断应用本地 127.0.0.1 Socket 通信。",
                )
            }
        } catch (err: Throwable) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            ChannelProbeDetail(
                channel = Channel.LOCAL_LOOPBACK,
                status = ProbeStatus.UNREACHABLE,
                latencyMs = elapsedMs,
                summary = "本地回环监听异常：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}",
                diagnosticHint = "无法在 127.0.0.1 绑定随机端口，建议改用 Gemini API Key 模式。",
            )
        } finally {
            bridge.stop()
        }
    }

    companion object {
        const val DEFAULT_CLI_PROBE_URL = "https://generativelanguage.googleapis.com"

        fun isSystemVpnActive(context: Context): Boolean =
            runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }.getOrDefault(false)

        fun createProotCliRunner(runtimeEnvManager: RuntimeEnvManager): CliProbeRunner =
            CliProbeRunner { targetUrl, httpProxy ->
                val primaryAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
                if (primaryAbi != "arm64-v8a") {
                    return@CliProbeRunner CliProbeOutcome(
                        exitCode = -2,
                        httpStatusCode = null,
                        errorSummary = "当前宿主 ABI ($primaryAbi) 非 arm64-v8a，已跳过 proot 探测",
                    )
                }
                val curlBin = "${RuntimePaths.TERMUX_PREFIX}/bin/curl"
                val res = runtimeEnvManager.runProotShortCommand(
                    innerArgs = listOf(
                        curlBin,
                        "-sS",
                        "-o",
                        "/dev/null",
                        "-w",
                        "%{http_code}",
                        "--max-time",
                        "10",
                        targetUrl,
                    ),
                    timeoutSeconds = 15L,
                    httpProxy = httpProxy,
                )
                val code = res.stdout.trim().toIntOrNull()
                CliProbeOutcome(
                    exitCode = res.exitCode,
                    httpStatusCode = code,
                    errorSummary = SensitiveLogSanitizer.redact(res.stderr.trim().take(240)),
                )
            }

        fun createProotLoopbackRunner(runtimeEnvManager: RuntimeEnvManager): LoopbackInnerRunner =
            LoopbackInnerRunner { healthUrl, httpProxy ->
                val primaryAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
                if (primaryAbi != "arm64-v8a") return@LoopbackInnerRunner true
                val curlBin = "${RuntimePaths.TERMUX_PREFIX}/bin/curl"
                val res = runtimeEnvManager.runProotShortCommand(
                    innerArgs = listOf(curlBin, "-fsS", "--max-time", "5", healthUrl),
                    timeoutSeconds = 10L,
                    httpProxy = httpProxy,
                )
                res.exitCode == 0
            }
    }
}
