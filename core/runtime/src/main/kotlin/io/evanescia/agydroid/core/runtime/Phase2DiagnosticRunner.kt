package io.evanescia.agydroid.core.runtime

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Executes non-destructive on-device Phase 2 verification checks on Android emulators and
 * native ARM64 devices, producing a structured Markdown report for `docs/compatibility-evidence.md`.
 */
class Phase2DiagnosticRunner(
    private val context: Context,
    private val runtimeEnvManager: RuntimeEnvManager,
) {
    data class Report(
        val deviceModel: String,
        val sdkInt: Int,
        val primaryAbi: String,
        val kernelPageSizeBytes: Long,
        val keystoreEncryptionPassed: Boolean,
        val fourChannelReport: NetworkProbe.FourChannelReport,
        val oauthBridgeSingleUseAndSsrfPassed: Boolean,
        val binaryRollbackSandboxPassed: Boolean,
        val authCancelReplayLogoutSandboxPassed: Boolean,
        val arm64OfficialAgySummary: String? = null,
        val arm64AcpLoginNonTtySummary: String? = null,
    ) {
        val allCoreChecksPassed: Boolean
            get() = keystoreEncryptionPassed &&
                oauthBridgeSingleUseAndSsrfPassed &&
                binaryRollbackSandboxPassed &&
                authCancelReplayLogoutSandboxPassed &&
                fourChannelReport.localLoopback == NetworkProbe.ProbeStatus.REACHABLE &&
                fourChannelReport.systemBrowser == NetworkProbe.ProbeStatus.MANUAL_VERIFICATION_REQUIRED

        fun toMarkdownEvidence(): String = buildString {
            appendLine("### Phase 2 四链路网络、灰度自检与多路径认证实测报告")
            appendLine("- **机型与系统**：`$deviceModel` (`SDK_INT=$sdkInt`, `primaryAbi=$primaryAbi`, `PAGESIZE=$kernelPageSizeBytes`)")
            appendLine("- **Android Keystore 加密存储 (`EncryptedSharedPreferences`)**：`${if (keystoreEncryptionPassed) "通过" else "失败"}`")
            appendLine("- **OAuthBridge 单次令牌防重放与非回环 SSRF 阻断**：`${if (oauthBridgeSingleUseAndSsrfPassed) "通过" else "失败"}`")
            appendLine("- **损坏/未授权二进制拦截与 `agy.bak` 自动回滚沙箱验证**：`${if (binaryRollbackSandboxPassed) "通过" else "失败"}`")
            appendLine("- **登录进程组 (`-pgid`) 取消回收、手动 `127.0.0.1` 回调重放、API Key 配置与登出清凭据验证**：`${if (authCancelReplayLogoutSandboxPassed) "通过" else "失败"}`")
            appendLine(fourChannelReport.toMarkdownSummary().trimEnd())
            arm64OfficialAgySummary?.let {
                appendLine("- **ARM64 真机官方 `agy` 下载/校验与 `proot` ACP `initialize` 握手自检**：$it")
            }
            arm64AcpLoginNonTtySummary?.let {
                appendLine("- **ARM64 真机 `agy acp --login` 无 TTY 授权链接捕获与进程组回收实测**：$it")
            }
        }
    }

    suspend fun runDiagnostics(
        runArm64LiveAgyChecks: Boolean = false,
    ): Report = withContext(Dispatchers.IO) {
        runtimeEnvManager.ensureRuntimeReady(forceReset = false)

        val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)

        val keystoreOk = verifyAndroidKeystorePrefs()
        val probeReport = runtimeEnvManager.runFourChannelProbe()
        val bridgeOk = verifyOAuthBridgeOnDevice()
        val rollbackOk = verifyBinaryInterceptionAndRollbackSandbox()
        val authSandboxOk = verifyAuthProcessGroupReplayAndLogoutSandbox()

        var arm64BinarySummary: String? = null
        var arm64LoginSummary: String? = null

        if (runArm64LiveAgyChecks && primaryAbi == "arm64-v8a") {
            arm64BinarySummary = verifyOrInstallRealArm64Agy()
            if (runtimeEnvManager.binaryManager.isInstalled()) {
                arm64LoginSummary = verifyRealArm64AcpLoginNonTty()
            }
        }

        Report(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            sdkInt = Build.VERSION.SDK_INT,
            primaryAbi = primaryAbi,
            kernelPageSizeBytes = pageSize,
            keystoreEncryptionPassed = keystoreOk,
            fourChannelReport = probeReport,
            oauthBridgeSingleUseAndSsrfPassed = bridgeOk,
            binaryRollbackSandboxPassed = rollbackOk,
            authCancelReplayLogoutSandboxPassed = authSandboxOk,
            arm64OfficialAgySummary = arm64BinarySummary,
            arm64AcpLoginNonTtySummary = arm64LoginSummary,
        )
    }

    @Suppress("DEPRECATION")
    private fun verifyAndroidKeystorePrefs(): Boolean = runCatching {
        val appCtx = context.applicationContext
        val mk = MasterKey.Builder(appCtx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        val prefs = EncryptedSharedPreferences.create(
            appCtx,
            "agydroid_phase2_diag_keystore_check",
            mk,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
        val probeVal = "diag-${System.nanoTime()}"
        prefs.edit().putString("k", probeVal).commit()
        val readBack = prefs.getString("k", null)
        prefs.edit().clear().commit()
        readBack == probeVal
    }.getOrDefault(false)

    private fun verifyOAuthBridgeOnDevice(): Boolean = runCatching {
        val bridge = OAuthBridgeServer()
        try {
            val session = bridge.startSession()
            val client = OkHttpProxyFactory.buildLoopbackDirectClient()
            val testUrl = "https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=http%3A%2F%2F127.0.0.1%3A45123%2Fcallback&state=st1"

            // 1. Wrong token -> 401
            val badCode = client.newCall(
                okhttp3.Request.Builder()
                    .url("http://127.0.0.1:${session.port}/open-url")
                    .header(OAuthBridgeServer.HEADER_BRIDGE_TOKEN, "wrong")
                    .post(testUrl.toByteArray().toRequestBody(null))
                    .build(),
            ).execute().use { it.code }
            if (badCode != 401) return@runCatching false

            // 2. Valid token -> 200
            val okCode = client.newCall(
                okhttp3.Request.Builder()
                    .url("http://127.0.0.1:${session.port}/open-url")
                    .header(OAuthBridgeServer.HEADER_BRIDGE_TOKEN, session.token)
                    .post(testUrl.toByteArray().toRequestBody(null))
                    .build(),
            ).execute().use { it.code }
            if (okCode != 200 || session.reportedPayload()?.expectedCallbackPort != 45123) {
                return@runCatching false
            }

            // 3. Reused single-use token -> 403
            val replayCode = client.newCall(
                okhttp3.Request.Builder()
                    .url("http://127.0.0.1:${session.port}/open-url")
                    .header(OAuthBridgeServer.HEADER_BRIDGE_TOKEN, session.token)
                    .post(testUrl.toByteArray().toRequestBody(null))
                    .build(),
            ).execute().use { it.code }
            if (replayCode != 403) return@runCatching false

            // 4. SSRF external host blocked
            val ssrfBlocked = runCatching {
                bridge.validateManualCallbackUrl("http://8.8.8.8:45123/callback?code=abc")
                false
            }.getOrDefault(true)
            ssrfBlocked
        } finally {
            bridge.stop()
        }
    }.getOrDefault(false)

    private suspend fun verifyBinaryInterceptionAndRollbackSandbox(): Boolean = runCatching {
        val sandboxRoot = File(runtimeEnvManager.paths.tmpStagingDir, "phase2-bin-sandbox")
        BootstrapInstaller.deleteTreeNoFollow(sandboxRoot)
        try {
            val sandboxPaths = RuntimePaths.fromAppDataDir(
                appDataDir = sandboxRoot,
                nativeLibraryDir = runtimeEnvManager.paths.nativeLibraryDir,
            )
            val store = InMemoryRuntimeSecretStore()
            val v1Bytes = buildMinimalArm64Elf(pAlign = 16384L, tag = "GOOD_V1")
            val brokenAcpBytes = buildMinimalArm64Elf(pAlign = 16384L, tag = "BAD_ACP")

            val mgr = AgyBinaryManager(
                paths = sandboxPaths,
                secretStore = store,
                kernelPageSizeProvider = { 16384L },
                smokeTester = { f, _ ->
                    val content = String(f.readBytes(), StandardCharsets.ISO_8859_1)
                    if ("BAD_ACP" in content) {
                        AgyBinaryManager.SmokeTestOutcome(passed = false, failureReason = "mock handshake failure")
                    } else {
                        AgyBinaryManager.SmokeTestOutcome(
                            passed = true,
                            versionOutput = "1.5.18",
                            protocolVersion = AcpMethods.SUPPORTED_PROTOCOL_VERSION,
                        )
                    }
                },
            )

            val c1 = mgr.prepareCustomImportCandidate({ ByteArrayInputStream(v1Bytes) }, "good.bin")
            val blockedWithoutConsent = runCatching {
                mgr.installCustomCandidate(c1, userExplicitlyAcceptedRisk = false)
                false
            }.getOrDefault(true)
            if (!blockedWithoutConsent) return@runCatching false

            mgr.installCustomCandidate(c1, userExplicitlyAcceptedRisk = true)

            val cBad = mgr.prepareCustomImportCandidate({ ByteArrayInputStream(brokenAcpBytes) }, "bad.bin")
            val blockedBadSmoke = runCatching {
                mgr.installCustomCandidate(cBad, userExplicitlyAcceptedRisk = true)
                false
            }.getOrDefault(true)
            if (!blockedBadSmoke) return@runCatching false

            // Simulate corrupted overwrite after backup and verify automatic rollback
            sandboxPaths.agyBinary.copyTo(sandboxPaths.agyBackupBinary, overwrite = true)
            store.backupBinaryMetadata = store.activeBinaryMetadata
            sandboxPaths.agyBinary.writeBytes("CORRUPTED".toByteArray())

            val health = mgr.verifyInstalledBinaryOrRollback()
            health.rolledBackToBackup &&
                String(sandboxPaths.agyBinary.readBytes(), StandardCharsets.ISO_8859_1).contains("GOOD_V1")
        } finally {
            BootstrapInstaller.deleteTreeNoFollow(sandboxRoot)
        }
    }.getOrDefault(false)

    private suspend fun verifyAuthProcessGroupReplayAndLogoutSandbox(): Boolean = runCatching {
        val sandboxRoot = File(runtimeEnvManager.paths.tmpStagingDir, "phase2-auth-sandbox")
        BootstrapInstaller.deleteTreeNoFollow(sandboxRoot)
        try {
            val sandboxPaths = RuntimePaths.fromAppDataDir(
                appDataDir = sandboxRoot,
                nativeLibraryDir = runtimeEnvManager.paths.nativeLibraryDir,
            )
            val store = InMemoryRuntimeSecretStore()
            val childPidFile = File(sandboxRoot, "grandchild.pid")

            // Part A: Process-group cancel on Android (`/system/bin/sh`)
            val cancelMgr = AgyAuthManager(
                paths = sandboxPaths,
                secretStore = store,
                loginProcessStarter = { _, _, _, _ ->
                    val cmd = "sleep 30 &\necho $! > '${childPidFile.absolutePath}'\necho 'https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=http%3A%2F%2F127.0.0.1%3A46111%2Fcallback'\nwait"
                    ProcessGroupLauncher.startInNewProcessGroup(
                        command = listOf("/system/bin/sh", "-c", cmd),
                        environment = emptyMap(),
                        workingDir = sandboxRoot,
                    )
                },
            )
            cancelMgr.startGoogleOAuthLogin()
            var waited = 0
            while (waited < 40 && !childPidFile.isFile) {
                delay(50L)
                waited++
            }
            cancelMgr.markBrowserLaunched()
            cancelMgr.onHostActivityResumed(gracePeriodMs = 100L)
            val childPid = childPidFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
            cancelMgr.cancelActiveOAuthLogin()
            delay(200L)
            if (childPid != null && File("/proc/$childPid").exists()) {
                return@runCatching false
            }

            // Part B: Manual 127.0.0.1 callback replay + API Key + Logout cleanup
            val cbSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            val cbPort = cbSocket.localPort
            val gotCallback = AtomicBoolean(false)
            Thread {
                runCatching {
                    cbSocket.use { srv ->
                        srv.soTimeout = 5000
                        srv.accept().use { s ->
                            val reqLine = s.getInputStream().bufferedReader().readLine().orEmpty()
                            if ("code=android_diag_ok" in reqLine) {
                                gotCallback.set(true)
                                File(sandboxPaths.geminiDir, "oauth_creds.json").apply {
                                    parentFile?.mkdirs()
                                    writeText("""{"access_token":"ya29.test"}""")
                                }
                            }
                            s.getOutputStream().write(
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(),
                            )
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val doneMarker = File(sandboxRoot, "cb.done")
            val replayMgr = AgyAuthManager(
                paths = sandboxPaths,
                secretStore = store,
                loginProcessStarter = { _, _, _, _ ->
                    val script = "echo 'https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=http%3A%2F%2F127.0.0.1%3A$cbPort%2Fcallback'\ni=0\nwhile [ ! -f '${doneMarker.absolutePath}' ] && [ \$i -lt 50 ]; do sleep 0.1; i=\$((i+1)); done"
                    ProcessGroupLauncher.startInNewProcessGroup(
                        command = listOf("/system/bin/sh", "-c", script),
                        environment = emptyMap(),
                        workingDir = sandboxRoot,
                    )
                },
            )
            replayMgr.startGoogleOAuthLogin()
            var w2 = 0
            while (w2 < 40 &&
                (replayMgr.loginFlowState.value as? AgyAuthManager.OAuthLoginFlowState.AwaitingBrowserCallback)?.expectedCallbackPort != cbPort
            ) {
                delay(50L)
                w2++
            }
            val repRes = replayMgr.replayManualCallbackUrl("http://127.0.0.1:$cbPort/callback?code=android_diag_ok")
            doneMarker.writeText("1")
            if (!repRes.success || !gotCallback.get()) return@runCatching false

            // API Key offline persistence & deterministic logout
            File(sandboxPaths.defaultWorkspaceDir, "keep.txt").apply {
                parentFile?.mkdirs()
                writeText("workspace-ok")
            }
            replayMgr.configureGeminiApiKey("AIzaSyDiagOfflineTestKey123456", verifyConnectivity = false)
            if (!sandboxPaths.cliSettingsFile.readText().contains("\"gemini\"")) return@runCatching false

            replayMgr.logout()
            replayMgr.findOAuthCredentialFiles().isEmpty() &&
                File(sandboxPaths.defaultWorkspaceDir, "keep.txt").isFile &&
                !sandboxPaths.cliSettingsFile.readText().contains("\"gemini\"")
        } finally {
            BootstrapInstaller.deleteTreeNoFollow(sandboxRoot)
        }
    }.getOrDefault(false)

    private suspend fun verifyOrInstallRealArm64Agy(): String =
        runCatching {
            val binMgr = runtimeEnvManager.binaryManager
            if (!binMgr.isInstalled()) {
                val res = binMgr.installFromOfficialRelease()
                "下载并校验通过：`version=${res.metadata.version}`, `sha256=${res.metadata.sha256}`, `protocolVersion=${res.smokeOutcome.protocolVersion}`"
            } else {
                val check = binMgr.verifyInstalledBinaryOrRollback()
                val sha = AgyBinaryManager.computeFileHashHex(runtimeEnvManager.paths.agyBinary, "SHA-256")
                "已安装二进制健康自检：`healthy=${check.healthy}`, `sha256=$sha` (${check.message})"
            }
        }.getOrElse { err ->
            "失败：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}"
        }

    private suspend fun verifyRealArm64AcpLoginNonTty(): String =
        runCatching {
            val authMgr = runtimeEnvManager.authManager
            authMgr.startGoogleOAuthLogin()
            var waitedMs = 0L
            var capturedUrl: String? = null
            var callbackPort: Int? = null
            while (waitedMs < 15_000L) {
                val st = authMgr.loginFlowState.value
                if (st is AgyAuthManager.OAuthLoginFlowState.AwaitingBrowserCallback && !st.authUrl.isNullOrBlank()) {
                    capturedUrl = st.authUrl
                    callbackPort = st.expectedCallbackPort
                    break
                }
                if (st is AgyAuthManager.OAuthLoginFlowState.CancelledOrFailed ||
                    st is AgyAuthManager.OAuthLoginFlowState.Completed
                ) {
                    break
                }
                delay(200L)
                waitedMs += 200L
            }
            val tokenConsumed = authMgr.oauthBridgeServer.currentSession()?.isTokenConsumed() == true
            val finalStateBeforeCancel = authMgr.loginFlowState.value
            authMgr.cancelActiveOAuthLogin("Phase 2 非交互登录探测完成，自动回收登录进程组")

            if (!capturedUrl.isNullOrBlank()) {
                val host = runCatching { java.net.URI(capturedUrl).host }.getOrDefault("unknown")
                "通过（耗时 ${waitedMs}ms 捕获授权主机 `$host`，单次令牌桥接消费=`$tokenConsumed`，本地回调监听端口=`${callbackPort ?: "动态"}`，随后成功回收 `-pgid` 进程组）"
            } else {
                "未捕获 URL（状态：`$finalStateBeforeCancel`）"
            }
        }.getOrElse { err ->
            "异常：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}"
        }

    private fun buildMinimalArm64Elf(pAlign: Long, tag: String): ByteArray {
        val tagBytes = tag.toByteArray(StandardCharsets.US_ASCII)
        val total = 64 + 56 + tagBytes.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x7F.toByte()).put('E'.code.toByte()).put('L'.code.toByte()).put('F'.code.toByte())
        buf.put(2.toByte()).put(1.toByte()).put(1.toByte())
        repeat(9) { buf.put(0.toByte()) }
        buf.putShort(3).putShort(ElfAlignmentInspector.EM_AARCH64.toShort()).putInt(1)
        buf.putLong(0x1000L).putLong(64L).putLong(0L).putInt(0)
        buf.putShort(64).putShort(56).putShort(1).putShort(0).putShort(0).putShort(0)
        buf.putInt(1).putInt(5).putLong(0L).putLong(0L).putLong(0L)
        buf.putLong(total.toLong()).putLong(total.toLong()).putLong(pAlign)
        buf.put(tagBytes)
        return buf.array()
    }
}
