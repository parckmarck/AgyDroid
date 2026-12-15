package io.evanescia.agydroid.feature.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.EvanesciaScreenBackdrop
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingCard
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import io.evanescia.agydroid.core.designsystem.RulerTickDivider
import io.evanescia.agydroid.core.runtime.AcpSessionController
import io.evanescia.agydroid.core.runtime.ModelAndEffortCatalog
import io.evanescia.agydroid.core.runtime.PowerKeepAliveHelper
import io.evanescia.agydroid.core.runtime.ReasoningEffortLevel
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(runtimeEnvManager: RuntimeEnvManager) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller: AcpSessionController = runtimeEnvManager.acpSessionController
    val uiState by controller.repository.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    var inputText by remember { mutableStateOf("") }
    val pendingImages = remember { mutableStateListOf<SessionRepository.ImageAttachmentPreview>() }
    var composerFeedback by remember { mutableStateOf<String?>(null) }
    var compressingImage by remember { mutableStateOf(false) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showModelDialog by remember { mutableStateOf(false) }
    var showEffortDialog by remember { mutableStateOf(false) }

    val secretStore = runtimeEnvManager.secretStore
    var authStatus by remember { mutableStateOf(runtimeEnvManager.authManager.currentAuthStatus()) }
    var selectedModelId by remember { mutableStateOf(secretStore.selectedModelId) }
    var thirdPartyConfig by remember { mutableStateOf(secretStore.thirdPartyApiConfig) }
    var selectedEffort by remember {
        mutableStateOf(ReasoningEffortLevel.fromCliValue(secretStore.selectedEffortLevel))
    }
    var cliDiscoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var probingCliModels by remember { mutableStateOf(false) }

    var ignoringBatteryOpt by remember {
        mutableStateOf(PowerKeepAliveHelper.isIgnoringBatteryOptimizations(context))
    }
    var notificationsEnabled by remember {
        mutableStateOf(PowerKeepAliveHelper.areNotificationsEnabled(context))
    }

    fun syncModelAndEffortState() {
        authStatus = runtimeEnvManager.authManager.currentAuthStatus()
        selectedModelId = secretStore.selectedModelId
        thirdPartyConfig = secretStore.thirdPartyApiConfig
        selectedEffort = ReasoningEffortLevel.fromCliValue(secretStore.selectedEffortLevel)
    }

    LaunchedEffect(Unit) {
        syncModelAndEffortState()
    }

    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoringBatteryOpt = PowerKeepAliveHelper.isIgnoringBatteryOptimizations(context)
                notificationsEnabled = PowerKeepAliveHelper.areNotificationsEnabled(context)
                syncModelAndEffortState()
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    // Connect lazily on first entry into ChatScreen when binary & auth are ready
    LaunchedEffect(controller) {
        if (uiState.connectionState == SessionRepository.ConnectionState.DISCONNECTED &&
            runtimeEnvManager.binaryManager.isInstalled() &&
            runtimeEnvManager.authManager.currentAuthStatus().isAuthenticated
        ) {
            controller.ensureConnectedAndSessionReady()
        }
    }

    // Keep the reader's position while selecting text or reading earlier messages.
    val lastEntry = uiState.timeline.lastOrNull()
    LaunchedEffect(lastEntry?.entryId) {
        val last = lastEntry ?: return@LaunchedEffect
        val visibleEnd = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
        if (last is SessionRepository.TimelineEntry.UserMessage ||
            visibleEnd == null || visibleEnd >= uiState.timeline.lastIndex - 1
        ) {
            listState.scrollToItem(uiState.timeline.lastIndex)
        }
    }

    val streamingEntry = (lastEntry as? SessionRepository.TimelineEntry.AgentMessage)?.takeIf { it.isStreaming }
    LaunchedEffect(streamingEntry?.entryId) {
        val id = streamingEntry?.entryId ?: return@LaunchedEffect
        var previousHeight = 0
        snapshotFlow { listState.layoutInfo }.collect { layout ->
            val item = layout.visibleItemsInfo.lastOrNull()?.takeIf { it.key == id }
            val height = item?.size ?: 0
            if (item != null && previousHeight > 0 && height > previousHeight && !listState.isScrollInProgress) {
                val bottom = layout.viewportEndOffset - layout.afterContentPadding
                if (item.offset + previousHeight <= bottom && item.offset + height > bottom) {
                    listState.scrollBy((item.offset + height - bottom).toFloat())
                }
            }
            previousHeight = height
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 4),
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        compressingImage = true
        composerFeedback = null
        scope.launch {
            for (uri in uris) {
                runCatching {
                    ChatImageProcessor.compressUriToAttachment(context, uri)
                }.onSuccess { attachment ->
                    pendingImages.add(attachment)
                }.onFailure { err ->
                    composerFeedback = "图片处理失败：${err.message}"
                }
            }
            compressingImage = false
        }
    }

    EvanesciaScreenBackdrop {
        Column(modifier = Modifier.fillMaxSize()) {
            // ==================== Top Session & Capability Header ====================
            Surface(
                color = EvanesciaPalette.VelvetSurface.copy(alpha = 0.94f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = uiState.activeSessionTitle?.takeIf { it.isNotBlank() } ?: "AgyDroid",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.FrostText,
                    )
                    Text(
                        text = "${connectionBadge(uiState.connectionState)} ${uiState.connectionMessage}",
                        style = MaterialTheme.typography.bodySmall,
                        color = when (uiState.connectionState) {
                            SessionRepository.ConnectionState.READY -> EvanesciaPalette.SakuraSoft
                            SessionRepository.ConnectionState.CRASH_CIRCUIT_OPEN,
                            SessionRepository.ConnectionState.INCOMPATIBLE_PROTOCOL -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )

                    val activeModelBadge = ModelAndEffortCatalog.formatActiveModelBadge(
                        authMode = authStatus.mode,
                        selectedModelId = selectedModelId,
                        thirdPartyConfig = thirdPartyConfig,
                        acpModelOption = uiState.modelConfigOption,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FeiyingOutlinedButton(
                            enabled = uiState.turnPhase == SessionRepository.TurnPhase.IDLE,
                            highlighted = true,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            onClick = {
                                syncModelAndEffortState()
                                showModelDialog = true
                            },
                        ) {
                            Text("模型: $activeModelBadge ▾", style = MaterialTheme.typography.labelMedium)
                        }

                        FeiyingOutlinedButton(
                            enabled = uiState.turnPhase == SessionRepository.TurnPhase.IDLE,
                            highlighted = selectedEffort != ReasoningEffortLevel.DEFAULT,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            onClick = {
                                syncModelAndEffortState()
                                showEffortDialog = true
                            },
                        ) {
                            Text("思考: ${selectedEffort.shortBadge} ▾", style = MaterialTheme.typography.labelMedium)
                        }

                        FeiyingOutlinedButton(
                            enabled = uiState.turnPhase == SessionRepository.TurnPhase.IDLE,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            onClick = {
                                scope.launch {
                                    controller.startNewSession().onFailure { err ->
                                        composerFeedback = "新建会话失败：${err.message}"
                                    }
                                }
                            },
                        ) {
                            Text("新建会话", style = MaterialTheme.typography.labelMedium)
                        }

                        if (uiState.supportsHistoryLoad) {
                            FeiyingOutlinedButton(
                                enabled = uiState.turnPhase == SessionRepository.TurnPhase.IDLE,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    scope.launch {
                                        controller.refreshAvailableSessions().onSuccess {
                                            showHistoryDialog = true
                                        }.onFailure { composerFeedback = "读取历史会话失败：${it.message}" }
                                    }
                                },
                            ) {
                                Text("历史会话", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        if (uiState.connectionState != SessionRepository.ConnectionState.READY &&
                            uiState.connectionState != SessionRepository.ConnectionState.CONNECTING
                        ) {
                            FeiyingBladeButton(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    scope.launch {
                                        controller.manualReconnect().onFailure { err ->
                                            composerFeedback = "重连失败：${err.message}"
                                        }
                                    }
                                },
                            ) {
                                Text("手动重连", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        if (!notificationsEnabled) {
                            FeiyingOutlinedButton(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    PowerKeepAliveHelper.openNotificationSettings(context)
                                },
                            ) {
                                Text("开启常驻通知", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        if (!ignoringBatteryOpt) {
                            FeiyingOutlinedButton(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    PowerKeepAliveHelper.requestIgnoreBatteryOptimizations(context)
                                },
                            ) {
                                Text("锁屏保活白名单", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    RulerTickDivider()
                }
            }

        if (uiState.turnPhase != SessionRepository.TurnPhase.IDLE ||
            uiState.connectionState == SessionRepository.ConnectionState.CONNECTING
        ) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        // ==================== Incompatible Protocol / 60s 3-Crash Circuit Breaker Card ====================
        if (uiState.connectionState == SessionRepository.ConnectionState.INCOMPATIBLE_PROTOCOL ||
            uiState.connectionState == SessionRepository.ConnectionState.CRASH_CIRCUIT_OPEN
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = uiState.connectionMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = {
                                scope.launch { controller.manualReconnect() }
                            },
                        ) {
                            Text("重置熔断并手动重连")
                        }
                        if (uiState.canRollbackBinary) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        controller.rollbackBinaryAndReconnect().onSuccess {
                                            composerFeedback = "已成功回滚至上一可用版本 agy.bak 并重新连接。"
                                        }.onFailure { err ->
                                            composerFeedback = "回滚重连失败：${err.message}"
                                        }
                                    }
                                },
                            ) {
                                Text("回滚至上一版 agy.bak")
                            }
                        }
                    }
                }
            }
        }

        // ==================== Timeline Message Stream ====================
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (uiState.timeline.isEmpty()) {
                item(key = "empty-placeholder") {
                    FeiyingCard(
                        accentColor = EvanesciaPalette.ArbiterGold,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "开始与 Antigravity 对话",
                                style = MaterialTheme.typography.titleSmall,
                                color = EvanesciaPalette.SakuraSoft,
                            )
                            Text(
                                text = "当前工作区：${uiState.workspacePath.ifBlank { runtimeEnvManager.paths.defaultWorkspaceDir.path }}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            items(
                items = uiState.timeline,
                key = { it.entryId },
            ) { entry ->
                // Selection must not span recycled LazyColumn items.
                SelectionContainer {
                    when (entry) {
                        is SessionRepository.TimelineEntry.UserMessage -> UserMessageBubble(entry)
                        is SessionRepository.TimelineEntry.AgentMessage -> AgentMessageBubble(entry)
                        is SessionRepository.TimelineEntry.ToolCallCard -> ToolCallTimelineCard(entry)
                        is SessionRepository.TimelineEntry.PlanCard -> PlanTimelineCard(entry)
                        is SessionRepository.TimelineEntry.SystemBanner -> SystemBannerCard(entry)
                    }
                }
            }
        }

        // ==================== Composer & Image Attachment Strip ====================
        Surface(
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                composerFeedback?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }

                if (uiState.connectionState == SessionRepository.ConnectionState.READY && !uiState.supportsImageInput) {
                    Text(
                        text = "当前 agy 版本不支持图片输入。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (pendingImages.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        pendingImages.forEachIndexed { idx, img ->
                            AssistChip(
                                onClick = { pendingImages.removeAt(idx) },
                                label = {
                                    Text("${img.fileName} (${img.compressedBytes / 1024}KB) ×")
                                },
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 5,
                    placeholder = { Text("输入指令或问题...") },
                )

                val imageAllowed = uiState.connectionState != SessionRepository.ConnectionState.READY ||
                    uiState.supportsImageInput
                val canSend = uiState.turnPhase == SessionRepository.TurnPhase.IDLE &&
                    !compressingImage &&
                    (imageAllowed || pendingImages.isEmpty()) &&
                    (inputText.isNotBlank() || pendingImages.isNotEmpty())

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FeiyingOutlinedButton(
                        enabled = imageAllowed && !compressingImage && uiState.turnPhase == SessionRepository.TurnPhase.IDLE,
                        onClick = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                    ) {
                        Text(if (compressingImage) "压缩中..." else "添加图片")
                    }

                    if (uiState.turnPhase == SessionRepository.TurnPhase.IDLE) {
                        FeiyingBladeButton(
                            enabled = canSend,
                            onClick = {
                                val textSnapshot = inputText
                                val imagesSnapshot = pendingImages.toList()
                                composerFeedback = null
                                val accepted = controller.submitPrompt(
                                    text = textSnapshot,
                                    images = imagesSnapshot,
                                ) { error ->
                                    scope.launch {
                                        composerFeedback = "发送失败：${SensitiveLogSanitizer.redact(error.message.orEmpty())}"
                                    }
                                }
                                if (accepted) {
                                    inputText = ""
                                    pendingImages.clear()
                                }
                            },
                        ) {
                            Text("发送")
                        }
                    } else {
                        FeiyingBladeButton(
                            isDanger = true,
                            onClick = { controller.cancelActiveTurn() },
                        ) {
                            Text("停止生成")
                        }
                    }
                }
            }
        }
        }
    }

    // ==================== Graded Permission Approval Dialog (5-Minute Timeout) ====================
    uiState.pendingPermission?.let { prompt ->
        PermissionApprovalDialog(
            prompt = prompt,
            onSelectOption = { optionId -> controller.submitPermissionOption(prompt.requestKey, optionId) },
            onCancel = { controller.cancelPermissionPrompt(prompt.requestKey) },
        )
    }

    // ==================== Session History Picker Dialog ====================
    if (showHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            title = { Text("恢复历史对话") },
            text = {
                if (uiState.availableSessions.isEmpty()) {
                    Text("当前工作区暂无可恢复的历史会话记录。", style = MaterialTheme.typography.bodySmall)
                } else {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        uiState.availableSessions.forEach { session ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showHistoryDialog = false
                                        scope.launch {
                                            controller.loadHistorySession(session.sessionId).onFailure { err ->
                                                composerFeedback = "恢复会话失败：${err.message}"
                                            }
                                        }
                                    },
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = session.title?.takeIf { it.isNotBlank() } ?: session.sessionId,
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    session.updatedAt?.let { ts ->
                                        Text(text = ts, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHistoryDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    // ==================== Model Selection Dialog ====================
    if (showModelDialog) {
        val choices = remember(authStatus.mode, thirdPartyConfig, uiState.modelConfigOption, cliDiscoveredModels) {
            ModelAndEffortCatalog.buildMergedModelChoices(
                authMode = authStatus.mode,
                thirdPartyConfig = thirdPartyConfig,
                acpModelOption = uiState.modelConfigOption,
                cliDiscoveredModels = cliDiscoveredModels,
            )
        }
        val activeValue = when {
            authStatus.mode == io.evanescia.agydroid.core.runtime.AgyAuthManager.AuthMode.THIRD_PARTY_API ->
                thirdPartyConfig?.modelId.orEmpty()
            !uiState.modelConfigOption?.currentValue.isNullOrBlank() ->
                uiState.modelConfigOption?.currentValue.orEmpty()
            else -> selectedModelId.orEmpty()
        }
        var customModelInput by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showModelDialog = false },
            title = { Text("选择对话与 CLI 模型") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "当前接入模式：${authStatus.summary}",
                        style = MaterialTheme.typography.labelSmall,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    FeiyingOutlinedButton(
                        enabled = !probingCliModels,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        onClick = {
                            probingCliModels = true
                            scope.launch {
                                cliDiscoveredModels = runtimeEnvManager.queryCliAvailableModels()
                                probingCliModels = false
                            }
                        },
                    ) {
                        Text(
                            if (probingCliModels) "正在探测 CLI 模型列表..." else "刷新 CLI 可用模型 (agy models)",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }

                    choices.forEach { item ->
                        val isSelected = item.value == activeValue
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
                                    showModelDialog = false
                                    scope.launch {
                                        controller.selectModel(item.value).onSuccess { msg ->
                                            syncModelAndEffortState()
                                            composerFeedback = msg
                                        }.onFailure { err ->
                                            composerFeedback = "切换模型失败：${err.message}"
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
                        value = customModelInput,
                        onValueChange = { customModelInput = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("自定义模型 ID (如 gemini-4-neon-xhigh / deepseek-reasoner)") },
                    )
                    if (customModelInput.isNotBlank()) {
                        FeiyingBladeButton(
                            onClick = {
                                val target = customModelInput.trim()
                                showModelDialog = false
                                scope.launch {
                                    controller.selectModel(target).onSuccess { msg ->
                                        syncModelAndEffortState()
                                        composerFeedback = msg
                                    }.onFailure { err ->
                                        composerFeedback = "切换自定义模型失败：${err.message}"
                                    }
                                }
                            },
                        ) {
                            Text("应用自定义模型")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModelDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    // ==================== Reasoning Effort Selection Dialog ====================
    if (showEffortDialog) {
        AlertDialog(
            onDismissRequest = { showEffortDialog = false },
            title = { Text("选择思考程度 (Reasoning Effort)") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "设置将用于聊天和终端，实际可选档位取决于模型。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
                                    showEffortDialog = false
                                    scope.launch {
                                        controller.selectEffortLevel(level).onSuccess { msg ->
                                            syncModelAndEffortState()
                                            composerFeedback = msg
                                        }.onFailure { err ->
                                            composerFeedback = "切换思考程度失败：${err.message}"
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
                TextButton(onClick = { showEffortDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }
}

@Composable
private fun CopyButton(text: String, label: String = "复制") {
    val content = copyableText(text) ?: return
    val context = LocalContext.current
    var feedback by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(attempt) {
        if (attempt > 0) {
            delay(1_800)
            feedback = null
        }
    }
    DisableSelection {
        TextButton(
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            onClick = {
                feedback = try {
                    checkNotNull(context.getSystemService(ClipboardManager::class.java))
                        .setPrimaryClip(ClipData.newPlainText("AgyDroid", content))
                    "已复制"
                } catch (_: RuntimeException) {
                    "复制失败"
                }
                attempt++
            },
        ) { Text(feedback ?: label) }
    }
}

@Composable
private fun UserMessageBubble(entry: SessionRepository.TimelineEntry.UserMessage) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            modifier = Modifier.fillMaxWidth(0.88f),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                entry.imageSummaries.forEach { imgDesc ->
                    Text(
                        text = "[附图] $imgDesc",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                if (entry.text.isNotEmpty()) {
                    Text(
                        text = entry.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    CopyButton(entry.text)
                }
            }
        }
    }
}

@Composable
private fun AgentMessageBubble(entry: SessionRepository.TimelineEntry.AgentMessage) {
    val parsedDoc = remember(entry.entryId, entry.text) {
        MarkdownBlockParser.parse(entry.text)
    }
    var showThought by remember(entry.entryId) { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (entry.thoughtText.isNotBlank()) {
                DisableSelection {
                    TextButton(onClick = { showThought = !showThought }) {
                        Text(if (showThought) "收起思考过程" else "展开思考过程")
                    }
                }
                if (showThought) {
                    Text(
                        text = entry.thoughtText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    CopyButton(entry.thoughtText, "复制思考过程")
                }
            }

            parsedDoc.blocks.forEach { block ->
                when (block) {
                    is MarkdownBlockParser.Block.Heading -> {
                        val headingStyle = when (block.level) {
                            1 -> MaterialTheme.typography.titleLarge
                            2 -> MaterialTheme.typography.titleMedium
                            else -> MaterialTheme.typography.titleSmall
                        }
                        Text(text = renderInlineMarkdown(block.text), style = headingStyle)
                    }

                    is MarkdownBlockParser.Block.CodeBlock -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp),
                                )
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                DisableSelection {
                                    Text(
                                        text = block.language.ifBlank { "code" },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                    )
                                }
                                CopyButton(block.code)
                            }
                            Text(
                                text = block.code,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    is MarkdownBlockParser.Block.ListItem -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(text = block.bullet, style = MaterialTheme.typography.bodyMedium)
                            Text(text = renderInlineMarkdown(block.text), style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    is MarkdownBlockParser.Block.Quote -> {
                        Text(
                            text = "│ ${block.text}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    is MarkdownBlockParser.Block.Paragraph -> {
                        Text(
                            text = renderInlineMarkdown(block.text),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CopyButton(entry.text, "复制全文")
                if (entry.isStreaming) {
                    DisableSelection {
                        Text(
                            text = "▍生成中...",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolCallTimelineCard(entry: SessionRepository.TimelineEntry.ToolCallCard) {
    var expanded by remember(entry.entryId) { mutableStateOf(false) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${toolKindBadge(entry.kind)} ${entry.title}  [${toolStatusLabel(entry.status)}]",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (entry.locations.isNotEmpty()) {
                val locText = entry.locations.joinToString(", ") { loc ->
                    if (loc.line != null) "${loc.path}:${loc.line}" else loc.path
                }
                Text(
                    text = locText,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            entry.detailText?.takeIf { it.isNotBlank() }?.let { details ->
                DisableSelection {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "收起详情" else "展开详情")
                    }
                }
                if (expanded) {
                    Text(
                        text = details,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    CopyButton(details, "复制详情")
                }
            }
        }
    }
}

@Composable
private fun PlanTimelineCard(entry: SessionRepository.TimelineEntry.PlanCard) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = "执行计划", style = MaterialTheme.typography.titleSmall)
            val plan = remember(entry.entries) { planText(entry.entries) }
            Text(text = plan, style = MaterialTheme.typography.bodySmall)
            CopyButton(plan, "复制计划")
        }
    }
}

@Composable
private fun SystemBannerCard(entry: SessionRepository.TimelineEntry.SystemBanner) {
    val container = if (entry.severity == "error") {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = if (entry.severity == "error") {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = entry.text,
            style = MaterialTheme.typography.bodySmall,
            color = contentColor,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PermissionApprovalDialog(
    prompt: SessionRepository.PendingPermissionPrompt,
    onSelectOption: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var remainingSeconds by remember(prompt.requestKey) {
        mutableLongStateOf(((prompt.expiresAtEpochMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L))
    }

    LaunchedEffect(prompt.requestKey) {
        while (true) {
            val remMs = prompt.expiresAtEpochMs - System.currentTimeMillis()
            if (remMs <= 0L) {
                remainingSeconds = 0L
                onCancel()
                break
            }
            remainingSeconds = remMs / 1000L
            delay(1_000L)
        }
    }

    val mins = remainingSeconds / 60L
    val secs = remainingSeconds % 60L
    val isHighRisk = prompt.kind in setOf("execute", "delete", "move")

    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(if (isHighRisk) "高风险工具调用审批" else "工具操作权限审批")
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "${toolKindBadge(prompt.kind)} ${prompt.title}",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (isHighRisk) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                prompt.toolName?.let { name ->
                    Text(text = "工具标识：$name", style = MaterialTheme.typography.labelSmall)
                }
                if (prompt.locations.isNotEmpty()) {
                    Text(
                        text = "目标路径：\n" + prompt.locations.joinToString("\n") { it.path },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                prompt.detailPreview?.let { preview ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))
                            .padding(8.dp),
                    ) {
                        Text(
                            text = preview,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Text(
                    text = "超时自动取消倒计时：%d:%02d".format(mins, secs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    prompt.options.forEach { opt ->
                        when (opt.kind) {
                            "allow_once" -> FeiyingBladeButton(onClick = { onSelectOption(opt.optionId) }) {
                                Text("允许一次")
                            }
                            "allow_always" -> FeiyingOutlinedButton(onClick = { onSelectOption(opt.optionId) }) {
                                Text("始终允许")
                            }
                            "reject_once", "reject_always" -> FeiyingOutlinedButton(onClick = { onSelectOption(opt.optionId) }) {
                                Text(if (opt.kind == "reject_once") "拒绝一次" else "始终拒绝")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("取消 / 拒绝")
            }
        },
    )
}

private fun renderInlineMarkdown(raw: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < raw.length) {
        when {
            raw.startsWith("**", i) -> {
                val close = raw.indexOf("**", i + 2)
                if (close > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(raw.substring(i + 2, close))
                    }
                    i = close + 2
                } else {
                    append("**")
                    i += 2
                }
            }
            raw[i] == '`' -> {
                val close = raw.indexOf('`', i + 1)
                if (close > i + 1) {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) {
                        append(raw.substring(i + 1, close))
                    }
                    i = close + 1
                } else {
                    append('`')
                    i++
                }
            }
            else -> {
                append(raw[i])
                i++
            }
        }
    }
}

private fun connectionBadge(state: SessionRepository.ConnectionState): String =
    when (state) {
        SessionRepository.ConnectionState.READY -> "[在线]"
        SessionRepository.ConnectionState.CONNECTING -> "[握手中]"
        SessionRepository.ConnectionState.CRASH_CIRCUIT_OPEN -> "[已熔断]"
        SessionRepository.ConnectionState.INCOMPATIBLE_PROTOCOL -> "[版本不兼容]"
        SessionRepository.ConnectionState.DISCONNECTED -> "[未连接]"
    }

private fun toolKindBadge(kind: String): String =
    when (kind) {
        "read" -> "[读取]"
        "edit" -> "[编辑]"
        "delete" -> "[删除]"
        "move" -> "[移动]"
        "search" -> "[搜索]"
        "execute" -> "[命令执行]"
        "fetch" -> "[网络请求]"
        "think" -> "[推理]"
        else -> "[工具]"
    }

private fun toolStatusLabel(status: String): String =
    when (status) {
        "pending" -> "等待中"
        "in_progress" -> "执行中"
        "completed" -> "已完成"
        "cancelled" -> "已取消"
        "interrupted" -> "异常中断待确认"
        "failed" -> "失败"
        else -> status
    }
