package io.evanescia.agydroid.core.acp.client

import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import io.evanescia.agydroid.core.acp.protocol.AgentCapabilities
import io.evanescia.agydroid.core.acp.protocol.ContentBlock
import io.evanescia.agydroid.core.acp.protocol.InitializeResult
import io.evanescia.agydroid.core.acp.protocol.ParsedSessionUpdate
import io.evanescia.agydroid.core.acp.protocol.PermissionOption
import io.evanescia.agydroid.core.acp.protocol.PlanEntryItem
import io.evanescia.agydroid.core.acp.protocol.RequestPermissionParams
import io.evanescia.agydroid.core.acp.protocol.RequestPermissionResult
import io.evanescia.agydroid.core.acp.protocol.SessionConfigOption
import io.evanescia.agydroid.core.acp.protocol.SessionConfigParser
import io.evanescia.agydroid.core.acp.protocol.SessionInfoItem
import io.evanescia.agydroid.core.acp.protocol.SessionUpdateParser
import io.evanescia.agydroid.core.acp.protocol.ToolCallLocation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/**
 * Host-side session state aggregator residing in service/application scope so backgrounding
 * or recreating `MainActivity` never drops streamed chunks.
 *
 * Key guarantees:
 * 1. Synchronous authoritative accumulation of `session/update` chunks + `40ms` throttled UI `StateFlow` emission;
 * 2. Strict crash-recovery semantics: crashes during `IDLE` auto-resume silently; crashes during
 *    `STREAMING` or `WAITING_APPROVAL` mark the interrupted turn `[已中断 - 工具执行结果待确认]` and NEVER
 *    blindly replay the prompt or unconfirmed side-effecting tool calls;
 * 3. Graded `session/request_permission` queue with 5-minute timeout cancellation.
 */
