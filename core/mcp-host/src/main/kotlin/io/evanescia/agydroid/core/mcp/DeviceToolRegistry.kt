package io.evanescia.agydroid.core.mcp

import kotlinx.serialization.Serializable

/**
 * Declares MCP tool descriptors exposed by `LocalMcpServer` (MCP 2025-03-26 Streamable HTTP).
 */
object DeviceToolRegistry {
    @Serializable
    data class ToolSummary(
        val name: String,
        val description: String,
    )

    val defaultTools: List<ToolSummary> = listOf(
        ToolSummary("device_screenshot", "Capture downscaled in-memory WebP screen frame"),
        ToolSummary("device_ui_tree", "Dump active window accessibility hierarchy"),
        ToolSummary("device_tap", "Tap coordinates mapped from scaled viewport"),
        ToolSummary("device_swipe", "Perform cancellable segmented swipe gesture"),
        ToolSummary("device_input_text", "Input text into focused non-sensitive field"),
        ToolSummary("device_press_key", "Send standard navigation key event"),
        ToolSummary("device_launch_app", "Launch non-blacklisted package"),
    )
}
