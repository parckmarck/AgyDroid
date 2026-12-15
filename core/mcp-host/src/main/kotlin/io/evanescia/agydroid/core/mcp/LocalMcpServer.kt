package io.evanescia.agydroid.core.mcp

import io.evanescia.agydroid.core.device.DeviceControlException
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.DeviceController
import io.evanescia.agydroid.core.device.DisplayScaler
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.host
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Host-resident MCP `2025-03-26` Streamable HTTP server bound strictly to `127.0.0.1`
 * at `/mcp/<secret-token>`, injected dynamically via ACP `session/new` / `session/load`.
 *
 * Security invariants:
 * 1. Binds exclusively to `127.0.0.1` (`port = 0` ephemeral) and validates `Host` / `Origin` headers
 *    against DNS-rebinding and browser cross-origin requests;
 * 2. Authenticates both `/mcp/{token}` and an independent Bearer credential, and requires a valid `Mcp-Session-Id`
 *    on every non-`initialize` request (`400` when missing, `404` when unknown/terminated),
 *    continually re-verifying session liveness mid-flight and prior to response delivery;
 * 3. Enforces [HostSecurityGuard] active-turn lease (`NO_ACTIVE_TURN` when idle/completed/cancelled)
 *    plus pre-capture, mid-resolution, pre-dispatch, and post-capture window verification;
 * 4. Binds coordinate gestures (`device_tap`, `device_swipe`) and inputs to the exact approved
 *    [DeviceController.ForegroundWindowSnapshot] (including `windowDescriptor` for same-package
 *    Activity/Dialog changes) and isolated per-session `ScaleViewport`;
 * 5. Scopes `notifications/cancelled` strictly to `(Mcp-Session-Id, requestId)` while keeping
 *    host emergency stop global.
 */
