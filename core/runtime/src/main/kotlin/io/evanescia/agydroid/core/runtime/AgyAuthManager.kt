package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

class ApiKeyValidationException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

class CliLogoutSkippedException(message: String) : IllegalStateException(message)

/**
 * Coordinates mutual exclusion between transient `agy acp --login` process groups and the
 * persistent `agy acp --stdio` session, Custom Tabs lifecycle / manual loopback callback replay,
 * Gemini API Key mode (`modelProvider = "gemini"` + `GEMINI_API_KEY`), and deterministic logout cleanup.
 */
class AgyAuthManager(
    private val paths: RuntimePaths,
    private val secretStore: RuntimeSecretStore = InMemoryRuntimeSecretStore(),
    val oauthBridgeServer: OAuthBridgeServer = OAuthBridgeServer(),
    val thirdPartyBridgeServer: ThirdPartyOpenAiBridgeServer = ThirdPartyOpenAiBridgeServer(),
    private val loginProcessStarter: LoginProcessStarter? = null,
    private val cliLogoutRunner: (suspend () -> Unit)? = null,
    private val persistentSessionController: PersistentAcpSessionController = PersistentAcpSessionController {},
    private val clientFactory: (String?) -> OkHttpClient = { proxy ->
        OkHttpProxyFactory.buildExternalClient(
            httpProxyUrl = proxy,
            connectTimeoutSeconds = 12L,
            readTimeoutSeconds = 15L,
        )
    },
    private val loginTimeoutMs: Long = DEFAULT_LOGIN_TIMEOUT_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    enum class AuthMode {
        UNAUTHENTICATED,
        GOOGLE_OAUTH,
        GEMINI_API_KEY,
        THIRD_PARTY_API,
    }

    data class EffectiveModelSessionEnv(
        val geminiApiKey: String? = null,
        val googleGeminiBaseUrl: String? = null,
        val preferredCliModel: String? = null,
        val preferredCliEffort: String? = null,
    )

    data class AuthStatus(
        val mode: AuthMode,
        val isAuthenticated: Boolean,
        val summary: String,
    )

    data class LogoutResult(
        val deletedCredentialFiles: Int,
        val remainingCredentialFiles: List<String>,
        val secretsCleared: Boolean,
        val cliEnvDeleted: Boolean,
        val settingsCleaned: Boolean,
        val cliLogoutAttempted: Boolean,
        val cliLogoutSucceeded: Boolean,
        val cliLogoutSkipped: Boolean = false,
        val cliLogoutMessage: String? = null,
        val cleanupErrors: List<String> = emptyList(),
    ) {
        val localPurgeVerified: Boolean
            get() = remainingCredentialFiles.isEmpty() &&
                secretsCleared &&
                cliEnvDeleted &&
                settingsCleaned &&
                cleanupErrors.isEmpty()

        val fullySucceeded: Boolean
            get() = localPurgeVerified && !cliLogoutSkipped && (!cliLogoutAttempted || cliLogoutSucceeded)

        fun toUserMessage(): String = when {
            !localPurgeVerified -> buildString {
                append("退出登录清理未完全成功：")
                if (remainingCredentialFiles.isNotEmpty()) {
                    append("仍有 ${remainingCredentialFiles.size} 个本地凭据文件未能删除（${remainingCredentialFiles.joinToString()}）；")
                }
                if (!secretsCleared) append("加密密钥库未能完成清零提交；")
                if (!cliEnvDeleted) append("终端偏好文件未能移除；")
                if (!settingsCleaned) append("settings.json 模型提供商覆盖项未能重置；")
                if (cleanupErrors.isNotEmpty()) {
                    append(cleanupErrors.joinToString("；")).append("；")
                }
                append("请检查目录权限后再次点击「退出登录」重试。")
            }
            cliLogoutSkipped -> buildString {
                append("本地凭据与加密密钥已核验彻底清除（移除 $deletedCredentialFiles 个凭据文件），")
                append("但 CLI 远端登出无法执行（未确认远端状态）：${cliLogoutMessage ?: "CLI 可执行文件不可用"}。")
            }
            cliLogoutAttempted && !cliLogoutSucceeded -> buildString {
                append("本地凭据与加密密钥已核验彻底清除（移除 $deletedCredentialFiles 个凭据文件），")
                append("但 CLI 登出命令未确认完成：${cliLogoutMessage ?: "进程返回异常"}。")
            }
            else -> "已退出登录：本地凭据与加密密钥已核验彻底清除（移除 $deletedCredentialFiles 个凭据文件，工作区与历史会话已保留）。"
        }
    }

    sealed interface OAuthLoginFlowState {
        data object Idle : OAuthLoginFlowState

        data class StartingProcess(
            val message: String = "正在准备隔离桥接端口并拉起 agy 登录进程...",
        ) : OAuthLoginFlowState

        data class AwaitingBrowserCallback(
            val authUrl: String?,
            val bridgePort: Int,
            val expectedCallbackPort: Int?,
            val startedAtEpochMs: Long,
            val deadlineAtEpochMs: Long,
            val browserLaunched: Boolean = false,
            val returnedFromBrowserWithoutCompletion: Boolean = false,
            val usesStdinCodePrompt: Boolean = false,
            val statusMessage: String = "等待 agy 上报 Google OAuth 授权地址...",
        ) : OAuthLoginFlowState

        data class Completed(
            val mode: AuthMode,
            val message: String,
        ) : OAuthLoginFlowState

        data class CancelledOrFailed(
            val timedOut: Boolean,
            val cancelledByUser: Boolean,
            val message: String,
        ) : OAuthLoginFlowState
    }

    fun interface PersistentAcpSessionController {
        suspend fun stopActivePersistentSession()
    }

    fun interface LoginProcessStarter {
        fun startLoginProcess(
            bridgePort: Int,
            bridgeToken: String,
            httpProxyUrl: String?,
            allocatePty: Boolean,
        ): ProcessGroupLauncher.ManagedProcessGroup
    }

    private val prettyJson = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val authMutex = Mutex()
    private val _loginFlowState = MutableStateFlow<OAuthLoginFlowState>(OAuthLoginFlowState.Idle)
    val loginFlowState: StateFlow<OAuthLoginFlowState> = _loginFlowState.asStateFlow()

    @Volatile
    private var activeLoginProcessGroup: ProcessGroupLauncher.ManagedProcessGroup? = null

    @Volatile
    private var activeMonitorJob: Job? = null

    @Volatile
    private var activeTimeoutJob: Job? = null

    fun hasSavedOAuthCredentials(): Boolean = findOAuthCredentialFiles().isNotEmpty()

    suspend fun switchToSavedGoogleOAuth(): AuthStatus = authMutex.withLock {
        check(findOAuthCredentialFiles().isNotEmpty()) {
            "本地未检测到已保存的 Google OAuth 凭据，请前往引导页发起登录"
        }
        terminateActiveLoginInternal()
        thirdPartyBridgeServer.stop()
        persistentSessionController.stopActivePersistentSession()
        withContext(Dispatchers.IO) {
            secretStore.preferredAuthMode = AuthMode.GOOGLE_OAUTH
            resolveEffectiveSessionEnv()
        }
        currentAuthStatus()
    }

    fun currentAuthStatus(): AuthStatus {
        val preferred = secretStore.preferredAuthMode
        val tpConfig = secretStore.thirdPartyApiConfig
        val tpKey = secretStore.thirdPartyApiKey
        if (preferred == AuthMode.THIRD_PARTY_API && tpConfig != null && !tpKey.isNullOrBlank()) {
            val tail = tpKey.takeLast(4)
            val protoName = when (tpConfig.protocol) {
                ThirdPartyProtocol.OPENAI_COMPATIBLE -> "OpenAI 兼容本地桥接"
                ThirdPartyProtocol.GEMINI_COMPATIBLE -> "Gemini 兼容中转直连"
            }
            return AuthStatus(
                mode = AuthMode.THIRD_PARTY_API,
                isAuthenticated = true,
                summary = "已接入第三方 API：${tpConfig.effectiveLabel} ($protoName | 尾号 ****$tail)",
            )
        }
        val apiKey = secretStore.geminiApiKey
        if (preferred == AuthMode.GEMINI_API_KEY && !apiKey.isNullOrBlank()) {
            val tail = apiKey.takeLast(4)
            return AuthStatus(
                mode = AuthMode.GEMINI_API_KEY,
                isAuthenticated = true,
                summary = "已配置 Gemini API Key (尾号 ****$tail，免浏览器模式)",
            )
        }
        val hasOAuthFiles = findOAuthCredentialFiles().isNotEmpty()
        if (preferred == AuthMode.GOOGLE_OAUTH || hasOAuthFiles) {
            return AuthStatus(
                mode = AuthMode.GOOGLE_OAUTH,
                isAuthenticated = true,
                summary = "已完成 Google 账号 OAuth 授权",
            )
        }
        return AuthStatus(
            mode = AuthMode.UNAUTHENTICATED,
            isAuthenticated = false,
            summary = "尚未登录账号",
        )
    }

    /**
     * Synchronizes `~/.gemini/antigravity-cli/settings.json` (`modelProvider`, `model`, `customModelsConfig`),
     * manages the local `127.0.0.1` OpenAI-to-Gemini bridge lifecycle, and writes `files/run/agy-cli.env` (`0600`)
     * so both `agy acp --stdio` and interactive Terminal `shims/agy` share identical model/effort/API routing.
     */
    fun resolveEffectiveSessionEnv(): EffectiveModelSessionEnv {
        val status = currentAuthStatus()
        val effort = ReasoningEffortLevel.fromCliValue(secretStore.selectedEffortLevel)
            .cliValue
            .takeIf { it.isNotBlank() }

        val env = when (status.mode) {
            AuthMode.THIRD_PARTY_API -> {
                val cfg = secretStore.thirdPartyApiConfig
                val tpKey = secretStore.thirdPartyApiKey
                if (cfg != null && !tpKey.isNullOrBlank()) {
                    if (cfg.protocol == ThirdPartyProtocol.OPENAI_COMPATIBLE) {
                        val endpoint = thirdPartyBridgeServer.ensureStarted(
                            configProvider = { secretStore.thirdPartyApiConfig },
                            apiKeyProvider = { secretStore.thirdPartyApiKey },
                            effortProvider = { ReasoningEffortLevel.fromCliValue(secretStore.selectedEffortLevel) },
                            httpProxyProvider = { secretStore.httpProxyUrl },
                        )
                        syncCliSettingsFile(
                            provider = "gemini",
                            effectiveModel = ModelAndEffortCatalog.BRIDGE_PLACEHOLDER_GEMINI_MODEL,
                            geminiCustomConfig = null,
                        )
                        EffectiveModelSessionEnv(
                            geminiApiKey = endpoint.bridgeToken,
                            googleGeminiBaseUrl = endpoint.baseUrl,
                            preferredCliModel = null,
                            preferredCliEffort = effort,
                        )
                    } else {
                        thirdPartyBridgeServer.stop()
                        val cleanBase = ThirdPartyOpenAiBridgeServer.sanitizePersistableEndpointOrNull(cfg.baseUrl)
                        if (cleanBase != null) {
                            syncCliSettingsFile(
                                provider = "gemini",
                                effectiveModel = cfg.effectiveLabel,
                                geminiCustomConfig = cfg.copy(baseUrl = cleanBase),
                            )
                            EffectiveModelSessionEnv(
                                geminiApiKey = tpKey,
                                googleGeminiBaseUrl = cleanBase,
                                preferredCliModel = cfg.effectiveLabel,
                                preferredCliEffort = effort,
                            )
                        } else {
                            syncCliSettingsFile(
                                provider = "gemini",
                                effectiveModel = null,
                                geminiCustomConfig = null,
                            )
                            EffectiveModelSessionEnv(preferredCliEffort = effort)
                        }
                    }
                } else {
                    thirdPartyBridgeServer.stop()
                    EffectiveModelSessionEnv(preferredCliEffort = effort)
                }
            }

            AuthMode.GEMINI_API_KEY -> {
                thirdPartyBridgeServer.stop()
                val model = secretStore.selectedModelId?.takeIf { it.isNotBlank() }
                syncCliSettingsFile(
                    provider = "gemini",
                    effectiveModel = model,
                    geminiCustomConfig = null,
                )
                EffectiveModelSessionEnv(
                    geminiApiKey = secretStore.geminiApiKey,
                    googleGeminiBaseUrl = null,
                    preferredCliModel = model,
                    preferredCliEffort = effort,
                )
            }

            AuthMode.GOOGLE_OAUTH, AuthMode.UNAUTHENTICATED -> {
                thirdPartyBridgeServer.stop()
                val model = secretStore.selectedModelId?.takeIf { it.isNotBlank() }
                syncCliSettingsFile(
                    provider = null,
                    effectiveModel = model,
                    geminiCustomConfig = null,
                )
                EffectiveModelSessionEnv(
                    geminiApiKey = null,
                    googleGeminiBaseUrl = null,
                    preferredCliModel = model,
                    preferredCliEffort = effort,
                )
            }
        }

        writeDynamicCliEnvFile(env)
        return env
    }

    /**
     * Starts an isolated `agy acp --login` process group after stopping any persistent ACP session.
     */
    suspend fun startGoogleOAuthLogin(
        httpProxyUrl: String? = secretStore.httpProxyUrl,
        allocatePty: Boolean = false,
    ): OAuthLoginFlowState = authMutex.withLock {
        val starter = loginProcessStarter
            ?: throw IllegalStateException("当前环境未配置 agy 登录进程启动器，请先安装或导入 agy 二进制")

        // Mutual exclusion: terminate any prior login attempt AND stop persistent ACP session
        terminateActiveLoginInternal()
        persistentSessionController.stopActivePersistentSession()

        _loginFlowState.value = OAuthLoginFlowState.StartingProcess()

        // Ensure `modelProvider = "gemini"` and `customModelsConfig` do not shadow OAuth credentials
        thirdPartyBridgeServer.stop()
        syncCliSettingsFile(
            provider = null,
            effectiveModel = secretStore.selectedModelId,
            geminiCustomConfig = null,
        )
        paths.geminiDir.mkdirs()
        paths.acpLoginLogFile.parentFile?.mkdirs()

        val now = System.currentTimeMillis()
        val deadline = now + loginTimeoutMs

        val bridgeSession = oauthBridgeServer.startSession { payload ->
            val cur = _loginFlowState.value
            if (cur is OAuthLoginFlowState.AwaitingBrowserCallback && cur.startedAtEpochMs == now) {
                _loginFlowState.compareAndSet(cur, cur.copy(
                    authUrl = payload.authUrl,
                    expectedCallbackPort = payload.expectedCallbackPort ?: cur.expectedCallbackPort,
                    usesStdinCodePrompt = cur.usesStdinCodePrompt || payload.usesRemoteCodeCallback,
                    statusMessage = "已获取 Google OAuth 授权地址，请在浏览器完成授权。",
                ))
            }
        }

        _loginFlowState.value = OAuthLoginFlowState.AwaitingBrowserCallback(
            authUrl = null,
            bridgePort = bridgeSession.port,
            expectedCallbackPort = null,
            startedAtEpochMs = now,
            deadlineAtEpochMs = deadline,
        )

        val managedGroup = try {
            starter.startLoginProcess(
                bridgePort = bridgeSession.port,
                bridgeToken = bridgeSession.token,
                httpProxyUrl = httpProxyUrl,
                allocatePty = allocatePty,
            )
        } catch (err: Throwable) {
            oauthBridgeServer.stop()
            val failed = OAuthLoginFlowState.CancelledOrFailed(
                timedOut = false,
                cancelledByUser = false,
                message = "启动 agy 登录子进程失败：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}",
            )
            _loginFlowState.value = failed
            return@withLock failed
        }

        activeLoginProcessGroup = managedGroup

        // Monitor stdout/stderr both for printed fallback URLs and error diagnostics
        val diagnosticTail = StringBuilder()
        startOutputScanner(managedGroup, managedGroup.process.inputStream, diagnosticTail)
        startOutputScanner(managedGroup, managedGroup.process.errorStream, diagnosticTail)

        activeTimeoutJob = scope.launch {
            delay(loginTimeoutMs)
            authMutex.withLock {
                if (activeLoginProcessGroup === managedGroup) {
                    terminateActiveLoginInternal()
                    _loginFlowState.value = OAuthLoginFlowState.CancelledOrFailed(
                        timedOut = true,
                        cancelledByUser = false,
                        message = "Google OAuth 登录等待超过 ${loginTimeoutMs / 1000} 秒已超时，已清理登录进程组并释放本地端口。",
                    )
                }
            }
        }

        activeMonitorJob = scope.launch {
            val exitCode = runCatching {
                withContext(Dispatchers.IO) { managedGroup.process.waitFor() }
            }.getOrDefault(-1)

            var needsPtyRetry = false
            authMutex.withLock {
                if (activeLoginProcessGroup !== managedGroup) {
                    // Already cancelled or superseded
                    return@withLock
                }
                activeTimeoutJob?.cancel()
                activeTimeoutJob = null
                activeLoginProcessGroup = null
                oauthBridgeServer.stop()

                val currentState = _loginFlowState.value
                val hadAuthUrl = (currentState as? OAuthLoginFlowState.AwaitingBrowserCallback)?.authUrl != null
                val rawDiag = synchronized(diagnosticTail) { diagnosticTail.toString() }

                if (exitCode == 0) {
                    enforceOwnerOnlyOnCredentialFiles()
                    secretStore.geminiApiKey = null
                    secretStore.preferredAuthMode = AuthMode.GOOGLE_OAUTH
                    resolveEffectiveSessionEnv()
                    _loginFlowState.value = OAuthLoginFlowState.Completed(
                        mode = AuthMode.GOOGLE_OAUTH,
                        message = "Google 账号授权成功，凭据已安全保存。",
                    )
                } else if (!allocatePty && !hadAuthUrl && looksLikeTtyRequirement(rawDiag)) {
                    needsPtyRetry = true
                } else {
                    val sanitizedErr = SensitiveLogSanitizer.redact(rawDiag.trim().takeLast(300))
                    val detail = if (sanitizedErr.isNotBlank()) " ($sanitizedErr)" else ""
                    _loginFlowState.value = OAuthLoginFlowState.CancelledOrFailed(
                        timedOut = false,
                        cancelledByUser = false,
                        message = "登录子进程异常退出 (exitCode=$exitCode)$detail",
                    )
                }
            }

            if (needsPtyRetry) {
                startGoogleOAuthLogin(httpProxyUrl = httpProxyUrl, allocatePty = true)
            }
        }

        _loginFlowState.value
    }

    fun markBrowserLaunched() {
        val current = _loginFlowState.value
        if (current is OAuthLoginFlowState.AwaitingBrowserCallback) {
            _loginFlowState.compareAndSet(current, current.copy(
                browserLaunched = true,
                returnedFromBrowserWithoutCompletion = false,
                statusMessage = "已在浏览器打开授权页，完成授权后将自动返回...",
            ))
        }
    }

    /**
     * Invoked when `MainActivity` hits `ON_RESUME` after launching Custom Tabs / external browser.
     * Gives a brief grace period for in-flight token exchange to finish; if still waiting, surfaces
     * both "取消并重试" and manual `http://127.0.0.1:...` callback URL paste controls.
     */
    suspend fun onHostActivityResumed(gracePeriodMs: Long = 1_000L) {
        val initial = _loginFlowState.value as? OAuthLoginFlowState.AwaitingBrowserCallback ?: return
        if (!initial.browserLaunched) return

        var waited = 0L
        val step = 100L
        while (waited < gracePeriodMs) {
            if (_loginFlowState.value !is OAuthLoginFlowState.AwaitingBrowserCallback) {
                return
            }
            delay(step)
            waited += step
        }

        val current = _loginFlowState.value
        if (current is OAuthLoginFlowState.AwaitingBrowserCallback && current.bridgePort == initial.bridgePort) {
            val guidance = if (current.usesStdinCodePrompt) {
                "已从浏览器返回：请将网页展示的授权码（或跳转后的完整 https://antigravity.google/oauth-callback?... 链接）粘贴至下方提交；若放弃登录可点击“取消本次登录并重试”。"
            } else {
                "检测到从浏览器返回但尚未收到回调：若已关闭页面可点击“取消并重试”；若浏览器因 VPN 无法访问 127.0.0.1，请在下方粘贴回调链接完成授权。"
            }
            _loginFlowState.compareAndSet(current, current.copy(
                returnedFromBrowserWithoutCompletion = true,
                statusMessage = guidance,
            ))
        }
    }

    /**
     * Cancels an in-flight OAuth login attempt, killing the entire `-pgid` process group
     * and releasing the loopback bridge socket immediately.
     */
    suspend fun cancelActiveOAuthLogin(
        reason: String = "已取消本次 Google OAuth 登录，进程组与桥接端口已释放，可重新发起或改用 API Key。",
    ) = authMutex.withLock {
        terminateActiveLoginInternal()
        _loginFlowState.value = OAuthLoginFlowState.CancelledOrFailed(
            timedOut = false,
            cancelledByUser = true,
            message = reason,
        )
    }

    /**
     * Completes an active OAuth login either by:
     * 1. Replaying a `http://127.0.0.1:<port>/callback?code=...` URL directly over loopback, OR
     * 2. Writing a PKCE authorization code or `https://antigravity.google/oauth-callback?code=...` URL
     *    to the waiting `agy acp --login` process `stdin` (matching real `agy 1.5.18` Android behavior).
     */
    suspend fun replayManualCallbackUrl(rawPastedUrl: String): OAuthBridgeServer.CallbackReplayResult = authMutex.withLock {
        val current = _loginFlowState.value as? OAuthLoginFlowState.AwaitingBrowserCallback
            ?: throw IllegalStateException("当前没有正在等待回调的登录会话，请先点击“Google 账号登录”")

        val trimmed = rawPastedUrl.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 8192) { "请输入有效的授权码或完整的回调链接" }
        val expectedState = current.authUrl?.let { oauthBridgeServer.parseAndValidateOutboundAuthUrl(it).expectedState }

        val result = if (trimmed.startsWith("http://", ignoreCase = true)) {
            oauthBridgeServer.replayManualCallbackUrl(
                rawCallbackUrl = trimmed,
                expectedCallbackPort = current.expectedCallbackPort,
                expectedState = expectedState,
            )
        } else if (trimmed.startsWith("https://", ignoreCase = true)) {
            val uri = runCatching { java.net.URI(trimmed) }.getOrElse {
                throw IllegalArgumentException("回调链接格式无效")
            }
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.rawPath.orEmpty()
            if (host != "antigravity.google" || path != "/oauth-callback" ||
                uri.rawUserInfo != null || uri.port !in listOf(-1, 443) || uri.rawFragment != null
            ) {
                throw SecurityException("已拒绝非官方 HTTPS 回调域名 ($host)：仅支持 127.0.0.1 回环或 https://antigravity.google/oauth-callback")
            }
            val qMap = OAuthBridgeServer.parseQueryMap(uri.rawQuery.orEmpty())
            require(expectedState == null || qMap["state"] == expectedState) { "回调与当前登录会话不匹配" }
            require(current.usesStdinCodePrompt) { "当前登录未请求粘贴授权码" }
            require(!qMap["code"].isNullOrBlank() && "error" !in qMap) { "官方回调未返回有效的授权码" }
            writeStdinLineToActiveLoginProcess(trimmed)
        } else if ("://" in trimmed) {
            throw SecurityException("不支持的回调链接协议")
        } else {
            // Raw authorization code pasted from https://antigravity.google/oauth-callback
            require(current.usesStdinCodePrompt) { "当前登录需要完整的回调链接" }
            if (trimmed.length !in 8..2048 || trimmed.any { it.isWhitespace() || it.isISOControl() }) {
                throw IllegalArgumentException("授权码格式无效，请粘贴完整无空格的授权码或回调链接")
            }
            writeStdinLineToActiveLoginProcess(trimmed)
        }

        val latest = _loginFlowState.value
        if (latest is OAuthLoginFlowState.AwaitingBrowserCallback) {
            _loginFlowState.value = latest.copy(
                statusMessage = result.message,
            )
        }
        result
    }

    private suspend fun writeStdinLineToActiveLoginProcess(singleLinePayload: String): OAuthBridgeServer.CallbackReplayResult =
        withContext(Dispatchers.IO) {
            val procGroup = activeLoginProcessGroup
                ?: return@withContext OAuthBridgeServer.CallbackReplayResult(
                    success = false,
                    httpStatusCode = -1,
                    message = "登录进程已退出，请重新点击“Google 账号登录”",
                )
            runCatching {
                val cleanLine = singleLinePayload.replace("\r", "").replace("\n", "") + "\n"
                procGroup.process.outputStream.write(cleanLine.toByteArray(StandardCharsets.UTF_8))
                procGroup.process.outputStream.flush()
                OAuthBridgeServer.CallbackReplayResult(
                    success = true,
                    httpStatusCode = 200,
                    message = "已将授权码提交至 agy 登录进程，正在等待交换令牌并落盘...",
                )
            }.getOrElse { err ->
                OAuthBridgeServer.CallbackReplayResult(
                    success = false,
                    httpStatusCode = -1,
                    message = "向登录进程写入授权码失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}",
                )
            }
        }

    /**
     * Configures browserless Gemini API Key authentication (`settings.json` `modelProvider = "gemini"`
     * + encrypted `GEMINI_API_KEY` storage) with optional live endpoint verification.
     */
    suspend fun configureGeminiApiKey(
        rawApiKey: String,
        verifyConnectivity: Boolean = true,
        validationEndpointUrl: String = DEFAULT_GEMINI_MODELS_URL,
        httpProxyUrl: String? = secretStore.httpProxyUrl,
    ): AuthStatus = authMutex.withLock {
        val cleanKey = rawApiKey.trim()
        if (cleanKey.length < 12 || cleanKey.any { it.isWhitespace() }) {
            throw ApiKeyValidationException("API Key 格式无效，请检查是否包含多余空格或截断")
        }

        terminateActiveLoginInternal()
        persistentSessionController.stopActivePersistentSession()

        if (verifyConnectivity) {
            verifyGeminiApiKeyOnline(
                apiKey = cleanKey,
                endpointUrl = validationEndpointUrl,
                httpProxyUrl = httpProxyUrl,
            )
        }

        withContext(Dispatchers.IO) {
            secretStore.geminiApiKey = cleanKey
            secretStore.preferredAuthMode = AuthMode.GEMINI_API_KEY
            resolveEffectiveSessionEnv()
        }

        val status = currentAuthStatus()
        _loginFlowState.value = OAuthLoginFlowState.Completed(
            mode = AuthMode.GEMINI_API_KEY,
            message = status.summary,
        )
        status
    }

    /**
     * Configures third-party API authentication supporting both OpenAI-compatible providers
     * (via [ThirdPartyOpenAiBridgeServer] on `127.0.0.1`) and Gemini-compatible relays
     * (via `customModelsConfig` + `GOOGLE_GEMINI_BASE_URL`).
     */
    suspend fun configureThirdPartyApi(
        config: ThirdPartyApiConfig,
        rawApiKey: String?,
        verifyConnectivity: Boolean = true,
        httpProxyUrl: String? = secretStore.httpProxyUrl,
    ): AuthStatus = authMutex.withLock {
        val cleanBaseUrl = try {
            ThirdPartyOpenAiBridgeServer.normalizeBaseUrl(config.baseUrl)
        } catch (e: IllegalArgumentException) {
            throw ApiKeyValidationException(e.message ?: "第三方 Base URL 格式无效", e)
        }
        val cleanModelId = config.modelId.trim()
        if (cleanModelId.isEmpty() || cleanModelId.any { it.isWhitespace() }) {
            throw ApiKeyValidationException("请输入有效的第三方模型 ID（如 deepseek-chat）")
        }
        val effectiveKey = rawApiKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: secretStore.thirdPartyApiKey
            ?: throw ApiKeyValidationException("请输入第三方 API Key")
        if (effectiveKey.length < 8 || effectiveKey.any { it.isWhitespace() }) {
            throw ApiKeyValidationException("第三方 API Key 格式无效，请检查是否包含空格或截断")
        }

        val normalizedConfig = config.copy(
            baseUrl = cleanBaseUrl,
            modelId = cleanModelId,
            displayLabel = config.displayLabel.trim().ifBlank { cleanModelId },
        )

        terminateActiveLoginInternal()
        persistentSessionController.stopActivePersistentSession()

        if (verifyConnectivity) {
            thirdPartyBridgeServer.verifyConnectivity(
                config = normalizedConfig,
                apiKey = effectiveKey,
                httpProxyUrl = httpProxyUrl,
            )
        }

        withContext(Dispatchers.IO) {
            secretStore.thirdPartyApiConfig = normalizedConfig
            secretStore.thirdPartyApiKey = effectiveKey
            secretStore.preferredAuthMode = AuthMode.THIRD_PARTY_API
            resolveEffectiveSessionEnv()
        }

        val status = currentAuthStatus()
        _loginFlowState.value = OAuthLoginFlowState.Completed(
            mode = AuthMode.THIRD_PARTY_API,
            message = status.summary,
        )
        status
    }

    /**
     * Deterministically signs out and verifies post-conditions:
     * 1. Stops active login, local API bridge, persistent ACP, and terminal sessions;
     * 2. Executes CLI `logout` when OAuth credentials exist and records any remote/CLI failure separately;
     * 3. Synchronously clears Keystore secrets, deletes `agy-cli.env`, resets `settings.json` overrides,
     *    deletes all OAuth credential files, and re-scans disk to verify zero credentials remain.
     */
    suspend fun logoutDetailed(): LogoutResult = authMutex.withLock {
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { purgeLogin() }
    }

    private suspend fun purgeLogin(): LogoutResult {
        val cleanupErrors = ArrayList<String>()
        runCatching { terminateActiveLoginInternal() }.onFailure { cleanupErrors.add("未能结束登录进程") }
        thirdPartyBridgeServer.stop()
        runCatching { persistentSessionController.stopActivePersistentSession() }.onFailure {
            cleanupErrors.add("未能确认后台会话已关闭")
        }
        val hadOAuthFiles = runCatching {
            requireSafeCredentialPaths()
            findOAuthCredentialFiles().isNotEmpty()
        }.getOrElse {
            cleanupErrors.add("无法核验 OAuth 凭据目录")
            false
        }

        val shouldRunCliLogout = cliLogoutRunner != null && hadOAuthFiles
        var cliLogoutAttempted = false
        var cliLogoutSkipped = false
        var cliLogoutOk = !shouldRunCliLogout
        var cliLogoutMsg: String? = null
        if (shouldRunCliLogout) {
            runCatching { cliLogoutRunner?.invoke() }.fold(
                onSuccess = {
                    cliLogoutAttempted = true
                    cliLogoutOk = true
                },
                onFailure = { err ->
                    if (err is CliLogoutSkippedException) {
                        cliLogoutAttempted = false
                        cliLogoutSkipped = true
                        cliLogoutOk = false
                    } else {
                        cliLogoutAttempted = true
                        cliLogoutSkipped = false
                        cliLogoutOk = false
                    }
                    cliLogoutMsg = SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())
                },
            )
        }

        val secretsCleared = runCatching {
            secretStore.clearAuthSecretsSynchronously()
        }.getOrElse { err ->
            cleanupErrors.add("清理加密存储失败(${SensitiveLogSanitizer.redact(err.message.orEmpty())})")
            false
        }

        return run {
            val envPath = paths.agyDynamicCliEnvFile.toPath()
            runCatching { Files.deleteIfExists(envPath) }.onFailure { err ->
                cleanupErrors.add("删除 agy-cli.env 失败(${SensitiveLogSanitizer.redact(err.message.orEmpty())})")
            }
            val cliEnvDeleted = !Files.exists(envPath, LinkOption.NOFOLLOW_LINKS)

            var settingsCleaned = true
            runCatching {
                syncCliSettingsFile(
                    provider = null,
                    effectiveModel = secretStore.selectedModelId,
                    geminiCustomConfig = null,
                )
                if (paths.cliSettingsFile.isFile) {
                    val parsed = prettyJson.parseToJsonElement(
                        paths.cliSettingsFile.readText(StandardCharsets.UTF_8),
                    ) as? JsonObject
                    if (parsed != null) {
                        val prov = parsed["modelProvider"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                        if (prov == "gemini" || "customModelsConfig" in parsed) {
                            settingsCleaned = false
                        }
                    }
                }
            }.onFailure { err ->
                settingsCleaned = false
                cleanupErrors.add("重置 settings.json 失败(${SensitiveLogSanitizer.redact(err.message.orEmpty())})")
            }

            var deletedCount = 0
            val remaining = runCatching {
                requireSafeCredentialPaths()
                deletedCount = purgeGeminiCredentialFilesPreservingHistory(cleanupErrors)
                findOAuthCredentialFiles().map { it.name }
            }.getOrElse {
                cleanupErrors.add("无法核验本地 OAuth 凭据清除结果")
                emptyList()
            }

            val result = LogoutResult(
                deletedCredentialFiles = deletedCount,
                remainingCredentialFiles = remaining,
                secretsCleared = secretsCleared,
                cliEnvDeleted = cliEnvDeleted,
                settingsCleaned = settingsCleaned,
                cliLogoutAttempted = cliLogoutAttempted,
                cliLogoutSucceeded = cliLogoutOk,
                cliLogoutSkipped = cliLogoutSkipped,
                cliLogoutMessage = cliLogoutMsg,
                cleanupErrors = cleanupErrors,
            )
            if (result.localPurgeVerified) {
                secretStore.onboardingCompleted = false
                _loginFlowState.value = OAuthLoginFlowState.Idle
            }
            result
        }
    }

    /**
     * Convenience wrapper around [logoutDetailed] throwing [IOException] if local credential
     * verification detects any undeleted token file or uncleaned secret.
     */
    suspend fun logout(): Int {
        val result = logoutDetailed()
        if (!result.localPurgeVerified) {
            throw IOException(result.toUserMessage())
        }
        return result.deletedCredentialFiles
    }

    private suspend fun verifyGeminiApiKeyOnline(
        apiKey: String,
        endpointUrl: String,
        httpProxyUrl: String?,
    ) = withContext(Dispatchers.IO) {
        val client = clientFactory(httpProxyUrl)
        val req = Request.Builder()
            .url(endpointUrl)
            .get()
            .header("x-goog-api-key", apiKey)
            .header("Accept", "application/json")
            .build()
        val resp = try {
            client.newCall(req).execute()
        } catch (ioe: IOException) {
            throw ApiKeyValidationException(
                "无法连接 Google Gemini API 验证密钥（${SensitiveLogSanitizer.redact(ioe.message ?: "网络不可达")}）。请检查代理配置或关闭在线校验后保存。",
                ioe,
            )
        }
        resp.use { response ->
            when {
                response.isSuccessful -> Unit
                response.code in listOf(400, 401, 403) -> {
                    throw ApiKeyValidationException("Gemini API Key 验证被拒绝 (HTTP ${response.code})，请核对密钥是否正确且未过期")
                }
                else -> {
                    throw ApiKeyValidationException("Gemini API 服务返回异常状态 (HTTP ${response.code})")
                }
            }
        }
    }

    internal fun updateCliSettingsModelProvider(provider: String?) {
        syncCliSettingsFile(
            provider = provider,
            effectiveModel = secretStore.selectedModelId,
            geminiCustomConfig = null,
        )
    }

    internal fun syncCliSettingsFile(
        provider: String?,
        effectiveModel: String?,
        geminiCustomConfig: ThirdPartyApiConfig?,
    ) {
        requireSafeCredentialPaths()
        val settingsFile = paths.cliSettingsFile
        settingsFile.parentFile?.mkdirs()

        val existingMap = LinkedHashMap<String, JsonElement>()
        if (settingsFile.isFile) {
            runCatching {
                val parsed = prettyJson.parseToJsonElement(settingsFile.readText(StandardCharsets.UTF_8))
                if (parsed is JsonObject) {
                    existingMap.putAll(parsed)
                }
            }
        }

        if (provider.isNullOrBlank()) {
            val currentVal = existingMap["modelProvider"]?.let { elem ->
                runCatching { elem.jsonPrimitive.content }.getOrNull()
            }
            if (currentVal == "gemini") {
                existingMap.remove("modelProvider")
            }
        } else {
            existingMap["modelProvider"] = JsonPrimitive(provider)
        }

        val cleanModel = effectiveModel?.trim().orEmpty()
        if (cleanModel.isEmpty()) {
            existingMap.remove("model")
        } else {
            existingMap["model"] = JsonPrimitive(cleanModel)
        }

        if (geminiCustomConfig != null && geminiCustomConfig.protocol == ThirdPartyProtocol.GEMINI_COMPATIBLE) {
            val sanitizedBase = ThirdPartyOpenAiBridgeServer.sanitizePersistableEndpointOrNull(geminiCustomConfig.baseUrl)
            if (sanitizedBase != null) {
                val baseWithoutScheme = ThirdPartyOpenAiBridgeServer.stripSchemeForGeminiCustomModelUri(sanitizedBase)
                val labelKey = geminiCustomConfig.effectiveLabel
                val customEntry = buildJsonObject {
                    put(
                        "modelName",
                        JsonPrimitive("gemini-api://$baseWithoutScheme/models/${geminiCustomConfig.modelId.trim()}"),
                    )
                    put("label", JsonPrimitive(labelKey))
                    put("maxTokens", JsonPrimitive(geminiCustomConfig.maxTokens.coerceAtLeast(4096)))
                    put(
                        "toolFormatterType",
                        JsonPrimitive(
                            if (geminiCustomConfig.nativeToolCalling) {
                                "TOOL_FORMATTER_TYPE_NONE"
                            } else {
                                "TOOL_FORMATTER_TYPE_XML"
                            },
                        ),
                    )
                    put(
                        "modelFeatures",
                        buildJsonObject {
                            put("supportsImages", JsonPrimitive(geminiCustomConfig.supportsImages))
                            put("supportsVideo", JsonPrimitive(false))
                            put("supportsPdf", JsonPrimitive(false))
                            put("supportsAudio", JsonPrimitive(false))
                            put("supportsToolCalls", JsonPrimitive(true))
                            put("supportsThinking", JsonPrimitive(geminiCustomConfig.supportsThinking))
                        },
                    )
                }
                existingMap["customModelsConfig"] = buildJsonObject {
                    put(
                        "customModels",
                        buildJsonObject {
                            put(labelKey, customEntry)
                        },
                    )
                }
            } else {
                existingMap.remove("customModelsConfig")
            }
        } else {
            existingMap.remove("customModelsConfig")
        }

        if (existingMap.isEmpty()) {
            if (settingsFile.exists()) {
                settingsFile.writeText("{}\n", StandardCharsets.UTF_8)
                setOwnerRwOnly(settingsFile)
            }
            return
        }

        val encoded = prettyJson.encodeToString(JsonObject.serializer(), JsonObject(existingMap)) + "\n"
        settingsFile.writeText(encoded, StandardCharsets.UTF_8)
        setOwnerRwOnly(settingsFile)
    }

    /**
     * Persists ONLY non-secret CLI preferences (`AGY_PREFERRED_MODEL`, `AGY_PREFERRED_EFFORT`,
     * and credential-free `GOOGLE_GEMINI_BASE_URL`) to `files/run/agy-cli.env`.
     *
     * Security invariant (§6.5): Long-lived API keys (`GEMINI_API_KEY` / third-party keys) are
     * NEVER written to plaintext files on disk; they remain encrypted in Keystore and are passed
     * exclusively via child-process memory environments (`ProcessBuilder` / `TerminalSession`).
     */
    private fun writeDynamicCliEnvFile(env: EffectiveModelSessionEnv) {
        runCatching {
            val envFile = paths.agyDynamicCliEnvFile
            envFile.parentFile?.mkdirs()
            val safeBaseUrl = ThirdPartyOpenAiBridgeServer.sanitizePersistableEndpointOrNull(env.googleGeminiBaseUrl)
            val content = buildString {
                appendLine("# Auto-generated non-secret CLI preferences (owner-only 0600; NO API keys stored here)")
                appendShellExport("AGY_PREFERRED_MODEL", env.preferredCliModel)
                appendShellExport("AGY_PREFERRED_EFFORT", env.preferredCliEffort)
                appendShellExport("GOOGLE_GEMINI_BASE_URL", safeBaseUrl)
            }
            envFile.writeText(content, StandardCharsets.UTF_8)
            setOwnerRwOnly(envFile)
        }
    }

    private fun StringBuilder.appendShellExport(varName: String, rawValue: String?) {
        if (rawValue.isNullOrBlank()) {
            appendLine("unset $varName")
        } else {
            val escaped = rawValue.replace("'", "'\"'\"'")
            appendLine("export $varName='$escaped'")
        }
    }

    private fun requireSafeCredentialPaths() {
        val file = paths.cliSettingsFile
        if (listOf(paths.homeDir, paths.geminiDir, file.parentFile, file).any { Files.isSymbolicLink(it.toPath()) }) {
            throw IOException("Refusing a symlink in the CLI credential/settings path")
        }
    }

    internal fun findOAuthCredentialFiles(): List<File> {
        val root = paths.geminiDir
        if (!root.isDirectory) return emptyList()
        val matches = ArrayList<File>()
        Files.walkFileTree(
            root.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != root.toPath()) {
                        val name = dir.fileName?.toString()?.lowercase().orEmpty()
                        if (name in PRESERVED_HISTORY_DIRS) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val f = file.toFile()
                    if (isCredentialFileName(f.name)) {
                        matches.add(f)
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return matches
    }

    private fun purgeGeminiCredentialFilesPreservingHistory(
        cleanupErrors: MutableList<String>? = null,
    ): Int {
        val targets = findOAuthCredentialFiles()
        var deleted = 0
        for (file in targets) {
            runCatching {
                if (Files.deleteIfExists(file.toPath())) {
                    deleted++
                }
            }.onFailure { err ->
                cleanupErrors?.add(
                    "删除凭据 ${file.name} 失败(${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())})",
                )
            }
        }
        return deleted
    }

    private fun enforceOwnerOnlyOnCredentialFiles() {
        for (file in findOAuthCredentialFiles()) {
            if (!Files.isSymbolicLink(file.toPath())) setOwnerRwOnly(file)
        }
    }

    private fun terminateActiveLoginInternal() {
        activeTimeoutJob?.cancel()
        activeTimeoutJob = null
        activeMonitorJob?.cancel()
        activeMonitorJob = null

        val proc = activeLoginProcessGroup
        activeLoginProcessGroup = null
        proc?.terminateProcessGroup()
        oauthBridgeServer.stop()
    }

    private fun startOutputScanner(
        owner: ProcessGroupLauncher.ManagedProcessGroup,
        stream: java.io.InputStream,
        diagnosticTail: StringBuilder,
    ) {
        Thread(
            {
                runCatching {
                    stream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
                        if (activeLoginProcessGroup !== owner) return@forEachLine
                        val sanitized = SensitiveLogSanitizer.redact(line)
                        synchronized(diagnosticTail) {
                            if (diagnosticTail.length > 2048) {
                                diagnosticTail.delete(0, diagnosticTail.length - 1024)
                            }
                            diagnosticTail.appendLine(sanitized)
                        }
                        extractAuthUrlFromConsoleLine(line)?.let { detectedUrl ->
                            val cur = _loginFlowState.value
                            if (cur is OAuthLoginFlowState.AwaitingBrowserCallback && cur.authUrl == null) {
                                val parsed = runCatching {
                                    oauthBridgeServer.parseAndValidateOutboundAuthUrl(detectedUrl)
                                }.getOrNull()
                                if (parsed != null && activeLoginProcessGroup === owner) {
                                    _loginFlowState.compareAndSet(cur, cur.copy(
                                        authUrl = parsed.authUrl,
                                        expectedCallbackPort = parsed.expectedCallbackPort ?: cur.expectedCallbackPort,
                                        usesStdinCodePrompt = cur.usesStdinCodePrompt || parsed.usesRemoteCodeCallback,
                                        statusMessage = "已捕获 Google OAuth 授权地址，请在浏览器完成登录。",
                                    ))
                                }
                            }
                        }
                        if (line.contains("paste the authorization code", ignoreCase = true)) {
                            val cur = _loginFlowState.value
                            if (cur is OAuthLoginFlowState.AwaitingBrowserCallback && !cur.usesStdinCodePrompt) {
                                if (activeLoginProcessGroup === owner) {
                                    _loginFlowState.compareAndSet(cur, cur.copy(usesStdinCodePrompt = true))
                                }
                            }
                        }
                    }
                }
            },
            "agydroid-login-output-scanner",
        ).apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        const val DEFAULT_LOGIN_TIMEOUT_MS: Long = 180_000L
        const val DEFAULT_GEMINI_MODELS_URL =
            "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1"

        private val PRESERVED_HISTORY_DIRS = setOf(
            "conversations",
            "sessions",
            "history",
            "brain",
            "log",
            "logs",
            "workspace",
        )

        private val EXACT_CREDENTIAL_FILENAMES = setOf(
            "oauth_creds.json",
            "credentials.json",
            "google_accounts.json",
            "google_account_id",
            "auth.json",
            "token.json",
            "tokens.json",
            "adc.json",
            "application_default_credentials.json",
        )

        private val CONSOLE_HTTPS_URL_REGEX = Regex("""https://[^\s"'<>]+""")

        internal fun isCredentialFileName(fileName: String): Boolean {
            val lower = fileName.lowercase()
            if (lower == "settings.json" || lower == "mcp_config.json") return false
            if (lower in EXACT_CREDENTIAL_FILENAMES) return true
            return lower.contains("oauth") ||
                lower.contains("token") ||
                lower.contains("cred") ||
                lower.contains("keyring") ||
                lower.startsWith(".auth")
        }

        internal fun extractAuthUrlFromConsoleLine(line: String): String? {
            val match = CONSOLE_HTTPS_URL_REGEX.find(line)?.value?.trimEnd('.', ',', ')', ']') ?: return null
            return if (match.contains("accounts.google.com") || match.contains("oauth") || match.contains("redirect_uri=")) {
                match
            } else {
                null
            }
        }

        private fun looksLikeTtyRequirement(output: String): Boolean {
            val lower = output.lowercase()
            return lower.contains("not a tty") ||
                lower.contains("inappropriate ioctl") ||
                lower.contains("requires a tty") ||
                lower.contains("interactive terminal")
        }

        private fun setOwnerRwOnly(file: File) {
            if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return
            runCatching {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
            }.onFailure {
                file.setReadable(false, false)
                file.setWritable(false, false)
                file.setExecutable(false, false)
                file.setReadable(true, true)
                file.setWritable(true, true)
            }
        }
    }
}
