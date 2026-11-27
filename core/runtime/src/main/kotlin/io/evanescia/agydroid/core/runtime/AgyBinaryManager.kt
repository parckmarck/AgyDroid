package io.evanescia.agydroid.core.runtime

import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import io.evanescia.agydroid.core.acp.protocol.InitializeHandshakeValidator
import io.evanescia.agydroid.core.acp.protocol.InitializeParams
import io.evanescia.agydroid.core.acp.protocol.InitializeResult
import io.evanescia.agydroid.core.acp.protocol.JsonRpcRequest
import io.evanescia.agydroid.core.acp.transport.AcpProcessTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

class InsecureTransportException(message: String) : SecurityException(message)

class HashVerificationException(
    val algorithm: String,
    val expectedHex: String,
    val actualHex: String,
) : SecurityException(
    "官方二进制压缩包 $algorithm 哈希不匹配（预期 ${expectedHex.take(16)}...，实际 ${actualHex.take(16)}...），已阻断安装并清理临时文件",
)

class RiskConsentRequiredException(
    message: String = "自定义导入二进制无官方签名或可信哈希源，必须由用户显式勾选风险确认后方可执行安装",
) : SecurityException(message)

class BinaryValidationException(
    val step: AgyBinaryManager.ValidationStep,
    message: String,
    val rolledBackToBackup: Boolean = false,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Five-step atomic installation, ELF/ACP handshake smoke-test, and `agy.bak` rollback manager:
 * 1. Staging (`files/tmp/agy.staging` with `0700`);
 * 2. Static ELF64 check (`EM_AARCH64` + kernel page size alignment `p_align >= 0x4000` on 16KB kernels);
 * 3. Smoke test inside `proot` (10s timeout: `agy --version` + minimal `agy acp --stdio` `initialize` `protocolVersion == 1`);
 * 4. Atomic backup of working `files/bin/agy` -> `files/bin/agy.bak` and atomic swap `agy.staging` -> `files/bin/agy`;
 * 5. Automatic or one-click rollback from `agy.bak` on broken upgrades or failed imports.
 */
class AgyBinaryManager(
    private val paths: RuntimePaths,
    private val secretStore: RuntimeSecretStore = InMemoryRuntimeSecretStore(),
    private val clientFactory: (String?) -> OkHttpClient = { proxy ->
        OkHttpProxyFactory.buildExternalClient(
            httpProxyUrl = proxy,
            connectTimeoutSeconds = 20L,
            readTimeoutSeconds = 120L,
        )
    },
    private val kernelPageSizeProvider: () -> Long = {
        runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
    },
    private val smokeTester: BinarySmokeTester? = null,
    private val allowLoopbackHttpForTesting: Boolean = false,
    private val smokeTimeoutSeconds: Long = SMOKE_TEST_TIMEOUT_SECONDS,
) {
    @Serializable
    enum class SourceTrustLevel {
        OFFICIAL_HTTPS_HASH_VERIFIED,
        UNVERIFIED_CUSTOM_IMPORT_REQUIRES_RISK_CONSENT,
    }

    enum class ValidationStep {
        DOWNLOAD_OR_EXTRACT,
        ELF_STATIC_CHECK,
        ACP_SMOKE_TEST,
        ATOMIC_SWAP,
    }

    @Serializable
    data class OfficialReleaseManifest(
        val version: String,
        val url: String,
        val sha512: String? = null,
        val sha256: String? = null,
    )

    data class SmokeTestOutcome(
        val passed: Boolean,
        val versionOutput: String = "",
        val protocolVersion: Int? = null,
        val failureReason: String = "",
    )

    fun interface BinarySmokeTester {
        suspend fun runSmokeTest(stagingBinary: File, httpProxyUrl: String?): SmokeTestOutcome
    }

    /**
     * Pre-inspected custom import candidate presented to the user BEFORE execution/installation.
     * Per Section 6.1, UI must NEVER display "校验通过" for custom imports — only actual SHA-256,
     * ELF metadata, and an explicit dynamic code execution risk confirmation prompt.
     */
    data class CustomImportCandidate(
        val candidateFile: File,
        val fileSizeBytes: Long,
        val actualSha256: String,
        val elfReport: ElfAlignmentInspector.ElfAlignmentReport,
        val sourceLabel: String,
    ) {
        val trustLevel: SourceTrustLevel = SourceTrustLevel.UNVERIFIED_CUSTOM_IMPORT_REQUIRES_RISK_CONSENT

        val untrustedWarningBanner: String
            get() = "未验证来源（无官方签名或可信哈希源）：请核对下方实际 SHA-256 与 ELF 架构，确认来源可信后再继续。"
    }

    data class InstallResult(
        val metadata: InstalledBinaryMetadata,
        val elfReport: ElfAlignmentInspector.ElfAlignmentReport,
        val smokeOutcome: SmokeTestOutcome,
        val backedUpPreviousBinary: Boolean,
    )

    data class HealthCheckOrRollbackResult(
        val healthy: Boolean,
        val rolledBackToBackup: Boolean,
        val message: String,
    )

    fun isInstalled(): Boolean = paths.agyBinary.isFile && paths.agyBinary.canExecute()

    fun canRollback(): Boolean = paths.agyBackupBinary.isFile && paths.agyBackupBinary.length() > 0L

    fun activeMetadata(): InstalledBinaryMetadata? = secretStore.activeBinaryMetadata

    fun backupMetadata(): InstalledBinaryMetadata? = secretStore.backupBinaryMetadata

    /**
     * Restores `files/bin/agy.bak` ONLY after verifying that the backup binary itself passes
     * ELF/page-alignment and bootability (`smokeTester` or `--version`) checks.
     */
    suspend fun rollbackToBackup(
        httpProxyUrl: String? = secretStore.httpProxyUrl,
    ): Boolean = withContext(Dispatchers.IO) {
        val backup = paths.agyBackupBinary
        if (!backup.isFile || backup.length() <= 0L) return@withContext false
        paths.binDir.mkdirs()
        paths.tmpStagingDir.mkdirs()

        val current = paths.agyBinary
        val tempFailed = File(paths.tmpStagingDir, "agy.failed.${System.nanoTime()}")
        val tempRestore = File(paths.tmpStagingDir, "agy.restore.${System.nanoTime()}")
        var safeToDeletePrevCopy = true

        fun restorePreviousActiveAfterAbort() {
            if (tempFailed.exists()) {
                val restoredPrev = runCatching {
                    moveAtomicallyOrCopy(tempFailed, current)
                    setOwnerRwxOnly(current)
                    current.isFile && current.length() > 0L && current.canExecute()
                }.getOrDefault(false)
                safeToDeletePrevCopy = restoredPrev
            } else {
                current.delete()
            }
        }

        try {
            backup.copyTo(tempRestore, overwrite = true)
            setOwnerRwxOnly(tempRestore)

            if (!verifyCandidateBootable(tempRestore, httpProxyUrl)) {
                return@withContext false
            }

            if (current.exists()) {
                safeToDeletePrevCopy = false
                moveAtomicallyOrCopy(current, tempFailed)
                setOwnerRwxOnly(tempFailed)
            }
            try {
                moveAtomicallyOrCopy(tempRestore, current)
                setOwnerRwxOnly(current)
            } catch (swapErr: Throwable) {
                restorePreviousActiveAfterAbort()
                return@withContext false
            }

            if (!current.isFile || !current.canExecute() || !verifyCandidateBootable(current, httpProxyUrl)) {
                restorePreviousActiveAfterAbort()
                return@withContext false
            }
            safeToDeletePrevCopy = true

            val bakMeta = secretStore.backupBinaryMetadata
            if (bakMeta != null) {
                secretStore.activeBinaryMetadata = bakMeta
            } else {
                val restoredSha = runCatching { computeFileHashHex(current, "SHA-256") }.getOrNull()
                if (!restoredSha.isNullOrBlank()) {
                    val prev = secretStore.activeBinaryMetadata
                    secretStore.activeBinaryMetadata = InstalledBinaryMetadata(
                        version = prev?.version?.takeIf { prev.sha256 == restoredSha } ?: "restored-from-bak",
                        sha256 = restoredSha,
                        trustLevel = prev?.trustLevel ?: SourceTrustLevel.OFFICIAL_HTTPS_HASH_VERIFIED,
                        sourceDescription = "从 agy.bak 回滚恢复",
                        installedAtEpochMs = System.currentTimeMillis(),
                    )
                }
            }
            runCatching { File(paths.runDir, "agy-update-failed.tx").delete() }
            true
        } finally {
            tempRestore.delete()
            if (safeToDeletePrevCopy) {
                tempFailed.delete()
            }
        }
    }

    private suspend fun verifyCandidateBootable(
        candidate: File,
        httpProxyUrl: String?,
    ): Boolean {
        if (!candidate.isFile || candidate.length() < 4L || !candidate.canExecute()) {
            return false
        }
        val tester = smokeTester
        if (tester != null) {
            return runCatching { tester.runSmokeTest(candidate, httpProxyUrl).passed }.getOrDefault(false)
        }

        val magic = ByteArray(4)
        val n = runCatching { candidate.inputStream().use { it.read(magic) } }.getOrDefault(0)
        if (n < 2) return false

        // Support POSIX `#!` test/shim scripts in unit and on-device sandbox diagnostics
        // with full timed `--version` + `acp --stdio` (`protocolVersion == 1`) handshake verification.
        if (magic[0] == '#'.code.toByte() && magic[1] == '!'.code.toByte()) {
            return verifyScriptCandidateWithAcpHandshake(candidate, smokeTimeoutSeconds)
        }

        // Otherwise require a valid 64-bit ARM64 ELF compatible with the host page size
        if (n >= 4 &&
            magic[0] == 0x7F.toByte() &&
            magic[1] == 'E'.code.toByte() &&
            magic[2] == 'L'.code.toByte() &&
            magic[3] == 'F'.code.toByte()
        ) {
            val report = runCatching { ElfAlignmentInspector.inspect(candidate) }.getOrNull() ?: return false
            return report.isCompatibleWithKernelPageSize(kernelPageSizeProvider())
        }

        return false
    }

    private fun verifyScriptCandidateWithAcpHandshake(
        candidate: File,
        timeoutSeconds: Long,
    ): Boolean {
        val verOk = runCatching {
            val pb = ProcessBuilder("/bin/sh", candidate.absolutePath, "--version")
            pb.environment()["AGY_CLI_DISABLE_AUTO_UPDATE"] = "true"
            val proc = pb.start()
            val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        }.getOrDefault(false)
        if (!verOk) return false

        val procGroup = runCatching {
            ProcessGroupLauncher.startInNewProcessGroup(
                command = listOf("/bin/sh", candidate.absolutePath, "acp", "--stdio"),
                environment = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
                workingDir = paths.tmpStagingDir.apply { mkdirs() },
            )
        }.getOrNull() ?: return false

        return try {
            val initRes = executeStrictAcpInitializeHandshake(
                procGroup = procGroup,
                timeoutSeconds = timeoutSeconds,
            )
            runCatching { procGroup.process.outputStream.close() }
            if (initRes.protocolVersion != AcpMethods.SUPPORTED_PROTOCOL_VERSION) {
                false
            } else {
                val exitedAfterEof = procGroup.process.waitFor(2, TimeUnit.SECONDS)
                !exitedAfterEof || procGroup.process.exitValue() == 0
            }
        } catch (_: Throwable) {
            false
        } finally {
            procGroup.terminateProcessGroup()
        }
    }

    suspend fun fetchOfficialManifest(
        manifestUrl: String = OFFICIAL_MANIFEST_URL,
        httpProxyUrl: String? = secretStore.httpProxyUrl,
    ): OfficialReleaseManifest = withContext(Dispatchers.IO) {
        enforceHttpsUrl(manifestUrl, "官方更新清单地址")
        val client = clientFactory(httpProxyUrl)
        val req = Request.Builder()
            .url(manifestUrl)
            .get()
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("拉取官方更新清单失败：HTTP ${resp.code}")
            }
            val raw = resp.body?.string().orEmpty()
            val manifest = AcpJson.decodeFromString(OfficialReleaseManifest.serializer(), raw)
            enforceHttpsUrl(manifest.url, "官方二进制下载地址")
            if (manifest.sha512.isNullOrBlank() && manifest.sha256.isNullOrBlank()) {
                throw SecurityException("官方更新清单缺少哈希摘要字段 (sha512/sha256)，拒绝不安全下载")
            }
            manifest
        }
    }

    suspend fun installFromOfficialRelease(
        manifestUrl: String = OFFICIAL_MANIFEST_URL,
        httpProxyUrl: String? = secretStore.httpProxyUrl,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): InstallResult = withContext(Dispatchers.IO) {
        val manifest = fetchOfficialManifest(manifestUrl = manifestUrl, httpProxyUrl = httpProxyUrl)
        enforceHttpsUrl(manifest.url, "官方二进制下载地址")

        paths.tmpStagingDir.mkdirs()
        val downloadFile = File(paths.tmpStagingDir, "agy.download")
        val stagingFile = File(paths.tmpStagingDir, "agy.staging")
        downloadFile.delete()
        stagingFile.delete()

        try {
            val client = clientFactory(httpProxyUrl)
            val request = Request.Builder().url(manifest.url).get().build()
            val (actualSha256, actualSha512) = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("下载官方 agy 压缩包失败：HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("官方下载响应体为空")
                val totalBytes = body.contentLength()
                streamWithDualHash(
                    input = body.byteStream(),
                    destFile = downloadFile,
                    totalBytes = totalBytes,
                    onProgress = onProgress,
                )
            }

            manifest.sha256?.trim()?.takeIf { it.isNotEmpty() }?.let { expected256 ->
                if (!expected256.equals(actualSha256, ignoreCase = true)) {
                    downloadFile.delete()
                    throw HashVerificationException("SHA-256", expected256, actualSha256)
                }
            }
            manifest.sha512?.trim()?.takeIf { it.isNotEmpty() }?.let { expected512 ->
                if (!expected512.equals(actualSha512, ignoreCase = true)) {
                    downloadFile.delete()
                    throw HashVerificationException("SHA-512", expected512, actualSha512)
                }
            }

            extractPayloadToExecutableBinary(sourceFile = downloadFile, destBinaryFile = stagingFile)

            executeFiveStepPipeline(
                stagingFile = stagingFile,
                declaredVersion = manifest.version,
                trustLevel = SourceTrustLevel.OFFICIAL_HTTPS_HASH_VERIFIED,
                sourceDescription = "官方在线下载 (${manifest.version})",
                httpProxyUrl = httpProxyUrl,
            )
        } finally {
            downloadFile.delete()
            stagingFile.delete()
        }
    }

    /**
     * Stages an unverified local file or custom stream so the UI can display its real SHA-256
     * and ELF header report and ask for explicit high-risk execution consent.
     */
    suspend fun prepareCustomImportCandidate(
        openInput: () -> InputStream,
        sourceLabel: String,
    ): CustomImportCandidate = withContext(Dispatchers.IO) {
        paths.tmpStagingDir.mkdirs()
        val rawImportTemp = File(paths.tmpStagingDir, "agy.import.raw")
        val candidateFile = File(paths.tmpStagingDir, "agy.import.candidate")
        rawImportTemp.delete()
        candidateFile.delete()

        try {
            openInput().use { input ->
                rawImportTemp.outputStream().use { out ->
                    copyBounded(input, out, MAX_EXTRACTED_BINARY_BYTES)
                }
            }
            extractPayloadToExecutableBinary(sourceFile = rawImportTemp, destBinaryFile = candidateFile)
            val sha256 = computeFileHashHex(candidateFile, "SHA-256")
            val elfReport = ElfAlignmentInspector.inspect(candidateFile)
            CustomImportCandidate(
                candidateFile = candidateFile,
                fileSizeBytes = candidateFile.length(),
                actualSha256 = sha256,
                elfReport = elfReport,
                sourceLabel = sourceLabel,
            )
        } catch (t: Throwable) {
            candidateFile.delete()
            throw BinaryValidationException(
                step = ValidationStep.DOWNLOAD_OR_EXTRACT,
                message = "解析导入文件失败：${t.message ?: t::class.simpleName}",
                cause = t,
            )
        } finally {
            rawImportTemp.delete()
        }
    }

    fun discardCustomCandidate(candidate: CustomImportCandidate) {
        candidate.candidateFile.delete()
    }

    suspend fun installCustomCandidate(
        candidate: CustomImportCandidate,
        userExplicitlyAcceptedRisk: Boolean,
        httpProxyUrl: String? = secretStore.httpProxyUrl,
    ): InstallResult = withContext(Dispatchers.IO) {
        if (!userExplicitlyAcceptedRisk) {
            throw RiskConsentRequiredException()
        }
        if (!candidate.candidateFile.isFile) {
            throw BinaryValidationException(
                step = ValidationStep.DOWNLOAD_OR_EXTRACT,
                message = "待导入候选文件不存在或已失效，请重新选择文件",
            )
        }

        val stagingFile = File(paths.tmpStagingDir, "agy.staging")
        stagingFile.delete()
        try {
            moveAtomicallyOrCopy(candidate.candidateFile, stagingFile)
            executeFiveStepPipeline(
                stagingFile = stagingFile,
                declaredVersion = null,
                trustLevel = SourceTrustLevel.UNVERIFIED_CUSTOM_IMPORT_REQUIRES_RISK_CONSENT,
                sourceDescription = "手动本地导入 (${candidate.sourceLabel})",
                httpProxyUrl = httpProxyUrl,
            )
        } finally {
            candidate.candidateFile.delete()
            stagingFile.delete()
        }
    }

    /**
     * Verifies the currently installed `files/bin/agy` (e.g. after terminal `agy update`) and
     * automatically restores `files/bin/agy.bak` if the active binary is corrupted or incompatible.
     */
    suspend fun verifyInstalledBinaryOrRollback(
        httpProxyUrl: String? = secretStore.httpProxyUrl,
    ): HealthCheckOrRollbackResult = withContext(Dispatchers.IO) {
        val current = paths.agyBinary
        if (!current.isFile) {
            if (canRollback() && rollbackToBackup()) {
                return@withContext HealthCheckOrRollbackResult(
                    healthy = false,
                    rolledBackToBackup = true,
                    message = "检测到 agy 缺失，已自动回滚恢复至上一可用版本 agy.bak。",
                )
            }
            return@withContext HealthCheckOrRollbackResult(
                healthy = false,
                rolledBackToBackup = false,
                message = "尚未安装 agy 二进制。",
            )
        }

        val pageSize = kernelPageSizeProvider()
        val elfReport = runCatching { ElfAlignmentInspector.inspect(current) }.getOrNull()
        if (elfReport == null || !elfReport.isCompatibleWithKernelPageSize(pageSize)) {
            val rolledBack = canRollback() && rollbackToBackup()
            return@withContext HealthCheckOrRollbackResult(
                healthy = false,
                rolledBackToBackup = rolledBack,
                message = if (rolledBack) {
                    "当前 agy ELF 头或页对齐校验失败，已自动回滚至 agy.bak。"
                } else {
                    "当前 agy ELF 头或页对齐校验失败，且无可用备份。"
                },
            )
        }

        val tester = smokeTester
        if (tester != null) {
            val smoke = runCatching { tester.runSmokeTest(current, httpProxyUrl) }
                .getOrElse { err -> SmokeTestOutcome(passed = false, failureReason = err.message.orEmpty()) }
            if (!smoke.passed) {
                val rolledBack = canRollback() && rollbackToBackup()
                return@withContext HealthCheckOrRollbackResult(
                    healthy = false,
                    rolledBackToBackup = rolledBack,
                    message = if (rolledBack) {
                        "当前 agy 启动握手自检失败（${smoke.failureReason}），已自动回滚至 agy.bak。"
                    } else {
                        "当前 agy 启动握手自检失败（${smoke.failureReason}），且无可用备份。"
                    },
                )
            }
        }

        HealthCheckOrRollbackResult(
            healthy = true,
            rolledBackToBackup = false,
            message = "当前 agy 二进制状态正常。",
        )
    }

    private suspend fun executeFiveStepPipeline(
        stagingFile: File,
        declaredVersion: String?,
        trustLevel: SourceTrustLevel,
        sourceDescription: String,
        httpProxyUrl: String?,
    ): InstallResult {
        // Step 1: Staging permissions & digest
        setOwnerRwxOnly(stagingFile)
        val elfSha256 = computeFileHashHex(stagingFile, "SHA-256")

        // Step 2: Static ELF64 & kernel page alignment inspection
        val pageSize = kernelPageSizeProvider()
        val elfReport = ElfAlignmentInspector.inspect(stagingFile)
        if (!elfReport.isArm64) {
            stagingFile.delete()
            val restored = restoreIfCurrentMissingOrBroken()
            throw BinaryValidationException(
                step = ValidationStep.ELF_STATIC_CHECK,
                message = "ELF 架构校验失败：不是有效的 64 位 ARM64 (EM_AARCH64) 可执行文件（machine=${elfReport.machine}）",
                rolledBackToBackup = restored,
            )
        }
        if (!elfReport.isCompatibleWithKernelPageSize(pageSize)) {
            stagingFile.delete()
            val restored = restoreIfCurrentMissingOrBroken()
            throw BinaryValidationException(
                step = ValidationStep.ELF_STATIC_CHECK,
                message = "ELF 页对齐不兼容：当前内核页大小为 ${pageSize}B，而二进制最小 PT_LOAD p_align 为 0x${elfReport.minLoadAlignment.toString(16)}",
                rolledBackToBackup = restored,
            )
        }

        // Step 3: Smoke test (`agy --version` + minimal ACP `initialize` `protocolVersion == 1`, 10s timeout)
        val tester = smokeTester
        val smokeOutcome = if (tester != null) {
            val res = runCatching { tester.runSmokeTest(stagingFile, httpProxyUrl) }
                .getOrElse { err ->
                    SmokeTestOutcome(
                        passed = false,
                        failureReason = err.message ?: err::class.simpleName.orEmpty(),
                    )
                }
            if (!res.passed) {
                stagingFile.delete()
                val restored = restoreIfCurrentMissingOrBroken()
                throw BinaryValidationException(
                    step = ValidationStep.ACP_SMOKE_TEST,
                    message = "agy 启动与 ACP 握手自检未通过：${res.failureReason}",
                    rolledBackToBackup = restored,
                )
            }
            res
        } else {
            SmokeTestOutcome(
                passed = true,
                versionOutput = declaredVersion ?: "unverified-host-abi",
                protocolVersion = AcpMethods.SUPPORTED_PROTOCOL_VERSION,
            )
        }

        // Step 4 & Step 5: Atomic backup (`agy -> agy.bak`) + atomic swap (`agy.staging -> agy`) with rollback guard
        paths.binDir.mkdirs()
        val currentBinary = paths.agyBinary
        val backupBinary = paths.agyBackupBinary
        var backedUpPrevious = false
        val previousActiveMeta = secretStore.activeBinaryMetadata

        // Never overwrite an existing healthy `agy.bak` with a broken `currentBinary`!
        if (currentBinary.isFile && verifyCandidateBootable(currentBinary, httpProxyUrl)) {
            val tempBackup = File(paths.tmpStagingDir, "agy.bak.staging")
            currentBinary.copyTo(tempBackup, overwrite = true)
            setOwnerRwxOnly(tempBackup)
            moveAtomicallyOrCopy(tempBackup, backupBinary)
            setOwnerRwxOnly(backupBinary)
            if (previousActiveMeta != null) {
                secretStore.backupBinaryMetadata = previousActiveMeta
            }
            backedUpPrevious = true
        }
        val canRestoreFromBackup = backedUpPrevious || canRollback()

        try {
            moveAtomicallyOrCopy(stagingFile, currentBinary)
            setOwnerRwxOnly(currentBinary)
        } catch (swapErr: Throwable) {
            val restored = if (canRestoreFromBackup) rollbackToBackup(httpProxyUrl) else false
            throw BinaryValidationException(
                step = ValidationStep.ATOMIC_SWAP,
                message = "原子替换 agy 二进制失败：${swapErr.message}",
                rolledBackToBackup = restored,
                cause = swapErr,
            )
        }

        val resolvedVersion = declaredVersion
            ?.takeIf { it.isNotBlank() }
            ?: extractVersionToken(smokeOutcome.versionOutput)
            ?: "custom-${elfSha256.take(8)}"

        val newMeta = InstalledBinaryMetadata(
            version = resolvedVersion,
            sha256 = elfSha256,
            trustLevel = trustLevel,
            sourceDescription = sourceDescription,
            installedAtEpochMs = System.currentTimeMillis(),
        )
        secretStore.activeBinaryMetadata = newMeta

        return InstallResult(
            metadata = newMeta,
            elfReport = elfReport,
            smokeOutcome = smokeOutcome,
            backedUpPreviousBinary = backedUpPrevious,
        )
    }

    private suspend fun restoreIfCurrentMissingOrBroken(): Boolean {
        if (paths.agyBinary.isFile && verifyCandidateBootable(paths.agyBinary, secretStore.httpProxyUrl)) {
            // Existing working binary is still intact on disk; no overwrite occurred.
            return false
        }
        return canRollback() && rollbackToBackup()
    }

    private fun enforceHttpsUrl(rawUrl: String, label: String) {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrElse {
            throw InsecureTransportException("$label 格式非法：$rawUrl")
        }
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "https") return
        if (allowLoopbackHttpForTesting && scheme == "http" && OkHttpProxyFactory.isLoopbackHost(uri.host)) {
            return
        }
        throw InsecureTransportException("$label 必须使用 HTTPS 加密传输，已拦截非 HTTPS 链接：$rawUrl")
    }

    companion object {
        const val OFFICIAL_MANIFEST_URL =
            "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json"

        const val SMOKE_TEST_TIMEOUT_SECONDS: Long = 10L
        const val MAX_EXTRACTED_BINARY_BYTES: Long = 512L * 1024L * 1024L

        /**
         * Creates the production `proot` smoke tester running `agy --version` and a minimal
         * `agy acp --stdio` `initialize` handshake within a strict 10-second timeout.
         */
        fun createProotSmokeTester(runtimeEnvManager: RuntimeEnvManager): BinarySmokeTester =
            BinarySmokeTester { stagingBinary, httpProxyUrl ->
                val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
                if (primaryAbi != "arm64-v8a") {
                    return@BinarySmokeTester SmokeTestOutcome(
                        passed = false,
                        failureReason = "当前设备主架构为 $primaryAbi（非原生 arm64-v8a），无法执行 ARM64 agy 自检",
                    )
                }

                runtimeEnvManager.refreshResolvConf()
                val versionInvocation = runtimeEnvManager.commandBuilder.buildExecCommand(
                    innerArgs = listOf(stagingBinary.path, "--version"),
                    httpProxy = httpProxyUrl,
                    extraEnv = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
                )
                val verRes = runtimeEnvManager.runHostBinaryShortCommand(
                    command = versionInvocation.command,
                    environment = versionInvocation.environment,
                    workingDir = versionInvocation.workingDirectory,
                    timeoutSeconds = SMOKE_TEST_TIMEOUT_SECONDS,
                )
                if (verRes.exitCode != 0) {
                    val errDetail = SensitiveLogSanitizer.redact(
                        (verRes.stderr.ifBlank { verRes.stdout }).trim().take(240),
                    )
                    return@BinarySmokeTester SmokeTestOutcome(
                        passed = false,
                        failureReason = "`agy --version` 退出码 ${verRes.exitCode} ($errDetail)",
                    )
                }

                val smokeGeminiDir = File(runtimeEnvManager.paths.tmpStagingDir, "smoke-gemini").apply {
                    BootstrapInstaller.deleteTreeNoFollow(this)
                    mkdirs()
                }
                val smokeLogFile = File(smokeGeminiDir, "smoke-acp.log")
                val acpInvocation = runtimeEnvManager.commandBuilder.buildExecCommand(
                    innerArgs = listOf(
                        stagingBinary.path,
                        "acp",
                        "--stdio",
                        "--gemini-dir",
                        smokeGeminiDir.path,
                        "--log-file",
                        smokeLogFile.path,
                    ),
                    httpProxy = httpProxyUrl,
                    extraEnv = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
                )

                val procGroup = ProcessGroupLauncher.startInNewProcessGroup(
                    command = acpInvocation.command,
                    environment = acpInvocation.environment,
                    workingDir = acpInvocation.workingDirectory,
                )
                try {
                    val initResult = executeStrictAcpInitializeHandshake(
                        procGroup = procGroup,
                        timeoutSeconds = SMOKE_TEST_TIMEOUT_SECONDS,
                    )
                    if (initResult.protocolVersion != AcpMethods.SUPPORTED_PROTOCOL_VERSION) {
                        return@BinarySmokeTester SmokeTestOutcome(
                            passed = false,
                            versionOutput = verRes.stdout.trim(),
                            protocolVersion = initResult.protocolVersion,
                            failureReason = "ACP protocolVersion 不兼容（返回 ${initResult.protocolVersion}，要求 ${AcpMethods.SUPPORTED_PROTOCOL_VERSION}）",
                        )
                    }

                    SmokeTestOutcome(
                        passed = true,
                        versionOutput = (verRes.stdout.ifBlank { verRes.stderr }).trim(),
                        protocolVersion = initResult.protocolVersion,
                    )
                } catch (err: Throwable) {
                    SmokeTestOutcome(
                        passed = false,
                        versionOutput = verRes.stdout.trim(),
                        failureReason = SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty()),
                    )
                } finally {
                    procGroup.terminateProcessGroup()
                    BootstrapInstaller.deleteTreeNoFollow(smokeGeminiDir)
                }
            }

        internal fun parseStrictAcpInitializeResponseLine(
            rawLine: String,
            expectedRequestId: Long = 1L,
        ): InitializeResult? =
            InitializeHandshakeValidator.parseStrictInitializeResponseLine(
                rawLine = rawLine,
                expectedRequestId = expectedRequestId,
            )

        private fun executeStrictAcpInitializeHandshake(
            procGroup: ProcessGroupLauncher.ManagedProcessGroup,
            timeoutSeconds: Long,
            requestId: Long = 1L,
        ): InitializeResult {
            val executor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "agy-strict-acp-handshake").apply { isDaemon = true }
            }
            try {
                // Drain stderr asynchronously so stderr buffer never blocks stdout handshake
                Thread {
                    runCatching {
                        procGroup.process.errorStream.bufferedReader().forEachLine { /* discard non-JSON logs */ }
                    }
                }.apply { isDaemon = true; start() }

                val initReq = JsonRpcRequest(
                    id = requestId,
                    method = AcpMethods.INITIALIZE,
                    params = AcpJson.encodeToJsonElement(
                        InitializeParams.serializer(),
                        InitializeParams(),
                    ),
                )
                val wireLine = AcpJson.encodeToString(JsonRpcRequest.serializer(), initReq) + "\n"
                // Keep stdin OPEN while awaiting the correlated initialize response so candidates
                // that only flush on EOF are deterministically rejected!
                procGroup.process.outputStream.write(wireLine.toByteArray(StandardCharsets.UTF_8))
                procGroup.process.outputStream.flush()

                val transport = AcpProcessTransport()
                val future = executor.submit(
                    Callable {
                        while (true) {
                            val line = transport.readBoundedLine(procGroup.process.inputStream)
                                ?: throw IOException("ACP stdout 在返回匹配的 initialize (id=$requestId) 响应前关闭")
                            val parsed = parseStrictAcpInitializeResponseLine(line, expectedRequestId = requestId)
                            if (parsed != null) {
                                return@Callable parsed
                            }
                        }
                        @Suppress("UNREACHABLE_CODE")
                        throw IllegalStateException("Unreachable")
                    },
                )
                return future.get(timeoutSeconds, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
        }

        /**
         * Extracts `.tar.gz`, `.gz`, `.zip`, or raw ELF payload into [destBinaryFile].
         */
        internal fun extractPayloadToExecutableBinary(sourceFile: File, destBinaryFile: File) {
            val magic = ByteArray(4)
            val readCount = sourceFile.inputStream().use { it.read(magic) }
            if (readCount < 4) {
                throw IOException("二进制文件体积过小 (${sourceFile.length()} bytes)")
            }

            when {
                // Raw ELF: 0x7F 'E' 'L' 'F'
                magic[0] == 0x7F.toByte() &&
                    magic[1] == 'E'.code.toByte() &&
                    magic[2] == 'L'.code.toByte() &&
                    magic[3] == 'F'.code.toByte() -> {
                    sourceFile.copyTo(destBinaryFile, overwrite = true)
                }

                // GZIP: 0x1F 0x8B (either .tar.gz or raw .gz ELF)
                magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte() -> {
                    GZIPInputStream(BufferedInputStream(sourceFile.inputStream())).use { gz ->
                        val buffered = BufferedInputStream(gz, 65536)
                        buffered.mark(1024)
                        val probe = ByteArray(512)
                        val probeRead = readUpTo(buffered, probe)
                        buffered.reset()

                        if (probeRead >= 4 &&
                            probe[0] == 0x7F.toByte() &&
                            probe[1] == 'E'.code.toByte() &&
                            probe[2] == 'L'.code.toByte() &&
                            probe[3] == 'F'.code.toByte()
                        ) {
                            destBinaryFile.outputStream().use { out ->
                                copyBounded(buffered, out, MAX_EXTRACTED_BINARY_BYTES)
                            }
                        } else {
                            extractBinaryFromTarStream(buffered, destBinaryFile)
                        }
                    }
                }

                // ZIP: 0x50 0x4B 0x03 0x04
                magic[0] == 0x50.toByte() &&
                    magic[1] == 0x4B.toByte() &&
                    magic[2] == 0x03.toByte() &&
                    magic[3] == 0x04.toByte() -> {
                    extractBinaryFromZipFile(sourceFile, destBinaryFile)
                }

                else -> {
                    // Copy raw file so static ELF inspector produces a deterministic ELF error report
                    sourceFile.copyTo(destBinaryFile, overwrite = true)
                }
            }
        }

        private fun extractBinaryFromTarStream(tarInput: InputStream, destBinaryFile: File) {
            val header = ByteArray(512)
            var pendingLongName: String? = null

            while (true) {
                val readHeaderBytes = readUpTo(tarInput, header)
                if (readHeaderBytes == 0 || header.all { it == 0.toByte() }) {
                    break
                }
                if (readHeaderBytes < 512) {
                    throw IOException("损坏的 tar 归档头")
                }

                val entrySize = parseTarSize(header, offset = 124, length = 12)
                val typeFlag = header[156].toInt().toChar()
                val rawName = extractNullTerminatedString(header, 0, 100)
                val prefix = extractNullTerminatedString(header, 345, 155)
                val fullName = pendingLongName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                pendingLongName = null

                when (typeFlag) {
                    'L' -> {
                        // GNU LongLink filename block
                        if (entrySize in 1..4096) {
                            val nameBytes = ByteArray(entrySize.toInt())
                            readFullyOrThrow(tarInput, nameBytes)
                            pendingLongName = extractNullTerminatedString(nameBytes, 0, nameBytes.size)
                            skipTarPadding(tarInput, entrySize)
                        } else {
                            skipTarEntryAndPadding(tarInput, entrySize)
                        }
                    }

                    'x', 'g' -> {
                        // PAX extended header: parse optional `path=` record
                        if (entrySize in 1..65536) {
                            val paxBytes = ByteArray(entrySize.toInt())
                            readFullyOrThrow(tarInput, paxBytes)
                            parsePaxPath(String(paxBytes, StandardCharsets.UTF_8))?.let { paxPath ->
                                pendingLongName = paxPath
                            }
                            skipTarPadding(tarInput, entrySize)
                        } else {
                            skipTarEntryAndPadding(tarInput, entrySize)
                        }
                    }

                    '0', '\u0000' -> {
                        val baseName = fullName.trimEnd('/').substringAfterLast('/')
                        val isTargetBinary = baseName == "antigravity" || baseName == "agy"
                        if (isTargetBinary && entrySize > 0L) {
                            if (entrySize > MAX_EXTRACTED_BINARY_BYTES) {
                                throw IOException("归档内二进制体积超出安全上限 ($entrySize bytes)")
                            }
                            destBinaryFile.outputStream().use { out ->
                                copyExactBounded(tarInput, out, entrySize, MAX_EXTRACTED_BINARY_BYTES)
                            }
                            return
                        } else {
                            skipTarEntryAndPadding(tarInput, entrySize)
                        }
                    }

                    else -> {
                        skipTarEntryAndPadding(tarInput, entrySize)
                    }
                }
            }
            throw IOException("在 tar.gz 归档中未找到 antigravity 或 agy 可执行文件")
        }

        private fun extractBinaryFromZipFile(zipSource: File, destBinaryFile: File) {
            ZipInputStream(BufferedInputStream(zipSource.inputStream())).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val baseName = entry.name.trimEnd('/').substringAfterLast('/')
                        if (baseName == "antigravity" || baseName == "agy") {
                            destBinaryFile.outputStream().use { out ->
                                copyBounded(zis, out, MAX_EXTRACTED_BINARY_BYTES)
                            }
                            return
                        }
                    }
                    zis.closeEntry()
                }
            }
            throw IOException("在 zip 归档中未找到 antigravity 或 agy 可执行文件")
        }

        private fun parseTarSize(header: ByteArray, offset: Int, length: Int): Long {
            val firstByte = header[offset].toInt() and 0xFF
            if ((firstByte and 0x80) != 0) {
                // Base-256 GNU/STAR binary size encoding
                var value = 0L
                for (i in 1 until length) {
                    value = (value shl 8) or (header[offset + i].toLong() and 0xFFL)
                }
                return value
            }
            val octalStr = extractNullTerminatedString(header, offset, length).trim()
            if (octalStr.isEmpty()) return 0L
            return octalStr.toLong(8)
        }

        private fun parsePaxPath(paxContent: String): String? {
            var idx = 0
            while (idx < paxContent.length) {
                val spaceIdx = paxContent.indexOf(' ', idx)
                if (spaceIdx <= idx) break
                val recordLen = paxContent.substring(idx, spaceIdx).toIntOrNull() ?: break
                if (recordLen <= 0 || idx + recordLen > paxContent.length) break
                val record = paxContent.substring(spaceIdx + 1, idx + recordLen).trimEnd('\n')
                if (record.startsWith("path=")) {
                    return record.removePrefix("path=")
                }
                idx += recordLen
            }
            return null
        }

        private fun extractNullTerminatedString(buf: ByteArray, offset: Int, maxLen: Int): String {
            var end = offset
            val limit = minOf(buf.size, offset + maxLen)
            while (end < limit && buf[end] != 0.toByte()) {
                end++
            }
            return String(buf, offset, end - offset, StandardCharsets.UTF_8)
        }

        private fun skipTarEntryAndPadding(input: InputStream, entrySize: Long) {
            skipExact(input, entrySize)
            skipTarPadding(input, entrySize)
        }

        private fun skipTarPadding(input: InputStream, entrySize: Long) {
            val rem = (entrySize % 512L).toInt()
            if (rem != 0) {
                skipExact(input, (512 - rem).toLong())
            }
        }

        private fun skipExact(input: InputStream, bytesToSkip: Long) {
            var remaining = bytesToSkip
            val scratch = ByteArray(8192)
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                } else {
                    val toRead = minOf(scratch.size.toLong(), remaining).toInt()
                    val n = input.read(scratch, 0, toRead)
                    if (n < 0) throw IOException("归档流意外截断")
                    remaining -= n.toLong()
                }
            }
        }

        private fun readUpTo(input: InputStream, buf: ByteArray): Int {
            var total = 0
            while (total < buf.size) {
                val n = input.read(buf, total, buf.size - total)
                if (n < 0) break
                total += n
            }
            return total
        }

        private fun readFullyOrThrow(input: InputStream, buf: ByteArray) {
            if (readUpTo(input, buf) != buf.size) {
                throw IOException("归档读取意外结束")
            }
        }

        private fun copyExactBounded(
            input: InputStream,
            output: java.io.OutputStream,
            exactBytes: Long,
            maxBytes: Long,
        ) {
            if (exactBytes > maxBytes) {
                throw IOException("解压大小超出上限 ($maxBytes bytes)")
            }
            var remaining = exactBytes
            val buf = ByteArray(65536)
            while (remaining > 0L) {
                val chunk = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, chunk)
                if (n < 0) throw IOException("归档条目内容截断")
                output.write(buf, 0, n)
                remaining -= n.toLong()
            }
        }

        private fun copyBounded(
            input: InputStream,
            output: java.io.OutputStream,
            maxBytes: Long,
        ) {
            var total = 0L
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n.toLong()
                if (total > maxBytes) {
                    throw IOException("导入文件解压体积超过安全上限 (${maxBytes / (1024 * 1024)} MB)")
                }
                output.write(buf, 0, n)
            }
        }

        private fun streamWithDualHash(
            input: InputStream,
            destFile: File,
            totalBytes: Long,
            onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?,
        ): Pair<String, String> {
            val sha256 = MessageDigest.getInstance("SHA-256")
            val sha512 = MessageDigest.getInstance("SHA-512")
            var downloaded = 0L
            val buf = ByteArray(65536)
            destFile.outputStream().use { out ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    downloaded += n.toLong()
                    if (downloaded > MAX_EXTRACTED_BINARY_BYTES) {
                        throw IOException("下载文件超过最大体积限制")
                    }
                    sha256.update(buf, 0, n)
                    sha512.update(buf, 0, n)
                    out.write(buf, 0, n)
                    onProgress?.invoke(downloaded, totalBytes)
                }
            }
            return sha256.digest().toHexLower() to sha512.digest().toHexLower()
        }

        fun computeFileHashHex(file: File, algorithm: String): String {
            val md = MessageDigest.getInstance(algorithm)
            val buf = ByteArray(65536)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().toHexLower()
        }

        private fun ByteArray.toHexLower(): String =
            joinToString("") { "%02x".format(it) }

        private fun extractVersionToken(rawVersionOutput: String): String? {
            val m = Regex("""\b(\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.]+)?)\b""").find(rawVersionOutput)
            return m?.groupValues?.getOrNull(1)
        }

        private fun moveAtomicallyOrCopy(source: File, target: File) {
            target.parentFile?.mkdirs()
            runCatching {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            }.recoverCatching {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.onFailure {
                source.copyTo(target, overwrite = true)
                source.delete()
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
