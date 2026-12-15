package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.ceil

enum class StopTriggerSource { OVERLAY_BALL, NOTIFICATION, SETTINGS_UI, API }
enum class AcpStopOutcome { NO_ACTIVE_TURN, COOPERATIVE_CANCELLED, HARD_KILLED_UNCONFIRMED, HARD_KILLED_TIMEOUT }

data class EmergencyStopMetrics(
    val triggerSource: StopTriggerSource,
    val triggeredAtEpochMs: Long,
    val guardHaltLatencyMs: Long,
    val mcpAbortLatencyMs: Long,
    val driverKillLatencyMs: Long,
    val totalLocalStopMs: Long,
    val acpCancelLatencyMs: Long,
    val acpOutcome: AcpStopOutcome,
    val driverCancelSucceeded: Boolean = true,
    val driverCancelError: String? = null,
) {
    val withinLocalSla500Ms get() = driverCancelSucceeded && totalLocalStopMs <= 500
}
data class EmergencyStopStats(
    val totalTriggers: Long = 0,
    val slaPassCount: Long = 0,
    val slaPassRate: Double = 0.0,
    val localStopAvgMs: Double = 0.0,
    val localStopP50Ms: Long = 0,
    val localStopP95Ms: Long = 0,
    val localStopMaxMs: Long = 0,
    val lastEvent: EmergencyStopMetrics? = null,
    val recentEvents: List<EmergencyStopMetrics> = emptyList(),
)

class EmergencyStopTelemetry(private val capacity: Int = 100) {
    init { require(capacity > 0) }
    private val state = MutableStateFlow(EmergencyStopStats())
    val stats = state.asStateFlow()

    /** Percentiles use nearest rank over recent triggers; counts, mean and max are lifetime values. */
    @Synchronized fun record(event: EmergencyStopMetrics) {
        val old = state.value
        val events = (old.recentEvents + event).sortedBy { it.triggeredAtEpochMs }.takeLast(capacity)
        val values = events.map { it.totalLocalStopMs }.sorted()
        fun percentile(p: Double) = values[ceil(p * values.size).toInt() - 1]
        val n = old.totalTriggers + 1
        val passes = old.slaPassCount + if (event.withinLocalSla500Ms) 1 else 0
        state.value = EmergencyStopStats(n, passes, passes.toDouble() / n,
            old.localStopAvgMs + (event.totalLocalStopMs - old.localStopAvgMs) / n,
            percentile(.50), percentile(.95), maxOf(old.localStopMaxMs, event.totalLocalStopMs), events.last(), events)
    }
}

internal suspend fun executeStopPipeline(startNs: Long, source: StopTriggerSource, guard: HostSecurityGuard,
    server: LocalMcpServer, router: DeviceControlRouter, telemetry: EmergencyStopTelemetry,
    onLocalStopCompleted: (Long) -> Unit, stopAcp: suspend () -> AcpStopOutcome): EmergencyStopMetrics {
    val timestamp = System.currentTimeMillis()
    guard.triggerEmergencyHalt()
    val guardEnd = System.nanoTime()
    server.onTurnBoundary(abortDrivers = false)
    val mcpEnd = System.nanoTime()
    val immediateFailures = router.abortAccessibilityOperationsSync()
    return withContext(NonCancellable + Dispatchers.IO) {
        // An UNDISPATCHED ball tap already has IO in its context but is still on the UI thread.
        yield()
        val failures = immediateFailures + router.abortActiveDriverProcessesSync() + router.cancelAllActiveDriverOperations()
        val localEnd = System.nanoTime()
        val total = (localEnd - startNs) / 1_000_000
        runCatching { onLocalStopCompleted(total) }
        val acpStart = System.nanoTime()
        val outcome = stopAcp()
        EmergencyStopMetrics(source, timestamp, (guardEnd - startNs) / 1_000_000, (mcpEnd - guardEnd) / 1_000_000,
            (localEnd - mcpEnd) / 1_000_000, total, (System.nanoTime() - acpStart) / 1_000_000, outcome,
            driverCancelSucceeded = failures.isEmpty(),
            driverCancelError = failures.takeIf { it.isNotEmpty() }?.distinct()?.joinToString("; "),
        ).also(telemetry::record)
    }
}
