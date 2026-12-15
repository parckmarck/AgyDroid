package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.device.*
import io.evanescia.agydroid.core.device.DeviceController.ForegroundWindowSnapshot as Window
import io.evanescia.agydroid.core.device.driver.*
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class Phase6EmergencyStopTelemetryTest {
    private fun peer(vararg args: String) = listOf(File(System.getProperty("java.home"), "bin/java").path,
        "-cp", File(requireNotNull(Phase6AcpPeer::class.java.protectionDomain).codeSource.location.toURI()).path,
        Phase6AcpPeer::class.java.name) + args

    @Test fun localStopAbortsBothDriversBeforeTierThree() = runBlocking {
        val tapThread = Thread.currentThread()
        val firstKillThread = AtomicReference<Thread>()
        val shell = object : ShellCommandDriver() {
            suspend fun block() = executeLocalProcessCommand(peer("sleep"), null, 30_000, 4096)
        }
        val transport = object : ShellCommandDriver.CommandTransport {
            override fun killActiveCommands(): Int {
                firstKillThread.compareAndSet(null, Thread.currentThread())
                return shell.killAllActiveProcesses()
            }
            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long) = error("unexpected paste")
            override suspend fun execute(script: String, stdinBytes: ByteArray?, timeoutMs: Long, maxStdoutBytes: Int) = shell.block()
        }
        val bridgeEntered = CompletableDeferred<Unit>()
        val gestureCancelled = CompletableDeferred<Unit>()
        var segments = 0
        val bridge = object : AccessibilityBridge {
            override fun inspect() = Window("com.example.reader", windowDescriptor = "reader", logicalWidth = 400,
                logicalHeight = 600, hasWindowInventory = true, focusedWindowBounds = DeviceController.WindowBounds(0,0,400,600))
            override fun newGesture() = AccessibilityBridge.Gesture { _, check ->
                check()
                segments++
                suspendCancellableCoroutine<Nothing> { waiter ->
                    waiter.invokeOnCancellation { gestureCancelled.complete(Unit) }
                    bridgeEntered.complete(Unit)
                }
            }
            override suspend fun tree(window: Window): String = error("unexpected")
            override suspend fun screenshot(): AccessibilityBridge.Screenshot = error("unexpected")
            override fun edit(window: Window, text: String, beforeDispatch: () -> Unit) = error("unexpected")
            override fun key(window: Window, code: Int, beforeDispatch: () -> Unit) = error("unexpected")
            override fun resolveLaunchComponent(pkg: String): String = error("unexpected")
            override fun launch(component: String) = error("unexpected")
        }
        val accessibility = AccessibilityDriver(30, bridge = bridge)
        val privileged = ShizukuDriver(transportOverride = transport)
        val router = DeviceControlRouter(shizukuDriverOverride = privileged, accessibilityDriverOverride = accessibility)
        val guard = HostSecurityGuard().apply { setDeviceControlAuthorized(true); beginPromptTurn() }
        val server = LocalMcpServer(securityGuard = guard, deviceRouter = router)
        val telemetry = EmergencyStopTelemetry()
        val child = async(Dispatchers.IO) { transport.execute("blocking test", null, 5000L, 4096) }
        val swipe = async { runCatching { accessibility.swipe(10,10,200,200,5000) }.exceptionOrNull() }
        try {
            withTimeout(3000) { bridgeEntered.await(); while (shell.activeProcessCount() != 1) delay(1) }
            val pid = shell.trackedRootProcessPids().single()
            var callbackMs: Long? = null
            val stop = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                executeStopPipeline(System.nanoTime(), StopTriggerSource.OVERLAY_BALL, guard, server, router,
                    telemetry, { callbackMs = it }) {
                    assertNotNull(callbackMs)
                    assertTrue(child.await().cancelled)
                    // The test VM exposes ProcessHandle; Android 35's compile bootclasspath does not.
                    val type = Class.forName("java.lang.ProcessHandle")
                    val handle = type.getMethod("of", Long::class.javaPrimitiveType).invoke(null, pid) as Optional<*>
                    assertFalse(handle.isPresent && type.getMethod("isAlive").invoke(handle.get()) == true)
                    assertEquals("COMMAND_CANCELLED", (swipe.await() as DeviceControlException).errorCode)
                    AcpStopOutcome.NO_ACTIVE_TURN
                }
            }
            assertTrue(guard.isHalted)
            assertTrue("Swipe was not revoked synchronously", gestureCancelled.isCompleted)
            val event = withTimeout(3000) { stop.await() }
            assertNotNull(firstKillThread.get())
            assertNotSame("Shell kill ran on the tap thread", tapThread, firstKillThread.get())
            assertEquals(callbackMs, event.totalLocalStopMs)
            assertTrue("Tier 1: $event", event.guardHaltLatencyMs + event.mcpAbortLatencyMs <= 50)
            assertTrue("Tier 2: $event", event.withinLocalSla500Ms)
            assertEquals(1, segments)
            assertEquals(event, telemetry.stats.value.lastEvent)
        } finally { router.abortActiveDriverProcessesSync() }
    }

    @Test fun callerCancellationCannotSkipLocalCallbackOrTierThree() = runBlocking {
        val guard = HostSecurityGuard()
        val router = DeviceControlRouter()
        val server = LocalMcpServer(securityGuard = guard, deviceRouter = router)
        val telemetry = EmergencyStopTelemetry()
        val localDone = CompletableDeferred<Unit>()
        val releaseAcp = CompletableDeferred<Unit>()
        val stop = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            executeStopPipeline(System.nanoTime(), StopTriggerSource.NOTIFICATION, guard, server, router,
                telemetry, { localDone.complete(Unit) }) {
                check(localDone.isCompleted)
                releaseAcp.await()
                AcpStopOutcome.COOPERATIVE_CANCELLED
            }
        }
        assertTrue(guard.isHalted)
        stop.cancel()
        releaseAcp.complete(Unit)
        withTimeout(2000) { stop.join() }
        assertTrue(localDone.isCompleted)
        assertEquals(AcpStopOutcome.COOPERATIVE_CANCELLED, telemetry.stats.value.lastEvent?.acpOutcome)
    }

    @Test fun fastFailedDriverNeverCountsAsSuccessAndOtherDriversStillStop() = runBlocking {
        var remainingDriverCalls = 0
        var failedDriverCalls = 0
        fun transport(kill: () -> Int) = object : ShellCommandDriver.CommandTransport {
            override fun killActiveCommands() = kill()
            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long) = error("unexpected paste")
            override suspend fun execute(script: String, stdinBytes: ByteArray?, timeoutMs: Long, maxStdoutBytes: Int) =
                error("unexpected command")
        }
        val router = DeviceControlRouter(
            shizukuDriverOverride = ShizukuDriver(transportOverride = transport {
                failedDriverCalls++
                error("private command detail")
            }),
            rootDriverOverride = RootDriver(transportOverride = transport { ++remainingDriverCalls }),
        )
        val guard = HostSecurityGuard()
        val telemetry = EmergencyStopTelemetry()
        val result = executeStopPipeline(System.nanoTime(), StopTriggerSource.API, guard,
            LocalMcpServer(guard, router), router, telemetry, {}) { AcpStopOutcome.NO_ACTIVE_TURN }
        assertEquals(2, failedDriverCalls)
        assertEquals(2, remainingDriverCalls)
        assertTrue(result.totalLocalStopMs < 500)
        assertFalse(result.driverCancelSucceeded)
        assertTrue(result.driverCancelError!!.contains("IllegalStateException"))
        assertFalse(result.driverCancelError!!.contains("private command detail"))
        assertFalse(result.withinLocalSla500Ms)
        assertEquals(0L, telemetry.stats.value.slaPassCount)
    }

    @Test fun acpCancellationPreservesCooperativePeerAndKillsUnconfirmedPeers() = runBlocking {
        for ((mode, expected) in listOf(
            "cooperate" to AcpStopOutcome.COOPERATIVE_CANCELLED,
            "end_turn" to AcpStopOutcome.HARD_KILLED_UNCONFIRMED,
            "ignore" to AcpStopOutcome.HARD_KILLED_TIMEOUT,
            "ignore-stop" to AcpStopOutcome.HARD_KILLED_TIMEOUT,
            "ignore-fail" to AcpStopOutcome.HARD_KILLED_TIMEOUT,
        )) {
            val dir = Files.createTempDirectory("agy-stop").toFile()
            val paths = RuntimePaths.fromAppDataDir(dir, "/system/lib64")
            paths.agyBinary.parentFile!!.mkdirs()
            paths.agyBinary.writeText("test")
            paths.agyBinary.setExecutable(true)
            val marker = File(dir, "prompt-received")
            val store = InMemoryRuntimeSecretStore(preferredAuthMode = AgyAuthManager.AuthMode.GEMINI_API_KEY, geminiApiKey = "test")
            val processes = CopyOnWriteArrayList<Process>()
            val replay = File(dir, "unexpected-replay")
            val restartFailed = CompletableDeferred<Unit>()
            val controller = AcpSessionController(paths, ProotCommandBuilder(paths), store,
                AgyBinaryManager(paths, store, smokeTester = scriptSmokeTester(paths)), primaryAbiProvider = { "arm64-v8a" },
                processGroupStarter = {
                    if (processes.isNotEmpty() && mode == "ignore-fail") {
                        restartFailed.complete(Unit)
                        error("restart failed")
                    }
                    val promptMarker = if (processes.isEmpty()) marker else replay
                    ProcessGroupLauncher.startInNewProcessGroup(peer(mode.substringBefore('-'), promptMarker.path),
                        System.getenv(), dir).also { processes.add(it.process) }
                })
            try {
                assertEquals(AcpStopOutcome.NO_ACTIVE_TURN, controller.emergencyStopTurnAndProcess())
                val turn = async(Dispatchers.IO) { controller.sendPrompt("test") }
                withTimeout(5000) { while (!marker.exists()) delay(5) }
                val outcome = controller.emergencyStopTurnAndProcess(
                    timeoutMs = if (mode.startsWith("ignore")) 75 else 2000,
                    stopProcessAfterCooperativeCancel = mode == "ignore-stop",
                )
                assertEquals(mode, expected, outcome)
                turn.join()
                if (mode == "cooperate") {
                    assertTrue(processes.single().isAlive)
                    assertEquals(AcpStopOutcome.NO_ACTIVE_TURN, controller.emergencyStopTurnAndProcess(stopProcessAfterCooperativeCancel = true))
                } else if (mode == "ignore-fail") {
                    withTimeout(5000) {
                        restartFailed.await()
                        controller.repository.uiState.first { it.connectionState == SessionRepository.ConnectionState.DISCONNECTED }
                    }
                } else if (mode != "ignore-stop") {
                    withTimeout(5000) {
                        controller.repository.uiState.first { it.connectionState == SessionRepository.ConnectionState.READY }
                    }
                    assertEquals(2, processes.size)
                    assertTrue(processes.last().isAlive)
                    assertEquals(SessionRepository.TurnPhase.IDLE, controller.repository.currentSnapshot().turnPhase)
                    assertFalse(replay.exists())
                } else {
                    assertEquals(1, processes.size)
                    assertEquals(SessionRepository.ConnectionState.DISCONNECTED, controller.repository.currentSnapshot().connectionState)
                }
                assertTrue(processes.first().waitFor(2, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                controller.stopSessionAndProcessGroup()
                dir.deleteRecursively()
            }
        }
    }

    @Test fun boundedHistoryWithLifetimeSlaAndNearestRankPercentiles() {
        val telemetry = EmergencyStopTelemetry(20)
        for (i in 0L..20L) {
            val ms = if (i == 0L) 700L else i * 25
            telemetry.record(EmergencyStopMetrics(StopTriggerSource.API, i, 0,0,ms,ms,0,AcpStopOutcome.NO_ACTIVE_TURN))
        }
        with(telemetry.stats.value) {
            assertEquals(21L, totalTriggers); assertEquals(20L, slaPassCount)
            assertEquals(20.0/21, slaPassRate, 0.0001)
            assertEquals(20, recentEvents.size)
            assertEquals(250L, localStopP50Ms); assertEquals(475L, localStopP95Ms)
            assertEquals(700L, localStopMaxMs); assertTrue(lastEvent!!.withinLocalSla500Ms)
        }
    }
}
