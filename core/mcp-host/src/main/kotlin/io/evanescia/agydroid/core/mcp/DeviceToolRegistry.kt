package io.evanescia.agydroid.core.mcp

import android.view.KeyEvent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Declares MCP 2025-03-26 Streamable HTTP tool descriptors, JSON Schemas, and strict input
 * validators exposed by `LocalMcpServer`.
 */
object DeviceToolRegistry {
    const val TOOL_SCREENSHOT = "device_screenshot"
    const val TOOL_UI_TREE = "device_ui_tree"
    const val TOOL_TAP = "device_tap"
    const val TOOL_SWIPE = "device_swipe"
    const val TOOL_INPUT_TEXT = "device_input_text"
    const val TOOL_PRESS_KEY = "device_press_key"
    const val TOOL_LAUNCH_APP = "device_launch_app"

    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    @Serializable
    data class ToolSummary(
        val name: String,
        val description: String,
    )

    @Serializable
    data class ToolAnnotations(
        val title: String,
        val readOnlyHint: Boolean = false,
        val destructiveHint: Boolean = false,
        val idempotentHint: Boolean = false,
        val openWorldHint: Boolean = true,
    )

    @Serializable
    data class McpToolDescriptor(
        val name: String,
        val description: String,
        val inputSchema: JsonObject,
        val annotations: ToolAnnotations? = null,
    )

    enum class SafeNavigationKey(val wireName: String, val keyCode: Int) {
        BACK("BACK", KeyEvent.KEYCODE_BACK),
        HOME("HOME", KeyEvent.KEYCODE_HOME),
        RECENTS("RECENTS", KeyEvent.KEYCODE_APP_SWITCH),
        ENTER("ENTER", KeyEvent.KEYCODE_ENTER),
        DEL("DEL", KeyEvent.KEYCODE_DEL),
        FORWARD_DEL("FORWARD_DEL", KeyEvent.KEYCODE_FORWARD_DEL),
        TAB("TAB", KeyEvent.KEYCODE_TAB),
        ESCAPE("ESCAPE", KeyEvent.KEYCODE_ESCAPE),
        DPAD_UP("DPAD_UP", KeyEvent.KEYCODE_DPAD_UP),
        DPAD_DOWN("DPAD_DOWN", KeyEvent.KEYCODE_DPAD_DOWN),
        DPAD_LEFT("DPAD_LEFT", KeyEvent.KEYCODE_DPAD_LEFT),
        DPAD_RIGHT("DPAD_RIGHT", KeyEvent.KEYCODE_DPAD_RIGHT),
        DPAD_CENTER("DPAD_CENTER", KeyEvent.KEYCODE_DPAD_CENTER),
        MOVE_HOME("MOVE_HOME", KeyEvent.KEYCODE_MOVE_HOME),
        MOVE_END("MOVE_END", KeyEvent.KEYCODE_MOVE_END),
        PAGE_UP("PAGE_UP", KeyEvent.KEYCODE_PAGE_UP),
        PAGE_DOWN("PAGE_DOWN", KeyEvent.KEYCODE_PAGE_DOWN),
        ;

        companion object {
            fun fromWireName(raw: String): SafeNavigationKey? {
                val normalized = raw.trim().uppercase(Locale.ROOT)
                    .removePrefix("KEYCODE_")
                return entries.firstOrNull { it.wireName == normalized }
            }
        }
    }