class SessionRepository(
    private val throttleIntervalMs: Long = UI_THROTTLE_INTERVAL_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        READY,
        CRASH_CIRCUIT_OPEN,
        INCOMPATIBLE_PROTOCOL,
    }

    enum class TurnPhase {
        IDLE,
        STREAMING,
        WAITING_APPROVAL,
    }

    data class CrashRecoveryDecision(
        val autoResumeSilently: Boolean,
        val appendInterruptedPendingConfirmationNotice: Boolean,
        val statusBanner: String?,
    )

    data class ImageAttachmentPreview(
        val fileName: String,
        val mimeType: String,
        val width: Int,
        val height: Int,
        val compressedBytes: Int,
        val base64Data: String,
    )

    sealed interface TimelineEntry {
        val entryId: String

        data class UserMessage(
            override val entryId: String,
            val text: String,
            val imageSummaries: List<String> = emptyList(),
        ) : TimelineEntry

        data class AgentMessage(
            override val entryId: String,
            val messageId: String?,
            val text: String,
            val thoughtText: String = "",
            val isStreaming: Boolean = false,
        ) : TimelineEntry

        data class ToolCallCard(
            override val entryId: String,
            val toolCallId: String,
            val title: String,
            val toolName: String?,
            val kind: String,
            val status: String,
            val locations: List<ToolCallLocation> = emptyList(),
            val detailText: String? = null,
        ) : TimelineEntry

        data class PlanCard(
            override val entryId: String,
            val entries: List<PlanEntryItem>,
        ) : TimelineEntry

        data class SystemBanner(
            override val entryId: String,
            val severity: String,
            val text: String,
        ) : TimelineEntry
    }

    data class PendingPermissionPrompt(
        val requestKey: String,
        val sessionId: String,
        val toolCallId: String,
        val title: String,
        val toolName: String?,
        val kind: String,
        val locations: List<ToolCallLocation>,
        val detailPreview: String?,
        val options: List<PermissionOption>,
        val createdAtEpochMs: Long,
        val expiresAtEpochMs: Long,
    )

    data class ChatSessionState(
        val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
        val connectionMessage: String = "未连接常驻 ACP 服务",
        val agentVersion: String = "",
        val capabilities: AgentCapabilities = AgentCapabilities(),
        val activeSessionId: String? = null,
        val activeSessionTitle: String? = null,
        val workspacePath: String = "",
        val availableSessions: List<SessionInfoItem> = emptyList(),
        val sessionConfigOptions: List<SessionConfigOption> = emptyList(),
        val turnPhase: TurnPhase = TurnPhase.IDLE,
        val timeline: List<TimelineEntry> = emptyList(),
        val pendingPermission: PendingPermissionPrompt? = null,
        val lastStopReason: String? = null,
        val canRollbackBinary: Boolean = false,
        val unknownUpdatesCount: Int = 0,
    ) {
        val supportsImageInput: Boolean
            get() = capabilities.promptCapabilities.image

        val supportsHistoryLoad: Boolean
            get() = capabilities.supportsSessionLoad

        val modelConfigOption: SessionConfigOption?
            get() = sessionConfigOptions.firstOrNull { opt ->
                opt.category == "model" ||
                    opt.id.equals("model", ignoreCase = true) ||
                    opt.id == SessionConfigParser.LEGACY_MODEL_CONFIG_ID
            }

        val thoughtLevelConfigOption: SessionConfigOption?
            get() = sessionConfigOptions.firstOrNull { opt ->
                opt.category == "thought_level" ||
                    opt.id.lowercase() in setOf("thought_level", "effort", "reasoning_effort", "thinking_level")
            }
    }

    private val stateLock = Any()
    private var authoritativeState = ChatSessionState()
    private val _uiState = MutableStateFlow(authoritativeState)
    val uiState: StateFlow<ChatSessionState> = _uiState.asStateFlow()

    private var pendingThrottleJob: Job? = null
    private var lastUiEmitEpochMs: Long = 0L
    private var entrySeq: Long = 1L
    private var acceptingPermissions: Boolean = false
    private var permissionTurn = 0L
    private var activeTurnOwnerToken: Long? = null
    private var userMessageAppendedForActiveOwner: Boolean = false

    private data class Approval(
        val prompt: PendingPermissionPrompt,
        val decision: CompletableDeferred<RequestPermissionResult>,
    )

    private val approvals = linkedMapOf<String, Approval>()
    private var approvalSeq = 0L

    @Volatile
    var onActiveTurnStateChanged: ((Boolean) -> Unit)? = null

    @Volatile
    var onTurnOwnerEnded: ((Long?) -> Unit)? = null

    fun currentSnapshot(): ChatSessionState = synchronized(stateLock) { authoritativeState }

    fun isActiveTurnOwnedBy(ownerToken: Long): Boolean = synchronized(stateLock) {
        activeTurnOwnerToken == ownerToken
    }

    fun hasAppendedUserMessageForOwner(ownerToken: Long): Boolean = synchronized(stateLock) {
        activeTurnOwnerToken == ownerToken && userMessageAppendedForActiveOwner
    }

    fun onProcessUnexpectedExit(phaseAtExit: TurnPhase): CrashRecoveryDecision =
        when (phaseAtExit) {
            TurnPhase.IDLE -> CrashRecoveryDecision(
                autoResumeSilently = true,
                appendInterruptedPendingConfirmationNotice = false,
                statusBanner = null,
            )
            TurnPhase.STREAMING, TurnPhase.WAITING_APPROVAL -> CrashRecoveryDecision(
                autoResumeSilently = false,
                appendInterruptedPendingConfirmationNotice = true,
                statusBanner = INTERRUPTED_CONFIRMATION_MARKER,
            )
        }

    fun updateConnectionStatus(
        state: ConnectionState,
        message: String,
        canRollbackBinary: Boolean = currentSnapshot().canRollbackBinary,
        resetTurnIdle: Boolean = false,
    ) {
        var endedOwner: Long? = null
        var hadActiveTurn = false
        mutateAndPublish(immediate = true) { cur ->
            if (resetTurnIdle) {
                cancelAllPendingPermissionPrompts()
                hadActiveTurn = cur.turnPhase != TurnPhase.IDLE || activeTurnOwnerToken != null
                endedOwner = activeTurnOwnerToken
                activeTurnOwnerToken = null
                userMessageAppendedForActiveOwner = false
            }
            cur.copy(
                connectionState = state,
                connectionMessage = message,
                canRollbackBinary = canRollbackBinary,
                turnPhase = if (resetTurnIdle) TurnPhase.IDLE else cur.turnPhase,
                pendingPermission = if (resetTurnIdle) null else cur.pendingPermission,
            )
        }
        if (resetTurnIdle && hadActiveTurn) {
            onTurnOwnerEnded?.invoke(endedOwner)
            onActiveTurnStateChanged?.invoke(false)
        }
    }

    fun onInitialized(
        initResult: InitializeResult,
        workspacePath: String,
        canRollbackBinary: Boolean,
    ) = mutateAndPublish(immediate = true) { cur ->
        cur.copy(
            connectionState = ConnectionState.READY,
            connectionMessage = "已连接 ${initResult.agentInfo.name.ifBlank { "ACP" }} ${initResult.agentInfo.version}".trim(),
            agentVersion = initResult.agentInfo.version,
            capabilities = initResult.agentCapabilities,
            workspacePath = workspacePath,
            canRollbackBinary = canRollbackBinary,
        )
    }

    fun onSessionActivated(
        sessionId: String,
        workspacePath: String,
        clearTimeline: Boolean,
        title: String? = null,
        configOptions: List<SessionConfigOption>? = null,
    ) = mutateAndPublish(immediate = true) { cur ->
        cancelAllPendingPermissionPrompts()
        val preserveInFlightClaim = activeTurnOwnerToken != null && !userMessageAppendedForActiveOwner
        if (!preserveInFlightClaim) {
            activeTurnOwnerToken = null
            userMessageAppendedForActiveOwner = false
        }
        cur.copy(
            activeSessionId = sessionId,
            activeSessionTitle = title ?: if (clearTimeline) null else cur.activeSessionTitle,
            workspacePath = workspacePath,
            sessionConfigOptions = configOptions ?: if (clearTimeline || sessionId.isBlank()) emptyList() else cur.sessionConfigOptions,
            turnPhase = if (preserveInFlightClaim) TurnPhase.STREAMING else TurnPhase.IDLE,
            timeline = if (clearTimeline) emptyList() else cur.timeline,
            pendingPermission = null,
            lastStopReason = null,
        )
    }

    fun restoreSessionAfterFailedLoad(previous: ChatSessionState) =
        mutateAndPublish(immediate = true) { cur ->
            cur.copy(
                activeSessionId = previous.activeSessionId,
                activeSessionTitle = previous.activeSessionTitle,
                sessionConfigOptions = previous.sessionConfigOptions,
                workspacePath = previous.workspacePath,
                timeline = previous.timeline,
            )
        }

    fun finishHistoryReplay() = mutateAndPublish(immediate = true) { cur ->
        cur.copy(timeline = markAllAgentMessagesNotStreaming(cur.timeline))
    }

    fun updateSessionConfigOptions(options: List<SessionConfigOption>) =
        mutateAndPublish(immediate = true) { cur ->
            cur.copy(sessionConfigOptions = options)
        }

    fun updateAvailableSessions(sessions: List<SessionInfoItem>) =
        mutateAndPublish(immediate = true) { cur ->
            cur.copy(availableSessions = sessions)
        }

    fun forgetSession() = mutateAndPublish(immediate = true) { cur ->
        cancelAllPendingPermissionPrompts()
        activeTurnOwnerToken = null
        userMessageAppendedForActiveOwner = false
        ChatSessionState(connectionMessage = cur.connectionMessage, canRollbackBinary = cur.canRollbackBinary)
    }

    fun appendSystemBanner(
        severity: String,
        text: String,
    ) = mutateAndPublish(immediate = true) { cur ->
        cur.copy(
            timeline = cur.timeline + TimelineEntry.SystemBanner(
                entryId = "banner-${entrySeq++}",
                severity = severity,
                text = text,
            ),
        )
    }

    /**
     * Marks a prompt submission as claimed immediately prior to slow process/session connection so
     * Compose UI transitions out of `TurnPhase.IDLE` right away and blocks duplicate submissions.
     */
    fun markPromptTurnClaimed(ownerToken: Long) {
        mutateAndPublish(immediate = true) { cur ->
            acceptingPermissions = false
            activeTurnOwnerToken = ownerToken
            userMessageAppendedForActiveOwner = false
            cur.copy(
                turnPhase = TurnPhase.STREAMING,
                lastStopReason = null,
            )
        }
    }

    /**
     * Releases a pre-claimed prompt slot when connection/initialization fails or is cancelled
     * before [beginUserPromptTurn] runs, without disturbing any newer owner token.
     */
    fun abortClaimedPromptBeforeStart(ownerToken: Long): Boolean {
        var released = false
        mutateAndPublish(immediate = true) { cur ->
            if (activeTurnOwnerToken != ownerToken) {
                cur
            } else {
                released = true
                activeTurnOwnerToken = null
                userMessageAppendedForActiveOwner = false
                cur.copy(
                    turnPhase = TurnPhase.IDLE,
                    pendingPermission = null,
                )
            }
        }
        return released
    }

    fun beginUserPromptTurn(
        text: String,
        images: List<ImageAttachmentPreview> = emptyList(),
        ownerToken: Long? = null,
    ): Boolean {
        var accepted = false
        mutateAndPublish(immediate = true) { cur ->
            if (ownerToken != null && activeTurnOwnerToken != ownerToken) {
                return@mutateAndPublish cur
            }
            accepted = true
            acceptingPermissions = true
            permissionTurn++
            userMessageAppendedForActiveOwner = true
            val closedPrev = markAllAgentMessagesNotStreaming(cur.timeline)
            val userItem = TimelineEntry.UserMessage(
                entryId = "user-${entrySeq++}",
                text = text,
                imageSummaries = images.map { img ->
                    "${img.fileName} (${img.width}x${img.height}, ${img.compressedBytes / 1024}KB)"
                },
            )
            cur.copy(
                turnPhase = TurnPhase.STREAMING,
                timeline = closedPrev + userItem,
                lastStopReason = null,
            )
        }
        if (accepted) {
            onActiveTurnStateChanged?.invoke(true)
        }
        return accepted
    }

    fun completePromptTurn(
        stopReason: String,
        ownerToken: Long? = null,
    ): Boolean {
        var completed = false
        var endedOwner: Long? = null
        mutateAndPublish(immediate = true) { cur ->
            if (ownerToken != null && activeTurnOwnerToken != ownerToken) {
                return@mutateAndPublish cur
            }
            completed = true
            cancelAllPendingPermissionPrompts()
            endedOwner = activeTurnOwnerToken
            activeTurnOwnerToken = null
            userMessageAppendedForActiveOwner = false
            val updatedTimeline = cur.timeline.map { item ->
                when (item) {
                    is TimelineEntry.AgentMessage ->
                        if (item.isStreaming) item.copy(isStreaming = false) else item
                    is TimelineEntry.ToolCallCard ->
                        if (stopReason == "cancelled" && item.status in setOf("pending", "in_progress")) {
                            item.copy(status = "cancelled")
                        } else {
                            item
                        }
                    else -> item
                }
            }
            cur.copy(
                turnPhase = TurnPhase.IDLE,
                timeline = updatedTimeline,
                pendingPermission = null,
                lastStopReason = stopReason,
            )
        }
        if (completed) {
            onTurnOwnerEnded?.invoke(endedOwner)
            onActiveTurnStateChanged?.invoke(false)
        }
        return completed
    }

    fun markTurnCancelledPreemptively() {
        mutateAndPublish(immediate = true) { cur ->
            cancelAllPendingPermissionPrompts()
            val updated = cur.timeline.map { item ->
                if (item is TimelineEntry.ToolCallCard && item.status in setOf("pending", "in_progress")) {
                    item.copy(status = "cancelled")
                } else {
                    item
                }
            }
            cur.copy(
                timeline = updated,
                turnPhase = if (cur.turnPhase == TurnPhase.WAITING_APPROVAL) TurnPhase.STREAMING else cur.turnPhase,
                pendingPermission = null,
            )
        }
    }

    /**
     * Applies strict crash-recovery state transition upon unexpected `agy acp` process exit.
     */
    fun handleUnexpectedProcessExit(
        circuitTripped: Boolean,
        diagnosticMessage: String,
        canRollbackBinary: Boolean = currentSnapshot().canRollbackBinary,
    ): CrashRecoveryDecision {
        lateinit var decision: CrashRecoveryDecision
        var endedOwner: Long? = null
        mutateAndPublish(immediate = true) { cur ->
            cancelAllPendingPermissionPrompts()
            endedOwner = activeTurnOwnerToken
            val effectivePhase = if (cur.turnPhase == TurnPhase.STREAMING &&
                activeTurnOwnerToken != null &&
                !userMessageAppendedForActiveOwner
            ) {
                // Connection/handshake exited before any user prompt or tool started
                TurnPhase.IDLE
            } else {
                cur.turnPhase
            }
            activeTurnOwnerToken = null
            userMessageAppendedForActiveOwner = false
            decision = onProcessUnexpectedExit(effectivePhase)
            val cleanedTimeline = buildList {
                for (item in cur.timeline) {
                    when (item) {
                        is TimelineEntry.AgentMessage ->
                            add(if (item.isStreaming) item.copy(isStreaming = false) else item)
                        is TimelineEntry.ToolCallCard ->
                            add(
                                if (item.status in setOf("pending", "in_progress")) {
                                    item.copy(status = "interrupted")
                                } else {
                                    item
                                },
                            )
                        else -> add(item)
                    }
                }
                if (decision.appendInterruptedPendingConfirmationNotice) {
                    add(
                        TimelineEntry.SystemBanner(
                            entryId = "interrupt-${entrySeq++}",
                            severity = "warning",
                            text = "${decision.statusBanner}：ACP 进程在执行中途意外退出，为防止副作用命令重复执行，系统不会自动重发上一轮提问，请检查工作区后再继续。",
                        ),
                    )
                }
            }

            cur.copy(
                connectionState = if (circuitTripped) {
                    ConnectionState.CRASH_CIRCUIT_OPEN
                } else {
                    ConnectionState.DISCONNECTED
                },
                connectionMessage = diagnosticMessage,
                turnPhase = TurnPhase.IDLE,
                timeline = cleanedTimeline,
                pendingPermission = null,
                canRollbackBinary = canRollbackBinary,
            )
        }
        onTurnOwnerEnded?.invoke(endedOwner)
        onActiveTurnStateChanged?.invoke(false)
        return decision
    }

    /**
     * Handles raw JSON-RPC notification frames from [io.evanescia.agydroid.core.acp.transport.JsonRpcConnection].
     */
    fun onRawNotification(method: String, params: JsonElement?) {
        if (method != AcpMethods.SESSION_UPDATE) {
            // Unknown top-level notifications are tolerated per spec without crashing
            mutateAndPublish(immediate = false) { cur ->
                cur.copy(unknownUpdatesCount = cur.unknownUpdatesCount + 1)
            }
            return
        }
        val parsed = SessionUpdateParser.parse(params) ?: return
        applySessionUpdate(parsed)
    }

    fun applySessionUpdate(update: ParsedSessionUpdate) {
        val isImmediateEvent = update is ParsedSessionUpdate.ToolCallCreated ||
            update is ParsedSessionUpdate.NoticeEmitted ||
            update is ParsedSessionUpdate.SessionInfoUpdated ||
            update is ParsedSessionUpdate.ConfigOptionsUpdated

        mutateAndPublish(immediate = isImmediateEvent) { cur ->
            // Ignore updates addressed to a different session if activeSessionId is already bound
            if (cur.activeSessionId != null && update.sessionId != cur.activeSessionId) {
                return@mutateAndPublish cur
            }

            when (update) {
                is ParsedSessionUpdate.UserMessageChunk -> {
                    appendUserChunk(cur, update.content)
                }

                is ParsedSessionUpdate.AgentMessageChunk -> {
                    val delta = update.content.text.orEmpty()
                    if (delta.isEmpty()) return@mutateAndPublish cur
                    appendAgentMessageDelta(cur, update.messageId, textDelta = delta, thoughtDelta = "")
                }

                is ParsedSessionUpdate.AgentThoughtChunk -> {
                    if (update.text.isEmpty()) return@mutateAndPublish cur
                    appendAgentMessageDelta(cur, update.messageId, textDelta = "", thoughtDelta = update.text)
                }

                is ParsedSessionUpdate.ToolCallCreated -> {
                    val existingIdx = cur.timeline.indexOfLast {
                        it is TimelineEntry.ToolCallCard && it.toolCallId == update.toolCallId
                    }
                    val card = TimelineEntry.ToolCallCard(
                        entryId = if (existingIdx >= 0) cur.timeline[existingIdx].entryId else "tool-${entrySeq++}",
                        toolCallId = update.toolCallId,
                        title = update.title,
                        toolName = update.name,
                        kind = update.kind,
                        status = update.status,
                        locations = update.locations,
                        detailText = update.detailText,
                    )
                    val newList = if (existingIdx >= 0) {
                        cur.timeline.toMutableList().apply { set(existingIdx, card) }
                    } else {
                        markAllAgentMessagesNotStreaming(cur.timeline) + card
                    }
                    cur.copy(timeline = newList)
                }

                is ParsedSessionUpdate.ToolCallUpdated -> {
                    val idx = cur.timeline.indexOfLast {
                        it is TimelineEntry.ToolCallCard && it.toolCallId == update.toolCallId
                    }
                    if (idx < 0) {
                        val card = TimelineEntry.ToolCallCard(
                            entryId = "tool-${entrySeq++}",
                            toolCallId = update.toolCallId,
                            title = update.title ?: update.toolCallId,
                            toolName = update.name,
                            kind = update.kind ?: "other",
                            status = update.status ?: "in_progress",
                            locations = update.locations ?: emptyList(),
                            detailText = update.detailText,
                        )
                        cur.copy(timeline = cur.timeline + card)
                    } else {
                        val prev = cur.timeline[idx] as TimelineEntry.ToolCallCard
                        val patched = prev.copy(
                            title = update.title ?: prev.title,
                            toolName = update.name ?: prev.toolName,
                            kind = update.kind ?: prev.kind,
                            status = update.status ?: prev.status,
                            locations = update.locations ?: prev.locations,
                            detailText = update.detailText ?: prev.detailText,
                        )
                        cur.copy(
                            timeline = cur.timeline.toMutableList().apply { set(idx, patched) },
                        )
                    }
                }

                is ParsedSessionUpdate.PlanUpdated -> {
                    val idx = cur.timeline.indexOfLast { it is TimelineEntry.PlanCard }
                    val card = TimelineEntry.PlanCard(
                        entryId = if (idx >= 0) cur.timeline[idx].entryId else "plan-${entrySeq++}",
                        entries = update.entries,
                    )
                    val newList = if (idx >= 0) {
                        cur.timeline.toMutableList().apply { set(idx, card) }
                    } else {
                        cur.timeline + card
                    }
                    cur.copy(timeline = newList)
                }

                is ParsedSessionUpdate.SessionInfoUpdated -> {
                    cur.copy(
                        activeSessionTitle = update.title ?: cur.activeSessionTitle,
                    )
                }

                is ParsedSessionUpdate.NoticeEmitted -> {
                    val bannerText = buildString {
                        append(update.title)
                        if (!update.description.isNullOrBlank()) {
                            append("：").append(update.description)
                        }
                    }
                    cur.copy(
                        timeline = cur.timeline + TimelineEntry.SystemBanner(
                            entryId = "notice-${entrySeq++}",
                            severity = update.severity,
                            text = bannerText,
                        ),
                    )
                }

                is ParsedSessionUpdate.ConfigOptionsUpdated -> {
                    cur.copy(sessionConfigOptions = update.configOptions)
                }

                is ParsedSessionUpdate.Unknown -> {
                    cur.copy(unknownUpdatesCount = cur.unknownUpdatesCount + 1)
                }
            }
        }
    }

    /**
     * Suspends until the user selects an option in the UI or cancels (bounded by [timeoutMs]).
     */
    suspend fun awaitUserPermissionDecision(
        requestId: JsonElement,
        params: RequestPermissionParams,
        timeoutMs: Long = PERMISSION_TIMEOUT_MS,
    ): RequestPermissionResult {
        // A restarted agent may reuse a wire ID. Old UI callbacks must not approve a new request.
        val (reqKey, turn) = synchronized(stateLock) {
            if (!acceptingPermissions) return RequestPermissionResult.cancelled()
            "${++approvalSeq}:$requestId" to permissionTurn
        }
        val ids = params.options.map { it.optionId }
        if (ids.any { it.isBlank() } || ids.size != ids.distinct().size) return RequestPermissionResult.cancelled()
        val options = params.options.filter { it.kind in KNOWN_PERMISSION_KINDS }
        if (options.isEmpty()) return RequestPermissionResult.cancelled()
        val deferred = CompletableDeferred<RequestPermissionResult>()
        val now = clockMs()

        val existingCard = currentSnapshot().timeline
            .filterIsInstance<TimelineEntry.ToolCallCard>()
            .lastOrNull { it.toolCallId == params.toolCall.toolCallId }

        val detailPreview = SessionUpdateParser.extractToolDetailText(
            contentElem = params.toolCall.content,
            rawInputElem = params.toolCall.rawInput,
        ) ?: existingCard?.detailText

        val promptModel = PendingPermissionPrompt(
            requestKey = reqKey,
            sessionId = params.sessionId,
            toolCallId = params.toolCall.toolCallId,
            title = params.toolCall.title ?: existingCard?.title ?: "请求执行工具操作",
            toolName = params.toolCall.name ?: existingCard?.toolName,
            kind = params.toolCall.kind ?: existingCard?.kind ?: "execute",
            locations = params.toolCall.locations.ifEmpty { existingCard?.locations.orEmpty() },
            detailPreview = detailPreview,
            options = options,
            createdAtEpochMs = now,
            expiresAtEpochMs = now + timeoutMs,
        )

        mutateAndPublish(immediate = true) { cur ->
            if (!acceptingPermissions || permissionTurn != turn || cur.turnPhase == TurnPhase.IDLE ||
                cur.activeSessionId != params.sessionId
            ) {
                deferred.complete(RequestPermissionResult.cancelled())
                cur
            } else {
                approvals[reqKey] = Approval(promptModel, deferred)
                cur.copy(
                    turnPhase = TurnPhase.WAITING_APPROVAL,
                    pendingPermission = approvals.values.first().prompt,
                )
            }
        }

        return try {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                deferred.await()
            } ?: RequestPermissionResult.cancelled()
        } finally {
            mutateAndPublish(immediate = true) { cur ->
                if (approvals.remove(reqKey) == null) return@mutateAndPublish cur
                val next = approvals.values.firstOrNull()?.prompt
                cur.copy(
                    turnPhase = if (next == null) TurnPhase.STREAMING else TurnPhase.WAITING_APPROVAL,
                    pendingPermission = next,
                )
            }
        }
    }

    fun submitPermissionOption(requestKey: String, optionId: String): Boolean =
        synchronized(stateLock) {
            val approval = approvals[requestKey] ?: return false
            if (authoritativeState.pendingPermission?.requestKey != requestKey ||
                approval.prompt.options.none { it.optionId == optionId } ||
                clockMs() >= approval.prompt.expiresAtEpochMs
            ) return false
            approval.decision.complete(RequestPermissionResult.selected(optionId))
        }

    fun cancelPermissionRequest(requestKey: String): Boolean {
        val approval = synchronized(stateLock) { approvals[requestKey] } ?: return false
        return approval.decision.complete(RequestPermissionResult.cancelled())
    }

    private fun cancelAllPendingPermissionPrompts() {
        acceptingPermissions = false
        val all = approvals.values.toList()
        approvals.clear()
        all.forEach { it.decision.complete(RequestPermissionResult.cancelled()) }
    }

    private fun appendUserChunk(cur: ChatSessionState, block: ContentBlock): ChatSessionState {
        val chunkText = block.text.orEmpty()
        if (chunkText.isEmpty() && block.type != "image") return cur
        val last = cur.timeline.lastOrNull()
        val images = if (block.type == "image") listOf("图片 (${block.mimeType ?: "image"})") else emptyList()
        return if (last is TimelineEntry.UserMessage) {
            val updated = last.copy(text = last.text + chunkText, imageSummaries = last.imageSummaries + images)
            cur.copy(timeline = cur.timeline.dropLast(1) + updated)
        } else {
            val item = TimelineEntry.UserMessage(
                entryId = "user-replay-${entrySeq++}",
                text = chunkText,
                imageSummaries = images,
            )
            cur.copy(timeline = markAllAgentMessagesNotStreaming(cur.timeline) + item)
        }
    }

    private fun appendAgentMessageDelta(
        cur: ChatSessionState,
        messageId: String?,
        textDelta: String,
        thoughtDelta: String,
    ): ChatSessionState {
        val last = cur.timeline.lastOrNull()
        val canMergeWithLast = last is TimelineEntry.AgentMessage &&
            last.isStreaming &&
            (messageId == null || last.messageId == null || last.messageId == messageId)

        return if (canMergeWithLast) {
            val prev = last as TimelineEntry.AgentMessage
            val merged = prev.copy(
                messageId = prev.messageId ?: messageId,
                text = prev.text + textDelta,
                thoughtText = prev.thoughtText + thoughtDelta,
            )
            cur.copy(timeline = cur.timeline.dropLast(1) + merged)
        } else {
            val closedList = markAllAgentMessagesNotStreaming(cur.timeline)
            val fresh = TimelineEntry.AgentMessage(
                entryId = "agent-${entrySeq++}",
                messageId = messageId,
                text = textDelta,
                thoughtText = thoughtDelta,
                isStreaming = true,
            )
            cur.copy(timeline = closedList + fresh)
        }
    }

    private fun markAllAgentMessagesNotStreaming(list: List<TimelineEntry>): List<TimelineEntry> =
        list.map { entry ->
            if (entry is TimelineEntry.AgentMessage && entry.isStreaming) {
                entry.copy(isStreaming = false)
            } else {
                entry
            }
        }

    private fun mutateAndPublish(
        immediate: Boolean,
        transform: (ChatSessionState) -> ChatSessionState,
    ) {
        synchronized(stateLock) {
            val updated = transform(authoritativeState)
            authoritativeState = updated
            val now = clockMs()
            val elapsed = now - lastUiEmitEpochMs

            if (immediate || throttleIntervalMs <= 0L || elapsed >= throttleIntervalMs) {
                pendingThrottleJob?.cancel()
                pendingThrottleJob = null
                lastUiEmitEpochMs = now
                _uiState.value = updated
            } else if (pendingThrottleJob == null) {
                val scheduleDelayMs = (throttleIntervalMs - elapsed).coerceAtLeast(1L)
                pendingThrottleJob = scope.launch {
                    delay(scheduleDelayMs)
                    synchronized(stateLock) {
                        if (pendingThrottleJob !== coroutineContext[Job]) return@launch
                        pendingThrottleJob = null
                        lastUiEmitEpochMs = clockMs()
                        _uiState.value = authoritativeState
                    }
                }
            }
        }

    }

    companion object {
        const val UI_THROTTLE_INTERVAL_MS: Long = 40L
        const val PERMISSION_TIMEOUT_MS: Long = 5L * 60L * 1_000L
        private val KNOWN_PERMISSION_KINDS = setOf("allow_once", "allow_always", "reject_once", "reject_always")
        const val INTERRUPTED_CONFIRMATION_MARKER = "[已中断 - 工具执行结果待确认]"
    }
}
