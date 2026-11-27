package io.evanescia.agydroid.core.acp.transport

import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import io.evanescia.agydroid.core.acp.protocol.JsonRpcDynamicResponse
import io.evanescia.agydroid.core.acp.protocol.JsonRpcError
import io.evanescia.agydroid.core.acp.protocol.JsonRpcNotification
import io.evanescia.agydroid.core.acp.protocol.JsonRpcRequest
import io.evanescia.agydroid.core.acp.protocol.JsonRpcResponse
import io.evanescia.agydroid.core.acp.protocol.RequestPermissionParams
import io.evanescia.agydroid.core.acp.protocol.RequestPermissionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class JsonRpcRemoteException(
    val code: Int,
    override val message: String,
    val errorData: JsonElement? = null,
) : RuntimeException("JSON-RPC error ($code): $message")

class JsonRpcTimeoutException(
    val method: String,
    val timeoutMs: Long,
) : RuntimeException("ACP request '$method' timed out after ${timeoutMs}ms")

/**
 * Full-duplex JSON-RPC 2.0 connection multiplexing:
 * - Client-to-Agent requests with per-request timeout (`30s` default) or activity-reset idle watchdog (`session/prompt`);
 * - Agent-to-Client notifications (`session/update` + unknown notifications tolerated without crashing);
 * - Agent-to-Client bidirectional requests (`session/request_permission` with `5-minute` approval timeout & cancellation).
 */
