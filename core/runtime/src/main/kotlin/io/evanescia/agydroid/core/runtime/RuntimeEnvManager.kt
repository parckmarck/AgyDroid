package io.evanescia.agydroid.core.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.McpHttpHeader
import io.evanescia.agydroid.core.acp.protocol.McpHttpServerEndpoint
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.service.EmergencyStopOverlay
import io.evanescia.agydroid.core.mcp.DeviceToolRegistry
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Coordinates host environment preparation (`BootstrapInstaller`, isolated `loader-lib`
 * symlinks `libtalloc.so.2` & `libandroid-shmem.so`, `resolv.conf` generation, `shims/` deployment)
 * and executes live `proot` & ELF page-alignment diagnostics.
 */
class RuntimeEnvManager(
    private val context: Context,
    val paths: RuntimePaths = RuntimePaths.fromAppDataDir(
        appDataDir = context.filesDir.parentFile ?: context.filesDir,
        nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
    ),
    val bootstrapInstaller: BootstrapInstaller = BootstrapInstaller(paths),
    val commandBuilder: ProotCommandBuilder = ProotCommandBuilder(paths),
    val secretStore: RuntimeSecretStore = AndroidEncryptedSecretStore(context),
    val networkProbe: NetworkProbe = NetworkProbe(),
) {
    val binaryManager: AgyBinaryManager = AgyBinaryManager(
        paths = paths,
        secretStore = secretStore,
        smokeTester = AgyBinaryManager.createProotSmokeTester(this),
    )

    @Volatile
    var terminalSessionCleanupHook: (suspend () -> Unit)? = null

    val hostSecurityGuard: HostSecurityGuard = HostSecurityGuard(
        userBlockedPackages = secretStore.v2UserBlockedPackages,
    ).apply {
        setAuthorizationMode(parseSavedV2Mode(secretStore.v2DeviceControlMode))
    }

    val deviceControlRouter: DeviceControlRouter = DeviceControlRouter(context)
    val emergencyStopTelemetry = EmergencyStopTelemetry()
    private val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var localStopMs: Long? = null
    val emergencyStopOverlay = EmergencyStopOverlay {
        stopScope.launch(start = CoroutineStart.UNDISPATCHED) {
            executeThreeTierEmergencyStop(triggerSource = StopTriggerSource.OVERLAY_BALL)
        }
    }

    val localMcpServer: LocalMcpServer = LocalMcpServer(
        securityGuard = hostSecurityGuard,
        deviceRouter = deviceControlRouter,
    )

    val acpSessionController: AcpSessionController = AcpSessionController(
        paths = paths,
        commandBuilder = commandBuilder,
        secretStore = secretStore,
        binaryManager = binaryManager,
        refreshDnsHook = {
            prepareHostDirectories()
            deployLoaderLibraries()
            deployShimsFromAssets()
            refreshResolvConf()
        },
        mountSdcardProvider = { StorageWorkspaceHelper.resolveEffectiveMountSdcard(context, secretStore) },
        workspaceDirProvider = { StorageWorkspaceHelper.resolveEffectiveWorkspaceHostDir(context, paths, secretStore) },
        mcpEndpointsProvider = {
            resolveActiveMcpEndpoints()
        },
        onSessionStoppedHook = {
            hostSecurityGuard.endPromptTurn()
            localMcpServer.invalidateAllSessions()
            refreshEmergencyOverlay()
        },
        sessionEnvResolver = {
            authManager.resolveEffectiveSessionEnv()
        },
        onTurnLeaseAcquireHook = {
            val turnId = hostSecurityGuard.beginPromptTurn()
            localMcpServer.onTurnBoundary()
            refreshEmergencyOverlay()
            turnId
        },
        onTurnLeaseReleaseHook = { expectedTurnId ->
            if (hostSecurityGuard.endPromptTurn(expectedTurnId)) {
                localMcpServer.onTurnBoundary()
                refreshEmergencyOverlay()
            }
        },
    )

    val authManager: AgyAuthManager = AgyAuthManager(
        paths = paths,
        secretStore = secretStore,
        loginProcessStarter = { bridgePort, bridgeToken, httpProxyUrl, allocatePty ->
            refreshResolvConf()
            val invocation = commandBuilder.buildAcpLoginCommand(
                oauthBridgePort = bridgePort,
                oauthBridgeToken = bridgeToken,
                httpProxy = httpProxyUrl,
                allocatePtyWithScript = allocatePty,
            )
            ProcessGroupLauncher.startInNewProcessGroup(
                command = invocation.command,
                environment = invocation.environment,
                workingDir = invocation.workingDirectory,
            )
        },
        cliLogoutRunner = {
            executeProductionCliLogout(
                paths = paths,
                commandBuilder = commandBuilder,
                httpProxyUrl = secretStore.httpProxyUrl,
            )
        },
        persistentSessionController = {
            hostSecurityGuard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.DISABLED)
            secretStore.v2DeviceControlMode = null
            refreshEmergencyOverlay()
            try {
                localMcpServer.stop()
            } finally {
                try {
                    acpSessionController.stopActivePersistentSession()
                } finally {
                    terminalSessionCleanupHook?.invoke()
                }
            }
        },
    )

    init {
        refreshEmergencyOverlay()
    }

    fun setEmergencyOverlayEnabled(enabled: Boolean) {
        secretStore.v2EmergencyOverlayEnabled = enabled
        refreshEmergencyOverlay()
    }

    @Synchronized fun refreshEmergencyOverlay() {
        if (hostSecurityGuard.isDeviceControlAuthorized &&
            secretStore.v2EmergencyOverlayEnabled && EmergencyStopOverlay.canDrawOverlays(context)) {
            val state = when {
                hostSecurityGuard.isHalted -> EmergencyStopOverlay.State.HALTED
                hostSecurityGuard.isPromptTurnActive -> EmergencyStopOverlay.State.ACTIVE_TURN
                else -> EmergencyStopOverlay.State.IDLE
            }
            emergencyStopOverlay.show(context, state, localStopMs)
        } else emergencyStopOverlay.hide()
    }

    fun resetEmergencyHalt() {
        hostSecurityGuard.resetEmergencyHalt()
        localStopMs = null
        refreshEmergencyOverlay()
    }

    suspend fun resolveActiveMcpEndpoints(): List<McpHttpServerEndpoint> {
        if (!hostSecurityGuard.isDeviceControlAuthorized || hostSecurityGuard.isHalted) {
            return emptyList()
        }
        val endpoint = localMcpServer.ensureStarted()
        return listOf(
            McpHttpServerEndpoint(
                name = V2_MCP_SERVER_NAME,
                type = "http",
                url = endpoint.url,
                headers = listOf(McpHttpHeader("Authorization", endpoint.authorizationHeader)),
            ),
        )
    }

    suspend fun configureV2DeviceControlMode(
        mode: HostSecurityGuard.AuthorizationMode,
    ): LocalMcpServer.RunningMcpEndpoint? {
        secretStore.v2DeviceControlMode = if (mode == HostSecurityGuard.AuthorizationMode.DISABLED) {
            null
        } else {
            mode.name
        }
        hostSecurityGuard.setAuthorizationMode(mode)

        if (mode != HostSecurityGuard.AuthorizationMode.DISABLED) {
            resetEmergencyHalt()
        } else {
            refreshEmergencyOverlay()
            localMcpServer.stop()
        }

        // Refresh idle ACP session so `session/new` or `session/load` lazily starts & injects MCP endpoint
        val snap = acpSessionController.repository.currentSnapshot()
        if (snap.connectionState == SessionRepository.ConnectionState.READY &&
            snap.turnPhase == SessionRepository.TurnPhase.IDLE
        ) {
            acpSessionController.stopSessionAndProcessGroup(
                reason = "V2 手机操控配置已更新，下次对话自动注入最新 MCP 端点状态",
                stopForegroundService = false,
            )
        }
        return localMcpServer.currentEndpoint()
    }

    fun updateV2UserBlockedPackages(packages: Set<String>): Set<String> {
        val cleaned = packages.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && DeviceToolRegistry.isValidAndroidPackageName(it) }
            .toSet()
        secretStore.v2UserBlockedPackages = cleaned
        hostSecurityGuard.updateUserBlockedPackages(cleaned)
        return cleaned
    }

    /**
     * Executes the V2 3-tier emergency halt sequence:
     * 1. Trip local `HostSecurityGuard` circuit breaker & drain pending queue (`<= 50ms`)
     * 2. Force-kill active privileged driver (`Shizuku` / `Root` / `Accessibility`) operations (`<= 500ms`)
     * 3. Send cooperative ACP `session/cancel` with `acpTimeoutMs` hard `-pgid` fallback.
     */
    suspend fun executeThreeTierEmergencyStop(acpTimeoutMs: Long = 2_000L,
        triggerSource: StopTriggerSource = StopTriggerSource.API,
        stopProcessAfterCooperativeCancel: Boolean = false,
        onLocalStopCompleted: ((Long) -> Unit)? = null): EmergencyStopMetrics {
        val triggerStartNs = System.nanoTime()
        return executeStopPipeline(triggerStartNs, triggerSource, hostSecurityGuard, localMcpServer,
            deviceControlRouter, emergencyStopTelemetry, { ms ->
                localStopMs = ms
                refreshEmergencyOverlay()
                onLocalStopCompleted?.invoke(ms)
            }) { acpSessionController.emergencyStopTurnAndProcess(acpTimeoutMs, stopProcessAfterCooperativeCancel) }
    }

    /**
     * Queries `agy models` on native `arm64-v8a` devices to enrich the model selector with
     * account-specific models discovered dynamically by the CLI.
     */
    suspend fun queryCliAvailableModels(): List<String> = withContext(Dispatchers.IO) {
        val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        if (primaryAbi != "arm64-v8a" || !binaryManager.isInstalled()) {
            return@withContext emptyList()
        }
        val sessionEnv = authManager.resolveEffectiveSessionEnv()
        refreshResolvConf()
        val invocation = commandBuilder.buildExecCommand(
            innerArgs = listOf(paths.agyBinary.path, "models"),
            httpProxy = secretStore.httpProxyUrl,
            geminiApiKey = sessionEnv.geminiApiKey,
            googleGeminiBaseUrl = sessionEnv.googleGeminiBaseUrl,
            extraEnv = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
        )
        val res = runCatching {
            runHostBinaryShortCommand(
                command = invocation.command,
                environment = invocation.environment,
                workingDir = invocation.workingDirectory,
                timeoutSeconds = 12L,
            )
        }.getOrNull() ?: return@withContext emptyList()

        if (res.exitCode != 0) return@withContext emptyList()
        val ansiRegex = Regex("""\u001B\[[0-9;]*[A-Za-z]""")
        res.stdout.lineSequence()
            .map { ansiRegex.replace(it, "").trim() }
            .map { it.removePrefix("*").removePrefix("-").removePrefix("•").trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("Available", ignoreCase = true) &&
                    !line.startsWith("Usage:", ignoreCase = true) &&
                    !line.startsWith("Model", ignoreCase = true) &&
                    !line.startsWith("─") &&
                    !line.startsWith("=") &&
                    line.length <= 64
            }
            .map { line ->
                // Strip trailing parenthetical annotations if formatted as `Gemini 4 Neon (default)`
                line.substringBefore("  ").substringBefore(" (").trim()
            }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    fun isOnboardingSatisfied(): Boolean =
        secretStore.onboardingCompleted &&
            bootstrapInstaller.isInstalled(LOCKED_BOOTSTRAP_VERSION) &&
            binaryManager.isInstalled() &&
            authManager.currentAuthStatus().isAuthenticated

    suspend fun runFourChannelProbe(
        httpProxyUrl: String? = secretStore.httpProxyUrl,
        browserExplicitlyVerified: Boolean = false,
    ): NetworkProbe.FourChannelReport {
        val runtimeInstalled = bootstrapInstaller.isInstalled(LOCKED_BOOTSTRAP_VERSION)
        return networkProbe.probeAll(
            httpProxyUrl = httpProxyUrl,
            systemVpnActive = NetworkProbe.isSystemVpnActive(context),
            cliProbeRunner = if (runtimeInstalled) NetworkProbe.createProotCliRunner(this) else null,
            loopbackInnerRunner = if (runtimeInstalled) NetworkProbe.createProotLoopbackRunner(this) else null,
            browserExplicitlyVerified = browserExplicitlyVerified,
        )
    }
    data class CommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
    )

    data class RuntimeDiagnosticReport(
        val deviceModel: String,
        val sdkInt: Int,
        val primaryAbi: String,
        val kernelPageSizeBytes: Long,
        val bootstrapVersion: String,
        val prootVersionBanner: String,
        val elfReports: List<ElfAlignmentInspector.ElfAlignmentReport>,
        val uidOutput: String,
        val ldLibraryPathInsideProot: String,
        val aptVersionOutput: String,
    ) {
        val isNativeArm64Host: Boolean
            get() = primaryAbi == "arm64-v8a"

        val isNonRootUid: Boolean
            get() {
                val uid = uidOutput.trim().toLongOrNull()
                return uid != null && uid > 0L
            }

        val isLdLibraryPathClean: Boolean
            get() = ldLibraryPathInsideProot.trim().isEmpty()

        fun summary(): String = buildString {
            appendLine("$deviceModel · API $sdkInt · $primaryAbi · ${kernelPageSizeBytes / 1024} KB 页")
            appendLine("底座：$bootstrapVersion")
            appendLine("proot：$prootVersionBanner")
            if (!isNativeArm64Host) {
                appendLine("当前设备不支持原生 ARM64，已跳过底座命令。")
            } else {
                appendLine("UID：${uidOutput.trim()}（${if (isNonRootUid) "普通用户" else "异常"}）")
                appendLine("动态库路径：${if (isLdLibraryPathClean) "已清理" else ldLibraryPathInsideProot}")
                appendLine(aptVersionOutput.lineSequence().firstOrNull().orEmpty())
            }
            appendLine("ELF 页对齐：")
            elfReports.forEach { r ->
                val hexAlign = "0x" + r.minLoadAlignment.toString(16)
                appendLine("${r.fileName}：$hexAlign（${if (r.isCompatibleWithKernelPageSize(kernelPageSizeBytes)) "兼容" else "不兼容"}）")
            }
        }
    }

    suspend fun ensureRuntimeReady(forceReset: Boolean = false): BootstrapInstaller.InstallSummary =
        withContext(Dispatchers.IO) {
            val openZip = { context.assets.open(BOOTSTRAP_ASSET_NAME) }
            val openCert = { context.assets.open(CACERT_ASSET_NAME) }

            val summary = if (forceReset) {
                terminalSessionCleanupHook?.invoke()
                acpSessionController.stopSessionAndProcessGroup(reason = "正在重置运行时底座...")
                bootstrapInstaller.resetRuntimePreservingUserData(
                    bootstrapVersion = LOCKED_BOOTSTRAP_VERSION,
                    openBootstrapZip = openZip,
                    openCaCertPem = openCert,
                )
            } else {
                bootstrapInstaller.installIfNeeded(
                    bootstrapVersion = LOCKED_BOOTSTRAP_VERSION,
                    openBootstrapZip = openZip,
                    openCaCertPem = openCert,
                )
            }

            prepareHostDirectories()
            deployLoaderLibraries()
            deployShimsFromAssets()
            refreshResolvConf()
            summary
        }

    fun prepareHostDirectories() {
        listOf(
            paths.cacheDir,
            paths.aptArchivesPartialDir,
            File(paths.termuxCompatRootDir, "files/usr"),
            File(paths.termuxCompatRootDir, "files/home"),
            File(paths.termuxCompatRootDir, "cache"),
            paths.homeDir,
            paths.defaultWorkspaceDir,
            paths.geminiDir,
            paths.acpLogFile.parentFile,
            paths.binDir,
            paths.runDir,
            paths.tmpStagingDir,
            paths.shimsDir,
            paths.loaderLibDir,
            paths.usrTmpDir,
        ).filterNotNull().forEach { dir ->
            dir.mkdirs()
        }
        setOwnerRwxOnly(paths.usrTmpDir)
    }

    /**
     * Populates `files/loader-lib/` exclusively with `libtalloc.so.2` and `libandroid-shmem.so`
     * pointing to `applicationInfo.nativeLibraryDir` so `libproot.so` resolves its `DT_NEEDED` libraries.
     */
    fun deployLoaderLibraries() {
        paths.loaderLibDir.mkdirs()
        linkOrCopyNativeLib(paths.libtallocNativeSo, paths.loaderLibTalloc2)
        linkOrCopyNativeLib(paths.libandroidShmemNativeSo, paths.loaderLibShmem)
    }

    fun deployShimsFromAssets() {
        paths.shimsDir.mkdirs()
        for (shimName in RuntimePaths.SHIM_NAMES) {
            val dest = File(paths.shimsDir, shimName)
            context.assets.open("shims/$shimName").use { input ->
                dest.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            setOwnerRwxOnly(dest)
        }
        val profileDDir = File(paths.usrDir, "etc/profile.d")
        if (profileDDir.isDirectory || profileDDir.mkdirs()) {
            val shimPathGuard = File(profileDDir, "99-agydroid-path.sh")
            shimPathGuard.writeText(
                """
                # Ensure AgyDroid shims stay ahead of usr/bin across interactive login shells
                if [ -n "${'$'}{AGY_APP_FILES_DIR:-}" ] && [ -d "${'$'}AGY_APP_FILES_DIR/shims" ]; then
                    case ":${'$'}PATH:" in
                        *":${'$'}AGY_APP_FILES_DIR/shims:"*) ;;
                        *) export PATH="${'$'}AGY_APP_FILES_DIR/shims:${'$'}PATH" ;;
                    esac
                fi
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
        }
    }

    fun refreshResolvConf() {
        val dnsServers = queryActiveDnsLiterals(context)
        val content = buildResolvConfContent(dnsServers)
        paths.resolvConfFile.parentFile?.mkdirs()
        paths.resolvConfFile.writeText(content, StandardCharsets.UTF_8)
    }

    suspend fun runHostBinaryShortCommand(
        command: List<String>,
        environment: Map<String, String>,
        workingDir: File = paths.defaultWorkspaceDir,
        timeoutSeconds: Long = 30L,
    ): CommandResult = withContext(Dispatchers.IO) {
        val group = ProcessGroupLauncher.startInNewProcessGroup(command, environment, workingDir)
        val process = group.process
        val stdoutRef = AtomicReference("")
        val stderrRef = AtomicReference("")
        val outReader = Thread {
            runCatching {
                stdoutRef.set(readBoundedCommandOutput(process.inputStream))
            }
        }.apply { isDaemon = true; start() }
        val errReader = Thread {
            runCatching {
                stderrRef.set(readBoundedCommandOutput(process.errorStream))
            }
        }.apply { isDaemon = true; start() }

        val finished = try {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } finally {
            group.terminateProcessGroup(gracePeriodMs = 0)
        }
        if (!finished) {
            outReader.join(1000L)
            errReader.join(1000L)
            return@withContext CommandResult(
                exitCode = -1,
                stdout = stdoutRef.get(),
                stderr = "Command timed out after ${timeoutSeconds}s\n${stderrRef.get()}",
                timedOut = true,
            )
        }
        outReader.join(2000L)
        errReader.join(2000L)
        CommandResult(
            exitCode = process.exitValue(),
            stdout = stdoutRef.get(),
            stderr = stderrRef.get(),
        )
    }

    suspend fun runProotShortCommand(
        innerArgs: List<String>,
        timeoutSeconds: Long = 60L,
        httpProxy: String? = null,
    ): CommandResult {
        refreshResolvConf()
        val invocation = commandBuilder.buildExecCommand(
            innerArgs = innerArgs,
            httpProxy = httpProxy,
        )
        return runHostBinaryShortCommand(
            command = invocation.command,
            environment = invocation.environment,
            workingDir = invocation.workingDirectory,
            timeoutSeconds = timeoutSeconds,
        )
    }

    suspend fun runRuntimeDiagnostics(): RuntimeDiagnosticReport =
        withContext(Dispatchers.IO) {
            ensureRuntimeReady(forceReset = false)

            val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
            val elfTargets = listOfNotNull(
                paths.libprootBinary.takeIf { it.isFile },
                paths.libprootLoaderBinary.takeIf { it.isFile },
                paths.libtallocNativeSo.takeIf { it.isFile },
                paths.libandroidShmemNativeSo.takeIf { it.isFile },
                File(paths.usrDir, "bin/bash").takeIf { it.isFile },
                File(paths.usrDir, "bin/apt").takeIf { it.isFile },
                paths.agyBinary.takeIf { it.isFile },
            )
            val elfReports = elfTargets.map { ElfAlignmentInspector.inspect(it) }

            val prootVerRes = runHostBinaryShortCommand(
                command = listOf(paths.libprootBinary.path, "--version"),
                environment = mapOf(
                    "LD_LIBRARY_PATH" to paths.loaderLibDir.path,
                    "PROOT_TMP_DIR" to paths.usrTmpDir.path,
                    "PROOT_NO_SECCOMP" to "1",
                ),
                timeoutSeconds = 10L,
            )
            val prootBanner = parseProotVersion(prootVerRes.stdout + "\n" + prootVerRes.stderr)
                ?: "exit=${prootVerRes.exitCode}"

            if (primaryAbi != "arm64-v8a") {
                return@withContext RuntimeDiagnosticReport(
                    deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                    sdkInt = Build.VERSION.SDK_INT,
                    primaryAbi = primaryAbi,
                    kernelPageSizeBytes = pageSize,
                    bootstrapVersion = LOCKED_BOOTSTRAP_VERSION,
                    prootVersionBanner = prootBanner,
                    elfReports = elfReports,
                    uidOutput = "SKIPPED_NON_ARM64_HOST($primaryAbi)",
                    ldLibraryPathInsideProot = "",
                    aptVersionOutput = "SKIPPED_NON_ARM64_HOST($primaryAbi)",
                )
            }

            val shBin = "${RuntimePaths.TERMUX_PREFIX}/bin/sh"
            val uidRes = runProotShortCommand(listOf(shBin, "-c", "id -u"), timeoutSeconds = 20L)
            val ldRes = runProotShortCommand(
                listOf(shBin, "-c", "printf '%s' \"\${LD_LIBRARY_PATH:-}\""),
                timeoutSeconds = 20L,
            )
            val aptVerRes = runProotShortCommand(
                listOf("${RuntimePaths.TERMUX_PREFIX}/bin/apt", "--version"),
                timeoutSeconds = 20L,
            )
            RuntimeDiagnosticReport(
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                sdkInt = Build.VERSION.SDK_INT,
                primaryAbi = primaryAbi,
                kernelPageSizeBytes = pageSize,
                bootstrapVersion = LOCKED_BOOTSTRAP_VERSION,
                prootVersionBanner = prootBanner,
                elfReports = elfReports,
                uidOutput = if (uidRes.exitCode == 0) uidRes.stdout else "ERR(${uidRes.exitCode}): ${uidRes.stderr}",
                ldLibraryPathInsideProot = if (ldRes.exitCode == 0) ldRes.stdout else "检测失败",
                aptVersionOutput = if (aptVerRes.exitCode == 0) aptVerRes.stdout else "ERR(${aptVerRes.exitCode}): ${aptVerRes.stderr}",
            )
        }

    companion object {
        internal fun parseProotVersion(output: String): String? =
            Regex("""(?<![\d.])\d+(?:\.\d+){2,3}(?![\d.])""").find(output)?.value

        internal fun readBoundedCommandOutput(stream: java.io.InputStream): String =
            stream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                val buffer = CharArray(8192)
                val result = StringBuilder()
                // Keep draining after the cap so a verbose child cannot block on a full pipe.
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    result.append(buffer, 0, minOf(count, 64 * 1024 - result.length))
                }
                result.toString()
            }

        const val BOOTSTRAP_ASSET_NAME = "bootstrap-aarch64.zip"
        const val CACERT_ASSET_NAME = "cacert.pem"
        const val LOCKED_BOOTSTRAP_VERSION = "bootstrap-2026.11.15-r1+apt.android-7"
        const val V2_MCP_SERVER_NAME = "agydroid-device"

        internal fun parseSavedV2Mode(raw: String?): HostSecurityGuard.AuthorizationMode =
            when (raw?.trim()?.uppercase()) {
                HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY.name -> HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY
                HostSecurityGuard.AuthorizationMode.FULL_CONTROL.name -> HostSecurityGuard.AuthorizationMode.FULL_CONTROL
                else -> HostSecurityGuard.AuthorizationMode.DISABLED
            }

        internal suspend fun executeProductionCliLogout(
            paths: RuntimePaths,
            commandBuilder: ProotCommandBuilder,
            httpProxyUrl: String?,
            primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
            timeoutMs: Long = 4_000L,
            processGroupStarter: (ProotCommandBuilder.ProotInvocation) -> ProcessGroupLauncher.ManagedProcessGroup = { invocation ->
                ProcessGroupLauncher.startInNewProcessGroup(
                    command = invocation.command,
                    environment = invocation.environment,
                    workingDir = invocation.workingDirectory,
                )
            },
        ) {
            withContext(Dispatchers.IO) {
                if (primaryAbi != "arm64-v8a") {
                    throw CliLogoutSkippedException("当前宿主架构 ($primaryAbi) 不支持执行 ARM64 agy CLI，未运行远端登出")
                }
                if (!paths.agyBinary.isFile || !paths.agyBinary.canExecute()) {
                    throw CliLogoutSkippedException("本地 agy 可执行文件缺失或不可执行，无法运行 CLI 登出命令")
                }
                val acpInv = commandBuilder.buildAcpSessionCommand(
                    httpProxy = httpProxyUrl,
                    extraEnv = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
                )
                val group = processGroupStarter(acpInv)
                try {
                    thread(isDaemon = true, name = "agy-logout-stderr") {
                        try {
                            group.process.errorStream.use { stream ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (stream.read(buffer) != -1) {
                                    // Drain without retaining potentially sensitive CLI diagnostics.
                                }
                            }
                        } catch (_: IOException) {
                            // Process group termination can close the pipe during a read.
                        }
                    }
                    val confirmedRef = AtomicReference(false)
                    val errMsgRef = AtomicReference<String?>(null)
                    val readerThread = Thread {
                        runCatching {
                            group.process.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
                                val trimmed = line.trim()
                                if (!trimmed.startsWith("{")) return@forEachLine
                                val root = runCatching { AcpJson.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
                                    ?: return@forEachLine
                                val ver = root["jsonrpc"] as? JsonPrimitive
                                val idElem = root["id"] as? JsonPrimitive
                                if (ver?.isString == true && ver.content == "2.0" &&
                                    "method" !in root &&
                                    idElem != null && !idElem.isString && idElem.content == "2"
                                ) {
                                    val errElem = root["error"]
                                    if (errElem != null && errElem !is JsonNull) {
                                        errMsgRef.set(errElem.toString().take(200))
                                    } else if ("result" in root) {
                                        confirmedRef.set(true)
                                    }
                                }
                            }
                        }
                    }.apply { isDaemon = true; start() }

                    val payload =
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{"fs":{"readTextFile":false,"writeTextFile":false},"terminal":false}}}""" + "\n" +
                            """{"jsonrpc":"2.0","id":2,"method":"logout","params":{}}""" + "\n"
                    group.process.outputStream.write(payload.toByteArray(StandardCharsets.UTF_8))
                    group.process.outputStream.flush()
                    runCatching { group.process.outputStream.close() }

                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < deadline && !confirmedRef.get() && errMsgRef.get() == null) {
                        if (!group.isAlive() && !readerThread.isAlive) break
                        kotlinx.coroutines.delay(50L)
                    }
                    val remainingMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                    if (remainingMs > 0L && readerThread.isAlive && !confirmedRef.get() && errMsgRef.get() == null) {
                        readerThread.join(remainingMs)
                    }
                    errMsgRef.get()?.let { rpcErr ->
                        throw IOException("CLI logout 返回错误: $rpcErr")
                    }
                    if (!confirmedRef.get()) {
                        throw IOException("CLI logout 未在超时内返回确认响应")
                    }
                } finally {
                    group.terminateProcessGroup()
                }
            }
        }

        internal fun buildResolvConfContent(systemDnsServers: List<String>): String {
            val servers = LinkedHashSet<String>()
            systemDnsServers
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.contains('%') }
                .forEach { servers.add(it) }
            servers.add("8.8.8.8")
            servers.add("1.1.1.1")
            return servers.joinToString(separator = "\n", postfix = "\n") { "nameserver $it" }
        }

        private fun queryActiveDnsLiterals(context: Context): List<String> =
            runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
                val net = cm.activeNetwork ?: return emptyList()
                val props = cm.getLinkProperties(net) ?: return emptyList()
                props.dnsServers.mapNotNull { it.hostAddress }
            }.getOrDefault(emptyList())

        private fun linkOrCopyNativeLib(sourceSo: File, destLinkOrFile: File) {
            if (!sourceSo.isFile) return
            Files.deleteIfExists(destLinkOrFile.toPath())
            runCatching {
                Files.createSymbolicLink(destLinkOrFile.toPath(), Paths.get(sourceSo.absolutePath))
            }.onFailure {
                sourceSo.copyTo(destLinkOrFile, overwrite = true)
                setOwnerRwxOnly(destLinkOrFile)
            }
        }

        private fun setOwnerRwxOnly(file: File) {
            runCatching {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwx------"))
            }.onFailure {
                file.setReadable(true, true)
                file.setWritable(true, true)
                file.setExecutable(true, true)
            }
        }
    }
}