    val toolDescriptors: List<McpToolDescriptor> = listOf(
        McpToolDescriptor(
            name = TOOL_SCREENSHOT,
            description = "Capture downscaled in-memory WebP screen frame (long edge <= 1280px, never written to disk) and return viewport dimensions (`scaledWidth` x `scaledHeight`) used by `device_tap` and `device_swipe`.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "maxLongEdgePx",
                            buildJsonObject {
                                put("type", "integer")
                                put("minimum", 320)
                                put("maximum", 1280)
                                put("default", 1280)
                                put("description", "Maximum long edge in pixels (320..1280, default 1280).")
                            },
                        )
                    },
                )
                put("additionalProperties", false)
            },
            annotations = ToolAnnotations(
                title = "Capture Screen (In-Memory WebP)",
                readOnlyHint = true,
                idempotentHint = true,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_UI_TREE,
            description = "Dump active window accessibility UI hierarchy XML in memory (never written to disk) with password values redacted and scaled/physical display viewport metadata attached.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "compact",
                            buildJsonObject {
                                put("type", "boolean")
                                put("default", true)
                                put("description", "Use compressed layout hierarchy dump to reduce token footprint.")
                            },
                        )
                    },
                )
                put("additionalProperties", false)
            },
            annotations = ToolAnnotations(
                title = "Dump Active Window UI Tree",
                readOnlyHint = true,
                idempotentHint = true,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_TAP,
            description = "Tap screen coordinates. By default (`coordinateSpace = 'scaled'`), `(x, y)` are in the latest `device_screenshot` scaled viewport (`scaledWidth` x `scaledHeight`) and are inverse-mapped to physical display pixels automatically.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "x",
                            buildJsonObject {
                                put("type", "integer")
                                put("minimum", 0)
                                put("description", "Horizontal X coordinate.")
                            },
                        )
                        put(
                            "y",
                            buildJsonObject {
                                put("type", "integer")
                                put("minimum", 0)
                                put("description", "Vertical Y coordinate.")
                            },
                        )
                        put(
                            "coordinateSpace",
                            buildJsonObject {
                                put("type", "string")
                                put("enum", stringArray("scaled", "physical"))
                                put("default", "scaled")
                                put("description", "'scaled' (default, matches device_screenshot) or 'physical' (matches raw uiautomator bounds).")
                            },
                        )
                        put(
                            "longPressMs",
                            buildJsonObject {
                                put("type", "integer")
                                put("minimum", 0)
                                put("maximum", 5000)
                                put("default", 0)
                                put("description", "Optional hold duration in milliseconds (0 for normal tap, >=300 for long press).")
                            },
                        )
                    },
                )
                put("required", stringArray("x", "y"))
                put("additionalProperties", false)
            },
            annotations = ToolAnnotations(
                title = "Tap Screen Coordinates",
                readOnlyHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_SWIPE,
            description = "Perform a cancellable swipe/scroll gesture from `(startX, startY)` to `(endX, endY)`. Coordinates default to the `device_screenshot` scaled viewport.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("startX", intCoordProp("Start X coordinate."))
                        put("startY", intCoordProp("Start Y coordinate."))
                        put("endX", intCoordProp("End X coordinate."))
                        put("endY", intCoordProp("End Y coordinate."))
                        put(
                            "durationMs",
                            buildJsonObject {
                                put("type", "integer")
                                put("minimum", 50)
                                put("maximum", 5000)
                                put("default", 350)
                                put("description", "Swipe duration in milliseconds (50..5000, default 350).")
                            },
                        )
                        put(
                            "coordinateSpace",
                            buildJsonObject {
                                put("type", "string")
                                put("enum", stringArray("scaled", "physical"))
                                put("default", "scaled")
                            },
                        )
                    },
                )
                put("required", stringArray("startX", "startY", "endX", "endY"))
                put("additionalProperties", false)
            },
            annotations = ToolAnnotations(
                title = "Swipe / Scroll Gesture",
                readOnlyHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_INPUT_TEXT,
            description = "Input ASCII or Unicode/Chinese text into the currently focused non-sensitive field. Automatically refuses if the focused element is a password input (`password=true`).",
            inputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "text",
                            buildJsonObject {
                                put("type", "string")
                                put("minLength", 1)
                                put("maxLength", 4096)
                                put("description", "Text to enter (supports English, Chinese/CJK, symbols, and Unicode).")
                            },
                        )
                        put(
                            "pressEnter",
                            buildJsonObject {
                                put("type", "boolean")
                                put("default", false)
                                put("description", "Send ENTER key after inserting text.")
                            },
                        )
                    },
                )
                put("required", stringArray("text"))
                put("additionalProperties", false)
            },
            annotations = ToolAnnotations(
                title = "Input Text Into Focused Field",
                readOnlyHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_PRESS_KEY,
            description = "Send a standard navigation or editing Android key event (`BACK`, `HOME`, `RECENTS`, `ENTER`, `DEL`, `DPAD_*`, etc.). Hardware power/sleep keys are prohibited.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "key",
                            buildJsonObject {
                                put("type", "string")
                                put("enum", JsonArray(SafeNavigationKey.entries.map { JsonPrimitive(it.wireName) }))
                                put("description", "Allowed Android navigation/editing key name.")
                            },
                        )
                    },
                )
                put("required", stringArray("key"))
                put("additionalProperties", false)
            },
            annotations = ToolAnnotations(
                title = "Send Navigation Key",
                readOnlyHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_LAUNCH_APP,
            description = "Launch a non-blacklisted application by its Android `packageName` (`io.evanescia.agydroid`, permission controllers, root/Shizuku managers, and payment/password apps are strictly blocked).",
            inputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "packageName",
                            buildJsonObject {
                                put("type", "string")
                                put("description", "Target Android applicationId (e.g., 'com.android.settings' or 'com.android.chrome').")
                            },
                        )
                    },
                )
                put("required", stringArray("packageName"))
                put("additionalProperties", false)
            },
            annotations = ToolAnnotations(
                title = "Launch Application",
                readOnlyHint = false,
            ),
        ),
    )

    val defaultTools: List<ToolSummary> = toolDescriptors.map {
        ToolSummary(name = it.name, description = it.description)
    }

    fun isReadOnlyObservationTool(toolName: String): Boolean =
        toolName == TOOL_SCREENSHOT || toolName == TOOL_UI_TREE

    fun isValidAndroidPackageName(packageName: String): Boolean =
        packageName.length in 3..160 && PACKAGE_NAME_REGEX.matches(packageName)

    private fun intCoordProp(description: String): JsonObject = buildJsonObject {
        put("type", "integer")
        put("minimum", 0)
        put("description", description)
    }

    private fun stringArray(vararg items: String): JsonArray = buildJsonArray {
        items.forEach { add(JsonPrimitive(it)) }
    }
}
