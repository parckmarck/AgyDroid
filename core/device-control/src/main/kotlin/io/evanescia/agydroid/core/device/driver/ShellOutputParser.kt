package io.evanescia.agydroid.core.device.driver

import io.evanescia.agydroid.core.device.DeviceController
import io.evanescia.agydroid.core.device.DisplayScaler

/**
 * Pure Kotlin parsers & sanitizers for `dumpsys window displays`, `wm size`, and `uiautomator dump`
 * XML hierarchies across AOSP and OEM ROMs (ColorOS, MIUI, OneUI, OriginOS).
 * 100% JVM unit-testable without Android framework dependencies.
 */
object ShellOutputParser {
    private val CUR_SIZE_REGEX = Regex("""\bcur=(\d+)x(\d+)\b""")
    private val APP_SIZE_REGEX = Regex("""\bapp=(\d+)x(\d+)\b""")
    private val INIT_SIZE_REGEX = Regex("""\binit=(\d+)x(\d+)\b""")
    private val OVERRIDE_SIZE_REGEX = Regex("""Override size:\s*(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
    private val PHYSICAL_SIZE_REGEX = Regex("""Physical size:\s*(\d+)x(\d+)""", RegexOption.IGNORE_CASE)

    private val ROTATION_ENUM_REGEX = Regex("""ROTATION_(0|90|180|270)\b""")
    private val ROTATION_INT_REGEX = Regex("""\bmCurrentRotation=([0-3])\b|\brotation=([0-3])\b""")

    private val CURRENT_FOCUS_LINE_REGEX = Regex("""mCurrentFocus=Window\{([^}]*)\}""")
    private val FOCUSED_APP_REGEX = Regex(
        """(?:mFocusedApp|topResumedActivity|mResumedActivity|ResumedActivity:?)\s*=?\s*ActivityRecord\{[^}]*?\s([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+)/[^}]*\}""",
    )
    private val WINDOW_COMPONENT_PKG_REGEX = Regex(
        """\b([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+)/[^\s}]+""",
    )
    private val WINDOW_BLOCK_HEADER_REGEX = Regex("""(?m)^\s*Window\s+#(\d+)\s+Window\{([^}]*)\}:""")
    private val WINDOW_PACKAGE_ATTR_REGEX = Regex("""\bpackage=([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+)\b""")
    private val WINDOW_TYPE_REGEX = Regex("""\bty=([A-Z0-9_]+|\d+)\b""")
    private val FRAME_RECT_REGEX = Regex("""\b(?:mFrame|frame)=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
    private val SURFACE_RECT_REGEX = Regex("""\bsurface=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
    private val SHOWN_FRAME_FLOAT_REGEX = Regex("""Shown frame:\s*\[(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)\]\[(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)\]""")
    private val TOUCHABLE_REGION_LINE_REGEX = Regex("""touchable region=([^\r\n]+)""")
    private val MULTI_WINDOW_MODE_REGEX = Regex(
        """\bwindowingMode=(?:split-screen-primary|split-screen-secondary|multi-window|freeform|pinned|[23456])\b|\binMultiWindowMode=true\b""",
        RegexOption.IGNORE_CASE,
    )

    private val NODE_TAG_REGEX = Regex("""<node\b[^>]*>""")
    private val XML_ATTRIBUTE = Regex("""([\w:-]+)=("[^"]*"|'[^']*')""")
    private val BOUNDS_ATTR_REGEX = Regex("""\bbounds="\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]"""")
    private val PASSWORD_VALUE_ATTR = Regex("""\b(text|content-desc|hint)="[^"]*"""")
    private val PACKAGE_ATTR_REGEX = Regex("""\bpackage="([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+)"""")
    private val CLASS_ATTR_REGEX = Regex("""\bclass="([^"]*)"""")
    private val EDITABLE_ATTR_REGEX = Regex("""\beditable="(true|false)"""")
    private val ENABLED_ATTR_REGEX = Regex("""\benabled="(true|false)"""")
    private val HIERARCHY_OPEN_REGEX = Regex("""<hierarchy\b([^>]*)>""")

    data class SanitizedUiTree(
        val xml: String,
        val hasFocusedNode: Boolean,
        val hasFocusedEditableField: Boolean,
        val hasFocusedPasswordField: Boolean,
        val detectedPackage: String?,
        val allPackages: Set<String>,
        val maxBoundsRight: Int,
        val maxBoundsBottom: Int,
        val rootPackage: String? = detectedPackage,
        val passwordBounds: List<DeviceController.WindowBounds> = emptyList(),
    )

    fun parseForegroundWindowSnapshot(
        dumpsysWindowOutput: String,
        wmSizeFallbackOutput: String = "",
    ): DeviceController.ForegroundWindowSnapshot {
        val focusMatch = CURRENT_FOCUS_LINE_REGEX.findAll(dumpsysWindowOutput).lastOrNull()
        val rawFocusInside = focusMatch?.groupValues?.getOrNull(1)?.trim()
        val windowDescriptor = focusMatch?.value

        val focusedWindowPkg = rawFocusInside?.let { resolvePackageFromWindowTokenContent(it) }
        val focusHashToken = rawFocusInside?.substringBefore(' ')?.trim()?.takeIf { it.isNotEmpty() }

        val allActivityMatches = FOCUSED_APP_REGEX.findAll(dumpsysWindowOutput).toList()
        val focusedAppMatch = allActivityMatches.lastOrNull { it.value.startsWith("mFocusedApp=") }
            ?: allActivityMatches.lastOrNull { it.value.startsWith("topResumedActivity=") }
            ?: allActivityMatches.lastOrNull()
        val resumedAppPkg = focusedAppMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
        val resumedActivityDescriptor = focusedAppMatch?.value?.trim()
        val allResumedActivityPackages = allActivityMatches
            .mapNotNull { it.groupValues.getOrNull(1)?.trim()?.takeIf { pkg -> pkg.isNotEmpty() } }
            .distinct()

        val rotationDeg = parseRotationDegrees(dumpsysWindowOutput)
        val (width, height) = parseLogicalDisplayDimensions(
            dumpsysWindowOutput = dumpsysWindowOutput,
            wmSizeOutput = wmSizeFallbackOutput,
            rotationDegrees = rotationDeg,
        )

        val hasWindowInventory = WINDOW_BLOCK_HEADER_REGEX.containsMatchIn(dumpsysWindowOutput)
        val parsedWindows = parseVisibleWindowsInZOrder(
            dumpsysOutput = dumpsysWindowOutput,
            focusedHashToken = focusHashToken,
            displayWidth = width,
            displayHeight = height,
        )

        val focusedWinEntry = parsedWindows.singleOrNull { it.isFocused }

        val focusedIdx = if (focusedWinEntry != null) parsedWindows.indexOf(focusedWinEntry) else -1
        val upperNonDecorWindows = if (focusedIdx > 0) {
            parsedWindows.subList(0, focusedIdx).filter { upper ->
                !upper.isSystemDecor && upper.windowToken != focusedWinEntry?.windowToken
            }
        } else {
            emptyList()
        }

        val targetBounds = focusedWinEntry?.bounds
        val emergencyBalls = upperNonDecorWindows.filter { it.isEmergencyBallAbove(focusedWinEntry) }.toSet()
        // Touchable higher-Z windows intercept touch input (`tap` / `swipe`)
        val touchOccludingBounds = upperNonDecorWindows
            .filter { upper ->
                upper in emergencyBalls || (upper.isTouchable &&
                    upper.bounds != null &&
                    upper.bounds.isValid &&
                    (targetBounds == null || upper.bounds.intersects(targetBounds)))
            }
            .mapNotNull { it.bounds }

        // ALL visible higher-Z non-decor windows — INCLUDING `FLAG_NOT_TOUCHABLE` overlays —
        // paint visible pixels over the focused window and MUST be masked in screenshots!
        val visualOccludingBounds = upperNonDecorWindows
            .filter { upper ->
                upper in emergencyBalls || (upper.bounds != null &&
                    upper.bounds.isValid &&
                    (targetBounds == null || upper.bounds.intersects(targetBounds)))
            }
            .mapNotNull { it.bounds }

        val hasUnboundedUpperOverlay = upperNonDecorWindows.any { it.bounds == null || !it.bounds.isValid }

        val nonDecorVisibleWindows = parsedWindows.filter { !it.isSystemDecor }
        val visibleAppPackages = nonDecorVisibleWindows
            .filterNot { it in emergencyBalls }
            .mapNotNull { it.packageName?.takeIf { pkg -> pkg.isNotEmpty() } }
            .distinct()

        val coVisiblePackages = buildList {
            addAll(allResumedActivityPackages)
            addAll(visibleAppPackages)
            // Also include any visible system/decor window whose package is NOT benign AOSP systemui/android
            for (win in parsedWindows) {
                if (win in emergencyBalls) continue
                val pkg = win.packageName
                if (!pkg.isNullOrEmpty() && pkg != "android" && pkg != "com.android.systemui") {
                    add(pkg)
                }
            }
        }.distinct()

        val distinctAppWindowPackages = nonDecorVisibleWindows
            .filter { it.isApplicationWindow }
            .mapNotNull { it.packageName }
            .distinct()

        val hasExplicitMultiWindowMarker = detectVisibleMultiWindowMode(dumpsysWindowOutput, nonDecorVisibleWindows)
        val isMultiWindow = hasExplicitMultiWindowMarker ||
            allResumedActivityPackages.size > 1 ||
            distinctAppWindowPackages.size > 1 ||
            (focusedWinEntry?.bounds != null && width != null && height != null &&
                isPartialMultiWindowFrame(focusedWinEntry.bounds, width, height))

        val hasUnverifiedCoVisible = hasUnboundedUpperOverlay ||
            nonDecorVisibleWindows.any { win ->
                win.packageName.isNullOrBlank() || (isMultiWindow && win.bounds == null)
            } || (isMultiWindow && focusedWinEntry?.bounds == null)

        val anyVisibleFlagSecure = detectActiveWindowFlagSecure(dumpsysWindowOutput, rawFocusInside) ||
            nonDecorVisibleWindows.any { it.isFlagSecure }

        return DeviceController.ForegroundWindowSnapshot(
            focusedWindowPackage = focusedWindowPkg ?: focusedWinEntry?.packageName,
            resumedActivityPackage = resumedAppPkg,
            windowDescriptor = windowDescriptor,
            resumedActivityDescriptor = resumedActivityDescriptor,
            logicalWidth = width,
            logicalHeight = height,
            rotationDegrees = rotationDeg,
            isFlagSecure = anyVisibleFlagSecure,
            focusedWindowBounds = focusedWinEntry?.bounds,
            occludingWindowBounds = touchOccludingBounds,
            visualOccludingWindowBounds = visualOccludingBounds,
            coVisiblePackages = coVisiblePackages,
            visibleWindows = nonDecorVisibleWindows,
            isMultiWindowOrSplitScreen = isMultiWindow,
            hasUnverifiedCoVisibleWindow = hasUnverifiedCoVisible,
            hasWindowInventory = hasWindowInventory && focusedWinEntry != null,
        )
    }

    fun parseRotationDegrees(dumpsysOutput: String): Int {
        ROTATION_ENUM_REGEX.find(dumpsysOutput)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it
        }
        val intMatch = ROTATION_INT_REGEX.find(dumpsysOutput)
        val rotIndex = (intMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
            ?: intMatch?.groupValues?.getOrNull(2)?.takeIf { it.isNotEmpty() })?.toIntOrNull()
        return when (rotIndex) {
            1 -> 90
            2 -> 180
            3 -> 270
            else -> 0
        }
    }

    fun parseLogicalDisplayDimensions(
        dumpsysWindowOutput: String,
        wmSizeOutput: String = "",
        rotationDegrees: Int = 0,
    ): Pair<Int?, Int?> {
        CUR_SIZE_REGEX.find(dumpsysWindowOutput)?.let { m ->
            val w = m.groupValues[1].toIntOrNull()
            val h = m.groupValues[2].toIntOrNull()
            if (w != null && h != null && w > 0 && h > 0) return w to h
        }
        APP_SIZE_REGEX.find(dumpsysWindowOutput)?.let { m ->
            val w = m.groupValues[1].toIntOrNull()
            val h = m.groupValues[2].toIntOrNull()
            if (w != null && h != null && w > 0 && h > 0) return w to h
        }

        val unrotated = OVERRIDE_SIZE_REGEX.find(wmSizeOutput)
            ?: PHYSICAL_SIZE_REGEX.find(wmSizeOutput)
            ?: INIT_SIZE_REGEX.find(dumpsysWindowOutput)

        if (unrotated != null) {
            val baseW = unrotated.groupValues[1].toIntOrNull()
            val baseH = unrotated.groupValues[2].toIntOrNull()
            if (baseW != null && baseH != null && baseW > 0 && baseH > 0) {
                return if (rotationDegrees == 90 || rotationDegrees == 270) {
                    baseH to baseW
                } else {
                    baseW to baseH
                }
            }
        }
        return null to null
    }

    private fun resolvePackageFromWindowTokenContent(inside: String): String? {
        WINDOW_COMPONENT_PKG_REGEX.find(inside)?.groupValues?.getOrNull(1)?.let { return it }
        return when {
            inside.contains("NotificationShade", ignoreCase = true) ||
                inside.contains("StatusBar", ignoreCase = true) ||
                inside.contains("NavigationBar", ignoreCase = true) ||
                inside.contains("Keyguard", ignoreCase = true) ||
                inside.contains("Bouncer", ignoreCase = true) ||
                inside.contains("ScreenDecorOverlay", ignoreCase = true) ||
                inside.contains("Biometric", ignoreCase = true) -> "com.android.systemui"
            else -> null
        }
    }

    private fun isPartialMultiWindowFrame(
        bounds: DeviceController.WindowBounds,
        displayWidth: Int,
        displayHeight: Int,
    ): Boolean {
        if (displayWidth <= 0 || displayHeight <= 0 || !bounds.isValid) return false
        // Allow up to 18% inset margin for standard status/navigation/cutout bars on single full-screen apps;
        // anything narrower than 85% width or shorter than 80% height is a split-screen / freeform / dialog window.
        val widthRatio = bounds.width.toDouble() / displayWidth.toDouble()
        val heightRatio = bounds.height.toDouble() / displayHeight.toDouble()
        return widthRatio < 0.85 || heightRatio < 0.80
    }

    private fun detectVisibleMultiWindowMode(
        dumpsysOutput: String,
        nonDecorVisibleWindows: List<DeviceController.VisibleWindowInfo>,
    ): Boolean {
        if (nonDecorVisibleWindows.any {
                it.windowDescriptor.contains("DockedStackDivider", ignoreCase = true) ||
                    it.windowDescriptor.contains("SplitScreen", ignoreCase = true)
            }
        ) {
            return true
        }
        val headers = WINDOW_BLOCK_HEADER_REGEX.findAll(dumpsysOutput).toList()
        if (headers.isEmpty()) {
            return MULTI_WINDOW_MODE_REGEX.containsMatchIn(dumpsysOutput)
        }
        // Check active visible window blocks for multi-window mode flags
        for (i in headers.indices) {
            val start = headers[i].range.first
            val end = if (i + 1 < headers.size) headers[i + 1].range.first else dumpsysOutput.length
            val block = dumpsysOutput.substring(start, end)
            if (isWindowBlockVisibleOnScreen(block) && MULTI_WINDOW_MODE_REGEX.containsMatchIn(block)) {
                return true
            }
        }
        return false
    }

    private fun isWindowBlockVisibleOnScreen(block: String): Boolean {
        if (block.contains("isVisible=false") ||
            block.contains("isOnScreen=false") ||
            block.contains("mHasSurface=false") ||
            block.contains("mViewVisibility=0x4") ||
            block.contains("mViewVisibility=0x8") ||
            block.contains("mDestroying=true") ||
            block.contains("mAnimatingExit=true")
        ) {
            return false
        }
        return block.contains("isOnScreen=true") ||
            block.contains("isVisible=true") ||
            block.contains("mHasSurface=true")
    }

    private fun isCollapsedZeroAreaInputMethod(block: String, windowType: String): Boolean {
        if (!windowType.equals("INPUT_METHOD", ignoreCase = true) && windowType != "2011") {
            return false
        }
        if (block.contains("LAYOUT_NO_LIMITS") || block.contains("FLAG_SECURE")) {
            return false
        }
        val frame = FRAME_RECT_REGEX.find(block) ?: return false
        val fl = frame.groupValues[1].toIntOrNull() ?: return false
        val ft = frame.groupValues[2].toIntOrNull() ?: return false
        val fr = frame.groupValues[3].toIntOrNull() ?: return false
        val fb = frame.groupValues[4].toIntOrNull() ?: return false
        if (fr < fl || fb < ft || (fr > fl && fb > ft)) return false

        SHOWN_FRAME_FLOAT_REGEX.find(block)?.let { sm ->
            val sl = sm.groupValues[1].toDoubleOrNull() ?: return false
            val st = sm.groupValues[2].toDoubleOrNull() ?: return false
            val sr = sm.groupValues[3].toDoubleOrNull() ?: return false
            val sb = sm.groupValues[4].toDoubleOrNull() ?: return false
            if (sr < sl || sb < st || (sr > sl && sb > st)) return false
        }
        SURFACE_RECT_REGEX.find(block)?.let { surf ->
            val sl = surf.groupValues[1].toIntOrNull() ?: return false
            val st = surf.groupValues[2].toIntOrNull() ?: return false
            val sr = surf.groupValues[3].toIntOrNull() ?: return false
            val sb = surf.groupValues[4].toIntOrNull() ?: return false
            if (sr < sl || sb < st || (sr > sl && sb > st)) return false
        }
        TOUCHABLE_REGION_LINE_REGEX.find(block)?.let { tr ->
            if (tr.groupValues[1].trim() != "SkRegion()") return false
        }
        return true
    }

    private fun parseWindowFrameBounds(
        block: String,
        displayWidth: Int?,
        displayHeight: Int?,
    ): DeviceController.WindowBounds? {
        val m = FRAME_RECT_REGEX.find(block)
        val rawBounds = if (m != null) {
            val l = m.groupValues[1].toIntOrNull()
            val t = m.groupValues[2].toIntOrNull()
            val r = m.groupValues[3].toIntOrNull()
            val b = m.groupValues[4].toIntOrNull()
            if (l != null && t != null && r != null && b != null) {
                DeviceController.WindowBounds(l, t, r, b)
            } else {
                null
            }
        } else {
            SHOWN_FRAME_FLOAT_REGEX.find(block)?.let { sm ->
                val l = sm.groupValues[1].toDoubleOrNull()?.toInt()
                val t = sm.groupValues[2].toDoubleOrNull()?.toInt()
                val r = sm.groupValues[3].toDoubleOrNull()?.toInt()
                val b = sm.groupValues[4].toDoubleOrNull()?.toInt()
                if (l != null && t != null && r != null && b != null) {
                    DeviceController.WindowBounds(l, t, r, b)
                } else {
                    null
                }
            }
        }
        if (rawBounds == null || !rawBounds.isValid) return null
        return if (displayWidth != null && displayHeight != null && displayWidth > 0 && displayHeight > 0) {
            rawBounds.clampTo(displayWidth, displayHeight).takeIf { it.isValid }
        } else {
            rawBounds
        }
    }

    private fun parseVisibleWindowsInZOrder(
        dumpsysOutput: String,
        focusedHashToken: String?,
        displayWidth: Int?,
        displayHeight: Int?,
    ): List<DeviceController.VisibleWindowInfo> {
        val headers = WINDOW_BLOCK_HEADER_REGEX.findAll(dumpsysOutput).toList()
        if (headers.isEmpty()) return emptyList()

        val result = ArrayList<DeviceController.VisibleWindowInfo>(headers.size)
        for (i in headers.indices) {
            val headerMatch = headers[i]
            val insideToken = headerMatch.groupValues[2].trim()
            val hashToken = insideToken.substringBefore(' ').trim()
            val blockStart = headerMatch.range.first
            val blockEnd = if (i + 1 < headers.size) {
                headers[i + 1].range.first
            } else {
                (blockStart + 4000).coerceAtMost(dumpsysOutput.length)
            }
            val block = dumpsysOutput.substring(blockStart, blockEnd)
            val isFocused = focusedHashToken != null && hashToken == focusedHashToken

            if (!isFocused && !isWindowBlockVisibleOnScreen(block)) {
                continue
            }

            val windowType = WINDOW_TYPE_REGEX.find(block)?.groupValues?.getOrNull(1).orEmpty()
            val owner = WINDOW_PACKAGE_ATTR_REGEX.find(block)?.groupValues?.getOrNull(1)
            val descriptorPackage = resolvePackageFromWindowTokenContent(insideToken)
            val hostWindow = owner == "io.evanescia.agydroid" || descriptorPackage == "io.evanescia.agydroid"
            if (!hostWindow && !isFocused && windowType in setOf("WALLPAPER", "2013")) {
                continue
            }
            if (!hostWindow && !isFocused && isCollapsedZeroAreaInputMethod(block, windowType)) {
                continue
            }

            val pkg = (if (hostWindow) "io.evanescia.agydroid" else owner ?: descriptorPackage)
                ?: when {
                    windowType.equals("INPUT_METHOD", ignoreCase = true) ||
                        windowType == "2011" ||
                        insideToken.contains("InputMethod", ignoreCase = true) ->
                        WINDOW_PACKAGE_ATTR_REGEX.find(block)?.groupValues?.getOrNull(1) ?: "android.inputmethod"
                    else -> null
                }

            val notTouchable = block.contains("FLAG_NOT_TOUCHABLE")
            val isPassiveSystemChrome = !isFocused && isPassiveSystemDecorWindow(
                insideToken = insideToken,
                windowType = windowType,
                packageName = pkg,
            )
            val isAppWin = windowType in setOf("1", "2", "3", "4", "BASE_APPLICATION", "APPLICATION", "APPLICATION_STARTING", "DRAWN_APPLICATION") ||
                (!isPassiveSystemChrome && windowType.isEmpty() && insideToken.contains('/'))

            val bounds = parseWindowFrameBounds(block, displayWidth, displayHeight)
            val flagSecure = block.contains("FLAG_SECURE")

            result.add(
                DeviceController.VisibleWindowInfo(
                    windowToken = hashToken,
                    packageName = pkg,
                    windowDescriptor = "Window{$insideToken}",
                    bounds = bounds,
                    isFocused = isFocused,
                    isFlagSecure = flagSecure,
                    isSystemDecor = isPassiveSystemChrome,
                    isTouchable = !notTouchable,
                    isApplicationWindow = isAppWin && !insideToken.contains("Splash Screen", ignoreCase = true) &&
                        !insideToken.contains("Starting ", ignoreCase = true),
                    isOverlayWindow = windowType in setOf("APPLICATION_OVERLAY", "2038", "ACCESSIBILITY_OVERLAY", "2032"),
                    windowTitle = insideToken.substringAfter(' ', "").substringAfter(' ', ""),
                ),
            )
        }
        return result
    }

    private fun isPassiveSystemDecorWindow(
        insideToken: String,
        windowType: String,
        packageName: String?,
    ): Boolean {
        val lower = insideToken.lowercase()
        // Never treat security dialogs, notification shade, keyguard, bouncer, or permission UI as passive decor!
        if (lower.contains("notificationshade") ||
            lower.contains("keyguard") ||
            lower.contains("bouncer") ||
            lower.contains("biometric") ||
            lower.contains("permission") ||
            lower.contains("packageinstaller") ||
            lower.contains("vpndialog") ||
            lower.contains("systemuidialog")
        ) {
            return false
        }
        return (packageName == null || packageName == "android" || packageName == "com.android.systemui") &&
            windowType in setOf("STATUS_BAR", "NAVIGATION_BAR", "2000", "2019")
    }

    private fun detectActiveWindowFlagSecure(
        dumpsysOutput: String,
        focusedWindowTokenDesc: String?,
    ): Boolean {
        if (focusedWindowTokenDesc.isNullOrBlank()) return false
        val windowHashToken = focusedWindowTokenDesc.substringBefore(' ').trim()
        if (windowHashToken.isEmpty()) return false
        val marker = "Window{$windowHashToken"
        var searchFrom = 0
        while (true) {
            val pos = dumpsysOutput.indexOf(marker, searchFrom)
            if (pos < 0) break
            val lineStart = dumpsysOutput.lastIndexOf('\n', pos).let { if (it < 0) 0 else it + 1 }
            val linePrefix = dumpsysOutput.substring(lineStart, pos)
            if (!linePrefix.contains("mCurrentFocus=")) {
                val blockEnd = dumpsysOutput.indexOf("\n  Window #", pos + marker.length)
                    .let { if (it < 0) (pos + 2400).coerceAtMost(dumpsysOutput.length) else it }
                val windowBlock = dumpsysOutput.substring(pos, blockEnd)
                if (windowBlock.contains("FLAG_SECURE")) {
                    return true
                }
            }
            searchFrom = pos + marker.length
        }
        return false
    }

    /**
     * Positively determines whether a `<node ...>` tag represents an enabled, non-password editable text input
     * control (e.g., `android.widget.EditText`, `AutoCompleteTextView`, `SearchAutoComplete`, Jetpack Compose /
     * WebView `EditText` semantics, or explicit `editable="true"`). Ordinary focused widgets (`Button`, `TextView`,
     * unclassified `<node focused="true">`) return `false`.
     */
    internal fun isConfirmedEditableNodeTag(nodeTag: String): Boolean {
        if (!nodeTag.contains("""focused="true"""")) return false
        if (nodeTag.contains("""password="true"""")) return false
        val enabledAttr = ENABLED_ATTR_REGEX.find(nodeTag)?.groupValues?.getOrNull(1)
        if (enabledAttr == "false") return false

        val editableAttr = EDITABLE_ATTR_REGEX.find(nodeTag)?.groupValues?.getOrNull(1)
        if (editableAttr == "false") return false
        if (editableAttr == "true") return true

        val className = CLASS_ATTR_REGEX.find(nodeTag)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (className.isEmpty()) return false
        val simpleName = className.substringAfterLast('.').substringAfterLast('$')
        return simpleName.contains("EditText", ignoreCase = true) ||
            simpleName.contains("AutoCompleteTextView", ignoreCase = true) ||
            simpleName.equals("SearchAutoComplete", ignoreCase = true) ||
            simpleName.endsWith("TextField", ignoreCase = true) ||
            simpleName.endsWith("EditBox", ignoreCase = true)
    }

    /**
     * Extracts clean `<hierarchy>...</hierarchy>` XML from `uiautomator dump` stdout, collects all
     * distinct node `package` names for security verification, redacts `password="true"` text values,
     * distinguishes generic focus ([SanitizedUiTree.hasFocusedNode]) from confirmed editable text focus
     * ([SanitizedUiTree.hasFocusedEditableField]), and enriches actionable nodes with `scaledCenter="x,y"`.
     */
    fun sanitizeUiTreeXml(
        rawDumpOutput: String,
        viewport: DisplayScaler.ScaleViewport? = null,
        maxChars: Int = 120_000,
        approvedBounds: DeviceController.WindowBounds? = null,
        occludingBounds: List<DeviceController.WindowBounds> = emptyList(),
    ): SanitizedUiTree {
        val xmlStart = rawDumpOutput.indexOf("<?xml").takeIf { it >= 0 }
            ?: rawDumpOutput.indexOf("<hierarchy").takeIf { it >= 0 }
            ?: -1
        val hierarchyEndTag = "</hierarchy>"
        val xmlEnd = rawDumpOutput.lastIndexOf(hierarchyEndTag)
        if (xmlStart < 0 || xmlEnd < xmlStart) {
            return SanitizedUiTree(
                xml = "",
                hasFocusedNode = false,
                hasFocusedEditableField = false,
                hasFocusedPasswordField = false,
                detectedPackage = null,
                allPackages = emptySet(),
                maxBoundsRight = 0,
                maxBoundsBottom = 0,
            )
        }

        val cleanRaw = rawDumpOutput.substring(xmlStart, xmlEnd + hierarchyEndTag.length)
        var anyFocused = false
        var focusedEditable = false
        var focusedPassword = false
        var seenFirstNodeTag = false
        var rootNodePkg: String? = null
        var primaryPkg: String? = null
        val collectedPackages = LinkedHashSet<String>()
        val passwordBounds = mutableListOf<DeviceController.WindowBounds>()
        var maxRight = 0
        var maxBottom = 0

        val transformed = NODE_TAG_REGEX.replace(cleanRaw) { match ->
            // KXmlSerializer switches delimiters for values containing double quotes. Normalize
            // complete attributes, never interpreting package/focus lookalikes inside UI text.
            var tag = if ('\'' !in match.value) match.value else XML_ATTRIBUTE.replace(match.value) { attr ->
                val value = attr.groupValues[2]
                if (!value.startsWith('\'')) attr.value
                else attr.groupValues[1] + "=\"" + value.substring(1, value.length - 1).replace("\"", "&quot;") + "\""
            }
            val isPassword = tag.contains("""password="true"""")
            val isFocused = tag.contains("""focused="true"""")
            if (isFocused) {
                anyFocused = true
                if (isPassword) {
                    focusedPassword = true
                } else if (isConfirmedEditableNodeTag(tag)) {
                    focusedEditable = true
                }
            }

            val pkg = PACKAGE_ATTR_REGEX.find(tag)?.groupValues?.getOrNull(1)?.trim()
            if (!seenFirstNodeTag) {
                seenFirstNodeTag = true
                rootNodePkg = pkg?.takeIf { it.isNotEmpty() }
            }
            if (!pkg.isNullOrEmpty()) {
                collectedPackages.add(pkg)
                if (primaryPkg == null && pkg != "com.android.systemui") {
                    primaryPkg = pkg
                }
            }

            if (isPassword) {
                tag = PASSWORD_VALUE_ATTR.replace(tag, """$1="[REDACTED_PASSWORD]"""")
            }

            val boundsMatch = BOUNDS_ATTR_REGEX.find(tag)
            if (isPassword) {
                val coords = boundsMatch?.groupValues?.drop(1)?.mapNotNull { it.toIntOrNull() }
                // An unlocatable password must never be mistaken for a field-free hierarchy.
                passwordBounds += if (coords?.size == 4) {
                    DeviceController.WindowBounds(coords[0], coords[1], coords[2], coords[3])
                } else DeviceController.WindowBounds(0, 0, 0, 0)
            }
            if (boundsMatch != null) {
                val left = boundsMatch.groupValues[1].toIntOrNull() ?: 0
                val top = boundsMatch.groupValues[2].toIntOrNull() ?: 0
                val right = boundsMatch.groupValues[3].toIntOrNull() ?: 0
                val bottom = boundsMatch.groupValues[4].toIntOrNull() ?: 0
                if (right > maxRight) maxRight = right
                if (bottom > maxBottom) maxBottom = bottom

                val actionable = tag.contains("""clickable="true"""") ||
                    tag.contains("""long-clickable="true"""") ||
                    tag.contains("""focusable="true"""") ||
                    tag.contains("""scrollable="true"""")

                if (viewport != null && actionable && right > left && bottom > top && !tag.contains("scaledCenter=")) {
                    val centerX = (left + right) / 2
                    val centerY = (top + bottom) / 2
                    val insideApproved = (approvedBounds == null || approvedBounds.containsPoint(centerX, centerY)) &&
                        occludingBounds.none { it.containsPoint(centerX, centerY) }
                    if (insideApproved) {
                        val (scX, scY) = viewport.toScaledPoint(centerX, centerY)
                        val insertPos = if (tag.endsWith("/>")) tag.length - 2 else tag.length - 1
                        tag = tag.substring(0, insertPos) + """ scaledCenter="$scX,$scY"""" + tag.substring(insertPos)
                    }
                }
            }
            tag
        }

        val boundsAttrMeta = if (approvedBounds != null) {
            """ approvedBounds="${approvedBounds.toBoundsString()}""""
        } else {
            ""
        }
        val withHeaderMeta = if (viewport != null) {
            HIERARCHY_OPEN_REGEX.replaceFirst(
                transformed,
                """<hierarchy$1 scaledViewport="${viewport.scaledWidth}x${viewport.scaledHeight}" physicalDisplay="${viewport.physicalWidth}x${viewport.physicalHeight}"$boundsAttrMeta>""",
            )
        } else if (approvedBounds != null) {
            HIERARCHY_OPEN_REGEX.replaceFirst(
                transformed,
                """<hierarchy$1$boundsAttrMeta>""",
            )
        } else {
            transformed
        }

        val boundedXml = if (withHeaderMeta.length <= maxChars) {
            withHeaderMeta
        } else {
            truncateSanitizedHierarchy(withHeaderMeta, maxChars)
        }

        return SanitizedUiTree(
            xml = boundedXml,
            hasFocusedNode = anyFocused,
            hasFocusedEditableField = focusedEditable && !focusedPassword,
            hasFocusedPasswordField = focusedPassword,
            detectedPackage = primaryPkg ?: rootNodePkg,
            allPackages = collectedPackages,
            maxBoundsRight = maxRight,
            maxBoundsBottom = maxBottom,
            rootPackage = rootNodePkg,
            passwordBounds = passwordBounds,
        )
    }

    private fun truncateSanitizedHierarchy(xml: String, budget: Int): String {
        val end = "<!-- truncated --></hierarchy>"
        val header = HIERARCHY_OPEN_REGEX.find(xml) ?: return ""
        var offset = header.range.last + 1
        if (offset + end.length > budget) return "<hierarchy/>".takeIf { it.length <= budget }.orEmpty()
        var openNodes = 0
        // In serializer output a literal '<' always starts a tag, never an attribute value.
        // Retain whole nodes/tags and reserve room for every ancestor's closing tag.
        while (offset < xml.length) {
            val start = xml.indexOf('<', offset)
            if (start < 0 || xml.startsWith("</hierarchy", start)) break
            val next = xml.indexOf('<', start + 1)
            if (next < 0 || next + end.length > budget) break
            val depth = when {
                xml.startsWith("</node", start) -> openNodes - 1
                xml.startsWith("<node", start) && !xml.substring(start, next).trimEnd().endsWith("/>") -> openNodes + 1
                else -> openNodes
            }
            if (depth < 0 || next + depth * "</node>".length + end.length > budget) break
            openNodes = depth
            offset = next
        }
        return xml.substring(0, offset) + "</node>".repeat(openNodes) + end
    }

    /**
     * Resolves the component line `pkg/cls` from `cmd package resolve-activity --brief ...` output.
     */
    fun parseResolvedActivityComponent(resolveOutput: String): String? =
        resolveOutput.lineSequence()
            .map { it.trim() }
            .lastOrNull { line ->
                line.isNotEmpty() &&
                    !line.startsWith("priority=", ignoreCase = true) &&
                    !line.contains("No activity found", ignoreCase = true) &&
                    WINDOW_COMPONENT_PKG_REGEX.matches(line)
            }
}
