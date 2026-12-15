package io.evanescia.agydroid.core.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostSecurityGuardTest {
    @Test
    fun `rejects requests when V2 authorization is disabled or foreground is protected`() {
        val guard = HostSecurityGuard(maxStepsPerTurn = 3)

        val unauth = guard.evaluateToolCall("com.android.chrome")
        assertTrue(unauth is HostSecurityGuard.GateVerdict.Denied)

        guard.setDeviceControlAuthorized(true)

        val selfAttempt = guard.evaluateToolCall("io.evanescia.agydroid")
        assertTrue("Must block clicking AgyDroid itself", selfAttempt is HostSecurityGuard.GateVerdict.Denied)

        val permAttempt = guard.evaluateToolCall("com.android.permissioncontroller")
        assertTrue(permAttempt is HostSecurityGuard.GateVerdict.Denied)
        assertTrue(guard.verifyInFlightWindowState(
            toolName = DeviceToolRegistry.TOOL_SCREENSHOT,
            expectedTurnId = null,
            foregroundPackages = listOf("com.android.settings"),
            additionalWindowDescriptors = listOf("com.android.settings/.DeviceAdminAdd"),
            requireActiveTurn = false,
        ) is HostSecurityGuard.GateVerdict.Denied)

        assertEquals(HostSecurityGuard.GateVerdict.Allowed, guard.evaluateToolCall("com.android.chrome"))
        assertEquals(HostSecurityGuard.GateVerdict.Allowed, guard.evaluateToolCall("com.android.chrome"))
        assertEquals(HostSecurityGuard.GateVerdict.Allowed, guard.evaluateToolCall("com.android.chrome"))

        val overLimit = guard.evaluateToolCall("com.android.chrome")
        assertTrue(overLimit is HostSecurityGuard.GateVerdict.Denied)
    }

    @Test
    fun `emergency halt trips in under 50ms and blocks subsequent tool calls`() {
        val guard = HostSecurityGuard()
        guard.setDeviceControlAuthorized(true)

        val startNs = System.nanoTime()
        guard.triggerEmergencyHalt()
        val verdict = guard.evaluateToolCall("com.android.settings")
        val elapsedNs = System.nanoTime() - startNs
        assertTrue(verdict is HostSecurityGuard.GateVerdict.Denied)
        assertTrue("Emergency halt and denial must take < 50ms (was ${elapsedNs}ns)", elapsedNs < 50_000_000L)
    }
}
