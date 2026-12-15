package io.evanescia.agydroid.app

import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.InitializeParams
import io.evanescia.agydroid.core.mcp.DeviceToolRegistry
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBaselineTest {
    @Test
    fun `locks package identity and serializes cross-module models`() {
        assertEquals("io.evanescia.agydroid", HostSecurityGuard.SELF_PACKAGE)
        assertTrue(HostSecurityGuard().isPackageBlocked("io.evanescia.agydroid"))

        val initJson = AcpJson.encodeToString(InitializeParams.serializer(), InitializeParams())
        val roundTrip = AcpJson.decodeFromString(InitializeParams.serializer(), initJson)
        assertEquals(1, roundTrip.protocolVersion)
        assertEquals("1.0.0", roundTrip.clientInfo.version)
        assertFalse(roundTrip.clientCapabilities.terminal)

        val toolsJson = AcpJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(DeviceToolRegistry.ToolSummary.serializer()),
            DeviceToolRegistry.defaultTools,
        )
        assertTrue(toolsJson.contains("device_screenshot"))
    }
}
