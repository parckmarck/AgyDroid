package io.evanescia.agydroid.core.runtime

import android.os.Build
import io.evanescia.agydroid.core.acp.client.AcpClient
import io.evanescia.agydroid.core.acp.client.CrashCircuitBreaker
import io.evanescia.agydroid.core.acp.client.IncompatibleAcpProtocolException
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.protocol.ContentBlock
import io.evanescia.agydroid.core.acp.protocol.McpHttpServerEndpoint
import io.evanescia.agydroid.core.acp.protocol.SessionPromptResult
import io.evanescia.agydroid.core.acp.transport.AcpProcessTransport
import io.evanescia.agydroid.core.acp.transport.JsonRpcConnection
import io.evanescia.agydroid.core.acp.transport.TransportClosedException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Thrown when a concurrent prompt submission arrives while an earlier prompt already holds
 * single-flight prompt ownership (including during slow `proot` / ACP connection setup).
 */
class PromptTurnBusyException(message: String) : IllegalStateException(message)

/**
 * Application/Service-scoped supervisor managing the persistent `agy acp --stdio` process group,
 * capability negotiation, `files/run/acp-streaming.lock` marker, 60s 3-crash circuit breaker,
 * and foreground wake-lock hooks.
 */
class AcpSessionController(
    private val paths: RuntimePaths,
    private val commandBuilder: ProotCommandBuilder,
    private val secretStore: RuntimeSecretStore,
    private val binaryManager: AgyBinaryManager,
    private val refreshDnsHook: () -> Unit = {},
    private val mountSdcardProvider: () -> Boolean = { false },
    private val workspaceDirProvider: () -> File = { paths.defaultWorkspaceDir },
    private val mcpEndpointsProvider: suspend () -> List<McpHttpServerEndpoint> = { emptyList() },
    private val onSessionStoppedHook: () -> Unit = {},
    private val sessionEnvResolver: () -> AgyAuthManager.EffectiveModelSessionEnv = {
        val effort = ReasoningEffortLevel.fromCliValue(secretStore.selectedEffortLevel).cliValue.takeIf { it.isNotBlank() }
        val apiKey = if (secretStore.preferredAuthMode == AgyAuthManager.AuthMode.GEMINI_API_KEY) {
            secretStore.geminiApiKey
        } else {
            null
        }
        AgyAuthManager.EffectiveModelSessionEnv(
            geminiApiKey = apiKey,
            preferredCliModel = secretStore.selectedModelId,
            preferredCliEffort = effort,
        )
    },
    val repository: SessionRepository = SessionRepository(),
    val circuitBreaker: CrashCircuitBreaker = CrashCircuitBreaker(),
    private val primaryAbiProvider: () -> String = { Build.SUPPORTED_ABIS?.firstOrNull().orEmpty() },
    private val processGroupStarter: (ProotCommandBuilder.ProotInvocation) -> ProcessGroupLauncher.ManagedProcessGroup = { invocation ->
        ProcessGroupLauncher.startInNewProcessGroup(
            command = invocation.command,
            environment = invocation.environment,
            workingDir = invocation.workingDirectory,
        )
    },
    private val reconnectDelayMs: Long = 1_200L,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onTurnLeaseAcquireHook: (() -> Long)? = null,
    private val onTurnLeaseReleaseHook: ((Long) -> Unit)? = null,
) : AgyAuthManager.PersistentAcpSessionController {

    interface ForegroundServiceBridge {
        fun onSessionConnected()
        fun onTurnActive(statusText: String)
        fun onTurnIdle()
        fun onSessionStopped()
    }

    @Volatile
    var foregroundBridge: ForegroundServiceBridge? = null

    private val lifecycleMutex = Mutex()
    private val lifecycleEpoch = AtomicLong(0L)

    private val promptOwnershipLock = Any()
    private val promptOwnerSeq = AtomicLong(0L)
    private var activePromptOwnerToken: Long = 0L
    private var emergencyStopsInProgress = 0
    private var activePromptExecutionJob: Job? = null
    private var promptRpcDispatchedForOwner: Long = 0L
    private var turnOpenedForOwnerToken: Long = 0L
    private var hostLeaseIdForOwnerToken: Long? = null

    @Volatile
    private var pendingReconnectJob: Job? = null

    @Volatile
    private var managedProcessGroup: ProcessGroupLauncher.ManagedProcessGroup? = null

    @Volatile
    private var activeClient: AcpClient? = null

    init {
        repository.onTurnOwnerEnded = { endedOwner ->
            if (endedOwner != null) {
                closeHostTurnForOwner(endedOwner)
            }
        }
        repository.onActiveTurnStateChanged = { isActive ->
            updateStreamingLockFile(isActive)
            if (isActive) {
                foregroundBridge?.onTurnActive("正在执行对话与工具任务（后台防断流保护中）")
            } else {
                foregroundBridge?.onTurnIdle()
            }
        }
    }

    private fun tryClaimPromptOwnership(): Long? = synchronized(promptOwnershipLock) {
        if (activePromptOwnerToken != 0L || emergencyStopsInProgress != 0) {
            return@synchronized null
        }
        val next = promptOwnerSeq.incrementAndGet()
        activePromptOwnerToken = next
        activePromptExecutionJob = null
        promptRpcDispatchedForOwner = 0L
        repository.markPromptTurnClaimed(next)
        next
    }

    private fun isPromptOwnedBy(ownerToken: Long): Boolean = synchronized(promptOwnershipLock) {
        activePromptOwnerToken == ownerToken
    }

    @Volatile
    internal var onBeforeOpenHostTurnHook: ((Long) -> Unit)? = null

    private fun openHostTurnForOwner(ownerToken: Long): Boolean {
        onBeforeOpenHostTurnHook?.invoke(ownerToken)
        synchronized(promptOwnershipLock) {
            if (activePromptOwnerToken != ownerToken) {
                return false
            }
            if (turnOpenedForOwnerToken == ownerToken) {
                return true
            }
            turnOpenedForOwnerToken = ownerToken
            hostLeaseIdForOwnerToken = onTurnLeaseAcquireHook?.invoke()
            return true
        }
    }

    private fun closeHostTurnForOwner(ownerToken: Long) {
        if (ownerToken <= 0L) return
        synchronized(promptOwnershipLock) {
            if (turnOpenedForOwnerToken != ownerToken) {
                return
            }
            turnOpenedForOwnerToken = 0L
            val leaseId = hostLeaseIdForOwnerToken
            hostLeaseIdForOwnerToken = null
            if (leaseId != null) onTurnLeaseReleaseHook?.invoke(leaseId)
        }
    }

    private fun releasePromptOwnershipAndTurn(ownerToken: Long) {
        closeHostTurnForOwner(ownerToken)
        synchronized(promptOwnershipLock) {
            if (activePromptOwnerToken == ownerToken) {
                activePromptOwnerToken = 0L
                activePromptExecutionJob = null
                promptRpcDispatchedForOwner = 0L
            }
        }
    }

    private fun forceEvictActivePromptOwnerOnStop(reason: String) {
        var evictedOwner = 0L
        var jobToCancel: Job? = null
        synchronized(promptOwnershipLock) {
            evictedOwner = activePromptOwnerToken
            jobToCancel = activePromptExecutionJob
            activePromptOwnerToken = 0L
            activePromptExecutionJob = null
            promptRpcDispatchedForOwner = 0L
        }
        if (evictedOwner != 0L) {
            closeHostTurnForOwner(evictedOwner)
        }
        jobToCancel?.cancel(CancellationException(reason))
    }

    override suspend fun stopActivePersistentSession() {
        stopSessionAndProcessGroup(reason = "账号配置已变更", forgetSession = true)
    }

    suspend fun stopSessionAndProcessGroup(
        reason: String = "常驻 ACP 会话已停止",
        stopForegroundService: Boolean = true,
        forceBeforeClose: Boolean = false,
        forgetSession: Boolean = false,
    ) {
        // Advance lifecycle generation immediately so any racing disconnect listener or waking reconnect job is invalidated
        lifecycleEpoch.incrementAndGet()
        if (forceBeforeClose) managedProcessGroup?.terminateProcessGroup(gracePeriodMs = 0)
        forceEvictActivePromptOwnerOnStop(reason)
        lifecycleMutex.withLock {
            val reconnectJob = pendingReconnectJob
            pendingReconnectJob = null
            reconnectJob?.cancel()
            stopInternalLocked()
            onSessionStoppedHook()
            updateStreamingLockFile(false)
            if (forgetSession) repository.forgetSession()
            repository.updateConnectionStatus(
                state = SessionRepository.ConnectionState.DISCONNECTED,
                message = reason,
                canRollbackBinary = binaryManager.canRollback(),
                resetTurnIdle = true,
            )
            if (stopForegroundService) {
                foregroundBridge?.onSessionStopped()
            }
        }
    }

    private suspend fun cancelPendingReconnectIfExternalLocked() {
        val reconnectJob = pendingReconnectJob ?: return
        val callerJob = currentCoroutineContext()[Job]
        if (reconnectJob !== callerJob) {
            pendingReconnectJob = null
            reconnectJob.cancel()
        }
    }

    suspend fun ensureConnectedAndSessionReady(
        workspaceDir: File = workspaceDirProvider(),
    ): Result<String> = lifecycleMutex.withLock {
        ensureConnectedInternalLocked(workspaceDir)
    }

    suspend fun startNewSession(
        workspaceDir: File = workspaceDirProvider(),
    ): Result<String> = lifecycleMutex.withLock {
        if (repository.currentSnapshot().turnPhase != SessionRepository.TurnPhase.IDLE) {
            return@withLock Result.failure(PromptTurnBusyException("请先结束当前提问"))
        }
        val connRes = ensureClientInitializedLocked(workspaceDir)
        if (connRes.isFailure) return@withLock Result.failure(connRes.exceptionOrNull()!!)

        val client = activeClient ?: return@withLock Result.failure(IllegalStateException("ACP 客户端未就绪"))
        runCatching {
            val created = client.newSession(
                cwd = workspaceDir.path,
                mcpServers = mcpEndpointsProvider(),
            )
            repository.onSessionActivated(
                sessionId = created.sessionId,
                workspacePath = workspaceDir.path,
                clearTimeline = true,
                configOptions = created.configOptions,
            )
            applySavedPreferencesToSessionQuietlyLocked(client, created.sessionId)
            refreshSessionsQuietlyLocked(client, workspaceDir)
            created.sessionId
        }
    }

    suspend fun loadHistorySession(
        sessionId: String,
        workspaceDir: File = workspaceDirProvider(),
    ): Result<Unit> = lifecycleMutex.withLock {
        if (repository.currentSnapshot().turnPhase != SessionRepository.TurnPhase.IDLE) {
            return@withLock Result.failure(PromptTurnBusyException("请先结束当前提问"))
        }
        val connRes = ensureClientInitializedLocked(workspaceDir)
        if (connRes.isFailure) return@withLock Result.failure(connRes.exceptionOrNull()!!)

        val client = activeClient ?: return@withLock Result.failure(IllegalStateException("ACP 客户端未就绪"))
        val previous = repository.currentSnapshot()
        runCatching {
            val matchedTitle = previous.availableSessions
                .firstOrNull { it.sessionId == sessionId }?.title
            repository.onSessionActivated(
                sessionId = sessionId,
                workspacePath = workspaceDir.path,
                clearTimeline = true,
                title = matchedTitle,
            )
            val loadedOptions = client.loadSession(
                sessionId = sessionId,
                cwd = workspaceDir.path,
                mcpServers = mcpEndpointsProvider(),
            )
            repository.finishHistoryReplay()
            if (loadedOptions.isNotEmpty()) {
                repository.updateSessionConfigOptions(loadedOptions)
            }
            applySavedPreferencesToSessionQuietlyLocked(client, sessionId)
        }.onFailure {
            repository.restoreSessionAfterFailedLoad(previous)
        }
    }

    suspend fun refreshAvailableSessions(
        workspaceDir: File = workspaceDirProvider(),
    ): Result<Unit> = lifecycleMutex.withLock {
        val connRes = ensureClientInitializedLocked(workspaceDir)
        if (connRes.isFailure) return@withLock Result.failure(connRes.exceptionOrNull()!!)
        val client = activeClient ?: return@withLock Result.failure(IllegalStateException("ACP 客户端未就绪"))
        runCatching {
            repository.updateAvailableSessions(client.listSessions(cwd = workspaceDir.path).sessions)
        }
    }

    /**
     * Submits a prompt turn asynchronously on the controller's persistent service/application
     * [scope], claiming single-flight prompt ownership synchronously before launching so UI
     * transitions out of `IDLE` immediately and concurrent submissions are deterministically rejected.
     */
    fun submitPrompt(
        text: String,
        images: List<SessionRepository.ImageAttachmentPreview> = emptyList(),
        workspaceDir: File = workspaceDirProvider(),
        onError: ((Throwable) -> Unit)? = null,
    ): Boolean {
        val cleanText = text.trim()
        if (cleanText.isEmpty() && images.isEmpty()) {
            onError?.invoke(IllegalArgumentException("请输入提问内容或添加图片"))
            return false
        }
        val ownerToken = tryClaimPromptOwnership()
        if (ownerToken == null) {
            onError?.invoke(PromptTurnBusyException("当前已有提问正在连接或执行中，请等待本轮结束或停止后再发送"))
            return false
        }
        val launchedJob = scope.launch {
            executeOwnedPrompt(
                ownerToken = ownerToken,
                cleanText = cleanText,
                images = images,
                workspaceDir = workspaceDir,
            ).onFailure { err -> onError?.invoke(err) }
        }
        synchronized(promptOwnershipLock) {
            if (activePromptOwnerToken == ownerToken && activePromptExecutionJob == null) {
                activePromptExecutionJob = launchedJob
            }
        }
        return true
    }

    suspend fun sendPrompt(
        text: String,
        images: List<SessionRepository.ImageAttachmentPreview> = emptyList(),
        workspaceDir: File = workspaceDirProvider(),
    ): Result<SessionPromptResult> {
        val cleanText = text.trim()
        if (cleanText.isEmpty() && images.isEmpty()) {
            return Result.failure(IllegalArgumentException("请输入提问内容或添加图片"))
        }
        val ownerToken = tryClaimPromptOwnership()
            ?: return Result.failure(PromptTurnBusyException("当前已有提问正在连接或执行中，拒绝并发提问"))
        return executeOwnedPrompt(
            ownerToken = ownerToken,
            cleanText = cleanText,
            images = images,
            workspaceDir = workspaceDir,
        )
    }

    private suspend fun executeOwnedPrompt(
        ownerToken: Long,
        cleanText: String,
        images: List<SessionRepository.ImageAttachmentPreview>,
        workspaceDir: File,
    ): Result<SessionPromptResult> {
        val myJob = currentCoroutineContext()[Job]
        synchronized(promptOwnershipLock) {
            if (activePromptOwnerToken != ownerToken) {
                repository.abortClaimedPromptBeforeStart(ownerToken)
                return Result.failure(CancellationException("提问在启动前已被取消"))
            }
            activePromptExecutionJob = myJob
        }

        var sessionIdForErrorNotice: String? = null
        return try {
            val sessionIdResult = ensureConnectedAndSessionReady(workspaceDir)
            val sessionId = sessionIdResult.getOrElse { err ->
                repository.abortClaimedPromptBeforeStart(ownerToken)
                return Result.failure(err)
            }
            sessionIdForErrorNotice = sessionId
            val client = activeClient
            if (client == null) {
                repository.abortClaimedPromptBeforeStart(ownerToken)
                return Result.failure(IllegalStateException("ACP 会话未连接"))
            }
            if (!isPromptOwnedBy(ownerToken)) {
                repository.abortClaimedPromptBeforeStart(ownerToken)
                return Result.failure(CancellationException("提问在连接完成前已被取消"))
            }

            val blocks = buildList {
                for (img in images) {
                    add(ContentBlock.image(base64Data = img.base64Data, mimeType = img.mimeType))
                }
                if (cleanText.isNotEmpty()) {
                    add(ContentBlock.text(cleanText))
                }
            }

            if (!openHostTurnForOwner(ownerToken)) {
                repository.abortClaimedPromptBeforeStart(ownerToken)
                return Result.failure(CancellationException("提问轮次在开启前已取消"))
            }
            synchronized(promptOwnershipLock) {
                if (activePromptOwnerToken != ownerToken ||
                    !repository.beginUserPromptTurn(cleanText, images, ownerToken)
                ) {
                    return Result.failure(CancellationException("提问已取消"))
                }
                promptRpcDispatchedForOwner = ownerToken
            }

            val promptResult = client.prompt(sessionId = sessionId, contentBlocks = blocks)
            if (isPromptOwnedBy(ownerToken)) {
                circuitBreaker.reset()
            }
            repository.completePromptTurn(promptResult.stopReason, ownerToken = ownerToken)
            Result.success(promptResult)
        } catch (err: Throwable) {
            // Only mutate repository if THIS owner still owns the active repository turn slot!
            if (repository.isActiveTurnOwnedBy(ownerToken)) {
                if (!repository.hasAppendedUserMessageForOwner(ownerToken)) {
                    repository.abortClaimedPromptBeforeStart(ownerToken)
                } else {
                    val liveClient = activeClient
                    if (err is TransportClosedException || liveClient?.connection?.hasDisconnectedUnexpectedly == true) {
                        repository.handleUnexpectedProcessExit(
                            circuitTripped = circuitBreaker.isOpen,
                            diagnosticMessage = "ACP 进程传输流意外断开：${SensitiveLogSanitizer.redact(err.message ?: "EOF")}",
                            canRollbackBinary = binaryManager.canRollback(),
                        )
                    } else {
                        val completed = repository.completePromptTurn("error", ownerToken = ownerToken)
                        val sid = sessionIdForErrorNotice
                        if (completed && !sid.isNullOrBlank()) {
                            repository.applySessionUpdate(
                                io.evanescia.agydroid.core.acp.protocol.ParsedSessionUpdate.NoticeEmitted(
                                    sessionId = sid,
                                    severity = "error",
                                    title = "请求执行中断",
                                    description = SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty()),
                                ),
                            )
                        }
                    }
                }
            }
            Result.failure(err)
        } finally {
            releasePromptOwnershipAndTurn(ownerToken)
        }
    }

    fun cancelActiveTurn() {
        var ownerToCancel = 0L
        var cancelBeforePromptRpc = false
        var connectJobToCancel: Job? = null
        synchronized(promptOwnershipLock) {
            ownerToCancel = activePromptOwnerToken
            if (ownerToCancel != 0L && promptRpcDispatchedForOwner != ownerToCancel) {
                cancelBeforePromptRpc = true
                connectJobToCancel = activePromptExecutionJob
                activePromptOwnerToken = 0L
                activePromptExecutionJob = null
            }
        }
        if (ownerToCancel != 0L) {
            closeHostTurnForOwner(ownerToCancel)
        }
        if (cancelBeforePromptRpc) {
            if (ownerToCancel != 0L) {
                repository.abortClaimedPromptBeforeStart(ownerToCancel)
            }
            connectJobToCancel?.cancel(CancellationException("用户在连接阶段取消了当前提问"))
            return
        }
        val snap = repository.currentSnapshot()
        val sessionId = snap.activeSessionId ?: return
        repository.markTurnCancelledPreemptively()
        val client = activeClient ?: return
        scope.launch {
            runCatching { client.cancel(sessionId) }
        }
    }

    /**
     * Cooperative cancel followed by hard `-pgid` process-group termination if still running after [timeoutMs].
     */
    suspend fun emergencyStopTurnAndProcess(timeoutMs: Long = 2_000L,
        stopProcessAfterCooperativeCancel: Boolean = false): AcpStopOutcome {
        synchronized(promptOwnershipLock) { emergencyStopsInProgress++ }
        return try {
            cancelOrTerminate(timeoutMs, stopProcessAfterCooperativeCancel)
        } finally {
            synchronized(promptOwnershipLock) { emergencyStopsInProgress-- }
        }
    }

    private suspend fun cancelOrTerminate(timeoutMs: Long, stopProcessAfterCooperativeCancel: Boolean): AcpStopOutcome {
        val epoch = lifecycleEpoch.get()
        val group = managedProcessGroup
        val dispatched = synchronized(promptOwnershipLock) { promptRpcDispatchedForOwner != 0L }
        if (repository.currentSnapshot().turnPhase == SessionRepository.TurnPhase.IDLE &&
            synchronized(promptOwnershipLock) { activePromptOwnerToken == 0L }) {
            if (stopProcessAfterCooperativeCancel) stopSessionAndProcessGroup()
            return AcpStopOutcome.NO_ACTIVE_TURN
        }
        cancelActiveTurn()
        val idle = withTimeoutOrNull(timeoutMs) {
            repository.uiState.first { it.turnPhase == SessionRepository.TurnPhase.IDLE }
        }
        if (idle != null && (!dispatched || idle.lastStopReason == "cancelled")) {
            if (stopProcessAfterCooperativeCancel) stopSessionAndProcessGroup()
            return if (dispatched) AcpStopOutcome.COOPERATIVE_CANCELLED else AcpStopOutcome.NO_ACTIVE_TURN
        }
        // A concurrent logout or manual stop owns the next lifecycle. Never restart over it.
        if (lifecycleEpoch.get() != epoch || managedProcessGroup !== group) return AcpStopOutcome.NO_ACTIVE_TURN
        stopSessionAndProcessGroup(reason = "已执行紧急停止并回收 ACP 进程组", forceBeforeClose = true)
        if (!stopProcessAfterCooperativeCancel && group != null && !group.isAlive()) {
            restartIdleAfterEmergencyStop(epoch + 1)
        }
        return if (idle == null) AcpStopOutcome.HARD_KILLED_TIMEOUT else AcpStopOutcome.HARD_KILLED_UNCONFIRMED
    }

    private fun restartIdleAfterEmergencyStop(expectedEpoch: Long) {
        scope.launch(Dispatchers.IO) {
            lifecycleMutex.withLock {
                if (lifecycleEpoch.get() != expectedEpoch || managedProcessGroup != null || circuitBreaker.isOpen ||
                    synchronized(promptOwnershipLock) { activePromptOwnerToken != 0L }
                ) return@withLock
                runCatching {
                    if (!binaryManager.isInstalled() || primaryAbiProvider() != "arm64-v8a") return@withLock
                    val workspace = workspaceDirProvider()
                    // Keep the visible transcript, but do not resume the interrupted session or open
                    // an MCP lease. A new user prompt will create the next session with fresh endpoints.
                    repository.onSessionActivated("", workspace.path, clearTimeline = false)
                    ensureClientInitializedLocked(workspace).getOrThrow()
                }.onFailure {
                    stopInternalLocked()
                    repository.updateConnectionStatus(
                        state = SessionRepository.ConnectionState.DISCONNECTED,
                        message = "急停后未能重新连接 ACP，请手动重连。",
                    )
                }
            }
        }
    }

    suspend fun manualReconnect(
        workspaceDir: File = workspaceDirProvider(),
    ): Result<String> {
        circuitBreaker.reset()
        stopSessionAndProcessGroup(reason = "正在重新启动常驻 ACP 进程...", stopForegroundService = false)
        return ensureConnectedAndSessionReady(workspaceDir)
    }

    suspend fun rollbackBinaryAndReconnect(
        workspaceDir: File = workspaceDirProvider(),
    ): Result<String> {
        stopSessionAndProcessGroup(reason = "正在回滚至上一可用版本 agy.bak...", stopForegroundService = false)
        val restored = withContext(Dispatchers.IO) { binaryManager.rollbackToBackup() }
        if (!restored) {
            repository.updateConnectionStatus(
                state = SessionRepository.ConnectionState.DISCONNECTED,
                message = "回滚失败：未找到有效的 agy.bak 备份文件",
                canRollbackBinary = false,
            )
            return Result.failure(IllegalStateException("未找到可用的 agy.bak 备份"))
        }
        circuitBreaker.reset()
        return ensureConnectedAndSessionReady(workspaceDir)
    }

    /**
     * Switches the active model across ACP `session/set_config_option`, `settings.json`,
     * `shims/agy`, and (when in `THIRD_PARTY_API` mode) the third-party model configuration.
     */
    suspend fun selectModel(
        modelValue: String,
        workspaceDir: File = workspaceDirProvider(),
    ): Result<String> {
        val clean = modelValue.trim()

        if (secretStore.preferredAuthMode == AgyAuthManager.AuthMode.THIRD_PARTY_API) {
            val existingCfg = secretStore.thirdPartyApiConfig
                ?: return Result.failure(IllegalStateException("尚未配置第三方 API，请先前往设置页完成配置"))
            if (clean.isEmpty()) {
                return Result.failure(IllegalArgumentException("第三方 API 模式下模型 ID 不能为空"))
            }
            val updatedCfg = existingCfg.copy(
                modelId = clean,
                displayLabel = clean,
            )
            withContext(Dispatchers.IO) {
                secretStore.thirdPartyApiConfig = updatedCfg
                sessionEnvResolver()
            }
            if (updatedCfg.protocol == ThirdPartyProtocol.GEMINI_COMPATIBLE &&
                repository.currentSnapshot().turnPhase == SessionRepository.TurnPhase.IDLE &&
                activeClient != null
            ) {
                manualReconnect(workspaceDir)
            }
            return Result.success("已切换第三方模型为 $clean（下一轮提问立即生效）")
        }

        withContext(Dispatchers.IO) {
            secretStore.selectedModelId = clean.ifEmpty { null }
            sessionEnvResolver()
        }

        val snap = repository.currentSnapshot()
        val client = activeClient
        val sessionId = snap.activeSessionId
        val modelOpt = snap.modelConfigOption

        if (client != null && !sessionId.isNullOrBlank() && modelOpt != null && clean.isNotEmpty()) {
            val rpcApplied = runCatching {
                val updatedOpts = client.setConfigOption(
                    sessionId = sessionId,
                    configId = modelOpt.id,
                    value = clean,
                )
                if (updatedOpts.isNotEmpty()) {
                    repository.updateSessionConfigOptions(updatedOpts)
                } else {
                    repository.updateSessionConfigOptions(
                        snap.sessionConfigOptions.map {
                            if (it.id == modelOpt.id) it.copy(currentValue = clean) else it
                        },
                    )
                }
            }
            if (rpcApplied.isSuccess) {
                return Result.success("已实时切换当前会话模型为 $clean，并同步写入 settings.json 与终端默认配置")
            }
        }

        if (client != null && snap.turnPhase == SessionRepository.TurnPhase.IDLE) {
            manualReconnect(workspaceDir)
            val label = clean.ifEmpty { "跟随默认" }
            return Result.success("已将模型切换为 $label，并自动刷新常驻 ACP 会话与终端配置")
        }

        val label = clean.ifEmpty { "跟随默认" }
        return Result.success("已保存模型偏好：$label（将在下次连接及终端 agy 命令中生效）")
    }

    /**
     * Updates reasoning / thinking effort (`low`, `medium`, `high`, `xhigh`, `max`, or default)
     * across ACP `configOptions`, local OpenAI bridge `reasoning_effort`, and Terminal `shims/agy`.
     */
    suspend fun selectEffortLevel(
        effort: ReasoningEffortLevel,
    ): Result<String> {
        withContext(Dispatchers.IO) {
            secretStore.selectedEffortLevel = effort.cliValue.ifEmpty { null }
            sessionEnvResolver()
        }

        val snap = repository.currentSnapshot()
        val client = activeClient
        val sessionId = snap.activeSessionId
        val thoughtOpt = snap.thoughtLevelConfigOption

        if (client != null && !sessionId.isNullOrBlank() && thoughtOpt != null && effort != ReasoningEffortLevel.DEFAULT) {
            val targetVal = thoughtOpt.options.firstOrNull { item ->
                item.value.equals(effort.cliValue, ignoreCase = true) ||
                    (effort == ReasoningEffortLevel.XHIGH && item.value.equals("extra", ignoreCase = true))
            }?.value ?: effort.cliValue

            val rpcRes = runCatching {
                val updatedOpts = client.setConfigOption(
                    sessionId = sessionId,
                    configId = thoughtOpt.id,
                    value = targetVal,
                )
                if (updatedOpts.isNotEmpty()) {
                    repository.updateSessionConfigOptions(updatedOpts)
                } else {
                    repository.updateSessionConfigOptions(
                        snap.sessionConfigOptions.map {
                            if (it.id == thoughtOpt.id) it.copy(currentValue = targetVal) else it
                        },
                    )
                }
            }
            if (rpcRes.isSuccess) {
                return Result.success("已实时切换思考程度为 ${effort.title}")
            }
        }

        return Result.success("已设置思考程度：${effort.title}（已同步至 ACP 会话、第三方推理预算与终端 agy --effort）")
    }

    fun submitPermissionOption(requestKey: String, optionId: String) {
        repository.submitPermissionOption(requestKey, optionId)
    }

    fun cancelPermissionPrompt(requestKey: String) {
        repository.cancelPermissionRequest(requestKey)
    }

    private suspend fun ensureConnectedInternalLocked(workspaceDir: File): Result<String> {
        val initRes = ensureClientInitializedLocked(workspaceDir)
        if (initRes.isFailure) return Result.failure(initRes.exceptionOrNull()!!)

        val client = activeClient ?: return Result.failure(IllegalStateException("ACP 客户端未连接"))
        val existingSessionId = repository.currentSnapshot().activeSessionId
        if (!existingSessionId.isNullOrBlank()) {
            return Result.success(existingSessionId)
        }

        return runCatching {
            val created = client.newSession(
                cwd = workspaceDir.path,
                mcpServers = mcpEndpointsProvider(),
            )
            repository.onSessionActivated(
                sessionId = created.sessionId,
                workspacePath = workspaceDir.path,
                clearTimeline = false,
                configOptions = created.configOptions,
            )
            applySavedPreferencesToSessionQuietlyLocked(client, created.sessionId)
            refreshSessionsQuietlyLocked(client, workspaceDir)
            created.sessionId
        }
    }

    private suspend fun ensureClientInitializedLocked(workspaceDir: File): Result<Unit> {
        cancelPendingReconnectIfExternalLocked()
        val currentClient = activeClient
        val currentProc = managedProcessGroup
        if (currentClient != null && currentProc != null && currentProc.isAlive() && currentClient.connection.isAttachedAndOpen) {
            return Result.success(Unit)
        }

        if (circuitBreaker.isOpen) {
            val msg = "ACP 进程在 60 秒内连续异常退出已触发熔断保护，请检查日志后点击“手动重连”或“回滚 agy.bak”。"
            repository.updateConnectionStatus(
                state = SessionRepository.ConnectionState.CRASH_CIRCUIT_OPEN,
                message = msg,
                canRollbackBinary = binaryManager.canRollback(),
            )
            return Result.failure(IllegalStateException(msg))
        }

        val primaryAbi = primaryAbiProvider()
        if (primaryAbi != "arm64-v8a") {
            val msg = "当前设备主架构为 $primaryAbi（如 x86_64 模拟器），不支持运行原生 ARM64 proot + agy 会话；请在 ARM64 真机使用对话功能。"
            repository.updateConnectionStatus(
                state = SessionRepository.ConnectionState.DISCONNECTED,
                message = msg,
                canRollbackBinary = binaryManager.canRollback(),
            )
            return Result.failure(UnsupportedOperationException(msg))
        }

        if (!binaryManager.isInstalled()) {
            val msg = "尚未安装 agy 可执行文件，请先前往引导页或设置中心下载/导入 agy。"
            repository.updateConnectionStatus(
                state = SessionRepository.ConnectionState.DISCONNECTED,
                message = msg,
                canRollbackBinary = binaryManager.canRollback(),
            )
            return Result.failure(IllegalStateException(msg))
        }

        stopInternalLocked()
        repository.updateConnectionStatus(
            state = SessionRepository.ConnectionState.CONNECTING,
            message = "正在启动 proot 环境并与 agy acp 握手...",
            canRollbackBinary = binaryManager.canRollback(),
        )

        return runCatching {
            val sessionEnv = withContext(Dispatchers.IO) {
                workspaceDir.mkdirs()
                paths.geminiDir.mkdirs()
                paths.acpLogFile.parentFile?.mkdirs()
                refreshDnsHook()
                sessionEnvResolver()
            }

            val invocation = commandBuilder.buildAcpSessionCommand(
                workspaceDir = workspaceDir,
                mountSdcard = mountSdcardProvider(),
                httpProxy = secretStore.httpProxyUrl,
                geminiApiKey = sessionEnv.geminiApiKey,
                googleGeminiBaseUrl = sessionEnv.googleGeminiBaseUrl,
                preferredModel = sessionEnv.preferredCliModel,
                preferredEffort = sessionEnv.preferredCliEffort,
                extraEnv = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
            )

            val group = processGroupStarter(invocation)

            val transport = AcpProcessTransport()
            val duplex = transport.attachStreams(
                stdout = group.process.inputStream,
                stdin = group.process.outputStream,
                stderr = group.process.errorStream,
                stderrLineSanitizer = SensitiveLogSanitizer::redact,
                onCloseHook = { group.terminateProcessGroup() },
            )

            val boundEpoch = lifecycleEpoch.get()
            val initializedAndManaged = AtomicBoolean(false)
            val rpc = JsonRpcConnection()
            rpc.notificationListener = JsonRpcConnection.NotificationListener { method, params ->
                if (lifecycleEpoch.get() == boundEpoch) {
                    repository.onRawNotification(method, params)
                }
            }
            rpc.permissionRequestHandler = JsonRpcConnection.PermissionRequestHandler { reqId, permParams ->
                if (lifecycleEpoch.get() != boundEpoch) {
                    return@PermissionRequestHandler io.evanescia.agydroid.core.acp.protocol.RequestPermissionResult.cancelled()
                }
                foregroundBridge?.onTurnActive("等待您确认工具调用权限")
                repository.awaitUserPermissionDecision(reqId, permParams)
            }
            rpc.disconnectListener = JsonRpcConnection.DisconnectListener { unexpected, cause, stderrTail ->
                if (unexpected && initializedAndManaged.get()) {
                    onUnexpectedProcessDisconnect(group, boundEpoch, cause, stderrTail, workspaceDir)
                }
            }
            rpc.attach(duplex, scope)

            val client = AcpClient(rpc)
            val initResult = try {
                client.initialize()
            } catch (incompat: IncompatibleAcpProtocolException) {
                rpc.close()
                group.terminateProcessGroup()
                repository.updateConnectionStatus(
                    state = SessionRepository.ConnectionState.INCOMPATIBLE_PROTOCOL,
                    message = incompat.message ?: "ACP 协议版本不兼容",
                    canRollbackBinary = binaryManager.canRollback(),
                )
                throw incompat
            } catch (other: Throwable) {
                rpc.close()
                group.terminateProcessGroup()
                throw other
            }

            if (lifecycleEpoch.get() != boundEpoch) {
                rpc.close()
                group.terminateProcessGroup()
                throw CancellationException("常驻 ACP 会话在握手完成前已被显式停止")
            }

            managedProcessGroup = group
            activeClient = client
            initializedAndManaged.set(true)

            repository.onInitialized(
                initResult = initResult,
                workspacePath = workspaceDir.path,
                canRollbackBinary = binaryManager.canRollback(),
            )
            foregroundBridge?.onSessionConnected()

            // If reconnecting with an existing activeSessionId, restore session context without replaying user prompt!
            val prevSessionId = repository.currentSnapshot().activeSessionId
            if (!prevSessionId.isNullOrBlank()) {
                val beforeReconnect = repository.currentSnapshot()
                val preservedInterruptBanners = beforeReconnect.timeline
                    .filterIsInstance<SessionRepository.TimelineEntry.SystemBanner>()
                    .filter { it.text.contains(SessionRepository.INTERRUPTED_CONFIRMATION_MARKER) }

                runCatching {
                    if (initResult.agentCapabilities.supportsSessionResume) {
                        val resumedOpts = client.resumeSession(
                            sessionId = prevSessionId,
                            cwd = workspaceDir.path,
                            mcpServers = mcpEndpointsProvider(),
                        )
                        if (resumedOpts.isNotEmpty()) {
                            repository.updateSessionConfigOptions(resumedOpts)
                        }
                        applySavedPreferencesToSessionQuietlyLocked(client, prevSessionId)
                    } else if (initResult.agentCapabilities.supportsSessionLoad) {
                        repository.onSessionActivated(
                            sessionId = prevSessionId,
                            workspacePath = workspaceDir.path,
                            clearTimeline = true,
                        )
                        val loadedOpts = client.loadSession(
                            sessionId = prevSessionId,
                            cwd = workspaceDir.path,
                            mcpServers = mcpEndpointsProvider(),
                        )
                        repository.finishHistoryReplay()
                        if (loadedOpts.isNotEmpty()) {
                            repository.updateSessionConfigOptions(loadedOpts)
                        }
                        applySavedPreferencesToSessionQuietlyLocked(client, prevSessionId)
                    } else {
                        repository.onSessionActivated("", workspaceDir.path, clearTimeline = false)
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    repository.restoreSessionAfterFailedLoad(beforeReconnect)
                    repository.onSessionActivated(
                        sessionId = "",
                        workspacePath = workspaceDir.path,
                        clearTimeline = false,
                    )
                }

                if (preservedInterruptBanners.isNotEmpty()) {
                    val hasInterruptBannerNow = repository.currentSnapshot().timeline
                        .filterIsInstance<SessionRepository.TimelineEntry.SystemBanner>()
                        .any { it.text.contains(SessionRepository.INTERRUPTED_CONFIRMATION_MARKER) }
                    if (!hasInterruptBannerNow) {
                        for (banner in preservedInterruptBanners) {
                            repository.appendSystemBanner(
                                severity = banner.severity,
                                text = banner.text,
                            )
                        }
                    }
                }
            }
            refreshSessionsQuietlyLocked(client, workspaceDir)
        }.onFailure { err ->
            if (err !is IncompatibleAcpProtocolException) {
                repository.updateConnectionStatus(
                    state = SessionRepository.ConnectionState.DISCONNECTED,
                    message = "连接 ACP 失败：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}",
                    canRollbackBinary = binaryManager.canRollback(),
                )
            }
        }
    }

    private suspend fun applySavedPreferencesToSessionQuietlyLocked(
        client: AcpClient,
        sessionId: String,
    ) {
        val snap = repository.currentSnapshot()
        if (secretStore.preferredAuthMode != AgyAuthManager.AuthMode.THIRD_PARTY_API) {
            val savedModel = secretStore.selectedModelId?.takeIf { it.isNotBlank() }
            val modelOpt = snap.modelConfigOption
            if (savedModel != null && modelOpt != null && modelOpt.currentValue != savedModel) {
                runCatching {
                    val opts = client.setConfigOption(sessionId, modelOpt.id, savedModel)
                    if (opts.isNotEmpty()) repository.updateSessionConfigOptions(opts)
                }
            }
        }
        val effort = ReasoningEffortLevel.fromCliValue(secretStore.selectedEffortLevel)
        val thoughtOpt = repository.currentSnapshot().thoughtLevelConfigOption
        if (effort != ReasoningEffortLevel.DEFAULT && thoughtOpt != null) {
            val targetVal = thoughtOpt.options.firstOrNull {
                it.value.equals(effort.cliValue, ignoreCase = true) ||
                    (effort == ReasoningEffortLevel.XHIGH && it.value.equals("extra", ignoreCase = true))
            }?.value ?: effort.cliValue
            if (thoughtOpt.currentValue != targetVal) {
                runCatching {
                    val opts = client.setConfigOption(sessionId, thoughtOpt.id, targetVal)
                    if (opts.isNotEmpty()) repository.updateSessionConfigOptions(opts)
                }
            }
        }
    }

    private suspend fun refreshSessionsQuietlyLocked(client: AcpClient, workspaceDir: File) {
        runCatching {
            val listRes = client.listSessions(cwd = workspaceDir.path)
            repository.updateAvailableSessions(listRes.sessions)
        }
    }

    private fun onUnexpectedProcessDisconnect(
        exitedGroup: ProcessGroupLauncher.ManagedProcessGroup,
        expectedEpoch: Long,
        cause: Throwable?,
        stderrTail: String,
        workspaceDir: File,
    ) {
        if (lifecycleEpoch.get() != expectedEpoch || managedProcessGroup !== exitedGroup) return

        // Synchronously record crash transition in SessionRepository BEFORE pendingCalls wake `sendPrompt()`
        val tripped = circuitBreaker.recordUnexpectedExit()
        val tail = SensitiveLogSanitizer.redact(
            stderrTail.lines().lastOrNull { it.isNotBlank() }
                ?: cause?.message.orEmpty(),
        )
        val msg = if (tripped) {
            "ACP 进程在 60 秒内连续异常退出达 ${circuitBreaker.tripThreshold} 次，已触发熔断停止自动重启${if (tail.isNotBlank()) " ($tail)" else ""}"
        } else {
            "ACP 进程意外退出，正在后台恢复连接${if (tail.isNotBlank()) " ($tail)" else ""}..."
        }
        repository.handleUnexpectedProcessExit(
            circuitTripped = tripped,
            diagnosticMessage = msg,
            canRollbackBinary = binaryManager.canRollback(),
        )
        if (tripped) {
            foregroundBridge?.onTurnIdle()
        }

        val reconnectJob = scope.launch {
            var shouldAutoReconnect = false
            lifecycleMutex.withLock {
                if (managedProcessGroup === exitedGroup) {
                    managedProcessGroup = null
                    activeClient = null
                }
                exitedGroup.terminateProcessGroup()
                shouldAutoReconnect = !tripped && lifecycleEpoch.get() == expectedEpoch
            }

            if (!shouldAutoReconnect) return@launch

            delay(reconnectDelayMs)

            lifecycleMutex.withLock {
                if (lifecycleEpoch.get() != expectedEpoch) {
                    return@withLock
                }
                if (pendingReconnectJob === currentCoroutineContext()[Job]) {
                    pendingReconnectJob = null
                }
                // Reconnects transport & session context ONLY; NEVER re-sends interrupted prompt!
                ensureConnectedInternalLocked(workspaceDir)
            }
        }
        if (lifecycleEpoch.get() != expectedEpoch) {
            reconnectJob.cancel()
        } else {
            pendingReconnectJob = reconnectJob
        }
    }

    private fun stopInternalLocked() {
        val client = activeClient
        val group = managedProcessGroup
        activeClient = null
        managedProcessGroup = null
        runCatching { client?.connection?.close() }
        runCatching { group?.terminateProcessGroup() }
    }

    private fun updateStreamingLockFile(active: Boolean) {
        runCatching {
            val marker = paths.activeAcpStreamingMarker
            if (active) {
                marker.parentFile?.mkdirs()
                marker.writeText("streaming_since=${System.currentTimeMillis()}\n", StandardCharsets.UTF_8)
            } else {
                marker.delete()
            }
        }
    }
}
