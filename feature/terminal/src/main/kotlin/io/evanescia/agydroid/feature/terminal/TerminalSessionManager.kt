package io.evanescia.agydroid.feature.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import io.evanescia.agydroid.core.runtime.AgyAuthManager
import io.evanescia.agydroid.core.runtime.ElfAlignmentInspector
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import io.evanescia.agydroid.core.runtime.StorageWorkspaceHelper
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.lang.ref.WeakReference
import java.nio.charset.StandardCharsets
import java.util.WeakHashMap

/**
 * Application/Runtime-scoped PTY session manager retaining live `TerminalSession` instances across
 * Compose bottom-navigation switches (`Chat` <-> `Terminal` <-> `Settings`).
 *
 * - On native `arm64-v8a` devices: spawns non-root `proot` + `/data/data/com.termux/files/usr/bin/bash -l`
 *   with `PATH` prioritizing `files/shims` (`shims/agy` concurrent session warning & `agy update` backup).
 * - On non-`arm64-v8a` emulators (`x86_64`): surfaces an architecture notice and spawns `/system/bin/sh`
 *   with `files/shims` in `PATH` (or degrades cleanly if PTY JNI cannot load under translation).
 */
class TerminalSessionManager private constructor(
    private val appContext: Context,
    private val runtimeEnvManager: RuntimeEnvManager,
) {
    data class ManagedTab(
        val id: String,
        val index: Int,
        val label: String,
        val title: String,
        val session: TerminalSession,
        val workspacePath: String,
        val isProotArm64: Boolean,
        val isRunning: Boolean = true,
        val exitCode: Int? = null,
    )

    data class UiState(
        val tabs: List<ManagedTab> = emptyList(),
        val activeTabId: String? = null,
        val initializing: Boolean = false,
        val isNativePtyCompatible: Boolean = true,
        val hostArchitectureNotice: String? = null,
        val fatalPtyError: String? = null,
        val screenUpdateTick: Long = 0L,
    ) {
        val activeTab: ManagedTab?
            get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mutex = Mutex()
    private var nextTabCounter = 1

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    @Volatile
    private var attachedViewRef: WeakReference<TerminalView>? = null

    init {
        runtimeEnvManager.terminalSessionCleanupHook = {
            closeAllSessions()
        }
    }

    fun bindTerminalView(view: TerminalView?) {
        attachedViewRef = view?.let { WeakReference(it) }
    }

    fun ensureDefaultSessionStarted() {
        val snap = _uiState.value
        if (snap.tabs.isNotEmpty() || snap.initializing || snap.fatalPtyError != null) return
        createNewSessionTab()
    }

    fun createNewSessionTab() {
        scope.launch {
            mutex.withLock {
                if (_uiState.value.tabs.size >= MAX_CONCURRENT_TABS) {
                    return@withLock
                }
                _uiState.value = _uiState.value.copy(initializing = true, fatalPtyError = null)

                val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
                val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()

                val alignmentBlockReason = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    evaluateNativePtyPageAlignment(
                        kernelPageSizeBytes = pageSize,
                        primaryAbi = primaryAbi,
                        nativeLibraryDir = appContext.applicationInfo.nativeLibraryDir,
                        apkSourcePath = appContext.applicationInfo.sourceDir,
                        tempDir = appContext.cacheDir,
                    )
                }
                if (alignmentBlockReason != null) {
                    Log.w(TAG, alignmentBlockReason)
                    _uiState.value = _uiState.value.copy(
                        tabs = emptyList(),
                        activeTabId = null,
                        initializing = false,
                        isNativePtyCompatible = false,
                        fatalPtyError = alignmentBlockReason,
                    )
                    return@withLock
                }

                val createdResult = runCatching {
                    // Eagerly trigger JNI library linkage BEFORE creating TerminalSession or mounting TerminalView
                    // so any linker/UnsatisfiedLinkError is caught here rather than crashing inside TerminalView.updateSize().
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        Class.forName("com.termux.terminal.JNI", true, TerminalSession::class.java.classLoader)
                    }
                    if (primaryAbi == "arm64-v8a") {
                        runtimeEnvManager.ensureRuntimeReady(forceReset = false)
                        createArm64ProotSession()
                    } else {
                        runtimeEnvManager.prepareHostDirectories()
                        runtimeEnvManager.deployShimsFromAssets()
                        createFallbackSystemShSession(primaryAbi)
                    }
                }

                createdResult.fold(
                    onSuccess = { newTab ->
                        val updatedTabs = _uiState.value.tabs + newTab
                        val archNotice = if (!newTab.isProotArm64) {
                            "当前宿主主架构为 $primaryAbi（非 arm64-v8a）：已降级为系统 /system/bin/sh 诊断终端（仍挂载 shims/agy 防冲突垫片）；完整 proot + apt/pkg 环境需在 ARM64 真机运行。"
                        } else {
                            null
                        }
                        _uiState.value = _uiState.value.copy(
                            tabs = updatedTabs,
                            activeTabId = newTab.id,
                            initializing = false,
                            isNativePtyCompatible = true,
                            hostArchitectureNotice = archNotice,
                            fatalPtyError = null,
                        )
                    },
                    onFailure = { err ->
                        val unwrapped = (err as? ExceptionInInitializerError)?.cause ?: err
                        val reason = if (pageSize > 4096L && unwrapped is UnsatisfiedLinkError) {
                            "当前设备内核页大小为 ${pageSize}B (16KB Page Size)，内置 terminal-emulator (libtermux.so) 暂未完成 16KB 段对齐重编，已在挂载视图前主动拦截终端加载以防崩溃。"
                        } else {
                            "初始化内嵌 PTY 终端失败：${unwrapped.message ?: unwrapped::class.simpleName}"
                        }
                        Log.e(TAG, SensitiveLogSanitizer.redact(reason))
                        _uiState.value = _uiState.value.copy(
                            initializing = false,
                            isNativePtyCompatible = false,
                            fatalPtyError = SensitiveLogSanitizer.redact(reason),
                        )
                    },
                )
            }
        }
    }

    fun selectTab(tabId: String) {
        val current = _uiState.value
        if (current.tabs.any { it.id == tabId }) {
            _uiState.value = current.copy(activeTabId = tabId)
        }
    }

    fun restartActiveTab() {
        val active = _uiState.value.activeTab ?: run {
            createNewSessionTab()
            return
        }
        closeTab(active.id, autoCreateIfEmpty = true)
    }

    fun closeTab(tabId: String, autoCreateIfEmpty: Boolean = false) {
        scope.launch {
            var shouldCreateFresh = false
            mutex.withLock {
                val target = _uiState.value.tabs.firstOrNull { it.id == tabId } ?: return@withLock
                terminateTerminalSessionSafely(target.session)
                val remaining = _uiState.value.tabs.filterNot { it.id == tabId }
                val nextActive = if (_uiState.value.activeTabId == tabId) {
                    remaining.lastOrNull()?.id
                } else {
                    _uiState.value.activeTabId
                }
                _uiState.value = _uiState.value.copy(
                    tabs = remaining,
                    activeTabId = nextActive,
                )
                shouldCreateFresh = autoCreateIfEmpty && remaining.isEmpty()
            }
            if (shouldCreateFresh) {
                createNewSessionTab()
            }
        }
    }

    private suspend fun closeAllSessions() = kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
        mutex.withLock {
            _uiState.value.tabs.forEach { terminateTerminalSessionSafely(it.session) }
            _uiState.value = UiState()
        }
    }

    fun writeTextToActiveSession(text: String) {
        val active = _uiState.value.activeTab?.session ?: return
        if (!active.isRunning) return
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        active.write(bytes, 0, bytes.size)
    }

    fun sendCtrlC() {
        writeTextToActiveSession("\u0003")
    }

    fun pasteFromClipboard() {
        val cm = appContext.getSystemService(ClipboardManager::class.java) ?: return
        val clip = cm.primaryClip ?: return
        if (clip.itemCount <= 0) return
        val text = clip.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
        if (text.isNotEmpty()) {
            writeTextToActiveSession(text)
        }
    }

    private fun createArm64ProotSession(): ManagedTab {
        val secretStore = runtimeEnvManager.secretStore
        val mountSdcard = StorageWorkspaceHelper.resolveEffectiveMountSdcard(appContext, secretStore)
        val workspaceDir = StorageWorkspaceHelper.resolveEffectiveWorkspaceHostDir(
            context = appContext,
            paths = runtimeEnvManager.paths,
            secretStore = secretStore,
        )
        val sessionEnv = runtimeEnvManager.authManager.resolveEffectiveSessionEnv()
        val invocation = runtimeEnvManager.commandBuilder.buildShellSessionCommand(
            workspaceDir = workspaceDir,
            mountSdcard = mountSdcard,
            httpProxy = secretStore.httpProxyUrl,
            geminiApiKey = sessionEnv.geminiApiKey,
            googleGeminiBaseUrl = sessionEnv.googleGeminiBaseUrl,
            preferredModel = sessionEnv.preferredCliModel,
            preferredEffort = sessionEnv.preferredCliEffort,
        )
        val idx = nextTabCounter++
        val tabId = "term_tab_$idx"
        val client = createSessionClient(tabId)
        val envArray = invocation.environment.entries
            .map { (k, v) -> "$k=$v" }
            .toTypedArray()
        val session = TerminalSession(
            invocation.command.first(),
            invocation.workingDirectory.path,
            invocation.command.toTypedArray(),
            envArray,
            DEFAULT_TRANSCRIPT_ROWS,
            client,
        )
        session.mSessionName = "终端 $idx"
        return ManagedTab(
            id = tabId,
            index = idx,
            label = "终端 $idx",
            title = workspaceDir.name,
            session = session,
            workspacePath = workspaceDir.path,
            isProotArm64 = true,
        )
    }

    private fun createFallbackSystemShSession(primaryAbi: String): ManagedTab {
        val paths = runtimeEnvManager.paths
        val workspaceDir = paths.defaultWorkspaceDir.apply { mkdirs() }
        runtimeEnvManager.authManager.resolveEffectiveSessionEnv()
        val idx = nextTabCounter++
        val tabId = "term_tab_$idx"
        val client = createSessionClient(tabId)
        val shPath = "/system/bin/sh"
        val envArray = arrayOf(
            "HOME=${paths.homeDir.path}",
            "AGY_APP_FILES_DIR=${paths.filesDir.path}",
            "PATH=${paths.shimsDir.path}:/system/bin",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "PS1=[agydroid-$primaryAbi]$ ",
        )
        val session = TerminalSession(
            shPath,
            workspaceDir.path,
            arrayOf(shPath),
            envArray,
            DEFAULT_TRANSCRIPT_ROWS,
            client,
        )
        session.mSessionName = "终端 $idx ($primaryAbi)"
        return ManagedTab(
            id = tabId,
            index = idx,
            label = "终端 $idx",
            title = "sh ($primaryAbi)",
            session = session,
            workspacePath = workspaceDir.path,
            isProotArm64 = false,
        )
    }

    private fun createSessionClient(tabId: String): TerminalSessionClient =
        object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) {
                mainHandler.post {
                    val activeSession = _uiState.value.activeTab?.session
                    if (activeSession === changedSession) {
                        attachedViewRef?.get()?.onScreenUpdated()
                    }
                    _uiState.value = _uiState.value.copy(
                        screenUpdateTick = _uiState.value.screenUpdateTick + 1L,
                    )
                }
            }

            override fun onTitleChanged(changedSession: TerminalSession) {
                val newTitle = changedSession.title?.takeIf { it.isNotBlank() } ?: return
                mainHandler.post {
                    _uiState.value = _uiState.value.copy(
                        tabs = _uiState.value.tabs.map { tab ->
                            if (tab.id == tabId) tab.copy(title = newTitle.take(40)) else tab
                        },
                    )
                }
            }

            override fun onSessionFinished(finishedSession: TerminalSession) {
                val pid = finishedSession.pid
                val exit = finishedSession.exitStatus
                if (pid > 1) {
                    runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
                }
                mainHandler.post {
                    _uiState.value = _uiState.value.copy(
                        tabs = _uiState.value.tabs.map { tab ->
                            if (tab.id == tabId) {
                                tab.copy(isRunning = false, exitCode = exit)
                            } else {
                                tab
                            }
                        },
                    )
                    attachedViewRef?.get()?.onScreenUpdated()
                }
            }

            override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
                if (text.isNullOrEmpty()) return
                val cm = appContext.getSystemService(ClipboardManager::class.java) ?: return
                cm.setPrimaryClip(ClipData.newPlainText("AgyDroid Terminal", text))
            }

            override fun onPasteTextFromClipboard(session: TerminalSession?) {
                pasteFromClipboard()
            }

            override fun onBell(session: TerminalSession) = Unit
            override fun onColorsChanged(session: TerminalSession) {
                mainHandler.post { attachedViewRef?.get()?.onScreenUpdated() }
            }

            override fun onTerminalCursorStateChange(state: Boolean) = Unit
            override fun getTerminalCursorStyle(): Int = 0

            override fun logError(tag: String?, message: String?) {
                if (!message.isNullOrBlank()) Log.e(tag ?: TAG, SensitiveLogSanitizer.redact(message))
            }

            override fun logWarn(tag: String?, message: String?) {
                if (!message.isNullOrBlank()) Log.w(tag ?: TAG, SensitiveLogSanitizer.redact(message))
            }

            override fun logInfo(tag: String?, message: String?) = Unit
            override fun logDebug(tag: String?, message: String?) = Unit
            override fun logVerbose(tag: String?, message: String?) = Unit

            override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
                Log.e(tag ?: TAG, SensitiveLogSanitizer.redact("${message.orEmpty()} ${e?.message.orEmpty()}"))
            }

            override fun logStackTrace(tag: String?, e: Exception?) {
                logStackTraceWithMessage(tag, "Terminal exception", e)
            }
        }

    private fun terminateTerminalSessionSafely(session: TerminalSession) {
        val pid = runCatching { session.pid }.getOrDefault(-1)
        runCatching { session.finishIfRunning() }
        if (pid > 1) {
            runCatching { Os.kill(-pid, OsConstants.SIGTERM) }
            runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
        }
    }

    companion object {
        private const val TAG = "AgyTerminal"
        const val MAX_CONCURRENT_TABS = 4
        private const val DEFAULT_TRANSCRIPT_ROWS = 4000

        private val instances = WeakHashMap<RuntimeEnvManager, TerminalSessionManager>()

        /**
         * Proactively inspects `libtermux.so` ELF `PT_LOAD` alignment BEFORE `TerminalSession` creation
         * or `TerminalView` attachment so 16KB page-size devices without 4KB-compat mode never hit
         * deferred `UnsatisfiedLinkError` inside `TerminalView.updateSize()`.
         */
        fun evaluateNativePtyPageAlignment(
            kernelPageSizeBytes: Long,
            primaryAbi: String,
            nativeLibraryDir: String?,
            apkSourcePath: String? = null,
            tempDir: File? = null,
        ): String? {
            if (kernelPageSizeBytes <= ElfAlignmentInspector.PAGE_SIZE_4KB) {
                return null
            }

            val report = inspectLibTermuxElf(
                primaryAbi = primaryAbi,
                nativeLibraryDir = nativeLibraryDir,
                apkSourcePath = apkSourcePath,
                tempDir = tempDir,
            )
            // On non-ARM64 hosts (e.g. x86_64 emulators), ElfAlignmentInspector.isArm64 is false; only enforce
            // ARM64 PT_LOAD check when an ARM64 ELF report is present or when primaryAbi is arm64-v8a.
            if (primaryAbi != "arm64-v8a" && (report == null || !report.isArm64)) {
                return null
            }
            if (report == null || !report.isCompatibleWithKernelPageSize(kernelPageSizeBytes)) {
                val actualHex = "0x" + (report?.minLoadAlignment ?: 0L).toString(16)
                return "终端库与本机 ${kernelPageSizeBytes / 1024}KB 内存页不兼容（对齐值 $actualHex），已停用终端。对话仍可使用。"
            }
            return null
        }

        private fun inspectLibTermuxElf(
            primaryAbi: String,
            nativeLibraryDir: String?,
            apkSourcePath: String?,
            tempDir: File?,
        ): ElfAlignmentInspector.ElfAlignmentReport? {
            if (!nativeLibraryDir.isNullOrBlank()) {
                val extracted = File(nativeLibraryDir, "libtermux.so")
                if (extracted.isFile) {
                    return runCatching { ElfAlignmentInspector.inspect(extracted) }.getOrNull()
                }
            }
            if (!apkSourcePath.isNullOrBlank()) {
                val apkFile = File(apkSourcePath)
                if (apkFile.isFile) {
                    return runCatching {
                        ZipFile(apkFile).use { zip ->
                            val entry = zip.getEntry("lib/$primaryAbi/libtermux.so")
                                ?: zip.getEntry("lib/arm64-v8a/libtermux.so")
                                ?: return@use null
                            val probeTmp = File.createTempFile("libtermux_elf_", ".so", tempDir)
                            try {
                                zip.getInputStream(entry).use { input ->
                                    probeTmp.outputStream().use { out ->
                                        val buf = ByteArray(8192)
                                        var remaining = 65536
                                        while (remaining > 0) {
                                            val n = input.read(buf, 0, minOf(buf.size, remaining))
                                            if (n <= 0) break
                                            out.write(buf, 0, n)
                                            remaining -= n
                                        }
                                    }
                                }
                                ElfAlignmentInspector.inspect(probeTmp)
                            } finally {
                                probeTmp.delete()
                            }
                        }
                    }.getOrNull()
                }
            }
            return null
        }

        @Synchronized
        fun getOrCreate(
            context: Context,
            runtimeEnvManager: RuntimeEnvManager,
        ): TerminalSessionManager =
            instances.getOrPut(runtimeEnvManager) {
                TerminalSessionManager(
                    appContext = context.applicationContext,
                    runtimeEnvManager = runtimeEnvManager,
                )
            }
    }
}
