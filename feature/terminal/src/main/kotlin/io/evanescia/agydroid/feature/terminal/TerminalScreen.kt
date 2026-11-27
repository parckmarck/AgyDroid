package io.evanescia.agydroid.feature.terminal

import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.Typeface
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.EvanesciaScreenBackdrop
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingCard
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import io.evanescia.agydroid.core.designsystem.RulerTickDivider
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager

private val ExtraKeyBladeShape = CutCornerShape(
    topStart = 7.dp,
    topEnd = 2.dp,
    bottomEnd = 7.dp,
    bottomStart = 2.dp,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(
    runtimeEnvManager: RuntimeEnvManager? = null,
) {
    if (runtimeEnvManager == null) {
        Box(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("终端视图未绑定 RuntimeEnvManager", style = MaterialTheme.typography.bodyLarge)
        }
        return
    }

    val context = LocalContext.current
    val sessionManager = remember(runtimeEnvManager) {
        TerminalSessionManager.getOrCreate(context, runtimeEnvManager)
    }
    val termState by sessionManager.uiState.collectAsStateWithLifecycle()
    val chatState by runtimeEnvManager.acpSessionController.repository.uiState.collectAsStateWithLifecycle()

    var ctrlLatched by remember { mutableStateOf(false) }
    var altLatched by remember { mutableStateOf(false) }
    var fontSizeSp by remember { mutableFloatStateOf(13f) }
    var appliedTextSizePx by remember { mutableIntStateOf(0) }
    var terminalViewRef by remember { mutableStateOf<TerminalView?>(null) }

    LaunchedEffect(sessionManager) {
        sessionManager.ensureDefaultSessionStarted()
    }

    DisposableEffect(sessionManager) {
        onDispose {
            terminalViewRef?.let { view ->
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(view.windowToken, 0)
            }
            sessionManager.bindTerminalView(null)
        }
    }

    val viewClient = remember(sessionManager) {
        object : TerminalViewClient {
            override fun onScale(scale: Float): Float {
                if (scale < 0.9f || scale > 1.1f) {
                    val delta = if (scale > 1f) 1f else -1f
                    fontSizeSp = (fontSizeSp + delta).coerceIn(10f, 28f)
                    return 1.0f
                }
                return scale
            }

            override fun onSingleTapUp(e: MotionEvent?) {
                val view = terminalViewRef ?: return
                view.requestFocus()
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
            }

            override fun shouldBackButtonBeMappedToEscape(): Boolean = false
            override fun shouldEnforceCharBasedInput(): Boolean = true
            override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
            override fun isTerminalViewSelected(): Boolean = true
            override fun copyModeChanged(copyMode: Boolean) = Unit

            override fun onKeyDown(
                keyCode: Int,
                e: KeyEvent?,
                session: TerminalSession?,
            ): Boolean {
                if (keyCode == KeyEvent.KEYCODE_ENTER && session != null && !session.isRunning) {
                    sessionManager.restartActiveTab()
                    return true
                }
                return false
            }

            override fun onKeyUp(keyCode: Int, e: KeyEvent?): Boolean = false
            override fun onLongPress(event: MotionEvent?): Boolean = false

            override fun readControlKey(): Boolean {
                val active = ctrlLatched
                if (active) ctrlLatched = false
                return active
            }

            override fun readAltKey(): Boolean {
                val active = altLatched
                if (active) altLatched = false
                return active
            }

            override fun readShiftKey(): Boolean = false
            override fun readFnKey(): Boolean = false

            override fun onCodePoint(
                codePoint: Int,
                ctrlDown: Boolean,
                session: TerminalSession?,
            ): Boolean {
                if (session == null || !session.isRunning) return false
                val useCtrl = ctrlDown || ctrlLatched
                val useAlt = altLatched
                if (ctrlLatched) ctrlLatched = false
                if (altLatched) altLatched = false

                if (useCtrl) {
                    val upper = Character.toUpperCase(codePoint)
                    if (upper in 'A'.code..'Z'.code) {
                        session.writeCodePoint(useAlt, upper - 'A'.code + 1)
                        return true
                    }
                }
                if (useAlt) {
                    session.writeCodePoint(true, codePoint)
                    return true
                }
                return false
            }

            override fun onEmulatorSet() = Unit
            override fun logError(tag: String?, message: String?) = Unit
            override fun logWarn(tag: String?, message: String?) = Unit
            override fun logInfo(tag: String?, message: String?) = Unit
            override fun logDebug(tag: String?, message: String?) = Unit
            override fun logVerbose(tag: String?, message: String?) = Unit
            override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
            override fun logStackTrace(tag: String?, e: Exception?) = Unit
        }
    }

    val activeTab = termState.activeTab
    val isChatStreaming = chatState.turnPhase != SessionRepository.TurnPhase.IDLE

    EvanesciaScreenBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
        ) {
            // ==================== Evanescia Ruler-Blade Terminal Header ====================
            Surface(
                color = EvanesciaPalette.VelvetSurface.copy(alpha = 0.94f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        termState.tabs.forEach { tab ->
                            val selected = tab.id == activeTab?.id
                            val statusSuffix = if (!tab.isRunning) " [已退出:${tab.exitCode ?: 0}]" else ""
                            if (selected) {
                                FeiyingBladeButton(
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    onClick = { sessionManager.selectTab(tab.id) },
                                ) {
                                    Text(
                                        text = "${tab.label}$statusSuffix",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            } else {
                                FeiyingOutlinedButton(
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    onClick = { sessionManager.selectTab(tab.id) },
                                ) {
                                    Text(
                                        text = "${tab.label}$statusSuffix",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }

                        if (termState.tabs.size < TerminalSessionManager.MAX_CONCURRENT_TABS &&
                            termState.fatalPtyError == null
                        ) {
                            FeiyingOutlinedButton(
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                onClick = { sessionManager.createNewSessionTab() },
                            ) {
                                Text("+ 新建", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        if (activeTab != null) {
                            FeiyingOutlinedButton(
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                onClick = { sessionManager.restartActiveTab() },
                            ) {
                                Text("重开当前", style = MaterialTheme.typography.labelMedium)
                            }
                            if (termState.tabs.size > 1) {
                                FeiyingOutlinedButton(
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    onClick = { sessionManager.closeTab(activeTab.id) },
                                ) {
                                    Text("关闭", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }

                    activeTab?.let { tab ->
                        Text(
                            text = "✦ 尺刀终端 | 工作区：${tab.workspacePath} | 垫片防冲突：已启用 (shims/agy)",
                            style = MaterialTheme.typography.labelSmall,
                            color = EvanesciaPalette.BlossomMutedText,
                        )
                    }
                    RulerTickDivider()
                }
            }

            if (termState.initializing) {
                LinearProgressIndicator(
                    color = EvanesciaPalette.SakuraPrimary,
                    trackColor = EvanesciaPalette.TwilightCard,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (isChatStreaming) {
                Surface(
                    color = EvanesciaPalette.ArbiterGoldContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "✦ 并发防冲突提醒：「对话」视图当前有正在流式执行的会话，请勿在终端同时修改同一历史对话；执行 agy update 将自动备份 agy.bak。",
                        style = MaterialTheme.typography.labelSmall,
                        color = EvanesciaPalette.OnArbiterGoldContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }

            termState.hostArchitectureNotice?.let { notice ->
                Surface(
                    color = EvanesciaPalette.MoonVioletContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.labelSmall,
                        color = EvanesciaPalette.OnMoonVioletContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }

            val ptyErr = termState.fatalPtyError
            if (ptyErr != null) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    FeiyingCard(
                        accentColor = EvanesciaPalette.VerdictCrimson,
                        containerColor = EvanesciaPalette.VerdictCrimsonContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "终端 PTY 加载受限",
                                style = MaterialTheme.typography.titleMedium,
                                color = EvanesciaPalette.OnVerdictCrimsonContainer,
                            )
                            Text(
                                text = ptyErr,
                                style = MaterialTheme.typography.bodyMedium,
                                color = EvanesciaPalette.OnVerdictCrimsonContainer,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FeiyingBladeButton(onClick = { sessionManager.createNewSessionTab() }) {
                                    Text("重试启动")
                                }
                            }
                        }
                    }
                }
            } else if (activeTab != null && termState.isNativePtyCompatible) {
                val textSizePx = remember(fontSizeSp, context) {
                    TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_SP,
                        fontSizeSp,
                        context.resources.displayMetrics,
                    ).toInt().coerceAtLeast(16)
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(Color(0xFF0E0916)),
                ) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        factory = { viewCtx ->
                            TerminalView(viewCtx, null).apply {
                                setBackgroundColor(AndroidColor.rgb(14, 9, 22))
                                isFocusable = true
                                isFocusableInTouchMode = true
                                keepScreenOn = true
                                setTerminalViewClient(viewClient)
                                setTextSize(textSizePx)
                                appliedTextSizePx = textSizePx
                                setTypeface(Typeface.MONOSPACE)
                                terminalViewRef = this
                                sessionManager.bindTerminalView(this)
                                attachSession(activeTab.session)
                            }
                        },
                        update = { view ->
                            terminalViewRef = view
                            sessionManager.bindTerminalView(view)
                            if (appliedTextSizePx != textSizePx) {
                                view.setTextSize(textSizePx)
                                appliedTextSizePx = textSizePx
                            }
                            if (view.currentSession !== activeTab.session) {
                                view.attachSession(activeTab.session)
                            }
                            view.onScreenUpdated()
                        },
                    )
                }

                TerminalExtraKeysBar(
                    ctrlLatched = ctrlLatched,
                    altLatched = altLatched,
                    onToggleCtrl = { ctrlLatched = !ctrlLatched },
                    onToggleAlt = { altLatched = !altLatched },
                    onSendSequence = { seq ->
                        if (ctrlLatched && seq.length == 1 && seq[0].uppercaseChar() in 'A'..'Z') {
                            val code = seq[0].uppercaseChar().code - 'A'.code + 1
                            ctrlLatched = false
                            sessionManager.writeTextToActiveSession(code.toChar().toString())
                        } else {
                            val payload = if (altLatched) {
                                altLatched = false
                                "\u001b$seq"
                            } else {
                                seq
                            }
                            sessionManager.writeTextToActiveSession(payload)
                        }
                        terminalViewRef?.requestFocus()
                    },
                    onCtrlC = {
                        ctrlLatched = false
                        altLatched = false
                        sessionManager.sendCtrlC()
                        terminalViewRef?.requestFocus()
                    },
                    onPaste = {
                        sessionManager.pasteFromClipboard()
                        terminalViewRef?.requestFocus()
                    },
                    onToggleKeyboard = {
                        val view = terminalViewRef ?: return@TerminalExtraKeysBar
                        view.requestFocus()
                        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        @Suppress("DEPRECATION")
                        imm?.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
                    },
                )
            } else {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("正在展开尺刀终端环境...", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun TerminalExtraKeysBar(
    ctrlLatched: Boolean,
    altLatched: Boolean,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onSendSequence: (String) -> Unit,
    onCtrlC: () -> Unit,
    onPaste: () -> Unit,
    onToggleKeyboard: () -> Unit,
) {
    Surface(
        color = Color(0xFF170F23),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ExtraKeyButton(label = "ESC", onClick = { onSendSequence("\u001b") })
                ExtraKeyButton(label = "TAB", onClick = { onSendSequence("\t") })
                ExtraKeyButton(label = "CTRL", latched = ctrlLatched, onClick = onToggleCtrl)
                ExtraKeyButton(label = "ALT", latched = altLatched, onClick = onToggleAlt)
                ExtraKeyButton(label = "-", onClick = { onSendSequence("-") })
                ExtraKeyButton(label = "/", onClick = { onSendSequence("/") })
                ExtraKeyButton(label = "|", onClick = { onSendSequence("|") })
                ExtraKeyButton(label = "↑", onClick = { onSendSequence("\u001b[A") })
                ExtraKeyButton(label = "粘贴", onClick = onPaste)
                ExtraKeyButton(label = "键盘", onClick = onToggleKeyboard)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ExtraKeyButton(label = "HOME", onClick = { onSendSequence("\u001b[H") })
                ExtraKeyButton(label = "END", onClick = { onSendSequence("\u001b[F") })
                ExtraKeyButton(label = "PGUP", onClick = { onSendSequence("\u001b[5~") })
                ExtraKeyButton(label = "PGDN", onClick = { onSendSequence("\u001b[6~") })
                ExtraKeyButton(label = "~", onClick = { onSendSequence("~") })
                ExtraKeyButton(label = "←", onClick = { onSendSequence("\u001b[D") })
                ExtraKeyButton(label = "↓", onClick = { onSendSequence("\u001b[B") })
                ExtraKeyButton(label = "→", onClick = { onSendSequence("\u001b[C") })
                ExtraKeyButton(label = "CTRL+C", highlightDanger = true, onClick = onCtrlC)
            }
        }
    }
}

@Composable
private fun ExtraKeyButton(
    label: String,
    latched: Boolean = false,
    highlightDanger: Boolean = false,
    onClick: () -> Unit,
) {
    val containerColor = when {
        latched -> EvanesciaPalette.SakuraPrimary
        highlightDanger -> EvanesciaPalette.VerdictCrimsonContainer
        else -> EvanesciaPalette.TwilightCard
    }
    val contentColor = when {
        latched -> EvanesciaPalette.OnSakuraDark
        highlightDanger -> EvanesciaPalette.OnVerdictCrimsonContainer
        else -> EvanesciaPalette.FrostText
    }
    val borderColor = when {
        latched -> EvanesciaPalette.ArbiterGoldBright
        highlightDanger -> EvanesciaPalette.VerdictCrimson.copy(alpha = 0.7f)
        else -> EvanesciaPalette.SakuraPrimary.copy(alpha = 0.35f)
    }
    Button(
        onClick = onClick,
        shape = ExtraKeyBladeShape,
        border = BorderStroke(1.dp, borderColor),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
        modifier = Modifier.defaultMinSize(minWidth = 42.dp, minHeight = 32.dp),
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
