package io.evanescia.agydroid.feature.settings

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.designsystem.EvanesciaCrestBanner
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.EvanesciaScreenBackdrop
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingCard
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.service.AgyAccessibilityService
import io.evanescia.agydroid.core.device.service.EmergencyStopOverlay
import io.evanescia.agydroid.core.runtime.StopTriggerSource
import io.evanescia.agydroid.core.device.driver.ShizukuDriver
import io.evanescia.agydroid.core.mcp.DeviceToolRegistry
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.runtime.AgyAuthManager
import io.evanescia.agydroid.core.runtime.ModelAndEffortCatalog
import io.evanescia.agydroid.core.runtime.PowerKeepAliveHelper
import io.evanescia.agydroid.core.runtime.ReasoningEffortLevel
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import io.evanescia.agydroid.core.runtime.StorageWorkspaceHelper
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    runtimeEnvManager: RuntimeEnvManager,
    onNavigateToOnboarding: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val binaryManager = runtimeEnvManager.binaryManager
    val authManager = runtimeEnvManager.authManager
    val secretStore = runtimeEnvManager.secretStore
    val controller = runtimeEnvManager.acpSessionController

    var resetting by remember { mutableStateOf(false) }
    var resetResult by remember { mutableStateOf<String?>(null) }
    var showWipeWorkspaceDialog by remember { mutableStateOf(false) }
    var showLogoutConfirmDialog by remember { mutableStateOf(false) }

    var canRollback by remember { mutableStateOf(binaryManager.canRollback()) }
    var activeMeta by remember { mutableStateOf(binaryManager.activeMetadata()) }
    var binaryChecking by remember { mutableStateOf(false) }
    var binaryActionMessage by remember { mutableStateOf<String?>(null) }

    var authStatus by remember { mutableStateOf(authManager.currentAuthStatus()) }
    var hasSavedOAuth by remember { mutableStateOf(authManager.hasSavedOAuthCredentials()) }
    var authActionMessage by remember { mutableStateOf<String?>(null) }
    var authActionIsError by remember { mutableStateOf(false) }

    // Model & Effort state
    var selectedModelId by remember { mutableStateOf(secretStore.selectedModelId) }
    var selectedEffort by remember {
        mutableStateOf(ReasoningEffortLevel.fromCliValue(secretStore.selectedEffortLevel))
    }
    var showModelPickerDialog by remember { mutableStateOf(false) }
    var showEffortPickerDialog by remember { mutableStateOf(false) }
    var modelEffortNotice by remember { mutableStateOf<String?>(null) }

    // Third-Party API configuration state
    val initialTp = remember {
        secretStore.thirdPartyApiConfig ?: ThirdPartyApiConfig()
    }
    var tpPresetId by remember { mutableStateOf(initialTp.presetId) }
    var tpProtocol by remember { mutableStateOf(initialTp.protocol) }
    var tpBaseUrl by remember { mutableStateOf(initialTp.baseUrl) }
    var tpModelId by remember { mutableStateOf(initialTp.modelId) }
    var tpDisplayLabel by remember { mutableStateOf(initialTp.displayLabel) }
    var tpApiKeyInput by remember { mutableStateOf("") }
    var tpHasSavedKey by remember { mutableStateOf(!secretStore.thirdPartyApiKey.isNullOrBlank()) }
    var tpSupportsImages by remember { mutableStateOf(initialTp.supportsImages) }
    var tpSupportsThinking by remember { mutableStateOf(initialTp.supportsThinking) }
    var tpVerifyOnline by remember { mutableStateOf(true) }
    var tpBusy by remember { mutableStateOf(false) }
    var tpFeedback by remember { mutableStateOf<String?>(null) }

    var hasStoragePerm by remember {
        mutableStateOf(StorageWorkspaceHelper.hasExternalStoragePermission(context))
    }
    var mountSdcardEnabled by remember { mutableStateOf(secretStore.mountSdcardEnabled) }
    var useSdcardWorkspace by remember { mutableStateOf(secretStore.useSdcardWorkspace) }
    var storageActionMessage by remember { mutableStateOf<String?>(null) }

    var ignoringBatteryOpt by remember {
        mutableStateOf(PowerKeepAliveHelper.isIgnoringBatteryOptimizations(context))
    }
    var notificationsEnabled by remember {
        mutableStateOf(PowerKeepAliveHelper.areNotificationsEnabled(context))
    }

    // V2 Host MCP & Security Guard state
    val securityGuard = runtimeEnvManager.hostSecurityGuard
    var v2Mode by remember { mutableStateOf(securityGuard.currentAuthorizationMode()) }
    var v2Halted by remember { mutableStateOf(securityGuard.isHalted) }
    var v2McpEndpointText by remember {
        mutableStateOf(runtimeEnvManager.localMcpServer.currentEndpoint()?.url?.let(SensitiveLogSanitizer::redact))
    }
    var v2BackendSnapshot by remember { mutableStateOf<DeviceControlRouter.BackendStatusSnapshot?>(null) }
    var v2CustomBlacklist by remember { mutableStateOf(securityGuard.userBlockedPackagesSnapshot()) }
    var v2CustomPkgInput by remember { mutableStateOf("") }
    var v2Busy by remember { mutableStateOf(false) }
    var v2ActionMessage by remember { mutableStateOf<String?>(null) }
    val connected by AgyAccessibilityService.connectionState.collectAsState()
    val ballVisible by runtimeEnvManager.emergencyStopOverlay.visible.collectAsState()
    val stopStats by runtimeEnvManager.emergencyStopTelemetry.stats.collectAsState()
    var overlayPermission by remember { mutableStateOf(EmergencyStopOverlay.canDrawOverlays(context)) }
    var ballEnabled by remember { mutableStateOf(secretStore.v2EmergencyOverlayEnabled) }
    var accessibilityEnabled by remember { mutableStateOf(DeviceControlRouter.isAccessibilityServiceEnabled(context)) }
    LaunchedEffect(overlayPermission) { runtimeEnvManager.refreshEmergencyOverlay() }
    LaunchedEffect(connected, accessibilityEnabled) {
        v2BackendSnapshot = runtimeEnvManager.deviceControlRouter.probeBackendStatus()
    }

    LaunchedEffect(Unit) {
        // Passive non-privileged check only: never auto-start MCP server or spawn `su` on Settings open!
        v2BackendSnapshot = runCatching {
            runtimeEnvManager.deviceControlRouter.probeBackendStatus(allowInteractiveRootProbe = false)
        }.getOrNull()
        while (true) {
            canRollback = binaryManager.canRollback()
            activeMeta = binaryManager.activeMetadata()
            authStatus = authManager.currentAuthStatus()
            hasSavedOAuth = authManager.hasSavedOAuthCredentials()
            selectedModelId = secretStore.selectedModelId
            selectedEffort = ReasoningEffortLevel.fromCliValue(secretStore.selectedEffortLevel)
            tpHasSavedKey = !secretStore.thirdPartyApiKey.isNullOrBlank()
            hasStoragePerm = StorageWorkspaceHelper.hasExternalStoragePermission(context)
            ignoringBatteryOpt = PowerKeepAliveHelper.isIgnoringBatteryOptimizations(context)
            notificationsEnabled = PowerKeepAliveHelper.areNotificationsEnabled(context)
            v2Mode = securityGuard.currentAuthorizationMode()
            overlayPermission = EmergencyStopOverlay.canDrawOverlays(context)
            accessibilityEnabled = DeviceControlRouter.isAccessibilityServiceEnabled(context)
            v2Halted = securityGuard.isHalted
            v2McpEndpointText = runtimeEnvManager.localMcpServer.currentEndpoint()?.url?.let(SensitiveLogSanitizer::redact)
            v2CustomBlacklist = securityGuard.userBlockedPackagesSnapshot()
            delay(1_500L)
        }
    }

    val storagePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val allGranted = grants.values.isNotEmpty() && grants.values.all { it }
        hasStoragePerm = StorageWorkspaceHelper.hasExternalStoragePermission(context)
        if (allGranted || hasStoragePerm) {
            secretStore.mountSdcardEnabled = true
            mountSdcardEnabled = true
            storageActionMessage = "已授予 /sdcard 共享存储读写权限，并自动开启 proot /sdcard 挂载。"
        } else {
            storageActionMessage = "未获得完整存储权限：若系统未弹窗，请点击「前往应用详情开启存储权限」。"
        }
    }

    val effectiveWorkspace = StorageWorkspaceHelper.resolveEffectiveWorkspaceHostDir(
        context = context,
        paths = runtimeEnvManager.paths,
        secretStore = secretStore,
    )

    val switchColors = SwitchDefaults.colors(
        checkedThumbColor = EvanesciaPalette.OnSakuraDark,
        checkedTrackColor = EvanesciaPalette.SakuraPrimary,
        uncheckedThumbColor = EvanesciaPalette.BlossomMutedText,
        uncheckedTrackColor = Color(0xFF2E2140),
    )

    val activeModelBadge = ModelAndEffortCatalog.formatActiveModelBadge(
        authMode = authStatus.mode,
        selectedModelId = selectedModelId,
        thirdPartyConfig = secretStore.thirdPartyApiConfig,
        acpModelOption = controller.repository.currentSnapshot().modelConfigOption,
    )

    EvanesciaScreenBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            EvanesciaCrestBanner(
                title = "设置",
                subtitle = "管理模型与思考预算、第三方 API 桥接、账号凭据、/sdcard 工作区挂载及系统兼容护栏",
                badgeText = "AGYDROID  |  SETTINGS",
            )

            // ==================== 1. Model & Thinking Effort Preferences ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.ArbiterGold,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "模型与思考程度设置",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "当前生效模型：$activeModelBadge  |  思考程度：${selectedEffort.title}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "说明：所选模型与思考档位自动同步至常驻 ACP 会话、settings.json、第三方推理接口以及内嵌终端 agy 命令。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            onClick = { showModelPickerDialog = true },
                        ) {
                            Text("选择模型 ($activeModelBadge)")
                        }
                        FeiyingOutlinedButton(
                            highlighted = selectedEffort != ReasoningEffortLevel.DEFAULT,
                            onClick = { showEffortPickerDialog = true },
                        ) {
                            Text("思考程度 (${selectedEffort.shortBadge})")
                        }
                    }
                    modelEffortNotice?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 2. Third-Party API Integration ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.SakuraPrimary,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "第三方 API 接入（OpenAI / Gemini 兼容）",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "内置 127.0.0.1 安全回环协议转换桥接：支持接入 DeepSeek、硅基流动、OpenRouter、阿里百炼、Kimi 等 OpenAI 兼容接口，或直连自定义 Gemini 中转站。真实 API Key 由 Android Keystore 加密保管，绝不明文落盘。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                                    tpDisplayLabel = "${preset.name} (${preset.defaultModelId})"
                                    tpSupportsImages = preset.supportsImagesByDefault
                                    tpSupportsThinking = preset.supportsThinkingByDefault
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
                            label = { Text("OpenAI 兼容 (/chat/completions)") },
                        )
                        FilterChip(
                            selected = tpProtocol == ThirdPartyProtocol.GEMINI_COMPATIBLE,
                            onClick = { tpProtocol = ThirdPartyProtocol.GEMINI_COMPATIBLE },
                            label = { Text("Gemini 原生兼容 (/v1beta)") },
                        )
                    }

                    OutlinedTextField(
                        value = tpBaseUrl,
                        onValueChange = { tpBaseUrl = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("API Base URL (如 https://api.deepseek.com/v1)") },
                    )

                    OutlinedTextField(
                        value = tpModelId,
                        onValueChange = {
                            tpModelId = it
                            val matchedPreset = ModelAndEffortCatalog.THIRD_PARTY_PRESETS.firstOrNull { p -> p.id == tpPresetId }
                            if (matchedPreset != null) {
                                tpDisplayLabel = "${matchedPreset.name} (${it.trim()})"
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("第三方模型 ID (如 deepseek-chat / deepseek-reasoner)") },
                    )

                    val activePreset = ModelAndEffortCatalog.THIRD_PARTY_PRESETS.firstOrNull { it.id == tpPresetId }
                    if (activePreset != null && activePreset.suggestedModels.size > 1) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            activePreset.suggestedModels.forEach { suggested ->
                                FeiyingOutlinedButton(
                                    highlighted = tpModelId.trim() == suggested,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                    onClick = {
                                        tpModelId = suggested
                                        tpDisplayLabel = "${activePreset.name} ($suggested)"
                                    },
                                ) {
                                    Text(suggested, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = tpDisplayLabel,
                        onValueChange = { tpDisplayLabel = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("显示名称 (可选)") },
                    )

                    OutlinedTextField(
                        value = tpApiKeyInput,
                        onValueChange = { tpApiKeyInput = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(
                                if (tpHasSavedKey) {
                                    "第三方 API Key (已加密保存密钥，留空则沿用现有密钥)"
                                } else {
                                    "输入第三方 API Key (如 sk-...)"
                                },
                            )
                        },
                    )

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = tpSupportsImages,
                            onCheckedChange = { tpSupportsImages = it },
                            enabled = !tpBusy,
                        )
                        Text("模型支持多模态图片理解", style = MaterialTheme.typography.bodySmall)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = tpSupportsThinking,
                            onCheckedChange = { tpSupportsThinking = it },
                            enabled = !tpBusy,
                        )
                        Text("支持透传思考程度预算 (reasoning_effort)", style = MaterialTheme.typography.bodySmall)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = tpVerifyOnline,
                            onCheckedChange = { tpVerifyOnline = it },
                            enabled = !tpBusy,
                        )
                        Text("启用前在线测试第三方 API 连通性", style = MaterialTheme.typography.bodySmall)
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = !tpBusy && tpBaseUrl.isNotBlank() && tpModelId.isNotBlank() &&
                                (tpApiKeyInput.isNotBlank() || tpHasSavedKey),
                            onClick = {
                                tpBusy = true
                                tpFeedback = null
                                scope.launch {
                                    val cfg = ThirdPartyApiConfig(
                                        presetId = tpPresetId,
                                        protocol = tpProtocol,
                                        baseUrl = tpBaseUrl,
                                        modelId = tpModelId,
                                        displayLabel = tpDisplayLabel.ifBlank { tpModelId },
                                        supportsImages = tpSupportsImages,
                                        supportsThinking = tpSupportsThinking,
                                    )
                                    runCatching {
                                        authManager.configureThirdPartyApi(
                                            config = cfg,
                                            rawApiKey = tpApiKeyInput.takeIf { it.isNotBlank() },
                                            verifyConnectivity = tpVerifyOnline,
                                            httpProxyUrl = secretStore.httpProxyUrl,
                                        )
                                    }.onSuccess { status ->
                                        tpApiKeyInput = ""
                                        tpHasSavedKey = true
                                        authStatus = status
                                        tpFeedback = "第三方 API 已启用：${status.summary}"
                                    }.onFailure { err ->
                                        tpFeedback = "第三方 API 启用失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                    }
                                    tpBusy = false
                                }
                            },
                        ) {
                            Text(
                                if (authStatus.mode == AgyAuthManager.AuthMode.THIRD_PARTY_API) {
                                    "更新并启用第三方 API"
                                } else {
                                    "验证并启用第三方 API"
                                },
                            )
                        }

                        if (authStatus.mode != AgyAuthManager.AuthMode.GOOGLE_OAUTH && hasSavedOAuth) {
                            FeiyingOutlinedButton(
                                enabled = !tpBusy,
                                onClick = {
                                    scope.launch {
                                        runCatching { authManager.switchToSavedGoogleOAuth() }
                                            .onSuccess { status ->
                                                authStatus = status
                                                tpFeedback = "已切回本地已保存的 Google OAuth 账号授权模式。"
                                            }
                                            .onFailure { err ->
                                                tpFeedback = "切回 Google OAuth 失败：${err.message}"
                                            }
                                    }
                                },
                            ) {
                                Text("切回已登录的 Google 账号")
                            }
                        }
                    }

                    if (tpBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    tpFeedback?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 3. Account & Logout Cleanup ====================
            FeiyingCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "账号认证与凭据清理",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "当前认证状态：${authStatus.summary}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (authStatus.isAuthenticated) {
                            FeiyingBladeButton(
                                isDanger = true,
                                onClick = { showLogoutConfirmDialog = true },
                            ) {
                                Text("退出登录")
                            }
                        }
                        FeiyingOutlinedButton(onClick = onNavigateToOnboarding) {
                            Text("打开配置与登录向导")
                        }
                    }
                    authActionMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (authActionIsError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }

            // ==================== 4. /sdcard Shared Storage & Workspace ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.MoonViolet,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "工作区与 /sdcard 共享存储权限",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "当前生效工作区：${effectiveWorkspace.path}",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "共享存储权限 (READ/WRITE_EXTERNAL_STORAGE)：${if (hasStoragePerm) "已授权" else "未授权（默认仅使用应用私有目录）"}",
                        style = MaterialTheme.typography.bodyMedium,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!hasStoragePerm) {
                            FeiyingBladeButton(
                                onClick = {
                                    storagePermLauncher.launch(StorageWorkspaceHelper.LEGACY_STORAGE_PERMISSIONS)
                                },
                            ) {
                                Text("动态申请 /sdcard 读写权限")
                            }
                            FeiyingOutlinedButton(
                                onClick = { PowerKeepAliveHelper.openAppDetailsSettings(context) },
                            ) {
                                Text("前往应用详情开启存储权限")
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("在 proot 中挂载 /sdcard", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "允许会话读写共享存储，需要先授予存储权限。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = mountSdcardEnabled && hasStoragePerm,
                            enabled = hasStoragePerm,
                            colors = switchColors,
                            onCheckedChange = { checked ->
                                secretStore.mountSdcardEnabled = checked
                                mountSdcardEnabled = checked
                                if (!checked) {
                                    secretStore.useSdcardWorkspace = false
                                    useSdcardWorkspace = false
                                }
                                scope.launch {
                                    runtimeEnvManager.acpSessionController.stopSessionAndProcessGroup(
                                        reason = "工作区 /sdcard 挂载设置已变更，下次提问自动按新挂载启动",
                                    )
                                }
                                storageActionMessage = if (checked) {
                                    "已开启 /sdcard 挂载（新建终端标签或下次对话将自动生效）。"
                                } else {
                                    "已关闭 /sdcard 挂载，新会话默认使用私有工作区。"
                                }
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                "默认使用 /sdcard/AgyWorkspace 作为工作区",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                "便于使用外部编辑器协同查看项目文件",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = useSdcardWorkspace && mountSdcardEnabled && hasStoragePerm,
                            enabled = hasStoragePerm && mountSdcardEnabled,
                            colors = switchColors,
                            onCheckedChange = { checked ->
                                secretStore.useSdcardWorkspace = checked
                                useSdcardWorkspace = checked
                                scope.launch {
                                    runtimeEnvManager.acpSessionController.stopSessionAndProcessGroup(
                                        reason = "默认工作区路径已切换，下次对话自动按新目录启动",
                                    )
                                }
                                storageActionMessage = if (checked) {
                                    "已切换默认工作区至 ${StorageWorkspaceHelper.VIRTUAL_SDCARD_WORKSPACE_PATH}。"
                                } else {
                                    "已切回应用私有工作区 files/home/workspace。"
                                }
                            },
                        )
                    }

                    storageActionMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 4.5 V2 Host MCP Streamable HTTP & Security Blacklist ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.SakuraPrimary,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "V2 手机操控（本地 MCP Streamable HTTP）与安全护栏",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "禁止截屏或操控 AgyDroid、系统授权弹窗和受保护的支付、银行与密码应用。截图只在内存中处理。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val modeItems = listOf(
                            HostSecurityGuard.AuthorizationMode.DISABLED to "已关闭 (默认)",
                            HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY to "仅观察 (截屏/UI树)",
                            HostSecurityGuard.AuthorizationMode.FULL_CONTROL to "完全控制 (触控/中文输入)",
                        )
                        modeItems.forEach { (targetMode, label) ->
                            FilterChip(
                                selected = v2Mode == targetMode,
                                enabled = !v2Busy,
                                onClick = {
                                    v2Busy = true
                                    scope.launch {
                                        runCatching {
                                            runtimeEnvManager.configureV2DeviceControlMode(targetMode)
                                        }.onSuccess { ep ->
                                            v2Mode = securityGuard.currentAuthorizationMode()
                                            v2Halted = securityGuard.isHalted
                                            v2McpEndpointText = ep?.url?.let(SensitiveLogSanitizer::redact)
                                            v2BackendSnapshot = runCatching {
                                                runtimeEnvManager.deviceControlRouter.probeBackendStatus(
                                                    allowInteractiveRootProbe = false,
                                                )
                                            }.getOrNull()
                                            v2ActionMessage = when (targetMode) {
                                                HostSecurityGuard.AuthorizationMode.DISABLED ->
                                                    "已关闭 V2 手机操控并停止本地 MCP 监听端口。"
                                                HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY ->
                                                    "已开启 V2 仅观察模式（将在对话会话启动时按需拉起本地 MCP 端点）。"
                                                HostSecurityGuard.AuthorizationMode.FULL_CONTROL ->
                                                    "已开启 V2 完全控制模式（将在活跃对话轮次中按需拉起并授权本地 MCP 端点）。"
                                            }
                                        }.onFailure { err ->
                                            v2ActionMessage = "切换 V2 模式失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                        }
                                        v2Busy = false
                                    }
                                },
                                label = { Text(label) },
                            )
                        }
                    }

                    Text(
                        text = buildString {
                            append("MCP 端点状态：")
                            append(
                                v2McpEndpointText
                                    ?: if (v2Mode == HostSecurityGuard.AuthorizationMode.DISABLED) {
                                        "未监听 (关闭态)"
                                    } else {
                                        "待命态 (对话会话建立时按需启动)"
                                    },
                            )
                            append("\n熔断器状态：")
                            append(if (v2Halted) "已触发急停熔断（拒绝一切工具调用）" else "正常守护中（仅活跃提问轮次内开放，单轮上限 ${securityGuard.maxStepsPerTurn} 步）")
                        },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )

                    Text(
                        text = "驱动后端状态：${v2BackendSnapshot?.summaryText() ?: "正在检测驱动能力..."}",
                        style = MaterialTheme.typography.bodyMedium,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingOutlinedButton(
                            enabled = !v2Busy,
                            onClick = {
                                v2Busy = true
                                scope.launch {
                                    v2BackendSnapshot = runCatching {
                                        runtimeEnvManager.deviceControlRouter.probeBackendStatus(
                                            allowInteractiveRootProbe = false,
                                        )
                                    }.getOrNull()
                                    v2ActionMessage = v2BackendSnapshot?.let { snap ->
                                        "免提权状态已刷新：Shizuku在线=${snap.shizukuBinderAlive}, Shizuku已授权=${snap.shizukuGranted}, Root状态=${snap.rootProbeState.name}, 无障碍=${snap.accessibilityEnabled}, 无障碍连接=${snap.accessibilityServiceConnected}"
                                    } ?: "驱动探测未返回结果"
                                    v2Busy = false
                                }
                            },
                        ) {
                            Text("刷新状态 (免提权)")
                        }

                        if (v2Mode != HostSecurityGuard.AuthorizationMode.DISABLED &&
                            v2BackendSnapshot?.shizukuGranted != true
                        ) {
                            FeiyingOutlinedButton(
                                enabled = !v2Busy,
                                onClick = {
                                    v2Busy = true
                                    scope.launch {
                                        v2BackendSnapshot = runCatching {
                                            runtimeEnvManager.deviceControlRouter.probeBackendStatus(
                                                allowInteractiveRootProbe = true,
                                            )
                                        }.getOrNull()
                                        v2ActionMessage = if (v2BackendSnapshot?.rootGranted == true) {
                                            "Root (su) 权限验证通过，已就绪。"
                                        } else {
                                            "未获得 Root (su) 权限，请在 Magisk / KernelSU / APatch 中授权或改用 Shizuku。"
                                        }
                                        v2Busy = false
                                    }
                                },
                            ) {
                                Text("检测 Root (su) 权限")
                            }
                        }

                        if (v2BackendSnapshot?.shizukuBinderAlive == true && v2BackendSnapshot?.shizukuGranted != true) {
                            FeiyingBladeButton(
                                onClick = {
                                    val requested = ShizukuDriver.requestPermissionIfAlive()
                                    v2ActionMessage = if (requested) {
                                        "已发起 Shizuku 授权请求，请在弹窗中点击允许后刷新探测。"
                                    } else {
                                        "无法发起 Shizuku 授权，请确认 Shizuku 服务正在运行且版本 >= v11。"
                                    }
                                },
                            ) {
                                Text("申请 Shizuku 授权")
                            }
                        }

                        if (v2Halted) {
                            FeiyingBladeButton(
                                onClick = {
                                    runtimeEnvManager.resetEmergencyHalt()
                                    v2Halted = securityGuard.isHalted
                                    v2ActionMessage = "已解除本地熔断器锁定。"
                                },
                            ) {
                                Text("复位急停熔断器")
                            }
                        } else if (v2Mode != HostSecurityGuard.AuthorizationMode.DISABLED) {
                            FeiyingBladeButton(
                                isDanger = true,
                                onClick = {
                                    scope.launch {
                                        val metrics = runtimeEnvManager.executeThreeTierEmergencyStop(triggerSource = StopTriggerSource.SETTINGS_UI)
                                        v2Halted = securityGuard.isHalted
                                        v2ActionMessage = if (metrics.driverCancelSucceeded) {
                                            "已触发三级急停：本地熔断 ${metrics.guardHaltLatencyMs}ms，驱动取消 ${metrics.driverKillLatencyMs}ms（总本地急停 ${metrics.totalLocalStopMs}ms）。"
                                        } else "已熔断，部分驱动取消失败：${metrics.driverCancelError}"
                                    }
                                },
                            ) {
                                Text("立即触发急停熔断")
                            }
                        }
                    }

                    val statusStyle = MaterialTheme.typography.bodySmall
                    val metricsStyle = statusStyle.copy(fontFamily = FontFamily.Monospace)
                    Text("无障碍兜底：${if (accessibilityEnabled) "系统已启用" else "系统未启用"} · ${if (connected) "服务已连接" else "服务未连接"}", style = statusStyle)
                    Text(if (Build.VERSION.SDK_INT >= 30) "支持内存截屏、UI 树和操作" else "API 28–29：仅 UI 树和操作，不支持无障碍截屏", style = statusStyle)
                    FeiyingOutlinedButton(onClick = { EmergencyStopOverlay.openAccessibilitySettings(context) }) { Text("打开无障碍设置") }
                    if (Build.VERSION.SDK_INT >= 33 && !accessibilityEnabled) {
                        Surface(color = MaterialTheme.colorScheme.tertiaryContainer) {
                            Column(Modifier.padding(12.dp)) {
                                Text("侧载应用的无障碍开关若置灰，请在应用信息右上角菜单选择“允许受限设置”。", style = statusStyle)
                                TextButton(onClick = { PowerKeepAliveHelper.openAppDetailsSettings(context) }) { Text("打开应用信息") }
                            }
                        }
                    }
                    Text("全局悬浮急停球 · ${if (overlayPermission) "已授权" else "未授权"} · ${if (ballVisible) "已显示" else "未显示"}", style = statusStyle)
                    if (overlayPermission) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("启用急停球", Modifier.weight(1f), style = statusStyle)
                            Switch(colors = switchColors, checked = ballEnabled, onCheckedChange = {
                                runtimeEnvManager.setEmergencyOverlayEnabled(it)
                                ballEnabled = it
                            })
                        }
                    } else FeiyingOutlinedButton(onClick = { EmergencyStopOverlay.openOverlayPermissionSettings(context) }) { Text("授予悬浮窗权限") }
                    stopStats.lastEvent?.let { last ->
                        Text("最近急停 ${last.triggerSource}：熔断 ${last.guardHaltLatencyMs}ms · 清队列 ${last.mcpAbortLatencyMs}ms · 驱动 ${last.driverKillLatencyMs}ms", style = metricsStyle)
                        val status = when {
                            !last.driverCancelSucceeded -> "驱动取消失败"
                            last.withinLocalSla500Ms -> "达标"
                            else -> "超时"
                        }
                        Text("本地 ${last.totalLocalStopMs}ms（$status） · ACP ${last.acpOutcome} ${last.acpCancelLatencyMs}ms", style = metricsStyle)
                        Text("最近 P50 ${stopStats.localStopP50Ms}ms / P95 ${stopStats.localStopP95Ms}ms · 累计最大 ${stopStats.localStopMaxMs}ms · 达标率 ${"%.1f".format(stopStats.slaPassRate * 100)}%", style = metricsStyle)
                    } ?: Text("尚无急停延迟记录", style = metricsStyle)

                    Text(
                        text = "自定义追加敏感应用黑名单（内置 ${HostSecurityGuard.HARDCODED_PROTECTED_PACKAGES.size} 个核心保护包名不可移除）",
                        style = MaterialTheme.typography.labelLarge,
                        color = EvanesciaPalette.ArbiterGoldBright,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = v2CustomPkgInput,
                            onValueChange = { v2CustomPkgInput = it },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            label = { Text("输入追加拦截包名 (如 com.tencent.mm)") },
                        )
                        FeiyingOutlinedButton(
                            enabled = v2CustomPkgInput.isNotBlank(),
                            onClick = {
                                val candidate = v2CustomPkgInput.trim()
                                if (!DeviceToolRegistry.isValidAndroidPackageName(candidate)) {
                                    v2ActionMessage = "包名格式无效：$candidate（示例：com.example.app）"
                                } else {
                                    v2CustomBlacklist = runtimeEnvManager.updateV2UserBlockedPackages(
                                        v2CustomBlacklist + candidate,
                                    )
                                    v2CustomPkgInput = ""
                                    v2ActionMessage = "已将 $candidate 加入宿主敏感包名黑名单（即时生效）。"
                                }
                            },
                        ) {
                            Text("添加")
                        }
                    }

                    if (v2CustomBlacklist.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            v2CustomBlacklist.sorted().forEach { pkg ->
                                FilterChip(
                                    selected = true,
                                    onClick = {
                                        v2CustomBlacklist = runtimeEnvManager.updateV2UserBlockedPackages(
                                            v2CustomBlacklist - pkg,
                                        )
                                        v2ActionMessage = "已移除自定义黑名单包名：$pkg"
                                    },
                                    label = { Text("$pkg  ✕") },
                                )
                            }
                        }
                    }

                    v2ActionMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 5. agy Binary Health Check & One-Tap Rollback ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.ArbiterGold,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Antigravity CLI (agy) 版本与一键回滚",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = activeMeta?.let {
                            "当前版本：${it.version} (SHA-256: ${it.sha256.take(16)}...)"
                        } ?: if (binaryManager.isInstalled()) "已安装 agy 二进制" else "尚未安装 agy 二进制",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = if (canRollback) {
                            "备份状态：检测到可用备份 agy.bak（若终端执行 agy update 失败可一键恢复）"
                        } else {
                            "备份状态：暂无 agy.bak（首次升级或执行终端 agy update 时将自动生成备份）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingOutlinedButton(
                            enabled = !binaryChecking,
                            onClick = {
                                binaryChecking = true
                                scope.launch {
                                    binaryActionMessage = runCatching {
                                        binaryManager.verifyInstalledBinaryOrRollback().message
                                    }.getOrElse { "自检失败：${SensitiveLogSanitizer.redact(it.message.orEmpty())}" }
                                    canRollback = binaryManager.canRollback()
                                    activeMeta = binaryManager.activeMetadata()
                                    binaryChecking = false
                                }
                            },
                        ) {
                            Text(if (binaryChecking) "自检中..." else "运行 agy 健康自检")
                        }
                        FeiyingBladeButton(
                            enabled = canRollback && !binaryChecking,
                            onClick = {
                                binaryChecking = true
                                scope.launch {
                                    binaryActionMessage = runCatching {
                                        controller.stopSessionAndProcessGroup(reason = "正在恢复上一版本...")
                                        if (binaryManager.rollbackToBackup()) "已恢复上一可用版本。"
                                        else "未找到可用的 agy.bak 备份。"
                                    }.getOrElse { "回滚失败：${SensitiveLogSanitizer.redact(it.message.orEmpty())}" }
                                    canRollback = binaryManager.canRollback()
                                    activeMeta = binaryManager.activeMetadata()
                                    binaryChecking = false
                                }
                            },
                        ) {
                            Text("回滚至上一版 agy.bak")
                        }
                    }
                    binaryActionMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 6. Runtime Bootstrap Reset & Workspace Wipe ====================
            FeiyingCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "运行时底座与工作区维护",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "「修复/重置运行时底座」仅原子重建 files/usr、loader-lib 与 shims，完整保留 files/home（工作区与历史会话）及 files/bin/agy。注意：proot 仅作用户态路径映射，不是安全隔离沙盒。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = !resetting,
                            onClick = {
                                resetting = true
                                scope.launch {
                                    resetResult = runCatching {
                                        val summary = runtimeEnvManager.ensureRuntimeReady(forceReset = true)
                                        "底座重置完成：已提取 ${summary.extractedFiles} 个文件、重建 ${summary.createdSymlinks} 条软链（用户工作区与 agy 二进制已完整保留）。"
                                    }.getOrElse { err ->
                                        "底座重置失败：${err.message ?: err::class.simpleName}"
                                    }
                                    resetting = false
                                }
                            },
                        ) {
                            Text("修复 / 重置运行时底座")
                        }

                        FeiyingOutlinedButton(
                            enabled = !resetting,
                            onClick = { showWipeWorkspaceDialog = true },
                        ) {
                            Text("清除全部工作区数据...")
                        }
                    }
                    if (resetting) {
                        CircularProgressIndicator(color = EvanesciaPalette.SakuraPrimary)
                    }
                    resetResult?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 7. Background & Screen-Off Keep-Alive ====================
            FeiyingCard(
                accentColor = EvanesciaPalette.MoonViolet,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "后台与锁屏防断流保护",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = buildString {
                            append("电池白名单：")
                            append(if (ignoringBatteryOpt) "已开启" else "未开启")
                            append(" | 常驻通知：")
                            append(if (notificationsEnabled) "已允许" else "未允许")
                            append("\n提示：在 ColorOS / OxygenOS / MIUI 等国产 ROM 上执行锁屏长任务，除系统电池白名单外，还需在「应用详情 -> 耗电管理」开启「完全允许后台行为」，防止 ROM 冻结器在息屏后代理回收 WakeLock。")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = !ignoringBatteryOpt,
                            onClick = {
                                PowerKeepAliveHelper.requestIgnoreBatteryOptimizations(context)
                            },
                        ) {
                            Text(if (ignoringBatteryOpt) "已开启电池白名单" else "申请忽略电池优化")
                        }
                        if (!notificationsEnabled) {
                            FeiyingOutlinedButton(
                                onClick = { PowerKeepAliveHelper.openNotificationSettings(context) },
                            ) {
                                Text("开启通知权限")
                            }
                        }
                        FeiyingOutlinedButton(
                            onClick = { PowerKeepAliveHelper.openAppDetailsSettings(context) },
                        ) {
                            Text("打开应用详情 (开启完全后台行为)")
                        }
                    }
                }
            }

            // ==================== 8. Android 12+ & 13+ Illustrated Step-by-Step Guides ====================
            SystemCompatibilityGuideCard(
                onOpenDeveloperOptions = {
                    StorageWorkspaceHelper.openDeveloperOptionsSettings(context)
                },
                onOpenAppDetails = {
                    PowerKeepAliveHelper.openAppDetailsSettings(context)
                },
            )
        }
    }

    if (showModelPickerDialog) {
        val choices = ModelAndEffortCatalog.buildMergedModelChoices(
            authMode = authStatus.mode,
            thirdPartyConfig = secretStore.thirdPartyApiConfig,
            acpModelOption = controller.repository.currentSnapshot().modelConfigOption,
            cliDiscoveredModels = emptyList(),
        )
        val curValue = if (authStatus.mode == AgyAuthManager.AuthMode.THIRD_PARTY_API) {
            secretStore.thirdPartyApiConfig?.modelId.orEmpty()
        } else {
            selectedModelId.orEmpty()
        }
        var customInput by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showModelPickerDialog = false },
            title = { Text("设置默认模型") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    choices.forEach { item ->
                        val isSelected = item.value == curValue
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) {
                                    EvanesciaPalette.SakuraContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showModelPickerDialog = false
                                    scope.launch {
                                        controller.selectModel(item.value).onSuccess { msg ->
                                            selectedModelId = secretStore.selectedModelId
                                            secretStore.thirdPartyApiConfig?.let { updatedTp ->
                                                tpModelId = updatedTp.modelId
                                                tpDisplayLabel = updatedTp.displayLabel
                                            }
                                            modelEffortNotice = msg
                                        }.onFailure { err ->
                                            modelEffortNotice = "设置模型失败：${err.message}"
                                        }
                                    }
                                },
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "${if (isSelected) "✦ " else ""}${item.label}  [${item.sourceTag}]",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isSelected) EvanesciaPalette.ArbiterGoldBright else EvanesciaPalette.FrostText,
                                )
                                Text(
                                    text = item.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = customInput,
                        onValueChange = { customInput = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("输入自定义模型标识") },
                    )
                    if (customInput.isNotBlank()) {
                        FeiyingBladeButton(
                            onClick = {
                                val target = customInput.trim()
                                showModelPickerDialog = false
                                scope.launch {
                                    controller.selectModel(target).onSuccess { msg ->
                                        selectedModelId = secretStore.selectedModelId
                                        secretStore.thirdPartyApiConfig?.let { updatedTp ->
                                            tpModelId = updatedTp.modelId
                                            tpDisplayLabel = updatedTp.displayLabel
                                        }
                                        modelEffortNotice = msg
                                    }.onFailure { err ->
                                        modelEffortNotice = "设置自定义模型失败：${err.message}"
                                    }
                                }
                            },
                        ) {
                            Text("保存自定义模型")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModelPickerDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    if (showEffortPickerDialog) {
        AlertDialog(
            onDismissRequest = { showEffortPickerDialog = false },
            title = { Text("设置思考程度") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ReasoningEffortLevel.entries.forEach { level ->
                        val isSelected = level == selectedEffort
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) {
                                    EvanesciaPalette.SakuraContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showEffortPickerDialog = false
                                    scope.launch {
                                        controller.selectEffortLevel(level).onSuccess { msg ->
                                            selectedEffort = level
                                            modelEffortNotice = msg
                                        }.onFailure { err ->
                                            modelEffortNotice = "设置思考程度失败：${err.message}"
                                        }
                                    }
                                },
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "${if (isSelected) "✦ " else ""}${level.title}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isSelected) EvanesciaPalette.ArbiterGoldBright else EvanesciaPalette.FrostText,
                                )
                                Text(
                                    text = level.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showEffortPickerDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    if (showLogoutConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirmDialog = false },
            title = { Text("确认退出登录？") },
            text = {
                Text("将停止聊天和终端，清除本地登录凭据、API Key 与代理配置。项目和历史对话文件会保留。")
            },
            confirmButton = {
                FeiyingBladeButton(
                    isDanger = true,
                    onClick = {
                        showLogoutConfirmDialog = false
                        scope.launch {
                            val logoutRes = authManager.logoutDetailed()
                            v2Mode = securityGuard.currentAuthorizationMode()
                            if (logoutRes.localPurgeVerified) {
                                tpHasSavedKey = false
                            }
                            authStatus = authManager.currentAuthStatus()
                            hasSavedOAuth = authManager.hasSavedOAuthCredentials()
                            authActionIsError = !logoutRes.localPurgeVerified
                            authActionMessage = logoutRes.toUserMessage()
                        }
                    },
                ) {
                    Text("确认退出并清除凭据")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirmDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    if (showWipeWorkspaceDialog) {
        AlertDialog(
            onDismissRequest = { showWipeWorkspaceDialog = false },
            title = { Text("危险操作：清除全部工作区数据？") },
            text = {
                Text("此操作将永久删除应用私有工作区 (files/home/workspace) 内的所有代码文件以及本地历史会话记录，不可恢复！是否确认删除？")
            },
            confirmButton = {
                FeiyingBladeButton(
                    isDanger = true,
                    onClick = {
                        showWipeWorkspaceDialog = false
                        resetting = true
                        scope.launch {
                            resetResult = runCatching {
                                runtimeEnvManager.terminalSessionCleanupHook?.invoke()
                                controller.stopSessionAndProcessGroup(
                                    reason = "正在清空工作区数据...",
                                    forgetSession = true,
                                )
                                val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    StorageWorkspaceHelper.clearPrivateWorkspaceAndConversationHistory(runtimeEnvManager.paths)
                                }
                                "已清除 ${res.deletedEntries} 项私有工作区与历史会话条目（底座、agy 二进制及软链外部目标已完整保留）。"
                            }.getOrElse { err ->
                                "清理工作区时发生异常：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}"
                            }
                            resetting = false
                        }
                    },
                ) {
                    Text("确认永久清空")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWipeWorkspaceDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SystemCompatibilityGuideCard(
    onOpenDeveloperOptions: () -> Unit,
    onOpenAppDetails: () -> Unit,
) {
    val sdk = Build.VERSION.SDK_INT
    val needsPhantomGuide = sdk >= Build.VERSION_CODES.S
    val needsRestrictedSettingsGuide = sdk >= Build.VERSION_CODES.TIRAMISU

    FeiyingCard(
        accentColor = EvanesciaPalette.ArbiterGold,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Android 12+ 子进程限制与 Android 13+ 受限设置图文引导",
                style = MaterialTheme.typography.titleMedium,
                color = EvanesciaPalette.SakuraSoft,
            )
            Surface(
                color = EvanesciaPalette.MoonVioletContainer,
                shape = MaterialTheme.shapes.small,
            ) {
                Text(
                    text = "当前设备系统：Android ${Build.VERSION.RELEASE} (API $sdk) | 子进程限制引导：${if (needsPhantomGuide) "适用本机" else "本机无需"} | 受限设置解锁：${if (needsRestrictedSettingsGuide) "适用本机" else "本机无需"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = EvanesciaPalette.OnMoonVioletContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            Surface(
                color = Color(0xFF1A1127),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "指南一：解除 Android 12+ 幻影进程限制（防 32 子进程被杀）",
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium,
                        color = EvanesciaPalette.ArbiterGoldBright,
                    )
                    GuideStepRow(
                        stepNumber = "1",
                        title = "启用开发者选项",
                        detail = "前往「系统设置 -> 关于本机 -> 版本号」，连续点击版本号 7 次开启开发者模式。",
                    )
                    GuideStepRow(
                        stepNumber = "2",
                        title = "定位功能开关",
                        detail = "进入「开发者选项」，搜索关键字「子进程」或下滑至「应用」分组。",
                    )
                    GuideStepRow(
                        stepNumber = "3",
                        title = "开启「停用子进程限制」",
                        detail = "打开「停用子进程限制」(Disable child process restrictions)，避免构建大型项目时触发信号 9 强杀。",
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FeiyingOutlinedButton(onClick = onOpenDeveloperOptions) {
                            Text("一键打开开发者选项")
                        }
                    }
                }
            }

            Surface(
                color = Color(0xFF1A1127),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "指南二：解锁 Android 13+ 侧载 APK「允许受限设置」",
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium,
                        color = EvanesciaPalette.ArbiterGoldBright,
                    )
                    GuideStepRow(
                        stepNumber = "1",
                        title = "先触发一次受限项点击",
                        detail = "从 GitHub Releases 侧载安装后，若后续 V2 无障碍服务开关置灰，先在无障碍列表中点一次 AgyDroid 触发系统受限提示。",
                    )
                    GuideStepRow(
                        stepNumber = "2",
                        title = "进入应用详情右上角菜单",
                        detail = "点击下方按钮进入 AgyDroid「应用详情」，点击页面右上角「⋮」（或更多设置图标）。",
                    )
                    GuideStepRow(
                        stepNumber = "3",
                        title = "勾选「允许受限设置」",
                        detail = "点击「允许受限设置」(Allow restricted settings) 并通过锁屏密码/指纹验证即可解除置灰。",
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FeiyingOutlinedButton(onClick = onOpenAppDetails) {
                            Text("一键打开应用详情解锁")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideStepRow(
    stepNumber: String,
    title: String,
    detail: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .background(
                    EvanesciaPalette.SakuraPrimary,
                    CutCornerShape(topStart = 6.dp, bottomEnd = 6.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stepNumber,
                color = EvanesciaPalette.OnSakuraDark,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
