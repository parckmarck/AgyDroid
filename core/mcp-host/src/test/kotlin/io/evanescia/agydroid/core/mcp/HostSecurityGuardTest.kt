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
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue("Emergency halt must trip in <= 50ms (was ${elapsedMs}ms)", elapsedMs <= 50L)
        val verdict = guard.evaluateToolCall("com.android.settings")
        assertTrue(verdict is HostSecurityGuard.GateVerdict.Denied)
    }
}