class LocalMcpServer(
    val securityGuard: HostSecurityGuard = HostSecurityGuard(),
    val deviceRouter: DeviceControlRouter = DeviceControlRouter(),
) {
    class RunningMcpEndpoint(
        val port: Int,
        val url: String,
        val authorizationHeader: String,
    )

    internal data class ApprovedObservationLease(
        val mcpSessionId: String,
        val turnId: Long,
        val approvedWindow: DeviceController.ForegroundWindowSnapshot,
        val approvedBounds: DeviceController.WindowBounds,
        val viewport: DisplayScaler.ScaleViewport?,
    ) {
        val approvedPrimaryPackage: String
            get() = approvedWindow.primaryForegroundPackage.orEmpty()
    }

    private data class RpcRequestKey(
        val mcpSessionId: String,
        val isStringId: Boolean,
        val idValue: String,
    )

    private class InFlightMcpRequest(
        val key: RpcRequestKey,
        val turnIdAtStart: Long,
        val job: CompletableJob,
        val cancelledByRequestCancel: AtomicBoolean = AtomicBoolean(false),
        val cancelledBySessionDelete: AtomicBoolean = AtomicBoolean(false),
        val cancelledByTurnEnd: AtomicBoolean = AtomicBoolean(false),
        val driverCleanupExecuted: AtomicBoolean = AtomicBoolean(false),
    ) {
        val driverTeardownMutex = Mutex()

        @Volatile
        var ownsDriverNow: Boolean = false

        @Volatile
        var boundController: DeviceController? = null
    }

    private data class HttpRequestAuthEnvelope(
        val sessionIdAtArrival: String?,
        val turnActiveAtArrival: Boolean,
        val turnIdAtArrival: Long,
        val haltEpochAtArrival: Long,
        val haltedAtArrival: Boolean,
        val authModeAtArrival: HostSecurityGuard.AuthorizationMode,
        val authEpochAtArrival: Long,
    )

    private data class PreparedRpcReply(
        val reqId: JsonElement,
        val payload: JsonObject,
        val isInitialize: Boolean = false,
        val isToolCall: Boolean = false,
        val toolName: String? = null,
        val observedPackages: Set<String> = emptySet(),
        val boundSessionId: String? = null,
        val boundTurnId: Long? = null,
        val boundHaltEpoch: Long? = null,
        val boundAuthEpoch: Long? = null,
        val cancelledByRequestFlag: AtomicBoolean? = null,
        val inFlightRecord: InFlightMcpRequest? = null,
    )

    private data class DispatchedToolOutcome(
        val result: JsonObject,
        val executedTurnId: Long,
        val executedHaltEpoch: Long,
        val observedPackages: Set<String> = emptySet(),
    )

    @OptIn(ExperimentalSerializationApi::class)
    private val mcpJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    val secretPathToken: String = generateRandomHexToken(24)
    @Volatile
    internal var authorizationHeader = "Bearer ${generateRandomHexToken(32)}"
        private set

    private val lifecycleMutex = Mutex()
    private val toolExecutionMutex = Mutex()
    private val driverKillLock = ReentrantLock()
    private val activeSessionIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val approvedLeasesBySession = ConcurrentHashMap<String, ApprovedObservationLease>()
    private val inFlightRequests = ConcurrentHashMap<RpcRequestKey, InFlightMcpRequest>()

    @Volatile
    private var activeDriverOwner: InFlightMcpRequest? = null

    @Volatile
    private var embeddedEngine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    @Volatile
    private var activeEndpoint: RunningMcpEndpoint? = null

    /**
     * Test-only hook invoked after candidate JSON/SSE payload serialization completes and
     * immediately before entering the linearized HTTP commit lock, enabling deterministic
     * verification of revocations occurring during large Base64 screenshot serialization.
     */
    @Volatile
    internal var onAfterSerializeBeforeCommitHook: (() -> Unit)? = null

    private fun evictLeaseIfMatchingTurn(mcpSessionId: String?, expectedTurnId: Long?) {
        if (mcpSessionId == null) return
        if (expectedTurnId == null) {
            approvedLeasesBySession.remove(mcpSessionId)
        } else {
            approvedLeasesBySession.computeIfPresent(mcpSessionId) { _, existing ->
                if (existing.turnId == expectedTurnId) null else existing
            }
        }
    }

    fun buildEndpointUrl(port: Int): String = "http://127.0.0.1:$port/mcp/$secretPathToken"

    fun currentEndpoint(): RunningMcpEndpoint? = activeEndpoint

    fun onTurnBoundary(abortDrivers: Boolean = true) {
        val activeTurnNow: Long? = securityGuard.withStateTransitionLock {
            val activeNow = if (securityGuard.isPromptTurnActive) securityGuard.activeTurnId else null
            approvedLeasesBySession.entries.removeIf { (_, lease) ->
                activeNow == null || lease.turnId != activeNow
            }
            for ((_, inflight) in inFlightRequests) {
                if (activeNow == null || inflight.turnIdAtStart != activeNow) {
                    inflight.cancelledByTurnEnd.set(true)
                }
            }
            activeNow
        }
        deviceRouter.displayScaler.clearLatestViewport()
        if (!abortDrivers) {
            // The stop pipeline owns unconditional Tier 2 cleanup. Queue revocation must not
            // wait behind another request currently reaping a privileged child.
            for (request in inFlightRequests.values) {
                if (request.cancelledByTurnEnd.get()) {
                    request.driverCleanupExecuted.set(true)
                    request.job.cancel(CancellationException("Emergency halt"))
                }
            }
            return
        }
        driverKillLock.withLock {
            var shouldAbortDriver = false
            for ((_, inflight) in inFlightRequests) {
                if (activeTurnNow == null || inflight.turnIdAtStart != activeTurnNow) {
                    inflight.cancelledByTurnEnd.set(true)
                    inflight.job.cancel(CancellationException("Prompt turn ended or changed"))
                    if (inflight.ownsDriverNow && inflight.driverCleanupExecuted.compareAndSet(false, true)) {
                        shouldAbortDriver = true
                    }
                }
            }
            if (shouldAbortDriver) {
                deviceRouter.abortActiveDriverProcessesSync()
            }
        }
    }

    fun invalidateAllSessions() {
        securityGuard.withStateTransitionLock {
            activeSessionIds.clear()
            approvedLeasesBySession.clear()
            for ((_, inflight) in inFlightRequests) {
                inflight.cancelledBySessionDelete.set(true)
            }
        }
        driverKillLock.withLock {
            var shouldAbortDriver = false
            for ((_, inflight) in inFlightRequests) {
                inflight.cancelledBySessionDelete.set(true)
                inflight.job.cancel(CancellationException("All MCP sessions invalidated"))
                if (inflight.ownsDriverNow && inflight.driverCleanupExecuted.compareAndSet(false, true)) {
                    shouldAbortDriver = true
                }
            }
            if (shouldAbortDriver) {
                deviceRouter.abortActiveDriverProcessesSync()
            }
        }
        deviceRouter.displayScaler.clearLatestViewport()
    }

    private suspend fun cancelSpecificInFlightRequest(
        target: InFlightMcpRequest,
        bySessionDelete: Boolean,
    ) {
        securityGuard.withStateTransitionLock {
            if (bySessionDelete) {
                target.cancelledBySessionDelete.set(true)
            } else {
                target.cancelledByRequestCancel.set(true)
            }
        }
        target.job.cancel(CancellationException("Scoped MCP request cancellation"))

        // Acquire `target.driverTeardownMutex` so any driver subprocess kill on `target`'s bound
        // controller completes strictly BEFORE `target`'s `finally` block can release `toolExecutionMutex`!
        target.driverTeardownMutex.withLock {
            val ctrlToCancel = driverKillLock.withLock {
                if (target.ownsDriverNow && target.driverCleanupExecuted.compareAndSet(false, true)) {
                    target.boundController
                } else {
                    null
                }
            }
            if (ctrlToCancel != null) {
                ctrlToCancel.cancelActiveOperations()
            }
        }
    }

    suspend fun ensureStarted(requestedPort: Int = 0): RunningMcpEndpoint = lifecycleMutex.withLock {
        activeEndpoint?.let { return@withLock it }

        val server = embeddedServer(
            factory = CIO,
            host = LOOPBACK_IPV4,
            port = requestedPort,
        ) {
            installMcpStreamableHttpRoutes(this)
        }
        val boundPort = try {
            server.start(wait = false)
            server.engine.resolvedConnectors().first().port
        } catch (failure: Throwable) {
            authorizationHeader = "Bearer ${generateRandomHexToken(32)}"
            runCatching { server.stop(0L, 400L) }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
        val endpoint = RunningMcpEndpoint(
            port = boundPort,
            url = buildEndpointUrl(boundPort),
            authorizationHeader = authorizationHeader,
        )
        embeddedEngine = server
        activeEndpoint = endpoint
        endpoint
    }

    suspend fun stop() = lifecycleMutex.withLock {
        val srv = embeddedEngine
        embeddedEngine = null
        activeEndpoint = null
        authorizationHeader = "Bearer ${generateRandomHexToken(32)}"
        invalidateAllSessions()
        try {
            deviceRouter.cancelAllActiveDriverOperations()
        } finally {
            srv?.stop(gracePeriodMillis = 100L, timeoutMillis = 400L)
        }
    }

    /**
     * Installs MCP `2025-03-26` Streamable HTTP routes onto [application] (used by both live Ktor CIO
     * server and JVM `testApplication` integration tests).
     */
    fun installMcpStreamableHttpRoutes(application: Application) {
        application.routing {
            options("/mcp/{token...}") {
                call.respondText("CORS preflight denied on local MCP loopback", status = HttpStatusCode.Forbidden)
            }

            get("/mcp/{token}") {
                if (!validateLoopbackHeadersAndToken(call)) return@get
                call.response.header(HttpHeaders.Allow, "POST, DELETE")
                call.respondText(
                    text = "Server-initiated SSE stream not offered; send JSON-RPC via HTTP POST",
                    status = HttpStatusCode.MethodNotAllowed,
                )
            }

            delete("/mcp/{token}") {
                if (!validateLoopbackHeadersAndToken(call)) return@delete
                val sessionId = call.request.header(HEADER_MCP_SESSION_ID)?.trim()
                if (sessionId.isNullOrEmpty()) {
                    call.respondText("Missing required Mcp-Session-Id header", status = HttpStatusCode.BadRequest)
                    return@delete
                }
                val (removed, sessionTargets) = securityGuard.withStateTransitionLock {
                    val wasRemoved = activeSessionIds.remove(sessionId)
                    approvedLeasesBySession.remove(sessionId)
                    val targets = if (wasRemoved) {
                        inFlightRequests.values.filter { it.key.mcpSessionId == sessionId }.also { list ->
                            for (req in list) {
                                req.cancelledBySessionDelete.set(true)
                            }
                        }
                    } else {
                        emptyList()
                    }
                    wasRemoved to targets
                }
                if (!removed) {
                    call.respondText("Unknown or expired Mcp-Session-Id", status = HttpStatusCode.NotFound)
                    return@delete
                }
                // Cancel only in-flight requests owned by THIS terminated MCP session,
                // waiting on each owned request's teardown barrier before handing off driver ownership!
                for (inflight in sessionTargets) {
                    cancelSpecificInFlightRequest(inflight, bySessionDelete = true)
                }
                call.respondBytes(ByteArray(0), status = HttpStatusCode.NoContent)
            }

            post("/mcp/{token}") {
                if (!validateLoopbackHeadersAndToken(call)) return@post

                val providedSessionId = call.request.header(HEADER_MCP_SESSION_ID)?.trim()
                if (providedSessionId != null && providedSessionId !in activeSessionIds) {
                    call.respondText("Unknown or expired Mcp-Session-Id", status = HttpStatusCode.NotFound)
                    return@post
                }

                // Capture the initial authorization envelope ONCE right at HTTP POST arrival (before body
                // streaming or batch iteration) so the entire single or JSON-RPC batch request is strictly
                // pinned to the turn, halt epoch, and authorization mode present when the request arrived.
                val arrivalEnvelope = securityGuard.withStateTransitionLock {
                    HttpRequestAuthEnvelope(
                        sessionIdAtArrival = providedSessionId,
                        turnActiveAtArrival = securityGuard.isPromptTurnActive,
                        turnIdAtArrival = securityGuard.activeTurnId,
                        haltEpochAtArrival = securityGuard.haltEpoch,
                        haltedAtArrival = securityGuard.isHalted,
                        authModeAtArrival = securityGuard.currentAuthorizationMode(),
                        authEpochAtArrival = securityGuard.authEpoch,
                    )
                }

                val rawBytes = try {
                    readBoundedRequestBytes(call, MAX_REQUEST_BODY_BYTES)
                } catch (_: PayloadTooLargeException) {
                    call.respondJsonRpcError(
                        id = JsonNull,
                        code = -32600,
                        message = "MCP request payload exceeds ${MAX_REQUEST_BODY_BYTES / 1024} KB limit",
                        httpStatus = HttpStatusCode.PayloadTooLarge,
                    )
                    return@post
                }

                val bodyText = String(rawBytes, StandardCharsets.UTF_8).trim()
                if (bodyText.isEmpty()) {
                    call.respondJsonRpcError(
                        id = JsonNull,
                        code = -32700,
                        message = "Empty JSON-RPC body",
                        httpStatus = HttpStatusCode.BadRequest,
                    )
                    return@post
                }

                val parsedRoot = try {
                    mcpJson.parseToJsonElement(bodyText)
                } catch (_: Exception) {
                    call.respondJsonRpcError(
                        id = JsonNull,
                        code = -32700,
                        message = "Invalid JSON payload",
                        httpStatus = HttpStatusCode.BadRequest,
                    )
                    return@post
                }

                when (parsedRoot) {
                    is JsonObject -> {
                        val isInit = parsedRoot["method"]?.jsonPrimitive?.contentOrNull == "initialize"
                        if (!isInit) {
                            if (providedSessionId == null) {
                                call.respondText(
                                    "Missing required Mcp-Session-Id header (initialize MCP session first)",
                                    status = HttpStatusCode.BadRequest,
                                )
                                return@post
                            }
                            if (providedSessionId !in activeSessionIds) {
                                call.respondText("Unknown or expired Mcp-Session-Id", status = HttpStatusCode.NotFound)
                                return@post
                            }
                        }

                        var singleReply: PreparedRpcReply? = null
                        try {
                            singleReply = handleSingleJsonRpcMessage(
                                call = call,
                                msg = parsedRoot,
                                mcpSessionId = providedSessionId,
                                arrivalEnvelope = arrivalEnvelope,
                                isBatchMember = false,
                            )
                            if (singleReply == null) {
                                call.respondBytes(ByteArray(0), status = HttpStatusCode.Accepted)
                            } else {
                                commitAndRespondJsonOrSse(
                                    call = call,
                                    replies = listOf(singleReply),
                                    isBatch = false,
                                )
                            }
                        } finally {
                            singleReply?.inFlightRecord?.let { rec ->
                                inFlightRequests.remove(rec.key, rec)
                            }
                        }
                    }

                    is JsonArray -> {
                        if (parsedRoot.isEmpty()) {
                            call.respondJsonRpcError(
                                id = JsonNull,
                                code = -32600,
                                message = "Empty JSON-RPC batch",
                                httpStatus = HttpStatusCode.BadRequest,
                            )
                            return@post
                        }
                        val hasInit = parsedRoot.any {
                            (it as? JsonObject)?.get("method")?.jsonPrimitive?.contentOrNull == "initialize"
                        }
                        val hasNonInit = parsedRoot.any {
                            (it as? JsonObject)?.get("method")?.jsonPrimitive?.contentOrNull != "initialize"
                        }
                        if (hasInit && hasNonInit) {
                            call.respondText(
                                "Cannot mix initialize and non-initialize messages in one batch",
                                status = HttpStatusCode.BadRequest,
                            )
                            return@post
                        }
                        if (hasNonInit) {
                            if (providedSessionId == null) {
                                call.respondText(
                                    "Missing required Mcp-Session-Id header (initialize MCP session first)",
                                    status = HttpStatusCode.BadRequest,
                                )
                                return@post
                            }
                            if (providedSessionId !in activeSessionIds) {
                                call.respondText("Unknown or expired Mcp-Session-Id", status = HttpStatusCode.NotFound)
                                return@post
                            }
                        }

                        val preparedReplies = ArrayList<PreparedRpcReply>(parsedRoot.size)
                        try {
                            for (elem in parsedRoot) {
                                val obj = elem as? JsonObject
                                if (obj == null) {
                                    preparedReplies.add(
                                        PreparedRpcReply(
                                            reqId = JsonNull,
                                            payload = buildJsonRpcErrorObj(JsonNull, -32600, "Invalid batch element"),
                                            boundSessionId = providedSessionId,
                                        ),
                                    )
                                    continue
                                }
                                val r = handleSingleJsonRpcMessage(
                                    call = call,
                                    msg = obj,
                                    mcpSessionId = providedSessionId,
                                    arrivalEnvelope = arrivalEnvelope,
                                    isBatchMember = true,
                                )
                                if (r != null) preparedReplies.add(r)
                            }
                            if (preparedReplies.isEmpty()) {
                                call.respondBytes(ByteArray(0), status = HttpStatusCode.Accepted)
                            } else {
                                commitAndRespondJsonOrSse(
                                    call = call,
                                    replies = preparedReplies,
                                    isBatch = true,
                                )
                            }
                        } finally {
                            for (r in preparedReplies) {
                                r.inFlightRecord?.let { rec ->
                                    inFlightRequests.remove(rec.key, rec)
                                }
                            }
                        }
                    }

                    else -> {
                        call.respondJsonRpcError(
                            id = JsonNull,
                            code = -32600,
                            message = "Expected JSON object or array",
                            httpStatus = HttpStatusCode.BadRequest,
                        )
                    }
                }
            }
        }
    }

    private suspend fun validateLoopbackHeadersAndToken(call: ApplicationCall): Boolean {
        val reqHost = call.request.host().lowercase()
        if (reqHost != "127.0.0.1" && reqHost != "localhost" && reqHost != "[::1]" && reqHost != "::1") {
            call.respondText("Forbidden Host header", status = HttpStatusCode.Forbidden)
            return false
        }

        if (call.request.headers.getAll(HttpHeaders.Origin) != null) {
            call.respondText("Browser Origin requests are forbidden on local MCP endpoint", status = HttpStatusCode.Forbidden)
            return false
        }

        val tokenParam = call.parameters["token"]
        val authorization = call.request.headers.getAll(HttpHeaders.Authorization)?.singleOrNull()
        if (!constantTimeEquals(secretPathToken, tokenParam) || !constantTimeEquals(authorizationHeader, authorization)) {
            call.respondText("Unauthorized MCP token", status = HttpStatusCode.Unauthorized)
            return false
        }
        if ((call.request.headers.getAll(HEADER_MCP_SESSION_ID)?.size ?: 0) > 1) {
            call.respondText("Ambiguous Mcp-Session-Id", status = HttpStatusCode.BadRequest)
            return false
        }
        return true
    }

    private fun computeCommitRevocationOverride(reply: PreparedRpcReply): JsonObject? {
        if (reply.isInitialize) return null

        if (!reply.isToolCall) {
            if (reply.boundSessionId != null &&
                reply.boundSessionId !in activeSessionIds &&
                "result" in reply.payload
            ) {
                return buildJsonRpcErrorObj(
                    reply.reqId,
                    -32600,
                    "MCP session was terminated prior to HTTP response commit",
                )
            }
            return null
        }

        val resultObj = reply.payload["result"] as? JsonObject ?: return null
        val isCurrentlyNonError = resultObj["isError"]?.jsonPrimitive?.booleanOrNull == false
        if (!isCurrentlyNonError) return null

        return when {
            securityGuard.isHalted ||
                (reply.boundHaltEpoch != null && securityGuard.haltEpoch != reply.boundHaltEpoch) -> {
                evictLeaseIfMatchingTurn(reply.boundSessionId, reply.boundTurnId)
                buildJsonRpcSuccessObj(
                    reply.reqId,
                    buildToolErrorResult(
                        "HALTED",
                        "Emergency stop triggered prior to HTTP response commit; cached result suppressed",
                    ),
                )
            }

            !securityGuard.isDeviceControlAuthorized -> {
                evictLeaseIfMatchingTurn(reply.boundSessionId, reply.boundTurnId)
                buildJsonRpcSuccessObj(
                    reply.reqId,
                    buildToolErrorResult(
                        "UNAUTHORIZED",
                        "Host V2 device control was disabled prior to HTTP response commit; cached result suppressed",
                    ),
                )
            }

            securityGuard.currentAuthorizationMode() == HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY &&
                reply.toolName != null &&
                !DeviceToolRegistry.isReadOnlyObservationTool(reply.toolName) -> {
                buildJsonRpcSuccessObj(
                    reply.reqId,
                    buildToolErrorResult(
                        "READ_ONLY_MODE",
                        "Host V2 device control switched to observe-only mode prior to HTTP response commit; mutating result suppressed",
                    ),
                )
            }

            reply.observedPackages.any { securityGuard.isPackageBlocked(it) } -> {
                evictLeaseIfMatchingTurn(reply.boundSessionId, reply.boundTurnId)
                buildJsonRpcSuccessObj(
                    reply.reqId,
                    buildToolErrorResult(
                        "BLOCKED_PACKAGE",
                        "Target or foreground package became blocked by host security policy prior to HTTP response commit; cached result suppressed",
                    ),
                )
            }

            reply.boundAuthEpoch != null && securityGuard.authEpoch != reply.boundAuthEpoch -> {
                evictLeaseIfMatchingTurn(reply.boundSessionId, reply.boundTurnId)
                buildJsonRpcSuccessObj(reply.reqId, buildToolErrorResult("AUTH_STATE_CHANGED", AUTH_CHANGED_MESSAGE))
            }

            reply.boundSessionId == null || reply.boundSessionId !in activeSessionIds -> {
                reply.boundSessionId?.let { approvedLeasesBySession.remove(it) }
                buildJsonRpcSuccessObj(
                    reply.reqId,
                    buildToolErrorResult(
                        "SESSION_TERMINATED",
                        "MCP session was terminated prior to HTTP response commit; cached result suppressed",
                    ),
                )
            }

            reply.cancelledByRequestFlag?.get() == true -> {
                buildJsonRpcSuccessObj(
                    reply.reqId,
                    buildToolErrorResult(
                        "REQUEST_CANCELLED",
                        "MCP request was cancelled prior to HTTP response commit; cached result suppressed",
                    ),
                )
            }

            !securityGuard.isPromptTurnActive ||
                (reply.boundTurnId != null && securityGuard.activeTurnId != reply.boundTurnId) -> {
                evictLeaseIfMatchingTurn(reply.boundSessionId, reply.boundTurnId)
                buildJsonRpcSuccessObj(
                    reply.reqId,
                    buildToolErrorResult(
                        "NO_ACTIVE_TURN",
                        "Prompt turn ended or changed prior to HTTP response commit; cached result suppressed",
                    ),
                )
            }

            else -> null
        }
    }

    private fun adjudicateReplyBeforeHttpCommit(reply: PreparedRpcReply): JsonObject =
        computeCommitRevocationOverride(reply) ?: reply.payload

    private suspend fun handleSingleJsonRpcMessage(
        call: ApplicationCall,
        msg: JsonObject,
        mcpSessionId: String?,
        arrivalEnvelope: HttpRequestAuthEnvelope,
        isBatchMember: Boolean,
    ): PreparedRpcReply? {
        val hasId = "id" in msg && msg["id"] !is JsonNull
        val reqId = msg["id"] ?: JsonNull
        val method = msg["method"]?.jsonPrimitive?.contentOrNull
        val paramsObj = msg["params"] as? JsonObject ?: JsonObject(emptyMap())

        // Notification or client response (no request `id`)
        if (!hasId) {
            if (method == "notifications/cancelled") {
                // Strictly scope ordinary MCP request cancellation to `(mcpSessionId, params.requestId)`!
                // If this notification is a late member of a stale batch whose initial turn already ended,
                // never cancel a newer turn's request that happened to reuse the same requestId!
                val targetKey = parseRpcRequestKey(mcpSessionId, paramsObj["requestId"])
                if (targetKey != null) {
                    val targetInFlight = inFlightRequests[targetKey]
                    if (targetInFlight != null) {
                        val batchTurnExpired = isBatchMember && (
                            !arrivalEnvelope.turnActiveAtArrival ||
                                !securityGuard.isPromptTurnActive ||
                                securityGuard.activeTurnId != arrivalEnvelope.turnIdAtArrival
                            )
                        if (!batchTurnExpired || targetInFlight.turnIdAtStart == arrivalEnvelope.turnIdAtArrival) {
                            cancelSpecificInFlightRequest(targetInFlight, bySessionDelete = false)
                        }
                    }
                }
            }
            return null
        }

        if (method.isNullOrBlank()) {
            return PreparedRpcReply(
                reqId = reqId,
                payload = buildJsonRpcErrorObj(reqId, -32600, "Missing JSON-RPC method"),
                boundSessionId = mcpSessionId,
            )
        }

        return when (method) {
            "initialize" -> {
                val clientProto = paramsObj["protocolVersion"]?.jsonPrimitive?.contentOrNull
                val negotiatedProto = if (clientProto != null && clientProto in SUPPORTED_MCP_VERSIONS) {
                    clientProto
                } else {
                    MCP_PROTOCOL_VERSION_2025_03_26
                }
                val newSessionId = generateRandomHexToken(16)
                activeSessionIds.add(newSessionId)
                call.response.header(HEADER_MCP_SESSION_ID, newSessionId)

                val result = buildJsonObject {
                    put("protocolVersion", negotiatedProto)
                    put(
                        "capabilities",
                        buildJsonObject {
                            put("tools", buildJsonObject { put("listChanged", false) })
                        },
                    )
                    put(
                        "serverInfo",
                        buildJsonObject {
                            put("name", "agydroid-host-device-mcp")
                            put("version", "0.2.0")
                        },
                    )
                    put(
                        "instructions",
                        "AgyDroid host V2 device control MCP server. Call `device_screenshot` or `device_ui_tree` first to bind the target window and viewport (`scaledWidth` x `scaledHeight`); `device_tap` and `device_swipe` require a valid observation on the current foreground window (including Activity/Dialog window identity) and display orientation. `device_input_text` requires a focused editable text field (non-password). Screenshot and UI tree inspection on AgyDroid itself (`io.evanescia.agydroid`), permission dialogs, root/Shizuku managers, and payment/password apps are blocked by host security policy; use `device_launch_app` to switch to a target app first.",
                    )
                }
                PreparedRpcReply(
                    reqId = reqId,
                    payload = buildJsonRpcSuccessObj(reqId, result),
                    isInitialize = true,
                    boundSessionId = newSessionId,
                )
            }

            "ping" -> {
                val sid = mcpSessionId
                val payload = if (sid == null || sid !in activeSessionIds) {
                    buildJsonRpcErrorObj(reqId, -32600, "Expired or missing Mcp-Session-Id")
                } else {
                    buildJsonRpcSuccessObj(reqId, JsonObject(emptyMap()))
                }
                PreparedRpcReply(reqId = reqId, payload = payload, boundSessionId = sid)
            }

            "tools/list" -> {
                val sid = mcpSessionId
                if (sid == null || sid !in activeSessionIds) {
                    return PreparedRpcReply(
                        reqId = reqId,
                        payload = buildJsonRpcErrorObj(reqId, -32600, "Expired or missing Mcp-Session-Id"),
                        boundSessionId = sid,
                    )
                }
                val toolsArr = JsonArray(
                    DeviceToolRegistry.toolDescriptors.map { desc ->
                        mcpJson.encodeToJsonElement(DeviceToolRegistry.McpToolDescriptor.serializer(), desc)
                    },
                )
                PreparedRpcReply(
                    reqId = reqId,
                    payload = buildJsonRpcSuccessObj(
                        reqId,
                        buildJsonObject { put("tools", toolsArr) },
                    ),
                    boundSessionId = sid,
                )
            }

            "tools/call" -> {
                val activeSid = mcpSessionId
                    ?: return PreparedRpcReply(
                        reqId = reqId,
                        payload = buildJsonRpcErrorObj(reqId, -32600, "Missing Mcp-Session-Id"),
                    )
                if (activeSid !in activeSessionIds) {
                    return PreparedRpcReply(
                        reqId = reqId,
                        payload = buildJsonRpcErrorObj(reqId, -32600, "Expired Mcp-Session-Id"),
                        boundSessionId = activeSid,
                    )
                }
                val toolName = paramsObj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val argsObj = paramsObj["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                if (toolName.isEmpty()) {
                    return PreparedRpcReply(
                        reqId = reqId,
                        payload = buildJsonRpcErrorObj(reqId, -32602, "Missing tool 'name' in tools/call"),
                        boundSessionId = activeSid,
                    )
                }
                val knownTool = DeviceToolRegistry.toolDescriptors.any { it.name == toolName }
                if (!knownTool) {
                    return PreparedRpcReply(
                        reqId = reqId,
                        payload = buildJsonRpcErrorObj(reqId, -32602, "Unknown device tool: '$toolName'"),
                        boundSessionId = activeSid,
                    )
                }

                val rpcKey = parseRpcRequestKey(activeSid, reqId)
                val parentJob = currentCoroutineContext()[Job]
                val reqJob = Job(parentJob)
                // Pin every member of a batch (and every single request) strictly to the authorization
                // envelope captured when the HTTP POST arrived — NEVER re-binding to a newly started turn,
                // and NEVER overwriting an active turn's `inFlightRequests` entry with a stale batch tail item!
                val initialTurnId = arrivalEnvelope.turnIdAtArrival
                val initialHaltEpoch = arrivalEnvelope.haltEpochAtArrival
                val candidateInFlight = rpcKey?.let {
                    InFlightMcpRequest(
                        key = it,
                        turnIdAtStart = initialTurnId,
                        job = reqJob,
                    )
                }

                val preRegistrationFailure: PreparedRpcReply? = securityGuard.withStateTransitionLock {
                    when {
                        arrivalEnvelope.haltedAtArrival ||
                            securityGuard.isHalted ||
                            securityGuard.haltEpoch != initialHaltEpoch -> {
                            evictLeaseIfMatchingTurn(activeSid, initialTurnId)
                            PreparedRpcReply(
                                reqId = reqId,
                                payload = buildJsonRpcSuccessObj(
                                    reqId,
                                    buildToolErrorResult("HALTED", "Emergency stop circuit breaker is active"),
                                ),
                                isToolCall = true,
                                toolName = toolName,
                                boundSessionId = activeSid,
                                boundTurnId = initialTurnId,
                                boundHaltEpoch = initialHaltEpoch,
                            )
                        }

                        arrivalEnvelope.authModeAtArrival == HostSecurityGuard.AuthorizationMode.DISABLED ||
                            !securityGuard.isDeviceControlAuthorized -> {
                            evictLeaseIfMatchingTurn(activeSid, initialTurnId)
                            PreparedRpcReply(
                                reqId = reqId,
                                payload = buildJsonRpcSuccessObj(
                                    reqId,
                                    buildToolErrorResult("UNAUTHORIZED", "Host V2 device control switch is disabled"),
                                ),
                                isToolCall = true,
                                toolName = toolName,
                                boundSessionId = activeSid,
                                boundTurnId = initialTurnId,
                                boundHaltEpoch = initialHaltEpoch,
                            )
                        }

                        activeSid !in activeSessionIds -> {
                            approvedLeasesBySession.remove(activeSid)
                            PreparedRpcReply(
                                reqId = reqId,
                                payload = buildJsonRpcSuccessObj(
                                    reqId,
                                    buildToolErrorResult("SESSION_TERMINATED", "MCP session is terminated"),
                                ),
                                isToolCall = true,
                                toolName = toolName,
                                boundSessionId = activeSid,
                                boundTurnId = initialTurnId,
                                boundHaltEpoch = initialHaltEpoch,
                            )
                        }

                        !arrivalEnvelope.turnActiveAtArrival ||
                            !securityGuard.isPromptTurnActive ||
                            securityGuard.activeTurnId != initialTurnId -> {
                            evictLeaseIfMatchingTurn(activeSid, initialTurnId)
                            PreparedRpcReply(
                                reqId = reqId,
                                payload = buildJsonRpcSuccessObj(
                                    reqId,
                                    buildToolErrorResult(
                                        "NO_ACTIVE_TURN",
                                        "Prompt turn is inactive or changed since this HTTP request/batch started; stale tool execution is denied",
                                    ),
                                ),
                                isToolCall = true,
                                toolName = toolName,
                                boundSessionId = activeSid,
                                boundTurnId = initialTurnId,
                                boundHaltEpoch = initialHaltEpoch,
                            )
                        }

                        (arrivalEnvelope.authModeAtArrival == HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY ||
                            securityGuard.currentAuthorizationMode() == HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY) &&
                            !DeviceToolRegistry.isReadOnlyObservationTool(toolName) -> {
                            PreparedRpcReply(
                                reqId = reqId,
                                payload = buildJsonRpcSuccessObj(
                                    reqId,
                                    buildToolErrorResult(
                                        "READ_ONLY_MODE",
                                        "Host V2 device control is in observe-only mode; mutating tool '$toolName' is denied",
                                    ),
                                ),
                                isToolCall = true,
                                toolName = toolName,
                                boundSessionId = activeSid,
                                boundTurnId = initialTurnId,
                                boundHaltEpoch = initialHaltEpoch,
                            )
                        }

                        rpcKey != null && candidateInFlight != null -> {
                            val existing = inFlightRequests[rpcKey]
                            val conflictInActiveTurn = existing != null &&
                                existing.turnIdAtStart == initialTurnId &&
                                !existing.cancelledBySessionDelete.get() &&
                                !existing.cancelledByTurnEnd.get()
                            if (conflictInActiveTurn) {
                                PreparedRpcReply(
                                    reqId = reqId,
                                    payload = buildJsonRpcErrorObj(
                                        reqId,
                                        -32600,
                                        "Duplicate in-flight JSON-RPC request id '${rpcKey.idValue}' on session",
                                    ),
                                    boundSessionId = activeSid,
                                )
                            } else {
                                inFlightRequests[rpcKey] = candidateInFlight
                                null
                            }
                        }

                        else -> null
                    }
                }

                if (preRegistrationFailure != null) {
                    reqJob.complete()
                    return preRegistrationFailure
                }
                val inFlight = candidateInFlight

                val outcome = try {
                    withContext(reqJob) {
                        dispatchGuardedToolCall(
                            mcpSessionId = activeSid,
                            toolName = toolName,
                            args = argsObj,
                            inFlight = inFlight,
                            arrivalEnvelope = arrivalEnvelope,
                        )
                    }
                } catch (ce: CancellationException) {
                    val errPayload = when {
                        inFlight?.cancelledBySessionDelete?.get() == true || activeSid !in activeSessionIds ->
                            buildToolErrorResult(
                                "SESSION_TERMINATED",
                                "MCP session was terminated while '$toolName' was in flight; result suppressed",
                            )
                        inFlight?.cancelledByTurnEnd?.get() == true ||
                            !securityGuard.isPromptTurnActive ||
                            securityGuard.activeTurnId != initialTurnId ->
                            buildToolErrorResult(
                                "NO_ACTIVE_TURN",
                                "Active prompt turn ended or changed while '$toolName' was in flight; result suppressed",
                            )
                        inFlight?.cancelledByRequestCancel?.get() == true ->
                            buildToolErrorResult(
                                "REQUEST_CANCELLED",
                                "Tool '$toolName' was cancelled by MCP notifications/cancelled",
                            )
                        else -> throw ce
                    }
                    DispatchedToolOutcome(
                        result = errPayload,
                        executedTurnId = initialTurnId,
                        executedHaltEpoch = initialHaltEpoch,
                    )
                } finally {
                    // NOTE: Do NOT remove `inFlight` from `inFlightRequests` here yet!
                    // Keeping `inFlight` registered (with `ownsDriverNow = false`) until the linearized
                    // HTTP commit lock in `commitAndRespondJsonOrSse` ensures `notifications/cancelled`
                    // arriving *during* subsequent batch items or Base64 screenshot serialization still
                    // marks `cancelledByRequestCancel = true` and suppresses the uncommitted response!
                    reqJob.complete()
                }

                val provisional = PreparedRpcReply(
                    reqId = reqId,
                    payload = buildJsonRpcSuccessObj(reqId, outcome.result),
                    isToolCall = true,
                    toolName = toolName,
                    observedPackages = outcome.observedPackages,
                    boundSessionId = activeSid,
                    boundTurnId = outcome.executedTurnId,
                    boundHaltEpoch = outcome.executedHaltEpoch,
                    boundAuthEpoch = arrivalEnvelope.authEpochAtArrival,
                    cancelledByRequestFlag = inFlight?.cancelledByRequestCancel,
                    inFlightRecord = inFlight,
                )
                // Adjudicate immediately AND preserve provenance for linearized HTTP commit-time adjudication!
                provisional.copy(payload = adjudicateReplyBeforeHttpCommit(provisional))
            }

            else -> PreparedRpcReply(
                reqId = reqId,
                payload = buildJsonRpcErrorObj(reqId, -32601, "Method not found: '$method'"),
                boundSessionId = mcpSessionId,
            )
        }
    }

    private fun ensureSessionAndTurnActiveOrThrow(
        mcpSessionId: String,
        arrival: HttpRequestAuthEnvelope,
        toolName: String,
        inFlight: InFlightMcpRequest?,
        targetPackage: String? = null,
    ) {
        if (securityGuard.isHalted || securityGuard.haltEpoch != arrival.haltEpochAtArrival) {
            throw DeviceControlException("HALTED", "Emergency stop circuit breaker is active")
        }
        if (!securityGuard.isDeviceControlAuthorized) {
            throw DeviceControlException("UNAUTHORIZED", "Host V2 device control switch is disabled")
        }
        if (securityGuard.currentAuthorizationMode() == HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY &&
            !DeviceToolRegistry.isReadOnlyObservationTool(toolName)
        ) {
            throw DeviceControlException(
                "READ_ONLY_MODE",
                "Host V2 device control switched to observe-only mode while '$toolName' was in flight",
            )
        }
        if (inFlight?.cancelledBySessionDelete?.get() == true || mcpSessionId !in activeSessionIds) {
            approvedLeasesBySession.remove(mcpSessionId)
            throw DeviceControlException(
                "SESSION_TERMINATED",
                "MCP session was terminated while '$toolName' was in flight",
            )
        }
        if (inFlight?.cancelledByRequestCancel?.get() == true) {
            throw DeviceControlException(
                "REQUEST_CANCELLED",
                "MCP request for '$toolName' was cancelled via notifications/cancelled",
            )
        }
        if (!securityGuard.isPromptTurnActive || securityGuard.activeTurnId != arrival.turnIdAtArrival) {
            evictLeaseIfMatchingTurn(mcpSessionId, arrival.turnIdAtArrival)
            throw DeviceControlException(
                "NO_ACTIVE_TURN",
                "Active prompt turn ended or changed while '$toolName' was in flight",
            )
        }
        if (securityGuard.authEpoch != arrival.authEpochAtArrival) {
            if (targetPackage != null && securityGuard.isPackageBlocked(targetPackage)) {
                throw DeviceControlException("BLOCKED_PACKAGE", "Launch target is blocked by host policy")
            }
            throw DeviceControlException("AUTH_STATE_CHANGED", AUTH_CHANGED_MESSAGE)
        }
    }

    private suspend fun dispatchGuardedToolCall(
        mcpSessionId: String,
        toolName: String,
        args: JsonObject,
        inFlight: InFlightMcpRequest?,
        arrivalEnvelope: HttpRequestAuthEnvelope,
    ): DispatchedToolOutcome {
        val boundEpoch = arrivalEnvelope.haltEpochAtArrival
        val boundTurnId = arrivalEnvelope.turnIdAtArrival

        // Fast-fail pre-queue check pinned strictly to the HTTP request's initial arrival envelope:
        // expired batch members fail here in < 1ms without touching any driver or borrowing a newer turn!
        if (arrivalEnvelope.haltedAtArrival || securityGuard.isHalted || securityGuard.haltEpoch != boundEpoch) {
            return DispatchedToolOutcome(
                result = buildToolErrorResult("HALTED", "Emergency stop circuit breaker is active"),
                executedTurnId = boundTurnId,
                executedHaltEpoch = boundEpoch,
            )
        }
        if (arrivalEnvelope.authModeAtArrival == HostSecurityGuard.AuthorizationMode.DISABLED ||
            !securityGuard.isDeviceControlAuthorized
        ) {
            return DispatchedToolOutcome(
                result = buildToolErrorResult("UNAUTHORIZED", "Host V2 device control switch is disabled"),
                executedTurnId = boundTurnId,
                executedHaltEpoch = boundEpoch,
            )
        }
        if (mcpSessionId !in activeSessionIds) {
            approvedLeasesBySession.remove(mcpSessionId)
            return DispatchedToolOutcome(
                result = buildToolErrorResult("SESSION_TERMINATED", "MCP session is terminated"),
                executedTurnId = boundTurnId,
                executedHaltEpoch = boundEpoch,
            )
        }
        if (!arrivalEnvelope.turnActiveAtArrival ||
            !securityGuard.isPromptTurnActive ||
            securityGuard.activeTurnId != boundTurnId
        ) {
            evictLeaseIfMatchingTurn(mcpSessionId, boundTurnId)
            return DispatchedToolOutcome(
                result = buildToolErrorResult(
                    "NO_ACTIVE_TURN",
                    "Prompt turn is inactive or changed since this HTTP request/batch started; stale tool execution is denied",
                ),
                executedTurnId = boundTurnId,
                executedHaltEpoch = boundEpoch,
            )
        }
        if ((arrivalEnvelope.authModeAtArrival == HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY ||
                securityGuard.currentAuthorizationMode() == HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY) &&
            !DeviceToolRegistry.isReadOnlyObservationTool(toolName)
        ) {
            return DispatchedToolOutcome(
                result = buildToolErrorResult(
                    "READ_ONLY_MODE",
                    "Host V2 device control is in observe-only mode; mutating tool '$toolName' is denied",
                ),
                executedTurnId = boundTurnId,
                executedHaltEpoch = boundEpoch,
            )
        }

        if (securityGuard.authEpoch != arrivalEnvelope.authEpochAtArrival) {
            return DispatchedToolOutcome(
                result = buildToolErrorResult("AUTH_STATE_CHANGED", AUTH_CHANGED_MESSAGE),
                executedTurnId = boundTurnId,
                executedHaltEpoch = boundEpoch,
            )
        }
        val targetPackageArg = if (toolName == DeviceToolRegistry.TOOL_LAUNCH_APP) {
            val rawPkg = args["packageName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (!DeviceToolRegistry.isValidAndroidPackageName(rawPkg)) {
                return DispatchedToolOutcome(
                    result = buildToolErrorResult("INVALID_PACKAGE", "Invalid Android package name '$rawPkg'"),
                    executedTurnId = boundTurnId,
                    executedHaltEpoch = boundEpoch,
                )
            }
            if (securityGuard.isPackageBlocked(rawPkg)) {
                return DispatchedToolOutcome(
                    result = buildToolErrorResult(
                        "BLOCKED_PACKAGE",
                        "Target package '$rawPkg' is protected by immutable host security blacklist",
                    ),
                    executedTurnId = boundTurnId,
                    executedHaltEpoch = boundEpoch,
                )
            }
            rawPkg
        } else {
            null
        }

        val observedPackages = Collections.synchronizedSet(LinkedHashSet<String>())
        if (targetPackageArg != null) {
            observedPackages.add(targetPackageArg)
        }

        val queueObservedEpoch = securityGuard.onEnterPendingQueue()
        val entryEpoch = boundEpoch
        val entryTurnId = boundTurnId
        val resultJson = try {
            if (queueObservedEpoch != entryEpoch) {
                buildToolErrorResult("HALTED", "Cancelled by emergency stop circuit breaker before entering queue")
            } else toolExecutionMutex.withLock {
                if (inFlight != null) {
                    inFlight.driverTeardownMutex.withLock {
                        if (securityGuard.isHalted || securityGuard.haltEpoch != entryEpoch) {
                            return@withLock buildToolErrorResult("HALTED", "Cancelled by emergency stop circuit breaker while queued")
                        }
                        ensureSessionAndTurnActiveOrThrow(mcpSessionId, arrivalEnvelope, toolName, inFlight)
                        driverKillLock.withLock {
                            inFlight.ownsDriverNow = true
                            activeDriverOwner = inFlight
                        }
                    }
                } else {
                    if (securityGuard.isHalted || securityGuard.haltEpoch != entryEpoch) {
                        return@withLock buildToolErrorResult("HALTED", "Cancelled by emergency stop circuit breaker while queued")
                    }
                    ensureSessionAndTurnActiveOrThrow(mcpSessionId, arrivalEnvelope, toolName, null)
                }

                try {
                    if (inFlight != null && !inFlight.ownsDriverNow) {
                        // Returned early inside `driverTeardownMutex.withLock` above
                        return@withLock buildToolErrorResult("HALTED", "Cancelled by emergency stop circuit breaker while queued")
                    }
                    val controller = deviceRouter.resolveActiveController()
                        ?: return@withLock buildToolErrorResult(
                            "BACKEND_UNAVAILABLE",
                            "No V2 device control backend is active (authorize Shizuku, grant Root access, or enable Accessibility service in AgyDroid Settings)",
                        )
                    if (inFlight != null) {
                        inFlight.driverTeardownMutex.withLock {
                            ensureSessionAndTurnActiveOrThrow(mcpSessionId, arrivalEnvelope, toolName, inFlight)
                            driverKillLock.withLock {
                                inFlight.boundController = controller
                            }
                        }
                    }

                    executeWithController(
                        mcpSessionId = mcpSessionId,
                        arrivalEnvelope = arrivalEnvelope,
                        inFlight = inFlight,
                        controller = controller,
                        toolName = toolName,
                        args = args,
                        targetPackageArg = targetPackageArg,
                        observedPackagesSink = observedPackages,
                    )
                } finally {
                    // Hold `toolExecutionMutex` until THIS request's `driverTeardownMutex` AND any active
                    // cancellation subprocess cleanup have completely finished so the next queued owner
                    // never overlaps with this request's teardown!
                    if (inFlight != null) {
                        withContext(NonCancellable) {
                            inFlight.driverTeardownMutex.withLock {
                                val ctrlToCancel = driverKillLock.withLock {
                                    val wasCancelled = inFlight.cancelledByRequestCancel.get() ||
                                        inFlight.cancelledBySessionDelete.get() ||
                                        inFlight.cancelledByTurnEnd.get()
                                    val hadOwnership = inFlight.ownsDriverNow
                                    val ctrl = inFlight.boundController
                                    inFlight.ownsDriverNow = false
                                    inFlight.boundController = null
                                    if (activeDriverOwner === inFlight) {
                                        activeDriverOwner = null
                                    }
                                    if (hadOwnership && wasCancelled && inFlight.driverCleanupExecuted.compareAndSet(false, true)) {
                                        ctrl
                                    } else {
                                        null
                                    }
                                }
                                if (ctrlToCancel != null) {
                                    ctrlToCancel.cancelActiveOperations()
                                }
                            }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ctrlErr: DeviceControlException) {
            if (ctrlErr.errorCode in LEASE_INVALIDATING_ERRORS) {
                approvedLeasesBySession.remove(mcpSessionId)
            }
            buildToolErrorResult(ctrlErr.errorCode, ctrlErr.message)
        } catch (other: Throwable) {
            buildToolErrorResult("EXECUTION_ERROR", other.message ?: other::class.simpleName.orEmpty())
        } finally {
            securityGuard.onExitPendingQueue()
        }

        return DispatchedToolOutcome(
            result = resultJson,
            executedTurnId = entryTurnId,
            executedHaltEpoch = entryEpoch,
            observedPackages = synchronized(observedPackages) { observedPackages.toSet() },
        )
    }

    private suspend fun executeWithController(
        mcpSessionId: String,
        arrivalEnvelope: HttpRequestAuthEnvelope,
        inFlight: InFlightMcpRequest?,
        controller: DeviceController,
        toolName: String,
        args: JsonObject,
        targetPackageArg: String?,
        observedPackagesSink: MutableSet<String>,
    ): JsonObject {
        val boundTurnId = arrivalEnvelope.turnIdAtArrival
        fun checkActive() = ensureSessionAndTurnActiveOrThrow(
            mcpSessionId, arrivalEnvelope, toolName, inFlight, targetPackageArg,
        )
        checkActive()
        val entrySnap = controller.inspectForegroundWindow()
        if (toolName != DeviceToolRegistry.TOOL_LAUNCH_APP) {
            observedPackagesSink.addAll(entrySnap.allForegroundPackages)
        }
        checkActive()

        val verdict = securityGuard.evaluateToolInvocation(
            toolName = toolName,
            foregroundPackages = entrySnap.allForegroundPackages,
            targetPackage = targetPackageArg,
            activeWindowDescriptor = entrySnap.windowDescriptor,
            additionalWindowDescriptors = entrySnap.visibleWindows.map { it.windowDescriptor },
            requireResolvedForeground = toolName != DeviceToolRegistry.TOOL_LAUNCH_APP,
            requireActiveTurn = true,
            expectedTurnId = boundTurnId,
        )
        if (verdict is HostSecurityGuard.GateVerdict.Denied) {
            if (verdict.code != "STEP_LIMIT_EXCEEDED") {
                evictLeaseIfMatchingTurn(mcpSessionId, boundTurnId)
            }
            return buildToolErrorResult(verdict.code, verdict.reason)
        }

        val inFlightVerifier = DeviceController.InFlightWindowVerifier { winSnap, treePkgs ->
            if (toolName != DeviceToolRegistry.TOOL_LAUNCH_APP) {
                observedPackagesSink.addAll(winSnap.allForegroundPackages)
            }
            observedPackagesSink.addAll(treePkgs)
            checkActive()
            val recheck = securityGuard.verifyInFlightWindowState(
                toolName = toolName,
                expectedTurnId = boundTurnId,
                foregroundPackages = winSnap.allForegroundPackages,
                additionalObservedPackages = treePkgs,
                targetPackage = targetPackageArg,
                activeWindowDescriptor = winSnap.windowDescriptor,
                additionalWindowDescriptors = winSnap.visibleWindows.map { it.windowDescriptor },
                requireResolvedForeground = toolName != DeviceToolRegistry.TOOL_LAUNCH_APP,
                requireActiveTurn = true,
            )
            if (recheck is HostSecurityGuard.GateVerdict.Denied) {
                throw DeviceControlException(recheck.code, recheck.reason)
            }
            if (toolName != DeviceToolRegistry.TOOL_LAUNCH_APP && winSnap.isFlagSecure) {
                throw DeviceControlException("FLAG_SECURE_PROTECTED", "Secure window")
            }
        }

        val liveDisplaySize = entrySnap.logicalWidth?.let { w ->
            entrySnap.logicalHeight?.let { h -> if (w > 0 && h > 0) w to h else null }
        }

        suspend fun verifiedFieldTree(): DeviceController.UiTreeSnapshot {
            val tree = controller.dumpUiTree(compact = false, windowVerifier = inFlightVerifier, useSharedViewport = false)
            checkActive()
            val window = tree.postCaptureWindow
            if (window == null || !entrySnap.matchesSameTargetWindow(window) || tree.foregroundPackage != entrySnap.primaryForegroundPackage) {
                throw DeviceControlException("TARGET_WINDOW_CHANGED", "Cannot bind field inspection to the authorized window")
            }
            if (tree.passwordBounds.any { !it.isValid }) {
                throw DeviceControlException("SENSITIVE_PASSWORD_FIELD", "Cannot locate a protected password field")
            }
            return tree
        }

        suspend fun checkGestureFields(x: Int, y: Int, endX: Int, endY: Int) {
            if (verifiedFieldTree().passwordBounds.any { it.intersectsSegment(x, y, endX, endY) }) {
                throw DeviceControlException("SENSITIVE_PASSWORD_FIELD", "Gesture intersects a protected password field")
            }
        }

        return when (toolName) {
            DeviceToolRegistry.TOOL_SCREENSHOT -> {
                if (controller.capability == DeviceController.BackendCapability.ACCESSIBILITY_UI_TREE_ONLY) {
                    return buildToolErrorResult(
                        "SCREENSHOT_UNSUPPORTED_API28",
                        "Pure Accessibility mode on Android 9-10 (API 28-29) does not support takeScreenshot(); call `device_ui_tree` instead or enable Shizuku/Root",
                    )
                }
                val maxEdge = args["maxLongEdgePx"]?.jsonPrimitive?.intOrNull
                    ?: DisplayScaler.DEFAULT_MAX_LONG_EDGE_PX

                val masks = verifiedFieldTree().passwordBounds
                val frame = controller.captureScreenshot(
                    maxLongEdgePx = maxEdge,
                    windowVerifier = inFlightVerifier,
                    additionalMasks = masks,
                )
                checkActive()

                val postWin = frame.postCaptureWindow ?: entrySnap
                if (!entrySnap.matchesSameTargetWindow(postWin)) {
                    approvedLeasesBySession.remove(mcpSessionId)
                    controller.displayScaler.clearLatestViewport()
                    return buildToolErrorResult(
                        "WINDOW_CHANGED_DURING_CAPTURE",
                        "Foreground window changed between host policy check and screenshot completion ('${entrySnap.windowIdentitySummary()}' -> '${postWin.windowIdentitySummary()}'); frame discarded",
                    )
                }
                val verifiedPkg = postWin.primaryForegroundPackage
                    ?: return buildToolErrorResult("UNKNOWN_FOREGROUND", "Screenshot frame has no verified foreground owner")
                val verifiedBounds = frame.verifiedBounds ?: postWin.resolveVerifiedTouchableBounds()
                    ?: run {
                        approvedLeasesBySession.remove(mcpSessionId)
                        return buildToolErrorResult(
                            "UNVERIFIED_WINDOW_BOUNDS",
                            "Screenshot window bounds could not be reliably verified for '${postWin.windowIdentitySummary()}'; discarding frame",
                        )
                    }

                if (verifiedFieldTree().passwordBounds != masks) {
                    throw DeviceControlException("SENSITIVE_PASSWORD_FIELD", "Password field layout changed during capture; discarding frame")
                }
                approvedLeasesBySession[mcpSessionId] = ApprovedObservationLease(
                    mcpSessionId = mcpSessionId,
                    turnId = boundTurnId,
                    approvedWindow = postWin,
                    approvedBounds = verifiedBounds,
                    viewport = frame.viewport,
                )

                val base64Webp = Base64.getEncoder().encodeToString(frame.webpBytes)
                val metaJson = buildJsonObject {
                    put("scaledWidth", frame.viewport.scaledWidth)
                    put("scaledHeight", frame.viewport.scaledHeight)
                    put("physicalWidth", frame.viewport.physicalWidth)
                    put("physicalHeight", frame.viewport.physicalHeight)
                    put("rotationDegrees", frame.viewport.rotationDegrees)
                    put("webpBytes", frame.webpBytes.size)
                    put("coordinateSpace", DisplayScaler.COORDINATE_SPACE_SCALED)
                    put("backend", controller.capability.name)
                    put("foregroundPackage", verifiedPkg)
                    put("approvedBounds", verifiedBounds.toBoundsString())
                }
                buildJsonObject {
                    put("isError", false)
                    put(
                        "content",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "image")
                                    put("data", base64Webp)
                                    put("mimeType", frame.mimeType)
                                },
                            )
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", metaJson.toString())
                                },
                            )
                        },
                    )
                }
            }

            DeviceToolRegistry.TOOL_UI_TREE -> {
                val compact = args["compact"]?.jsonPrimitive?.booleanOrNull ?: true
                val matchingPriorLease = approvedLeasesBySession[mcpSessionId]?.takeIf { lease ->
                    lease.turnId == boundTurnId && lease.approvedWindow.matchesSameTargetWindow(entrySnap)
                }

                // Pass this session's own viewport (`preferredViewport`) and isolate from shared
                // `displayScaler.latestViewport` (`useSharedViewport = false`) so returned XML
                // `scaledCenter` / `scaledViewport` and subsequent `device_tap` ALWAYS use the exact same viewport!
                val tree = controller.dumpUiTree(
                    compact = compact,
                    windowVerifier = inFlightVerifier,
                    preferredViewport = matchingPriorLease?.viewport,
                    useSharedViewport = false,
                )
                checkActive()

                val postWin = tree.postCaptureWindow ?: entrySnap
                if (!entrySnap.matchesSameTargetWindow(postWin)) {
                    evictLeaseIfMatchingTurn(mcpSessionId, boundTurnId)
                    return buildToolErrorResult(
                        "WINDOW_CHANGED_DURING_CAPTURE",
                        "Foreground window changed between host policy check and UI tree completion ('${entrySnap.windowIdentitySummary()}' -> '${postWin.windowIdentitySummary()}'); tree discarded",
                    )
                }
                val authorizedFgPkg = postWin.primaryForegroundPackage
                    ?: return buildToolErrorResult("UNKNOWN_FOREGROUND", "UI tree has no verified foreground owner")
                val treeOwnerPkg = tree.foregroundPackage
                if (treeOwnerPkg.isNullOrBlank() || !treeOwnerPkg.equals(authorizedFgPkg, ignoreCase = true)) {
                    evictLeaseIfMatchingTurn(mcpSessionId, boundTurnId)
                    return buildToolErrorResult(
                        "UI_TREE_UNAVAILABLE",
                        "Dumped UI hierarchy owner ('${treeOwnerPkg ?: "unknown"}') could not be verified as belonging to authorized foreground window '${postWin.windowIdentitySummary()}'; input lease withheld",
                    )
                }
                val verifiedBounds = tree.verifiedBounds ?: postWin.resolveVerifiedTouchableBounds()
                    ?: run {
                        evictLeaseIfMatchingTurn(mcpSessionId, boundTurnId)
                        return buildToolErrorResult(
                            "UNVERIFIED_WINDOW_BOUNDS",
                            "UI tree window bounds could not be reliably verified for '${postWin.windowIdentitySummary()}'; input lease withheld",
                        )
                    }

                approvedLeasesBySession[mcpSessionId] = ApprovedObservationLease(
                    mcpSessionId = mcpSessionId,
                    turnId = boundTurnId,
                    approvedWindow = postWin,
                    approvedBounds = verifiedBounds,
                    viewport = tree.viewport,
                )

                buildToolTextSuccess(tree.xml)
            }

            DeviceToolRegistry.TOOL_TAP -> {
                val x = args["x"]?.jsonPrimitive?.intOrNull
                    ?: return buildToolErrorResult("INVALID_ARGS", "Missing integer parameter 'x'")
                val y = args["y"]?.jsonPrimitive?.intOrNull
                    ?: return buildToolErrorResult("INVALID_ARGS", "Missing integer parameter 'y'")
                val coordSpace = args["coordinateSpace"]?.jsonPrimitive?.contentOrNull
                    ?: DisplayScaler.COORDINATE_SPACE_SCALED
                val longPressMs = (args["longPressMs"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, 5_000)

                val lease = verifyLeaseMatchesLiveWindowOrThrow(
                    mcpSessionId = mcpSessionId,
                    boundTurnId = boundTurnId,
                    liveSnap = entrySnap,
                )

                val (physX, physY) = controller.displayScaler.resolveToPhysicalPoint(
                    inputX = x,
                    inputY = y,
                    coordinateSpace = coordSpace,
                    liveDisplaySize = liveDisplaySize,
                    liveRotationDegrees = entrySnap.rotationDegrees,
                    referenceViewport = lease.viewport,
                    rejectOutOfBounds = true,
                )
                if (!lease.approvedBounds.containsPoint(physX, physY) ||
                    !entrySnap.isPointInsideVerifiedWindow(physX, physY)
                ) {
                    return buildToolErrorResult(
                        "OUT_OF_WINDOW_BOUNDS",
                        "Mapped tap coordinate ($physX, $physY) falls outside verified window bounds ${lease.approvedBounds.toBoundsString()}",
                    )
                }
                checkGestureFields(physX, physY, physX, physY)
                controller.tap(
                    physicalX = physX,
                    physicalY = physY,
                    longPressMs = longPressMs,
                    expectedWindow = lease.approvedWindow,
                    windowVerifier = inFlightVerifier,
                )
                buildToolTextSuccess(
                    buildJsonObject {
                        put("status", "ok")
                        put("action", if (longPressMs > 0) "long_press" else "tap")
                        put("inputX", x)
                        put("inputY", y)
                        put("coordinateSpace", coordSpace)
                        put("mappedPhysicalX", physX)
                        put("mappedPhysicalY", physY)
                        put("targetPackage", lease.approvedPrimaryPackage)
                        if (longPressMs > 0) put("longPressMs", longPressMs)
                    }.toString(),
                )
            }

            DeviceToolRegistry.TOOL_SWIPE -> {
                val startX = args["startX"]?.jsonPrimitive?.intOrNull
                    ?: return buildToolErrorResult("INVALID_ARGS", "Missing integer parameter 'startX'")
                val startY = args["startY"]?.jsonPrimitive?.intOrNull
                    ?: return buildToolErrorResult("INVALID_ARGS", "Missing integer parameter 'startY'")
                val endX = args["endX"]?.jsonPrimitive?.intOrNull
                    ?: return buildToolErrorResult("INVALID_ARGS", "Missing integer parameter 'endX'")
                val endY = args["endY"]?.jsonPrimitive?.intOrNull
                    ?: return buildToolErrorResult("INVALID_ARGS", "Missing integer parameter 'endY'")
                val durationMs = (args["durationMs"]?.jsonPrimitive?.intOrNull ?: 350).coerceIn(50, 5_000)
                val coordSpace = args["coordinateSpace"]?.jsonPrimitive?.contentOrNull
                    ?: DisplayScaler.COORDINATE_SPACE_SCALED

                val lease = verifyLeaseMatchesLiveWindowOrThrow(
                    mcpSessionId = mcpSessionId,
                    boundTurnId = boundTurnId,
                    liveSnap = entrySnap,
                )

                val (physStartX, physStartY) = controller.displayScaler.resolveToPhysicalPoint(
                    inputX = startX,
                    inputY = startY,
                    coordinateSpace = coordSpace,
                    liveDisplaySize = liveDisplaySize,
                    liveRotationDegrees = entrySnap.rotationDegrees,
                    referenceViewport = lease.viewport,
                    rejectOutOfBounds = true,
                )
                val (physEndX, physEndY) = controller.displayScaler.resolveToPhysicalPoint(
                    inputX = endX,
                    inputY = endY,
                    coordinateSpace = coordSpace,
                    liveDisplaySize = liveDisplaySize,
                    liveRotationDegrees = entrySnap.rotationDegrees,
                    referenceViewport = lease.viewport,
                    rejectOutOfBounds = true,
                )
                if (!lease.approvedBounds.containsSegment(physStartX, physStartY, physEndX, physEndY) ||
                    !entrySnap.isSegmentInsideVerifiedWindow(physStartX, physStartY, physEndX, physEndY)
                ) {
                    return buildToolErrorResult(
                        "OUT_OF_WINDOW_BOUNDS",
                        "Mapped swipe trajectory ($physStartX,$physStartY)->($physEndX,$physEndY) crosses outside verified window bounds ${lease.approvedBounds.toBoundsString()}",
                    )
                }

                checkGestureFields(physStartX, physStartY, physEndX, physEndY)
                controller.swipe(
                    startX = physStartX,
                    startY = physStartY,
                    endX = physEndX,
                    endY = physEndY,
                    durationMs = durationMs,
                    expectedWindow = lease.approvedWindow,
                    windowVerifier = inFlightVerifier,
                )
                buildToolTextSuccess(
                    buildJsonObject {
                        put("status", "ok")
                        put("mappedStart", "$physStartX,$physStartY")
                        put("mappedEnd", "$physEndX,$physEndY")
                        put("durationMs", durationMs)
                        put("targetPackage", lease.approvedPrimaryPackage)
                    }.toString(),
                )
            }

            DeviceToolRegistry.TOOL_INPUT_TEXT -> {
                val text = args["text"]?.jsonPrimitive?.contentOrNull
                if (text.isNullOrEmpty()) {
                    return buildToolErrorResult("INVALID_ARGS", "Parameter 'text' must be a non-empty string")
                }
                if (text.length > 4096) {
                    return buildToolErrorResult("INVALID_ARGS", "Parameter 'text' exceeds 4096 characters")
                }
                val pressEnter = args["pressEnter"]?.jsonPrimitive?.booleanOrNull ?: false

                val lease = verifyLeaseMatchesLiveWindowOrThrow(
                    mcpSessionId = mcpSessionId,
                    boundTurnId = boundTurnId,
                    liveSnap = entrySnap,
                )

                controller.inputText(
                    text = text,
                    pressEnter = pressEnter,
                    expectedForegroundPackage = lease.approvedPrimaryPackage,
                    expectedWindow = lease.approvedWindow,
                    windowVerifier = inFlightVerifier,
                )
                buildToolTextSuccess(
                    buildJsonObject {
                        put("status", "ok")
                        put("charCount", text.length)
                        put("pressEnter", pressEnter)
                        put("targetPackage", lease.approvedPrimaryPackage)
                    }.toString(),
                )
            }

            DeviceToolRegistry.TOOL_PRESS_KEY -> {
                val rawKey = args["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val safeKey = DeviceToolRegistry.SafeNavigationKey.fromWireName(rawKey)
                    ?: return buildToolErrorResult(
                        "DISALLOWED_KEY",
                        "Key '$rawKey' is not in the allowed safe navigation/editing key set",
                    )

                if (entrySnap.primaryForegroundPackage == null) {
                    return buildToolErrorResult("UNKNOWN_FOREGROUND", "Cannot verify foreground package for key injection")
                }
                val boundTargetWindow = if (safeKey == DeviceToolRegistry.SafeNavigationKey.HOME &&
                    approvedLeasesBySession[mcpSessionId]?.takeIf { it.turnId == boundTurnId } == null
                ) {
                    entrySnap
                } else {
                    verifyLeaseMatchesLiveWindowOrThrow(
                        mcpSessionId = mcpSessionId,
                        boundTurnId = boundTurnId,
                        liveSnap = entrySnap,
                    ).approvedWindow
                }

                if (verifiedFieldTree().hasFocusedPasswordField) {
                    throw DeviceControlException("SENSITIVE_PASSWORD_FIELD", "Key input to password fields is protected")
                }
                controller.pressKey(
                    keyCode = safeKey.keyCode,
                    expectedWindow = boundTargetWindow,
                    windowVerifier = inFlightVerifier,
                )
                if (safeKey == DeviceToolRegistry.SafeNavigationKey.BACK ||
                    safeKey == DeviceToolRegistry.SafeNavigationKey.HOME ||
                    safeKey == DeviceToolRegistry.SafeNavigationKey.RECENTS
                ) {
                    approvedLeasesBySession.clear()
                    controller.displayScaler.clearLatestViewport()
                }
                buildToolTextSuccess(
                    buildJsonObject {
                        put("status", "ok")
                        put("key", safeKey.wireName)
                        put("keyCode", safeKey.keyCode)
                    }.toString(),
                )
            }

            DeviceToolRegistry.TOOL_LAUNCH_APP -> {
                val pkg = targetPackageArg ?: return buildToolErrorResult("INVALID_PACKAGE", "Missing packageName")
                approvedLeasesBySession.clear()
                controller.displayScaler.clearLatestViewport()
                controller.launchApp(
                    packageName = pkg,
                    windowVerifier = inFlightVerifier,
                )
                buildToolTextSuccess(
                    buildJsonObject {
                        put("status", "ok")
                        put("launchedPackage", pkg)
                    }.toString(),
                )
            }

            else -> buildToolErrorResult("UNKNOWN_TOOL", "Unsupported tool '$toolName'")
        }
    }

    private fun verifyLeaseMatchesLiveWindowOrThrow(
        mcpSessionId: String,
        boundTurnId: Long,
        liveSnap: DeviceController.ForegroundWindowSnapshot,
    ): ApprovedObservationLease {
        val lease = approvedLeasesBySession[mcpSessionId]
        if (lease == null || lease.turnId != boundTurnId) {
            throw DeviceControlException(
                errorCode = "OBSERVATION_REQUIRED",
                message = "Must call `device_screenshot` or `device_ui_tree` in the current prompt turn before dispatching touch coordinates",
            )
        }
        if (liveSnap.resolveVerifiedTouchableBounds() == null) {
            approvedLeasesBySession.remove(mcpSessionId)
            throw DeviceControlException(
                errorCode = "UNVERIFIED_WINDOW_BOUNDS",
                message = "Cannot positively verify live foreground window bounds (${liveSnap.windowIdentitySummary()}); input denied",
            )
        }
        if (!lease.approvedWindow.matchesSameWindowIdentity(liveSnap)) {
            approvedLeasesBySession.remove(mcpSessionId)
            throw DeviceControlException(
                errorCode = "TARGET_WINDOW_CHANGED",
                message = "Active foreground window changed ('${lease.approvedWindow.windowIdentitySummary()}' -> '${liveSnap.windowIdentitySummary()}') since last observation; re-capture screen before dispatching input",
            )
        }
        if (!lease.approvedWindow.matchesSameDisplayGeometry(liveSnap)) {
            approvedLeasesBySession.remove(mcpSessionId)
            deviceRouter.displayScaler.clearLatestViewport()
            throw DeviceControlException(
                errorCode = "STALE_VIEWPORT",
                message = "Display resolution or rotation changed (${lease.approvedWindow.logicalWidth}x${lease.approvedWindow.logicalHeight}@${lease.approvedWindow.rotationDegrees} -> ${liveSnap.logicalWidth}x${liveSnap.logicalHeight}@${liveSnap.rotationDegrees}) since last observation; re-capture screen before dispatching coordinates",
            )
        }
        return lease
    }

    private fun parseRpcRequestKey(mcpSessionId: String?, idElem: JsonElement?): RpcRequestKey? {
        if (mcpSessionId.isNullOrEmpty()) return null
        val prim = idElem as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        val raw = prim.contentOrNull ?: return null
        if (raw.isEmpty()) return null
        return RpcRequestKey(
            mcpSessionId = mcpSessionId,
            isStringId = prim.isString,
            idValue = raw,
        )
    }

    private fun assembleMcpWireFragments(
        itemFragments: List<ByteArray>,
        isBatch: Boolean,
        prefersSseOnly: Boolean,
    ): ByteArray {
        var totalSize = 32
        for (frag in itemFragments) {
            totalSize += frag.size + 2
        }
        val out = ByteArrayOutputStream(totalSize)
        if (prefersSseOnly) {
            out.write(SSE_PREFIX_BYTES)
        }
        if (isBatch) {
            out.write('['.code)
            for (i in itemFragments.indices) {
                if (i > 0) out.write(','.code)
                out.write(itemFragments[i])
            }
            out.write(']'.code)
        } else if (itemFragments.isNotEmpty()) {
            out.write(itemFragments[0])
        }
        if (prefersSseOnly) {
            out.write(SSE_SUFFIX_BYTES)
        }
        return out.toByteArray()
    }

    /**
     * Defines an explicit, linearized commit point with all host/session/turn/request revocations
     * for BOTH `application/json` and `text/event-stream` (SSE) responses while keeping large
     * payload serialization strictly **outside** [HostSecurityGuard.withStateTransitionLock]:
     * 1. Pre-encodes each individual JSON-RPC reply item into its own UTF-8 `ByteArray` fragment
     *    outside the state lock;
     * 2. Inside [HostSecurityGuard.withStateTransitionLock], executes only `O(N)` volatile/set
     *    checks to record any newly revoked items (`postLockOverrides`) and removes `inFlightRequests`
     *    registrations — performing **zero** JSON encoding, **zero** large-object comparisons, and
     *    **zero** byte-array concatenation inside the emergency-stop lock;
     * 3. Outside the lock, encodes only ~150-byte error replacements for newly revoked items, reuses
     *    pre-encoded byte fragments verbatim for unrevoked items (even in partially cancelled mixed
     *    batches containing screenshots), and writes the assembled wire frame.
     */
    private suspend fun commitAndRespondJsonOrSse(
        call: ApplicationCall,
        replies: List<PreparedRpcReply>,
        isBatch: Boolean,
    ) {
        val accept = call.request.header(HttpHeaders.Accept).orEmpty().lowercase()
        val prefersSseOnly = accept.contains("text/event-stream") &&
            !accept.contains("application/json") &&
            !accept.contains("*/*")
        val targetContentType = if (prefersSseOnly) {
            ContentType.Text.EventStream
        } else {
            ContentType.Application.Json
        }

        val preEncodedFragments = Array(replies.size) { idx ->
            val elem = computeCommitRevocationOverride(replies[idx]) ?: replies[idx].payload
            mcpJson.encodeToString(JsonObject.serializer(), elem).toByteArray(StandardCharsets.UTF_8)
        }
        val alreadyTerminalError = BooleanArray(replies.size) { idx ->
            val elem = replies[idx].payload
            if ("error" in elem) {
                true
            } else {
                val res = elem["result"] as? JsonObject
                res != null && res["isError"]?.jsonPrimitive?.booleanOrNull == true
            }
        }

        onAfterSerializeBeforeCommitHook?.invoke()

        call.respondBytesWriter(
            contentType = targetContentType,
            status = HttpStatusCode.OK,
        ) {
            val postLockOverrides = securityGuard.withStateTransitionLock {
                val overrides = arrayOfNulls<JsonObject>(replies.size)
                for (i in replies.indices) {
                    val reply = replies[i]
                    if (!alreadyTerminalError[i]) {
                        overrides[i] = computeCommitRevocationOverride(reply)
                    }
                    reply.inFlightRecord?.let { rec ->
                        inFlightRequests.remove(rec.key, rec)
                    }
                }
                overrides
            }

            val finalFragments = List(replies.size) { i ->
                val overrideObj = postLockOverrides[i]
                if (overrideObj != null) {
                    mcpJson.encodeToString(JsonObject.serializer(), overrideObj).toByteArray(StandardCharsets.UTF_8)
                } else {
                    preEncodedFragments[i]
                }
            }
            val committedWireBytes = assembleMcpWireFragments(
                itemFragments = finalFragments,
                isBatch = isBatch,
                prefersSseOnly = prefersSseOnly,
            )
            writeFully(committedWireBytes)
            flush()
        }
    }

    private suspend fun ApplicationCall.respondJsonRpcError(
        id: JsonElement,
        code: Int,
        message: String,
        httpStatus: HttpStatusCode = HttpStatusCode.OK,
    ) {
        val obj = buildJsonRpcErrorObj(id, code, message)
        respondText(
            text = mcpJson.encodeToString(JsonObject.serializer(), obj),
            contentType = ContentType.Application.Json,
            status = httpStatus,
        )
    }

    private class PayloadTooLargeException : RuntimeException()

    private suspend fun readBoundedRequestBytes(call: ApplicationCall, maxBytes: Int): ByteArray {
        val packet = call.receiveChannel().readRemaining((maxBytes + 1).toLong())
        val bytes = packet.readByteArray()
        if (bytes.size > maxBytes) {
            throw PayloadTooLargeException()
        }
        return bytes
    }

    companion object {
        const val LOOPBACK_IPV4 = "127.0.0.1"
        const val HEADER_MCP_SESSION_ID = "Mcp-Session-Id"
        const val MCP_PROTOCOL_VERSION_2025_03_26 = "2025-03-26"
        const val MAX_REQUEST_BODY_BYTES = 256 * 1024 // 256 KB

        private val SSE_PREFIX_BYTES = "event: message\ndata: ".toByteArray(StandardCharsets.UTF_8)
        private val SSE_SUFFIX_BYTES = "\n\n".toByteArray(StandardCharsets.UTF_8)

        private val SUPPORTED_MCP_VERSIONS = setOf(
            MCP_PROTOCOL_VERSION_2025_03_26,
            "2024-11-05",
        )

        private const val AUTH_CHANGED_MESSAGE = "Host authorization or package policy changed; submit a new request"
        private val LEASE_INVALIDATING_ERRORS = setOf(
            "AUTH_STATE_CHANGED",
            "STALE_VIEWPORT",
            "TARGET_WINDOW_CHANGED",
            "WINDOW_CHANGED_DURING_CAPTURE",
            "WINDOW_INSPECTION_FAILED",
            "UNVERIFIED_WINDOW_BOUNDS",
            "FLAG_SECURE_PROTECTED",
            "BLOCKED_PACKAGE",
            "BLOCKED_SYSTEM_WINDOW",
            "SESSION_TERMINATED",
            "NO_ACTIVE_TURN",
            "HALTED",
            "UNAUTHORIZED",
        )

        internal fun generateRandomHexToken(numBytes: Int): String {
            val bytes = ByteArray(numBytes)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        internal fun constantTimeEquals(expected: String, actual: String?): Boolean {
            if (actual == null) return false
            val a = expected.toByteArray(StandardCharsets.UTF_8)
            val b = actual.toByteArray(StandardCharsets.UTF_8)
            if (a.size != b.size) return false
            var diff = 0
            for (i in a.indices) {
                diff = diff or (a[i].toInt() xor b[i].toInt())
            }
            return diff == 0
        }

        internal fun buildJsonRpcSuccessObj(id: JsonElement, result: JsonElement): JsonObject =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }

        internal fun buildJsonRpcErrorObj(id: JsonElement, code: Int, message: String): JsonObject =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put(
                    "error",
                    buildJsonObject {
                        put("code", code)
                        put("message", message)
                    },
                )
            }

        internal fun buildToolTextSuccess(text: String): JsonObject =
            buildJsonObject {
                put("isError", false)
                put(
                    "content",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", text)
                            },
                        )
                    },
                )
            }

        internal fun buildToolErrorResult(errorCode: String, reason: String): JsonObject =
            buildJsonObject {
                put("isError", true)
                put(
                    "content",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", "[$errorCode] $reason")
                            },
                        )
                    },
                )
            }
    }
}
