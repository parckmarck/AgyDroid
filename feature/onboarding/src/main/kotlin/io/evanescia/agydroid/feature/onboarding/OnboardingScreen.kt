package io.evanescia.agydroid.feature.onboarding

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.evanescia.agydroid.core.designsystem.EvanesciaCrestBanner
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.EvanesciaScreenBackdrop
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingCard
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import io.evanescia.agydroid.core.runtime.AgyAuthManager
import io.evanescia.agydroid.core.runtime.AgyBinaryManager
import io.evanescia.agydroid.core.runtime.ModelAndEffortCatalog
import io.evanescia.agydroid.core.runtime.NetworkProbe
import io.evanescia.agydroid.core.runtime.OkHttpProxyFactory
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingScreen(
    runtimeEnvManager: RuntimeEnvManager,
    onOnboardingCompleted: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val authManager = runtimeEnvManager.authManager
    val binaryManager = runtimeEnvManager.binaryManager
    val secretStore = runtimeEnvManager.secretStore

    val loginFlowState by authManager.loginFlowState.collectAsStateWithLifecycle()

    // Step 1: Bootstrap state
    var isBootstrapInstalled by remember {
        mutableStateOf(
            runtimeEnvManager.bootstrapInstaller.isInstalled(RuntimeEnvManager.LOCKED_BOOTSTRAP_VERSION),
        )
    }
    var bootstrapBusy by remember { mutableStateOf(false) }
    var bootstrapMessage by remember { mutableStateOf<String?>(null) }

    // Step 2: Proxy & 4-channel network probe state
    var proxyInput by remember { mutableStateOf(secretStore.httpProxyUrl.orEmpty()) }
    var proxySavedNotice by remember { mutableStateOf<String?>(null) }
    var probeBusy by remember { mutableStateOf(false) }
    var probeReport by remember { mutableStateOf<NetworkProbe.FourChannelReport?>(null) }

    // Step 3: agy binary download / custom import / rollback state
    var isBinaryInstalled by remember { mutableStateOf(binaryManager.isInstalled()) }
    var canRollbackBinary by remember { mutableStateOf(binaryManager.canRollback()) }
    var activeBinaryMeta by remember { mutableStateOf(binaryManager.activeMetadata()) }
    var agreeOfficialDownload by remember { mutableStateOf(false) }
    var binaryBusy by remember { mutableStateOf(false) }
    var downloadProgressFraction by remember { mutableStateOf<Float?>(null) }
    var downloadProgressLabel by remember { mutableStateOf<String?>(null) }
    var binaryMessage by remember { mutableStateOf<String?>(null) }

    var pendingCustomCandidate by remember { mutableStateOf<AgyBinaryManager.CustomImportCandidate?>(null) }
    var customRiskAccepted by remember { mutableStateOf(false) }

    // Step 4: Auth tab (0 = Google OAuth, 1 = Gemini API Key, 2 = Third-Party API)
    var selectedAuthTab by remember {
        mutableIntStateOf(
            when (authManager.currentAuthStatus().mode) {
                AgyAuthManager.AuthMode.GEMINI_API_KEY -> 1
                AgyAuthManager.AuthMode.THIRD_PARTY_API -> 2
                else -> 0
            },
        )
    }
    var authStatus by remember { mutableStateOf(authManager.currentAuthStatus()) }
    var autoOpenedUrl by remember { mutableStateOf<String?>(null) }
    var manualCallbackInput by remember { mutableStateOf("") }
    var authFeedbackMessage by remember { mutableStateOf<String?>(null) }

    var apiKeyInput by remember { mutableStateOf("") }
    var verifyApiKeyOnline by remember { mutableStateOf(true) }
    var apiKeyBusy by remember { mutableStateOf(false) }

    val initTp = remember { secretStore.thirdPartyApiConfig ?: ThirdPartyApiConfig() }
    var tpPresetId by remember { mutableStateOf(initTp.presetId) }
    var tpProtocol by remember { mutableStateOf(initTp.protocol) }
    var tpBaseUrl by remember { mutableStateOf(initTp.baseUrl) }
    var tpModelId by remember { mutableStateOf(initTp.modelId) }
    var tpApiKeyInput by remember { mutableStateOf("") }
    var tpVerifyOnline by remember { mutableStateOf(true) }

    fun refreshBinaryAndAuthSnapshots() {
        isBootstrapInstalled = runtimeEnvManager.bootstrapInstaller.isInstalled(RuntimeEnvManager.LOCKED_BOOTSTRAP_VERSION)
        isBinaryInstalled = binaryManager.isInstalled()
        canRollbackBinary = binaryManager.canRollback()
        activeBinaryMeta = binaryManager.activeMetadata()
        authStatus = authManager.currentAuthStatus()
    }

    // Automatically open Custom Tabs once when a new OAuth authorization URL is reported
    LaunchedEffect(loginFlowState) {
        when (val state = loginFlowState) {
            is AgyAuthManager.OAuthLoginFlowState.AwaitingBrowserCallback -> {
                val url = state.authUrl
                if (!url.isNullOrBlank() && autoOpenedUrl != url) {
                    autoOpenedUrl = url
                    val mode = CustomTabsLauncher.openAuthUrl(context, url)
                    authManager.markBrowserLaunched()
                    if (mode == CustomTabsLauncher.LaunchMode.NO_BROWSER_AVAILABLE) {
                        authFeedbackMessage = "未检测到系统浏览器，请点击“复制授权链接”在其他浏览器或设备打开，再粘贴回调链接。"
                    }
                }
            }
            is AgyAuthManager.OAuthLoginFlowState.Completed -> {
                authStatus = authManager.currentAuthStatus()
                authFeedbackMessage = state.message
            }
            is AgyAuthManager.OAuthLoginFlowState.CancelledOrFailed -> {
                autoOpenedUrl = null
                authStatus = authManager.currentAuthStatus()
                authFeedbackMessage = state.message
            }
            else -> Unit
        }
    }

    DisposableEffect(binaryManager) {
        onDispose { pendingCustomCandidate?.let(binaryManager::discardCustomCandidate) }
    }

    val importDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        binaryBusy = true
        binaryMessage = null
        scope.launch {
            val displayName = resolveDocumentDisplayName(context, uri)
            runCatching {
                binaryManager.prepareCustomImportCandidate(
                    openInput = {
                        context.contentResolver.openInputStream(uri)
                            ?: error("无法读取所选文件流")
                    },
                    sourceLabel = displayName,
                )
            }.onSuccess { candidate ->
                customRiskAccepted = false
                pendingCustomCandidate = candidate
            }.onFailure { err ->
                binaryMessage = SensitiveLogSanitizer.redact(err.message ?: "解析导入文件失败")
            }
            binaryBusy = false
        }
    }

    EvanesciaScreenBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            EvanesciaCrestBanner(
                title = "欢迎使用 AgyDroid",
                subtitle = "安装运行环境、检查网络并登录账号。APK 不含闭源 agy，需自行下载或导入。proot 仅映射路径，不是安全沙盒。",
                badgeText = "AGYDROID  |  首次引导",
            )

            // ==================== Step 1: Bootstrap ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.SakuraPrimary,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "1. 运行时底座初始化",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = if (isBootstrapInstalled) {
                            "状态：已就绪 (${RuntimeEnvManager.LOCKED_BOOTSTRAP_VERSION})"
                        } else {
                            "状态：尚未解压内置 Termux 开源精简底座（要求剩余存储 >= 500 MB）"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = !bootstrapBusy,
                            onClick = {
                                bootstrapBusy = true
                                scope.launch {
                                    bootstrapMessage = runCatching {
                                        val summary = runtimeEnvManager.ensureRuntimeReady(forceReset = false)
                                        refreshBinaryAndAuthSnapshots()
                                        if (summary.skippedAlreadyCurrent) {
                                            "底座已是最新版本并完成 loader-lib / shims / DNS 刷新。"
                                        } else {
                                            "底座原子解压完成：共释放 ${summary.extractedFiles} 个文件与 ${summary.createdSymlinks} 条软链。"
                                        }
                                    }.getOrElse { err ->
                                        "底座准备失败：${err.message ?: err::class.simpleName}"
                                    }
                                    bootstrapBusy = false
                                }
                            },
                        ) {
                            Text(if (isBootstrapInstalled) "校验并刷新底座环境" else "解压运行时底座")
                        }

                        FeiyingOutlinedButton(
                            enabled = !bootstrapBusy,
                            onClick = {
                                bootstrapBusy = true
                                scope.launch {
                                    bootstrapMessage = runCatching {
                                        val diag = runtimeEnvManager.runRuntimeDiagnostics()
                                        refreshBinaryAndAuthSnapshots()
                                        diag.summary()
                                    }.getOrElse { err ->
                                        "底座自检失败：${err.message ?: err::class.simpleName}"
                                    }
                                    bootstrapBusy = false
                                }
                            },
                        ) {
                            Text("运行 UID/ELF 自检")
                        }
                    }
                    if (bootstrapBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    bootstrapMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== Step 2: Proxy & 4-Channel Network Probe ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.MoonViolet,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "2. 代理配置与四链路连通性自检",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "区分宿主下载器、proot 内 CLI、外部系统浏览器与 127.0.0.1 本地回环四条独立链路（本地回环流量自动排除代理）。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = proxyInput,
                        onValueChange = { proxyInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("可选 App 代理 (如 http://127.0.0.1:7890 或 socks5://127.0.0.1:7891)") },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingOutlinedButton(
                            enabled = !probeBusy,
                            onClick = {
                                proxySavedNotice = runCatching {
                                    val parsed = OkHttpProxyFactory.parseProxyUrlOrNull(proxyInput)
                                    secretStore.httpProxyUrl = parsed?.rawUrl
                                    if (parsed == null) {
                                        "已清除 App 代理配置（将使用直连或系统级 VPN）。"
                                    } else {
                                        "已保存代理：${parsed.sanitizedDisplayUrl}（127.0.0.1 回环已自动排除）。"
                                    }
                                }.getOrElse { err ->
                                    "代理格式错误：${err.message}"
                                }
                            },
                        ) {
                            Text("保存代理设置")
                        }

                        FeiyingBladeButton(
                            enabled = !probeBusy,
                            onClick = {
                                probeBusy = true
                                scope.launch {
                                    runCatching {
                                        val parsed = OkHttpProxyFactory.parseProxyUrlOrNull(proxyInput)
                                        secretStore.httpProxyUrl = parsed?.rawUrl
                                        runtimeEnvManager.runFourChannelProbe(
                                            httpProxyUrl = parsed?.rawUrl,
                                            browserExplicitlyVerified = authStatus.mode == AgyAuthManager.AuthMode.GOOGLE_OAUTH && authStatus.isAuthenticated,
                                        )
                                    }.onSuccess { report ->
                                        probeReport = report
                                        proxySavedNotice = null
                                    }.onFailure { err ->
                                        proxySavedNotice = "四链路检测异常：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                    }
                                    probeBusy = false
                                }
                            },
                        ) {
                            Text("执行四链路检测")
                        }
                    }
                    if (probeBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    proxySavedNotice?.let { notice ->
                        Text(text = notice, style = MaterialTheme.typography.bodySmall)
                    }
                    probeReport?.let { report ->
                        Text(
                            text = report.toPlainTextSummary(),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            // ==================== Step 3: agy Binary Download / Import / Rollback ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.ArbiterGold,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "3. 获取与校验 Antigravity CLI (agy)",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                val currentDesc = if (isBinaryInstalled) {
                    val meta = activeBinaryMeta
                    if (meta != null) {
                        val trustText = when (meta.trustLevel) {
                            AgyBinaryManager.SourceTrustLevel.OFFICIAL_HTTPS_HASH_VERIFIED -> "官方 HTTPS 哈希校验通过"
                            AgyBinaryManager.SourceTrustLevel.UNVERIFIED_CUSTOM_IMPORT_REQUIRES_RISK_CONSENT -> "用户手动导入（未验证官方签名）"
                        }
                        "当前已安装：版本 ${meta.version} | $trustText | SHA-256: ${meta.sha256.take(16)}..."
                    } else {
                        "当前已检测到可执行 files/bin/agy"
                    }
                } else {
                    "当前尚未安装 agy 二进制"
                }
                Text(text = currentDesc, style = MaterialTheme.typography.bodyMedium)

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Checkbox(
                        checked = agreeOfficialDownload,
                        onCheckedChange = { agreeOfficialDownload = it },
                        enabled = !binaryBusy,
                    )
                    Text(
                        text = "我同意从 Google Antigravity 官方更新源在线下载闭源 agy 可执行文件并执行本地哈希与握手自检",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FeiyingBladeButton(
                        enabled = !binaryBusy && isBootstrapInstalled && agreeOfficialDownload,
                        onClick = {
                            binaryBusy = true
                            binaryMessage = null
                            downloadProgressFraction = 0f
                            downloadProgressLabel = "正在请求官方更新清单..."
                            scope.launch {
                                runCatching {
                                    binaryManager.installFromOfficialRelease(
                                        httpProxyUrl = secretStore.httpProxyUrl,
                                        onProgress = { downloaded, total ->
                                            val dlMb = downloaded / (1024f * 1024f)
                                            if (total > 0L) {
                                                val totalMb = total / (1024f * 1024f)
                                                downloadProgressFraction = (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                                downloadProgressLabel = "下载中：%.1f / %.1f MB".format(dlMb, totalMb)
                                            } else {
                                                downloadProgressFraction = null
                                                downloadProgressLabel = "已下载：%.1f MB".format(dlMb)
                                            }
                                        },
                                    )
                                }.onSuccess { res ->
                                    refreshBinaryAndAuthSnapshots()
                                    binaryMessage = "安装成功：agy ${res.metadata.version}（官方哈希校验 + ELF 页对齐 + ACP 握手自检全部通过${if (res.backedUpPreviousBinary) "，旧版已备份至 agy.bak" else ""}）。"
                                }.onFailure { err ->
                                    refreshBinaryAndAuthSnapshots()
                                    binaryMessage = "官方下载或自检失败：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}"
                                }
                                downloadProgressFraction = null
                                downloadProgressLabel = null
                                binaryBusy = false
                            }
                        },
                    ) {
                        Text(if (isBinaryInstalled) "在线升级官方 agy" else "在线下载官方 agy")
                    }

                    FeiyingOutlinedButton(
                        enabled = !binaryBusy && isBootstrapInstalled,
                        onClick = {
                            importDocumentLauncher.launch(arrayOf("*/*"))
                        },
                    ) {
                        Text("手动导入本地包")
                    }
                }

                if (canRollbackBinary) {
                    FeiyingOutlinedButton(
                        enabled = !binaryBusy,
                        onClick = {
                            binaryBusy = true
                            scope.launch {
                                val ok = binaryManager.rollbackToBackup()
                                refreshBinaryAndAuthSnapshots()
                                binaryMessage = if (ok) {
                                    "已成功从 agy.bak 回滚恢复至上一可用版本并通过启动校验。"
                                } else {
                                    "回滚失败：未找到有效的可启动 agy.bak 备份文件。"
                                }
                                binaryBusy = false
                            }
                        },
                    ) {
                        Text("回滚至上一可用版本 (agy.bak)")
                    }
                }

                if (binaryBusy) {
                    val prog = downloadProgressFraction
                    if (prog != null) {
                        LinearProgressIndicator(
                            progress = { prog },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    downloadProgressLabel?.let { lbl ->
                        Text(text = lbl, style = MaterialTheme.typography.bodySmall)
                    }
                }

                binaryMessage?.let { msg ->
                    Text(text = msg, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // ==================== Step 4: Multi-Path Authentication ====================
        FeiyingCard(
            accentColor = EvanesciaPalette.SakuraPrimary,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "4. 账号授权与认证",
                    style = MaterialTheme.typography.titleMedium,
                    color = EvanesciaPalette.SakuraSoft,
                )
                Text(
                    text = "当前状态：${authStatus.summary}",
                    style = MaterialTheme.typography.bodyMedium,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = selectedAuthTab == 0,
                        onClick = { selectedAuthTab = 0 },
                        label = { Text("Google 账号 OAuth") },
                    )
                    FilterChip(
                        selected = selectedAuthTab == 1,
                        onClick = { selectedAuthTab = 1 },
                        label = { Text("Gemini API Key (免浏览器)") },
                    )
                    FilterChip(
                        selected = selectedAuthTab == 2,
                        onClick = { selectedAuthTab = 2 },
                        label = { Text("第三方 API 接入") },
                    )
                }

                if (selectedAuthTab == 0) {
                    val isLoginStarting = loginFlowState is AgyAuthManager.OAuthLoginFlowState.StartingProcess
                    val awaitingState = loginFlowState as? AgyAuthManager.OAuthLoginFlowState.AwaitingBrowserCallback

                    Text(
                        text = "通过独立短期进程 agy acp --login 发起授权。完成浏览器授权后，支持粘贴官方授权码、https://antigravity.google/oauth-callback 链接，或本地 127.0.0.1 回调链接完成登录。",
                        style = MaterialTheme.typography.bodySmall,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = isBootstrapInstalled && isBinaryInstalled && !isLoginStarting && awaitingState == null,
                            onClick = {
                                authFeedbackMessage = null
                                autoOpenedUrl = null
                                scope.launch {
                                    runCatching {
                                        authManager.startGoogleOAuthLogin(httpProxyUrl = secretStore.httpProxyUrl)
                                    }.onFailure { err ->
                                        authFeedbackMessage = "启动登录失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                    }
                                }
                            },
                        ) {
                            Text("Google 账号登录")
                        }

                        if (awaitingState != null || isLoginStarting) {
                            FeiyingOutlinedButton(
                                onClick = {
                                    scope.launch {
                                        authManager.cancelActiveOAuthLogin()
                                    }
                                },
                            ) {
                                Text(
                                    if (awaitingState?.returnedFromBrowserWithoutCompletion == true) {
                                        "取消本次登录并重试"
                                    } else {
                                        "取消登录"
                                    },
                                )
                            }
                        }
                    }

                    if (isLoginStarting) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    if (awaitingState != null) {
                        Text(
                            text = awaitingState.statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (awaitingState.returnedFromBrowserWithoutCompletion) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )

                        awaitingState.authUrl?.let { authUrl ->
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FeiyingOutlinedButton(
                                    onClick = {
                                        CustomTabsLauncher.openAuthUrl(context, authUrl)
                                        authManager.markBrowserLaunched()
                                    },
                                ) {
                                    Text("重新打开浏览器")
                                }
                                FeiyingOutlinedButton(
                                    onClick = {
                                        copyToClipboard(context, "AgyDroid OAuth URL", authUrl)
                                        authFeedbackMessage = "已复制授权链接，可粘贴至任意浏览器或跨设备完成登录。"
                                    },
                                ) {
                                    Text("复制授权链接")
                                }
                            }
                        }

                        OutlinedTextField(
                            value = manualCallbackInput,
                            onValueChange = { manualCallbackInput = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = {
                                if (awaitingState.usesStdinCodePrompt) {
                                    Text("粘贴网页授权码或 https://antigravity.google/oauth-callback?... 链接")
                                } else {
                                    val portHint = awaitingState.expectedCallbackPort?.toString() ?: "<port>"
                                    Text("手动兜底：粘贴 http://127.0.0.1:$portHint/callback?code=... 链接")
                                }
                            },
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FeiyingOutlinedButton(
                                onClick = {
                                    val clip = readFromClipboard(context)
                                    if (!clip.isNullOrBlank()) {
                                        manualCallbackInput = clip.trim()
                                    }
                                },
                            ) {
                                Text("从剪贴板填入")
                            }
                            FeiyingBladeButton(
                                enabled = manualCallbackInput.isNotBlank(),
                                onClick = {
                                    scope.launch {
                                        runCatching {
                                            authManager.replayManualCallbackUrl(manualCallbackInput)
                                        }.onSuccess { res ->
                                            authFeedbackMessage = res.message
                                            if (res.success) {
                                                manualCallbackInput = ""
                                            }
                                        }.onFailure { err ->
                                            authFeedbackMessage = "回调校验阻断：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                        }
                                    }
                                },
                            ) {
                                Text(
                                    if (awaitingState.usesStdinCodePrompt) {
                                        "提交授权码 / 回调链接"
                                    } else {
                                        "本地重放回调完成授权"
                                    },
                                )
                            }
                        }
                    }
                } else if (selectedAuthTab == 1) {
                    Text(
                        text = "无需打开系统浏览器：密钥经 Android Keystore 加密保存，并自动在 settings.json 配置 modelProvider=\"gemini\"。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = apiKeyInput,
                        onValueChange = { apiKeyInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("输入 Google AI Studio Gemini API Key") },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = verifyApiKeyOnline,
                            onCheckedChange = { verifyApiKeyOnline = it },
                            enabled = !apiKeyBusy,
                        )
                        Text(
                            text = "保存前在线校验 API Key 连通性（走当前 App 代理）",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    FeiyingBladeButton(
                        enabled = !apiKeyBusy && apiKeyInput.isNotBlank(),
                        onClick = {
                            apiKeyBusy = true
                            authFeedbackMessage = null
                            scope.launch {
                                runCatching {
                                    authManager.configureGeminiApiKey(
                                        rawApiKey = apiKeyInput,
                                        verifyConnectivity = verifyApiKeyOnline,
                                        httpProxyUrl = secretStore.httpProxyUrl,
                                    )
                                }.onSuccess { status ->
                                    apiKeyInput = ""
                                    authStatus = status
                                    authFeedbackMessage = "Gemini API Key 配置完成：${status.summary}"
                                }.onFailure { err ->
                                    authFeedbackMessage = "API Key 配置失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                }
                                apiKeyBusy = false
                            }
                        },
                    ) {
                        Text("验证并保存 API Key")
                    }
                    if (apiKeyBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                } else {
                    Text(
                        text = "通过本地 127.0.0.1 协议桥接接入 DeepSeek、硅基流动、OpenRouter、阿里百炼、Kimi 等第三方 OpenAI 兼容接口，或自定义 Gemini 中转服务。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ModelAndEffortCatalog.THIRD_PARTY_PRESETS.forEach { preset ->
                            FilterChip(
                                selected = tpPresetId == preset.id,
                                onClick = {
                                    tpPresetId = preset.id
                                    tpProtocol = preset.protocol
                                    tpBaseUrl = preset.defaultBaseUrl
                                    tpModelId = preset.defaultModelId
                                },
                                label = { Text(preset.name) },
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = tpProtocol == ThirdPartyProtocol.OPENAI_COMPATIBLE,
                            onClick = { tpProtocol = ThirdPartyProtocol.OPENAI_COMPATIBLE },
                            label = { Text("OpenAI 兼容") },
                        )
                        FilterChip(
                            selected = tpProtocol == ThirdPartyProtocol.GEMINI_COMPATIBLE,
                            onClick = { tpProtocol = ThirdPartyProtocol.GEMINI_COMPATIBLE },
                            label = { Text("Gemini 兼容") },
                        )
                    }
                    OutlinedTextField(
                        value = tpBaseUrl,
                        onValueChange = { tpBaseUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("第三方 Base URL") },
                    )
                    OutlinedTextField(
                        value = tpModelId,
                        onValueChange = { tpModelId = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("模型 ID (如 deepseek-chat)") },
                    )
                    OutlinedTextField(
                        value = tpApiKeyInput,
                        onValueChange = { tpApiKeyInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("输入第三方 API Key") },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = tpVerifyOnline,
                            onCheckedChange = { tpVerifyOnline = it },
                            enabled = !apiKeyBusy,
                        )
                        Text(
                            text = "启用前在线校验连通性",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    FeiyingBladeButton(
                        enabled = !apiKeyBusy && tpBaseUrl.isNotBlank() && tpModelId.isNotBlank() && tpApiKeyInput.isNotBlank(),
                        onClick = {
                            apiKeyBusy = true
                            authFeedbackMessage = null
                            scope.launch {
                                val preset = ModelAndEffortCatalog.THIRD_PARTY_PRESETS.firstOrNull { it.id == tpPresetId }
                                val cfg = ThirdPartyApiConfig(
                                    presetId = tpPresetId,
                                    protocol = tpProtocol,
                                    baseUrl = tpBaseUrl,
                                    modelId = tpModelId,
                                    displayLabel = if (preset != null) "${preset.name} (${tpModelId.trim()})" else tpModelId.trim(),
                                    supportsImages = preset?.supportsImagesByDefault ?: true,
                                    supportsThinking = preset?.supportsThinkingByDefault ?: true,
                                )
                                runCatching {
                                    authManager.configureThirdPartyApi(
                                        config = cfg,
                                        rawApiKey = tpApiKeyInput,
                                        verifyConnectivity = tpVerifyOnline,
                                        httpProxyUrl = secretStore.httpProxyUrl,
                                    )
                                }.onSuccess { status ->
                                    tpApiKeyInput = ""
                                    authStatus = status
                                    authFeedbackMessage = "第三方 API 配置完成：${status.summary}"
                                }.onFailure { err ->
                                    authFeedbackMessage = "第三方 API 配置失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                }
                                apiKeyBusy = false
                            }
                        },
                    ) {
                        Text("验证并启用第三方 API")
                    }
                    if (apiKeyBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }

                if (authStatus.isAuthenticated) {
                    FeiyingOutlinedButton(
                        onClick = {
                            scope.launch {
                                val logoutRes = authManager.logoutDetailed()
                                refreshBinaryAndAuthSnapshots()
                                authFeedbackMessage = logoutRes.toUserMessage()
                            }
                        },
                    ) {
                        Text("退出当前账号")
                    }
                }

                authFeedbackMessage?.let { msg ->
                    Text(text = msg, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        val readyToFinish = isBootstrapInstalled && isBinaryInstalled && authStatus.isAuthenticated
        FeiyingBladeButton(
            enabled = readyToFinish && !bootstrapBusy && !binaryBusy && !apiKeyBusy,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                secretStore.onboardingCompleted = true
                onOnboardingCompleted()
            },
        ) {
            Text(if (readyToFinish) "完成引导，进入主工作台" else "请先完成底座、agy 安装与账号认证")
        }
        }
    }

    // High-risk dynamic code execution confirmation dialog for unverified local/custom imports
    pendingCustomCandidate?.let { candidate ->
        val elf = candidate.elfReport
        val alignHex = "0x" + elf.minLoadAlignment.toString(16)
        AlertDialog(
            onDismissRequest = {
                binaryManager.discardCustomCandidate(candidate)
                pendingCustomCandidate = null
            },
            title = { Text("高风险动态二进制导入确认") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = candidate.untrustedWarningBanner,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        text = buildString {
                            appendLine("文件来源：${candidate.sourceLabel}")
                            appendLine("解压体积：${candidate.fileSizeBytes / 1024} KB")
                            appendLine("实际 SHA-256：${candidate.actualSha256}")
                            appendLine("ELF64 ARM64 架构：${if (elf.isArm64) "是 (EM_AARCH64)" else "否 (machine=${elf.machine})"}")
                            append("PT_LOAD 最小对齐：$alignHex (16KB 页兼容：${elf.is16KbPageAligned})")
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = customRiskAccepted,
                            onCheckedChange = { customRiskAccepted = it },
                        )
                        Text(
                            text = "我已知悉该文件无官方哈希校验，确认来源可信并同意在应用空间执行",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = customRiskAccepted && !binaryBusy,
                    onClick = {
                        val chosen = candidate
                        pendingCustomCandidate = null
                        binaryBusy = true
                        scope.launch {
                            runCatching {
                                binaryManager.installCustomCandidate(
                                    candidate = chosen,
                                    userExplicitlyAcceptedRisk = true,
                                    httpProxyUrl = secretStore.httpProxyUrl,
                                )
                            }.onSuccess { res ->
                                refreshBinaryAndAuthSnapshots()
                                binaryMessage = "自定义导入完成并通过自检：版本 ${res.metadata.version}（若此前存在旧版已自动备份至 agy.bak）。"
                            }.onFailure { err ->
                                refreshBinaryAndAuthSnapshots()
                                binaryMessage = "已拦截异常二进制导入：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                            }
                            binaryBusy = false
                        }
                    },
                ) {
                    Text("确认导入并自检")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        binaryManager.discardCustomCandidate(candidate)
                        pendingCustomCandidate = null
                    },
                ) {
                    Text("取消丢弃")
                }
            },
        )
    }
}

private fun resolveDocumentDisplayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "imported-agy"
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text).apply {
        description.extras = android.os.PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    })
}

private fun readFromClipboard(context: Context): String? {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return null
    val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return null
    return item.coerceToText(context)?.toString()
}