class JsonRpcConnection(
    val defaultRequestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    val promptIdleTimeoutMs: Long = DEFAULT_PROMPT_IDLE_TIMEOUT_MS,
    val permissionApprovalTimeoutMs: Long = PERMISSION_APPROVAL_TIMEOUT_MS,
) : Closeable {
    fun interface NotificationListener {
        fun onNotification(method: String, params: JsonElement?)
    }

    fun interface PermissionRequestHandler {
        suspend fun onRequestPermission(
            requestId: JsonElement,
            params: RequestPermissionParams,
        ): RequestPermissionResult
    }

    fun interface DisconnectListener {
        fun onDisconnected(unexpected: Boolean, cause: Throwable?, stderrTail: String)
    }

    private val idCounter = AtomicLong(1L)
    private val pendingCalls = ConcurrentHashMap<Long, CompletableDeferred<JsonElement?>>()
    private val activePermissionJobs = ConcurrentHashMap<String, CompletableDeferred<RequestPermissionResult>>()
    private val lastInboundActivityAtMs = AtomicLong(System.currentTimeMillis())
    private val waitingForUserApprovalCount = AtomicLong(0L)
    private val closedExplicitly = AtomicBoolean(false)
    private val disconnectReported = AtomicBoolean(false)
    private val unexpectedDisconnectObserved = AtomicBoolean(false)

    val hasDisconnectedUnexpectedly: Boolean
        get() = unexpectedDisconnectObserved.get()

    @Volatile
    private var duplexSession: AcpProcessTransport.DuplexSession? = null

    @Volatile
    private var readerScope: CoroutineScope? = null

    @Volatile
    private var readerJob: Job? = null

    @Volatile
    var notificationListener: NotificationListener? = null

    @Volatile
    var permissionRequestHandler: PermissionRequestHandler? = null

    @Volatile
    var disconnectListener: DisconnectListener? = null

    fun nextRequestId(): Long = idCounter.getAndIncrement()

    fun decodeResponseOrNull(rawLine: String): JsonRpcResponse? =
        runCatching { AcpJson.decodeFromString(JsonRpcResponse.serializer(), rawLine) }.getOrNull()

    /**
     * Attaches this JSON-RPC multiplexer to an active [AcpProcessTransport.DuplexSession] and starts
     * background frame reading.
     */
    fun attach(
        session: AcpProcessTransport.DuplexSession,
        parentScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) {
        closedExplicitly.set(false)
        disconnectReported.set(false)
        unexpectedDisconnectObserved.set(false)
        lastInboundActivityAtMs.set(System.currentTimeMillis())
        duplexSession = session
        val connScope = CoroutineScope(parentScope.coroutineContext + SupervisorJob())
        readerScope = connScope
        readerJob = connScope.launch(Dispatchers.IO) {
            runReadLoop(session, connScope)
        }
    }

    val isAttachedAndOpen: Boolean
        get() {
            val s = duplexSession ?: return false
            return !s.isClosed() && !closedExplicitly.get()
        }

    /**
     * Sends a standard JSON-RPC request bounded by a fixed wall-clock timeout ([timeoutMs]).
     */
    suspend fun sendRequest(
        method: String,
        params: JsonElement? = null,
        timeoutMs: Long = defaultRequestTimeoutMs,
    ): JsonElement? {
        val session = duplexSession ?: throw TransportClosedException("ACP connection is not attached")
        val id = nextRequestId()
        val deferred = CompletableDeferred<JsonElement?>()
        pendingCalls[id] = deferred

        val req = JsonRpcRequest(id = id, method = method, params = params)
        val wire = AcpJson.encodeToString(JsonRpcRequest.serializer(), req)

        try {
            withContext(Dispatchers.IO) {
                session.writeFrameLine(wire)
            }
            return withTimeout(timeoutMs) {
                deferred.await()
            }
        } catch (_: TimeoutCancellationException) {
            throw JsonRpcTimeoutException(method = method, timeoutMs = timeoutMs)
        } finally {
            pendingCalls.remove(id)
        }
    }

    /**
     * Sends a long-running streaming request (`session/prompt`) guarded by an activity-resetting
     * idle watchdog. Every incoming `session/update` resets the idle clock, and while awaiting
     * user permission approval (`WAITING_APPROVAL`), the idle clock is paused so long tasks or
     * deliberate user review never trigger premature timeouts.
     */
    suspend fun sendStreamingPromptRequest(
        params: JsonElement,
        idleTimeoutMs: Long = promptIdleTimeoutMs,
    ): JsonElement? {
        val session = duplexSession ?: throw TransportClosedException("ACP connection is not attached")
        val id = nextRequestId()
        val deferred = CompletableDeferred<JsonElement?>()
        pendingCalls[id] = deferred
        lastInboundActivityAtMs.set(System.currentTimeMillis())

        val req = JsonRpcRequest(id = id, method = AcpMethods.SESSION_PROMPT, params = params)
        val wire = AcpJson.encodeToString(JsonRpcRequest.serializer(), req)

        return kotlinx.coroutines.coroutineScope {
            val watchdog = launch {
                val checkStep = minOf(500L, maxOf(50L, idleTimeoutMs / 4L))
                while (isActive && !deferred.isCompleted) {
                    delay(checkStep)
                    if (waitingForUserApprovalCount.get() > 0L) {
                        lastInboundActivityAtMs.set(System.currentTimeMillis())
                        continue
                    }
                    val idleFor = System.currentTimeMillis() - lastInboundActivityAtMs.get()
                    if (idleFor >= idleTimeoutMs && !deferred.isCompleted) {
                        deferred.completeExceptionally(
                            JsonRpcTimeoutException(method = AcpMethods.SESSION_PROMPT, timeoutMs = idleTimeoutMs),
                        )
                        break
                    }
                }
            }
            try {
                withContext(Dispatchers.IO) {
                    session.writeFrameLine(wire)
                }
                deferred.await()
            } finally {
                watchdog.cancel()
                pendingCalls.remove(id)
            }
        }
    }

    /**
     * Sends a one-way JSON-RPC notification (no `id`, no response awaited).
     */
    suspend fun sendNotification(
        method: String,
        params: JsonElement? = null,
    ) {
        val session = duplexSession ?: throw TransportClosedException("ACP connection is not attached")
        val notification = JsonRpcNotification(method = method, params = params)
        val wire = AcpJson.encodeToString(JsonRpcNotification.serializer(), notification)
        withContext(Dispatchers.IO) {
            session.writeFrameLine(wire)
        }
    }

    /**
     * Resolves all currently pending `session/request_permission` prompts with `cancelled`
     * (required by ACP v1 when `session/cancel` is issued).
     */
    fun cancelAllPendingPermissions() {
        for ((key, deferred) in activePermissionJobs) {
            if (deferred.complete(RequestPermissionResult.cancelled())) {
                activePermissionJobs.remove(key)
            }
        }
    }

    fun completePermissionDecision(requestKey: String, decision: RequestPermissionResult): Boolean {
        val deferred = activePermissionJobs.remove(requestKey) ?: return false
        return deferred.complete(decision)
    }

    private suspend fun runReadLoop(
        session: AcpProcessTransport.DuplexSession,
        connScope: CoroutineScope,
    ) {
        var loopError: Throwable? = null
        try {
            while (connScope.isActive && !session.isClosed()) {
                val rawLine = session.readNextFrameLine() ?: break
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
                    // Ignore stray non-JSON banners if any ever leak onto stdout
                    continue
                }
                lastInboundActivityAtMs.set(System.currentTimeMillis())

                val envelope = runCatching {
                    AcpJson.parseToJsonElement(trimmed) as? JsonObject
                }.getOrNull() ?: continue

                val hasId = envelope.containsKey("id") && envelope["id"] !is JsonNull
                val method = envelope["method"]?.jsonPrimitive?.contentOrNull

                when {
                    // 1. Response to our outgoing request
                    hasId && method == null -> {
                        val reqId = envelope["id"]?.jsonPrimitive?.longOrNull
                        if (reqId != null) {
                            val waiter = pendingCalls.remove(reqId)
                            if (waiter != null) {
                                val errElem = envelope["error"]
                                if (errElem != null && errElem !is JsonNull) {
                                    val rpcErr = runCatching {
                                        AcpJson.decodeFromJsonElement(JsonRpcError.serializer(), errElem)
                                    }.getOrElse {
                                        JsonRpcError(code = -32603, message = errElem.toString())
                                    }
                                    waiter.completeExceptionally(
                                        JsonRpcRemoteException(rpcErr.code, rpcErr.message, rpcErr.data),
                                    )
                                } else {
                                    waiter.complete(envelope["result"])
                                }
                            }
                        }
                    }

                    // 2. Bidirectional Agent-to-Client request (e.g. `session/request_permission`)
                    hasId && method != null -> {
                        val idElem = envelope["id"]!!
                        val paramsElem = envelope["params"]
                        connScope.launch {
                            handleInboundAgentRequest(session, idElem, method, paramsElem)
                        }
                    }

                    // 3. One-way Agent-to-Client notification (e.g. `session/update`)
                    !hasId && method != null -> {
                        val paramsElem = envelope["params"]
                        runCatching {
                            notificationListener?.onNotification(method, paramsElem)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            loopError = t
        } finally {
            val unexpected = !closedExplicitly.get()
            if (unexpected) {
                unexpectedDisconnectObserved.set(true)
            }
            val stderrSummary = session.recentStderrSummary()
            val closeCause = loopError ?: TransportClosedException(
                buildString {
                    append("ACP process stream closed")
                    if (stderrSummary.isNotBlank()) append(": ").append(stderrSummary.lines().last())
                },
            )
            session.close()
            // Invoke disconnectListener BEFORE waking pending request waiters or cancelling permission jobs
            // so SessionRepository records mid-turn crash banners while turnPhase is still STREAMING/WAITING_APPROVAL.
            if (disconnectReported.compareAndSet(false, true)) {
                runCatching {
                    disconnectListener?.onDisconnected(unexpected, loopError, stderrSummary)
                }
            }
            cancelAllPendingPermissions()
            for ((_, waiter) in pendingCalls) {
                waiter.completeExceptionally(closeCause)
            }
            pendingCalls.clear()
            connScope.cancel()
        }
    }

    private suspend fun handleInboundAgentRequest(
        session: AcpProcessTransport.DuplexSession,
        idElem: JsonElement,
        method: String,
        paramsElem: JsonElement?,
    ) {
        if (session.isClosed() || closedExplicitly.get() || unexpectedDisconnectObserved.get()) {
            return
        }
        if (method != AcpMethods.SESSION_REQUEST_PERMISSION) {
            val unsupportedResp = JsonRpcDynamicResponse(
                id = idElem,
                error = JsonRpcError(code = -32601, message = "Method not supported by client: $method"),
            )
            runCatching {
                session.writeFrameLine(
                    AcpJson.encodeToString(JsonRpcDynamicResponse.serializer(), unsupportedResp),
                )
            }
            return
        }

        val parsedParams = runCatching {
            paramsElem?.let { AcpJson.decodeFromJsonElement(RequestPermissionParams.serializer(), it) }
        }.getOrNull()

        if (parsedParams == null) {
            val badParamsResp = JsonRpcDynamicResponse(
                id = idElem,
                error = JsonRpcError(code = -32602, message = "Invalid params for session/request_permission"),
            )
            runCatching {
                session.writeFrameLine(
                    AcpJson.encodeToString(JsonRpcDynamicResponse.serializer(), badParamsResp),
                )
            }
            return
        }

        val requestKey = idElem.toString()
        val decisionDeferred = CompletableDeferred<RequestPermissionResult>()
        activePermissionJobs[requestKey] = decisionDeferred
        if (session.isClosed() || closedExplicitly.get() || unexpectedDisconnectObserved.get()) {
            activePermissionJobs.remove(requestKey)
            return
        }
        waitingForUserApprovalCount.incrementAndGet()

        val result: RequestPermissionResult = try {
            val handler = permissionRequestHandler
            if (handler != null) {
                withTimeout(permissionApprovalTimeoutMs) {
                    val handlerJob = CoroutineScope(kotlin.coroutines.coroutineContext).launch {
                        val chosen = runCatching {
                            handler.onRequestPermission(idElem, parsedParams)
                        }.getOrDefault(RequestPermissionResult.cancelled())
                        decisionDeferred.complete(chosen)
                    }
                    try {
                        decisionDeferred.await()
                    } finally {
                        handlerJob.cancel()
                    }
                }
            } else {
                withTimeout(permissionApprovalTimeoutMs) {
                    decisionDeferred.await()
                }
            }
        } catch (_: TimeoutCancellationException) {
            RequestPermissionResult.cancelled()
        } catch (_: Throwable) {
            RequestPermissionResult.cancelled()
        } finally {
            activePermissionJobs.remove(requestKey)
            waitingForUserApprovalCount.decrementAndGet()
            lastInboundActivityAtMs.set(System.currentTimeMillis())
        }

        val response = JsonRpcDynamicResponse(
            id = idElem,
            result = AcpJson.encodeToJsonElement(RequestPermissionResult.serializer(), result),
        )
        runCatching {
            session.writeFrameLine(
                AcpJson.encodeToString(JsonRpcDynamicResponse.serializer(), response),
            )
        }
    }

    override fun close() {
        closedExplicitly.set(true)
        cancelAllPendingPermissions()
        for ((_, waiter) in pendingCalls) {
            waiter.completeExceptionally(TransportClosedException("ACP connection closed"))
        }
        pendingCalls.clear()
        duplexSession?.close()
        readerJob?.cancel()
        readerScope?.cancel()
    }

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_PROMPT_IDLE_TIMEOUT_MS: Long = 180_000L
        const val PERMISSION_APPROVAL_TIMEOUT_MS: Long = 5L * 60L * 1_000L
    }
}
