package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.client.AcpClient
import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import io.evanescia.agydroid.core.acp.protocol.InitializeHandshakeValidator
import io.evanescia.agydroid.core.acp.transport.AcpProcessTransport
import io.evanescia.agydroid.core.acp.transport.JsonRpcConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class Phase4ReviewRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun locateRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            if (File(dir, "app/src/main/assets/shims/agy").isFile) {
                return dir
            }
            dir = dir.parentFile ?: return@repeat
        }
        error("Unable to locate repository root containing app/src/main/assets/shims/agy")
    }

    @Test
    fun `workspace cleanup never traverses symlinks to outside directories and blocks symlinked roots`() {
        val outsideProject = tempFolder.newFolder("external-precious-project")
        val preciousFile = File(outsideProject, "do-not-delete.kt").apply {
            writeText("val keep = true\n", StandardCharsets.UTF_8)
        }
        val outsideHistory = tempFolder.newFolder("external-history-target")
        val outsideHistFile = File(outsideHistory, "session.json").apply {
            writeText("""{"keep":true}""", StandardCharsets.UTF_8)
        }

        val appDataDir = tempFolder.newFolder("agydroid-app")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.defaultWorkspaceDir.mkdirs()
        File(paths.defaultWorkspaceDir, "normal-file.txt").writeText("delete-me")
        val nestedDir = File(paths.defaultWorkspaceDir, "subdir").apply { mkdirs() }

        Files.createSymbolicLink(
            File(paths.defaultWorkspaceDir, "ext-link").toPath(),
            outsideProject.toPath(),
        )
        Files.createSymbolicLink(
            File(nestedDir, "nested-ext-link").toPath(),
            outsideProject.toPath(),
        )
        paths.geminiDir.mkdirs()
        Files.createSymbolicLink(
            File(paths.geminiDir, "conversations").toPath(),
            outsideHistory.toPath(),
        )
        val oauthKeep = File(paths.geminiDir, "oauth_creds.json").apply {
            writeText("""{"access_token":"keep"}""")
        }

        val res = StorageWorkspaceHelper.clearPrivateWorkspaceAndConversationHistory(paths)
        assertTrue(res.deletedEntries >= 3)

        assertEquals(emptyList<String>(), paths.defaultWorkspaceDir.list()?.toList().orEmpty())
        assertFalse(Files.exists(File(paths.geminiDir, "conversations").toPath()))
        assertTrue("External symlink target file MUST NOT be deleted", preciousFile.isFile)
        assertEquals("val keep = true\n", preciousFile.readText(StandardCharsets.UTF_8))
        assertTrue("External history symlink target file MUST NOT be deleted", outsideHistFile.isFile)
        assertTrue("OAuth credentials must remain intact during workspace wipe", oauthKeep.isFile)

        oauthKeep.delete()
        paths.geminiDir.deleteRecursively()
        Files.createSymbolicLink(paths.geminiDir.toPath(), outsideHistory.toPath())
        try {
            StorageWorkspaceHelper.clearPrivateWorkspaceAndConversationHistory(paths)
            fail("Expected SecurityException when .gemini is a symbolic link")
        } catch (_: SecurityException) {
            assertTrue(outsideHistFile.isFile)
        }
    }

    @Test
    fun `shims agy aborts update when backup fails and propagates non-zero exit on failed rollback`() {
        val workspaceShim = File(locateRepoRoot(), "app/src/main/assets/shims/agy")
        assertTrue("Expected shims/agy in workspace", workspaceShim.isFile)

        val appFiles = tempFolder.newFolder("shim-fixture-files")
        val binDir = File(appFiles, "bin").apply { mkdirs() }
        val shimsDir = File(appFiles, "shims").apply { mkdirs() }
        val deployedShim = File(shimsDir, "agy")
        workspaceShim.copyTo(deployedShim, overwrite = true)
        deployedShim.setExecutable(true)

        val updateMarker = File(appFiles, "update_was_invoked.marker")
        val goodBinaryScript = """
            #!/bin/sh
            if [ "${'$'}{1:-}" = "--version" ]; then
                echo "agy 1.5.18-good"
                exit 0
            fi
            if [ "${'$'}{1:-}" = "acp" ]; then
                read -r _req || true
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}'
                exit 0
            fi
            if [ "${'$'}{1:-}" = "update" ]; then
                touch '${updateMarker.absolutePath}'
                exit 0
            fi
            exit 0
        """.trimIndent() + "\n"

        val realAgy = File(binDir, "agy").apply {
            writeText(goodBinaryScript)
            setExecutable(true)
        }

        val blockedTmp = File(appFiles, "tmp").apply {
            writeText("not-a-directory")
        }

        fun runShim(vararg args: String): Triple<Int, String, String> {
            val pb = ProcessBuilder(listOf("/bin/sh", deployedShim.absolutePath) + args)
            pb.environment()["AGY_APP_FILES_DIR"] = appFiles.absolutePath
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            return Triple(p.waitFor(), out, err)
        }

        // 1. `update` with unavailable staging dir MUST fail non-zero and MUST NOT run underlying update
        val (updCode, _, updErr) = runShim("update")
        assertNotEquals("Update must fail when agy.bak cannot be created", 0, updCode)
        assertFalse("Underlying update must NOT execute when backup fails", updateMarker.exists())
        assertFalse(File(binDir, "agy.bak").exists())
        assertTrue(updErr.contains("阻断") || updErr.contains("失败"))

        // 2. `--agydroid-rollback` with valid `agy.bak`, broken `agy`, and unavailable staging dir MUST fail non-zero
        File(binDir, "agy.bak").apply {
            writeText(goodBinaryScript)
            setExecutable(true)
        }
        realAgy.writeText("#!/bin/sh\nexit 1\n")
        realAgy.setExecutable(true)

        val (rbFailCode, _, rbFailErr) = runShim("--agydroid-rollback")
        assertNotEquals("Rollback must exit non-zero when restore staging fails", 0, rbFailCode)
        assertFalse("Failed rollback must never print success message", rbFailErr.contains("成功回滚"))

        // 3. Remove blocking file -> rollback succeeds AND post-restore `--version` passes!
        blockedTmp.delete()
        val (rbOkCode, _, rbOkErr) = runShim("--agydroid-rollback")
        assertEquals(0, rbOkCode)
        assertTrue(rbOkErr.contains("成功回滚"))
        val (verCode, verOut, _) = runShim("--version")
        assertEquals(0, verCode)
        assertTrue(verOut.contains("1.5.18-good"))
    }

    @Test
    fun `consecutive failed updates preserve last good agy_bak and both CLI and Kotlin rollback verify candidate bootability`() = runTest {
        val workspaceShim = File(locateRepoRoot(), "app/src/main/assets/shims/agy")
        val appDataDir = tempFolder.newFolder("consecutive-update-app")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.shimsDir.mkdirs()
        paths.tmpStagingDir.mkdirs()

        val deployedShim = File(paths.shimsDir, "agy")
        workspaceShim.copyTo(deployedShim, overwrite = true)
        deployedShim.setExecutable(true)

        val realAgy = paths.agyBinary
        val backupAgy = paths.agyBackupBinary

        val goodV1Script = """
            #!/bin/sh
            if [ "${'$'}{1:-}" = "--version" ]; then
                echo "agy 1.5.18-good-v1"
                exit 0
            fi
            if [ "${'$'}{1:-}" = "acp" ]; then
                read -r _req || true
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}'
                exit 0
            fi
            if [ "${'$'}{1:-}" = "update" ] || [ "${'$'}{1:-}" = "self-update" ]; then
                cat > '${realAgy.absolutePath}' <<'BROKEN'
            #!/bin/sh
            echo "corrupted-binary-cannot-boot" >&2
            exit 2
            BROKEN
                chmod 700 '${realAgy.absolutePath}'
                exit 1
            fi
            exit 0
        """.trimIndent() + "\n"

        realAgy.writeText(goodV1Script, StandardCharsets.UTF_8)
        realAgy.setExecutable(true)

        fun runCmd(script: File, vararg args: String): Triple<Int, String, String> {
            val pb = ProcessBuilder(listOf("/bin/sh", script.absolutePath) + args)
            pb.environment()["AGY_APP_FILES_DIR"] = paths.filesDir.absolutePath
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            return Triple(p.waitFor(), out, err)
        }

        // 1st failed `update`: leaves broken executable `bin/agy`, creates healthy `agy.bak`
        val (upd1Code, _, _) = runCmd(deployedShim, "update")
        assertNotEquals("1st failed update must return non-zero", 0, upd1Code)
        assertTrue("Broken agy still has execute bit", realAgy.canExecute())
        assertNotEquals("Broken agy --version must fail", 0, runCmd(realAgy, "--version").first)
        assertEquals("Backup agy.bak --version must succeed before retry", 0, runCmd(backupAgy, "--version").first)

        // 2nd consecutive `update` retry: MUST refuse to overwrite `agy.bak` with broken `bin/agy`!
        val (upd2Code, _, upd2Err) = runCmd(deployedShim, "update")
        assertNotEquals("2nd consecutive failed update must abort non-zero", 0, upd2Code)
        assertTrue(upd2Err.contains("保留现有") || upd2Err.contains("阻断"))
        val (bakCheckCode, bakCheckOut, _) = runCmd(backupAgy, "--version")
        assertEquals("agy.bak MUST remain bootable after consecutive failed update retry", 0, bakCheckCode)
        assertTrue(bakCheckOut.contains("1.5.18-good-v1"))

        // CLI rollback after consecutive failure must succeed and yield bootable v1
        val (cliRbCode, _, _) = runCmd(deployedShim, "--agydroid-rollback")
        assertEquals(0, cliRbCode)
        val (afterCliRbCode, afterCliRbOut, _) = runCmd(deployedShim, "--version")
        assertEquals(0, afterCliRbCode)
        assertTrue(afterCliRbOut.contains("1.5.18-good-v1"))

        // Settings / Kotlin `AgyBinaryManager.rollbackToBackup()` path:
        val binaryManager = AgyBinaryManager(
            paths = paths,
            secretStore = InMemoryRuntimeSecretStore(),
            smokeTester = scriptSmokeTester(paths),
        )
        // Corrupt `bin/agy` again -> Kotlin rollback verifies `agy.bak` boots and restores v1
        realAgy.writeText("#!/bin/sh\nexit 2\n", StandardCharsets.UTF_8)
        realAgy.setExecutable(true)
        assertTrue("Kotlin rollbackToBackup must restore verified healthy agy.bak", binaryManager.rollbackToBackup())
        val (afterKtRbCode, afterKtRbOut, _) = runCmd(realAgy, "--version")
        assertEquals(0, afterKtRbCode)
        assertTrue(afterKtRbOut.contains("1.5.18-good-v1"))

        // Corrupt `agy.bak` itself (executable 0700, but exits 2 on --version) -> BOTH CLI & Kotlin rollback MUST fail!
        backupAgy.writeText("#!/bin/sh\necho 'bad-backup' >&2\nexit 2\n", StandardCharsets.UTF_8)
        backupAgy.setExecutable(true)
        assertFalse(
            "Kotlin rollbackToBackup MUST return false when agy.bak cannot start (not merely isFile && canExecute)",
            binaryManager.rollbackToBackup(),
        )
        assertNotEquals(
            "CLI rollback MUST fail when agy.bak cannot start",
            0,
            runCmd(deployedShim, "--agydroid-rollback").first,
        )
        // Healthy `bin/agy` was NOT clobbered by the broken backup
        assertEquals(0, runCmd(realAgy, "--version").first)
    }

    @Test
    fun `version_only broken acp update retry never clobbers handshake-capable agy_bak and both rollback entrypoints restore v1 handshake`() = runTest {
        val workspaceShim = File(locateRepoRoot(), "app/src/main/assets/shims/agy")
        val appDataDir = tempFolder.newFolder("version-only-acp-broken-app")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.shimsDir.mkdirs()
        paths.tmpStagingDir.mkdirs()

        val deployedShim = File(paths.shimsDir, "agy")
        workspaceShim.copyTo(deployedShim, overwrite = true)
        deployedShim.setExecutable(true)

        val badV2File = File(appDataDir, "version-only-cli.sh").apply {
            writeText(
                """
                #!/bin/sh
                case "${'$'}{1:-}" in
                    --version) echo fixture-v2 ;;
                    acp) exit 45 ;;
                    update) exit 17 ;;
                    *) exit 1 ;;
                esac
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
            setExecutable(true)
        }

        val goodV1Text = """
            #!/bin/sh
            case "${'$'}{1:-}" in
                --version) echo fixture-v1 ;;
                acp) read -r request && printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}' ;;
                update) cp '${badV2File.absolutePath}' '${paths.agyBinary.absolutePath}' && chmod 700 '${paths.agyBinary.absolutePath}' && exit 21 ;;
                *) exit 1 ;;
            esac
        """.trimIndent() + "\n"

        paths.agyBinary.writeText(goodV1Text, StandardCharsets.UTF_8)
        paths.agyBinary.setExecutable(true)

        fun runShimOrBin(target: File, stdinText: String? = null, timeoutSec: Int = 5, vararg args: String): Triple<Int, String, String> {
            val pb = ProcessBuilder(listOf("/bin/sh", target.absolutePath) + args)
            pb.environment()["AGY_APP_FILES_DIR"] = paths.filesDir.absolutePath
            pb.environment()["AGY_SMOKE_TIMEOUT_SEC"] = timeoutSec.toString()
            val p = pb.start()
            if (stdinText != null) {
                p.outputStream.write(stdinText.toByteArray(StandardCharsets.UTF_8))
                p.outputStream.flush()
            }
            p.outputStream.close()
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            return Triple(p.waitFor(), out, err)
        }

        val acpInitLine = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}""" + "\n"

        // Step 1: 1st `update` installs v2 (`--version` exits 0, `acp` exits 45) and fails with exit 21
        val (upd1Code, _, _) = runShimOrBin(deployedShim, args = arrayOf("update"))
        assertEquals(21, upd1Code)
        assertEquals(0, runShimOrBin(paths.agyBinary, args = arrayOf("--version")).first)
        assertEquals(45, runShimOrBin(paths.agyBinary, stdinText = acpInitLine, args = arrayOf("acp", "--stdio")).first)
        val (bakAfter1Rc, bakAfter1Out, _) = runShimOrBin(paths.agyBackupBinary, stdinText = acpInitLine, args = arrayOf("acp", "--stdio"))
        assertEquals(0, bakAfter1Rc)
        assertTrue(bakAfter1Out.contains("\"protocolVersion\":1"))

        // Step 2: 2nd `update` retry MUST detect that v2 fails ACP v1 handshake, abort BEFORE overwriting agy.bak (NOT exit 17!)
        val (upd2Code, _, upd2Err) = runShimOrBin(deployedShim, args = arrayOf("update"))
        assertNotEquals("Retry must fail non-zero", 0, upd2Code)
        assertNotEquals("Retry MUST NOT execute broken v2 update or overwrite agy.bak", 17, upd2Code)
        assertTrue(upd2Err.contains("拒绝覆盖") || upd2Err.contains("阻断"))

        val (bakAfter2Rc, bakAfter2Out, _) = runShimOrBin(paths.agyBackupBinary, stdinText = acpInitLine, args = arrayOf("acp", "--stdio"))
        assertEquals("agy.bak MUST still be v1 and pass ACP v1 handshake", 0, bakAfter2Rc)
        assertTrue(bakAfter2Out.contains("\"protocolVersion\":1"))

        // Step 3A: CLI `--agydroid-rollback` restores v1 and passes ACP v1 handshake
        val (cliRbCode, _, _) = runShimOrBin(deployedShim, args = arrayOf("--agydroid-rollback"))
        assertEquals(0, cliRbCode)
        assertEquals("fixture-v1", runShimOrBin(deployedShim, args = arrayOf("--version")).second.trim())
        val (cliRestoredAcpRc, cliRestoredAcpOut, _) = runShimOrBin(paths.agyBinary, stdinText = acpInitLine, args = arrayOf("acp", "--stdio"))
        assertEquals(0, cliRestoredAcpRc)
        assertTrue(cliRestoredAcpOut.contains("\"protocolVersion\":1"))

        // Step 3B: Settings Kotlin `AgyBinaryManager.rollbackToBackup()` ALSO restores v1 and verifies ACP v1 handshake
        badV2File.copyTo(paths.agyBinary, overwrite = true)
        paths.agyBinary.setExecutable(true)
        val binaryManager = AgyBinaryManager(paths = paths, secretStore = InMemoryRuntimeSecretStore(), smokeTester = scriptSmokeTester(paths))
        assertTrue("Settings rollbackToBackup must restore v1", binaryManager.rollbackToBackup())
        val (ktRestoredAcpRc, ktRestoredAcpOut, _) = runShimOrBin(paths.agyBinary, stdinText = acpInitLine, args = arrayOf("acp", "--stdio"))
        assertEquals(0, ktRestoredAcpRc)
        assertTrue(ktRestoredAcpOut.contains("\"protocolVersion\":1"))

        // Step 4: If `agy.bak` itself only passes `--version` and fails `acp` (exit 45), BOTH rollback paths MUST reject it!
        badV2File.copyTo(paths.agyBackupBinary, overwrite = true)
        paths.agyBackupBinary.setExecutable(true)
        assertFalse("Kotlin rollback MUST reject version-only broken-ACP backup", binaryManager.rollbackToBackup())
        assertNotEquals("CLI rollback MUST reject version-only broken-ACP backup", 0, runShimOrBin(deployedShim, args = arrayOf("--agydroid-rollback")).first)

        // Step 5: Hung `acp` candidate respects timeout and is rejected without hanging
        val hungAcpScript = """
            #!/bin/sh
            case "${'$'}{1:-}" in
                --version) echo hung-v3 ;;
                acp) sleep 5 ;;
                *) exit 1 ;;
            esac
        """.trimIndent() + "\n"
        paths.agyBackupBinary.writeText(hungAcpScript, StandardCharsets.UTF_8)
        paths.agyBackupBinary.setExecutable(true)
        assertNotEquals(
            "CLI rollback MUST timeout and reject hung ACP candidate",
            0,
            runShimOrBin(deployedShim, timeoutSec = 1, args = arrayOf("--agydroid-rollback")).first,
        )
    }

    @Test
    fun `correlated JSON-RPC v1 handshake rejects wrong response IDs and malformed or smuggled responses across CLI shim and Kotlin rollback`() = runTest {
        val workspaceShim = File(locateRepoRoot(), "app/src/main/assets/shims/agy")
        val appDataDir = tempFolder.newFolder("wrong-id-and-malformed-acp-app")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.shimsDir.mkdirs()
        paths.tmpStagingDir.mkdirs()

        val deployedShim = File(paths.shimsDir, "agy")
        workspaceShim.copyTo(deployedShim, overwrite = true)
        deployedShim.setExecutable(true)

        val wrongIdV2File = File(appDataDir, "wrong-response-id.sh").apply {
            writeText(
                """
                #!/bin/sh
                case "${'$'}{1:-}" in
                    --version) echo wrong-response-id ;;
                    acp) read -r request && printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}' ;;
                    update) exit 17 ;;
                    *) exit 1 ;;
                esac
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
            setExecutable(true)
        }

        val goodV1Text = """
            #!/bin/sh
            case "${'$'}{1:-}" in
                --version) echo fixture-v1 ;;
                acp) read -r request && printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}' ;;
                update) cp '${wrongIdV2File.absolutePath}' '${paths.agyBinary.absolutePath}' && chmod 700 '${paths.agyBinary.absolutePath}' && exit 21 ;;
                *) exit 1 ;;
            esac
        """.trimIndent() + "\n"

        paths.agyBinary.writeText(goodV1Text, StandardCharsets.UTF_8)
        paths.agyBinary.setExecutable(true)
        val originalGoodDigest = MessageDigest.getInstance("SHA-256").digest(paths.agyBinary.readBytes())

        val acpInitLine = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{}}}""" + "\n"

        fun runShimOrBin(target: File, stdinText: String? = acpInitLine, vararg args: String): Triple<Int, String, String> {
            val pb = ProcessBuilder(listOf("/bin/sh", target.absolutePath) + args)
            pb.environment()["AGY_APP_FILES_DIR"] = paths.filesDir.absolutePath
            val p = pb.start()
            if (stdinText != null) {
                p.outputStream.write(stdinText.toByteArray(StandardCharsets.UTF_8))
                p.outputStream.flush()
            }
            p.outputStream.close()
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            return Triple(p.waitFor(), out, err)
        }

        // 1. First `update`: exits 21, backs up v1 to `agy.bak`, replaces `bin/agy` with wrong-response-id (`id: 2`)
        val (upd1Code, _, _) = runShimOrBin(deployedShim, args = arrayOf("update"))
        assertEquals(21, upd1Code)
        assertTrue(
            "agy.bak after 1st update must match original v1 bytes",
            originalGoodDigest.contentEquals(MessageDigest.getInstance("SHA-256").digest(paths.agyBackupBinary.readBytes())),
        )

        // 2. Second `update` retry: MUST reject `id: 2` response, abort BEFORE running v2 `update` (NOT exit 17!) and preserve `agy.bak`!
        val (upd2Code, _, _) = runShimOrBin(deployedShim, args = arrayOf("update"))
        assertEquals("2nd update must abort with exit 1 when current binary responds with mismatched id=2", 1, upd2Code)
        assertTrue(
            "agy.bak MUST remain byte-identical to v1 after consecutive update retry with id=2 binary",
            originalGoodDigest.contentEquals(MessageDigest.getInstance("SHA-256").digest(paths.agyBackupBinary.readBytes())),
        )

        // 3. CLI `--agydroid-rollback` restores v1 and correlated `id == 1` handshake succeeds
        assertEquals(0, runShimOrBin(deployedShim, args = arrayOf("--agydroid-rollback")).first)
        val (cliAcpRc, cliAcpOut, _) = runShimOrBin(paths.agyBinary, args = arrayOf("acp", "--stdio"))
        assertEquals(0, cliAcpRc)
        assertTrue(cliAcpOut.contains("\"id\":1") && cliAcpOut.contains("\"protocolVersion\":1"))

        // 4. Settings Kotlin `AgyBinaryManager.rollbackToBackup()` ALSO restores v1 cleanly
        wrongIdV2File.copyTo(paths.agyBinary, overwrite = true)
        paths.agyBinary.setExecutable(true)
        val binaryManager = AgyBinaryManager(paths = paths, secretStore = InMemoryRuntimeSecretStore(), smokeTester = scriptSmokeTester(paths))
        assertTrue(binaryManager.rollbackToBackup())
        val (_, ktAcpOut, _) = runShimOrBin(paths.agyBinary, args = arrayOf("acp", "--stdio"))
        assertTrue(ktAcpOut.contains("\"id\":1") && ktAcpOut.contains("\"protocolVersion\":1"))

        // 5. Exhaustive adversarial JSON-RPC negative matrix: BOTH `shims/agy` AND Kotlin `rollbackToBackup()` MUST reject all!
        val invalidHandshakeLines = listOf(
            """{"jsonrpc":"2.0","id":2,"result":{"protocolVersion":1}}""",
            """{"jsonrpc":"2.0","id":"1","result":{"protocolVersion":1}}""",
            """{"jsonrpc":"2.0","id":1.0,"result":{"protocolVersion":1}}""",
            """{"jsonrpc":"2.0","id":2,"result":{"id":1,"protocolVersion":1}}""",
            """{"jsonrpc":"2.0","id":1,"result":{"agentCapabilities":{"protocolVersion":1}}}""",
            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"1"}}""",
            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1.0}}""",
            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":2}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32600,"message":"bad"},"result":{"protocolVersion":1}}""",
            """{"jsonrpc":"2.0","id":1,"method":"ping","result":{"protocolVersion":1}}""",
            """{"jsonrpc":"2.0","id":2,"id":1,"result":{"protocolVersion":1}}""",
            """{"jsonrpc":"2.0","id":2,"result":{"note":"\"id\":1,\"protocolVersion\":1"}}""",
            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}""",
        )

        for ((idx, badLine) in invalidHandshakeLines.withIndex()) {
            paths.agyBackupBinary.writeText(
                buildString {
                    appendLine("#!/bin/sh")
                    appendLine("case \"\${1:-}\" in")
                    appendLine("  --version) echo bad-$idx ;;")
                    appendLine("  acp) read -r _r || true; cat <<'JSONEOF'")
                    appendLine(badLine)
                    appendLine("JSONEOF")
                    appendLine("  ;;")
                    appendLine("  *) exit 1 ;;")
                    appendLine("esac")
                },
                StandardCharsets.UTF_8,
            )
            paths.agyBackupBinary.setExecutable(true)

            assertNotEquals(
                "CLI shim rollback MUST reject adversarial payload #$idx: $badLine",
                0,
                runShimOrBin(deployedShim, args = arrayOf("--agydroid-rollback")).first,
            )
            assertFalse(
                "Kotlin rollbackToBackup MUST reject adversarial payload #$idx: $badLine",
                binaryManager.rollbackToBackup(),
            )
        }
    }

    @Test
    fun `incompatible InitializeResult shape like object authMethods never overwrites agy_bak and shim matches AcpClient decoder`() = runTest {
        val workspaceShim = File(locateRepoRoot(), "app/src/main/assets/shims/agy")
        val appDataDir = tempFolder.newFolder("bad-result-shape-app")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.shimsDir.mkdirs()
        paths.tmpStagingDir.mkdirs()

        val deployedShim = File(paths.shimsDir, "agy")
        workspaceShim.copyTo(deployedShim, overwrite = true)
        deployedShim.setExecutable(true)

        val badResultShapeV2 = File(appDataDir, "bad-result-shape.sh").apply {
            writeText(
                """
                #!/bin/sh
                case "${'$'}{1:-}" in
                    --version) echo fixture-incompatible-result ;;
                    acp) read -r request && printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":{}}}' ;;
                    update) exit 17 ;;
                    *) exit 1 ;;
                esac
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
            setExecutable(true)
        }

        val goodV1Text = """
            #!/bin/sh
            case "${'$'}{1:-}" in
                --version) echo fixture-v1 ;;
                acp) read -r request && printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}' ;;
                update) cp '${badResultShapeV2.absolutePath}' '${paths.agyBinary.absolutePath}' && chmod 700 '${paths.agyBinary.absolutePath}' && exit 21 ;;
                *) exit 1 ;;
            esac
        """.trimIndent() + "\n"

        paths.agyBinary.writeText(goodV1Text, StandardCharsets.UTF_8)
        paths.agyBinary.setExecutable(true)
        val originalGoodDigest = MessageDigest.getInstance("SHA-256").digest(paths.agyBinary.readBytes())

        val acpInitLine = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{}}}""" + "\n"

        fun runShimOrBin(target: File, stdinText: String? = acpInitLine, vararg args: String): Triple<Int, String, String> {
            val pb = ProcessBuilder(listOf("/bin/sh", target.absolutePath) + args)
            pb.environment()["AGY_APP_FILES_DIR"] = paths.filesDir.absolutePath
            val p = pb.start()
            if (stdinText != null) {
                p.outputStream.write(stdinText.toByteArray(StandardCharsets.UTF_8))
                p.outputStream.flush()
            }
            p.outputStream.close()
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            return Triple(p.waitFor(), out, err)
        }

        // 1. First failed `update` (exit 21): backs up v1, leaves `authMethods={}` broken v2 on `bin/agy`
        assertEquals(21, runShimOrBin(deployedShim, args = arrayOf("update")).first)
        assertTrue(
            originalGoodDigest.contentEquals(MessageDigest.getInstance("SHA-256").digest(paths.agyBackupBinary.readBytes())),
        )

        // 2. Second `update` retry: MUST reject `authMethods={}`, exit 1 (NOT 17!), and keep `agy.bak` SHA-256 untouched!
        assertEquals(1, runShimOrBin(deployedShim, args = arrayOf("update")).first)
        assertTrue(
            "agy.bak SHA-256 MUST remain identical after retry with authMethods={} candidate",
            originalGoodDigest.contentEquals(MessageDigest.getInstance("SHA-256").digest(paths.agyBackupBinary.readBytes())),
        )

        // 3. CLI `--agydroid-rollback` exits 0 AND native `InitializeHandshakeValidator` decodes restored binary's response!
        assertEquals(0, runShimOrBin(deployedShim, args = arrayOf("--agydroid-rollback")).first)
        val (restoredRc, restoredOut, _) = runShimOrBin(paths.agyBinary, args = arrayOf("acp", "--stdio"))
        assertEquals(0, restoredRc)
        val decodedFromCliRestore = InitializeHandshakeValidator.parseStrictInitializeResponseLine(restoredOut.trim(), expectedRequestId = 1L)
        assertEquals(AcpMethods.SUPPORTED_PROTOCOL_VERSION, decodedFromCliRestore?.protocolVersion)

        // 4. Settings Kotlin `AgyBinaryManager.rollbackToBackup()` ALSO restores v1 cleanly
        badResultShapeV2.copyTo(paths.agyBinary, overwrite = true)
        paths.agyBinary.setExecutable(true)
        val binaryManager = AgyBinaryManager(paths = paths, secretStore = InMemoryRuntimeSecretStore(), smokeTester = scriptSmokeTester(paths))
        assertTrue(binaryManager.rollbackToBackup())
        val (_, ktOut, _) = runShimOrBin(paths.agyBinary, args = arrayOf("acp", "--stdio"))
        assertEquals(
            AcpMethods.SUPPORTED_PROTOCOL_VERSION,
            InitializeHandshakeValidator.parseStrictInitializeResponseLine(ktOut.trim(), expectedRequestId = 1L)?.protocolVersion,
        )

        // 5. Differential equivalence test: `shims/agy` and `InitializeHandshakeValidator` MUST agree 100% across rich valid & invalid InitializeResult shapes
        val differentialCorpus = listOf(
            // Valid InitializeResult shapes
            true to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""",
            true to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":null,"agentInfo":null,"authMethods":null}}""",
            true to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"promptCapabilities":{"image":true,"audio":false,"embeddedContext":null},"sessionCapabilities":{"load":{},"resume":true,"list":[]},"mcpCapabilities":{"http":true,"sse":false}},"agentInfo":{"name":"agy","version":"1.5.18"},"authMethods":[{"id":"google-oauth","name":"Google","description":null}],"extraFutureField":{"nested":[1,2,3]}}}""",
            true to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":"false"}}}""",
            // Invalid InitializeResult shapes (all must fail BOTH InitializeHandshakeValidator AND shims/agy!)
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":{}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"\u0061uthMethods":{}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":"oauth"}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[null]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":["oauth"]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{}]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":null}]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":123}]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":"oauth","name":99}]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":"oauth","description":[]}]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":[]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":123}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"version":false}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":[]}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":123}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":"yes"}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"promptCapabilities":[]}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"promptCapabilities":{"image":1}}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":"bad"}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"mcpCapabilities":{"http":"yes"}}}}""",
            false to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[],"authMethods":{}}}""",
        )

        for ((expectedAccepted, line) in differentialCorpus) {
            val kotlinAccepted = runCatching {
                val r = InitializeHandshakeValidator.parseStrictInitializeResponseLine(line, expectedRequestId = 1L)
                r != null && r.protocolVersion == AcpMethods.SUPPORTED_PROTOCOL_VERSION
            }.getOrDefault(false)
            assertEquals("Kotlin validator mismatch for: $line", expectedAccepted, kotlinAccepted)

            paths.agyBackupBinary.writeText(
                buildString {
                    appendLine("#!/bin/sh")
                    appendLine("case \"\${1:-}\" in")
                    appendLine("  --version) echo cand ;;")
                    appendLine("  acp) read -r _r || true; cat <<'JSONEOF'")
                    appendLine(line)
                    appendLine("JSONEOF")
                    appendLine("  ;;")
                    appendLine("  *) exit 1 ;;")
                    appendLine("esac")
                },
                StandardCharsets.UTF_8,
            )
            paths.agyBackupBinary.setExecutable(true)

            val shimAccepted = runShimOrBin(deployedShim, args = arrayOf("--agydroid-rollback")).first == 0
            assertEquals("Shim vs Kotlin InitializeResult equivalence mismatch for: $line", kotlinAccepted, shimAccepted)
        }
    }

    @Test
    fun `eof_buffered candidate that only replies after stdin closes is rejected before overwriting agy_bak and restored v1 negotiates with live AcpClient`() = runBlocking {
        val workspaceShim = File(locateRepoRoot(), "app/src/main/assets/shims/agy")
        val appDataDir = tempFolder.newFolder("eof-buffered-acp-app")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.shimsDir.mkdirs()
        paths.tmpStagingDir.mkdirs()

        val deployedShim = File(paths.shimsDir, "agy")
        workspaceShim.copyTo(deployedShim, overwrite = true)
        deployedShim.setExecutable(true)

        val badUpdateCounterFile = File(appDataDir, "bad-updater-invocations.log")
        // Unconditional `printf` after `cat >/dev/null`: even if `cat` is killed during timeout cleanup,
        // timeout latch + process-group SIGKILL MUST prevent teardown output from passing!
        val eofBufferedV2 = File(appDataDir, "buffered-cli.sh").apply {
            writeText(
                """
                #!/bin/sh
                case "${'$'}{1:-}" in
                    --version) echo fixture-buffered ;;
                    acp)
                        read -r request || exit 8
                        cat >/dev/null
                        printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}'
                        ;;
                    update)
                        echo invoked >> '${badUpdateCounterFile.absolutePath}'
                        exit 17
                        ;;
                    *) exit 2 ;;
                esac
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
            setExecutable(true)
        }

        val goodV1Text = """
            #!/bin/sh
            case "${'$'}{1:-}" in
                --version) echo fixture-v1 ;;
                acp) read -r request && printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}' ;;
                update) cp '${eofBufferedV2.absolutePath}' '${paths.agyBinary.absolutePath}' && chmod 700 '${paths.agyBinary.absolutePath}' && exit 21 ;;
                *) exit 1 ;;
            esac
        """.trimIndent() + "\n"

        paths.agyBinary.writeText(goodV1Text, StandardCharsets.UTF_8)
        paths.agyBinary.setExecutable(true)
        val originalGoodDigest = MessageDigest.getInstance("SHA-256").digest(paths.agyBinary.readBytes())

        fun runShim(vararg args: String): Int {
            val pb = ProcessBuilder(listOf("/bin/sh", deployedShim.absolutePath) + args)
            pb.environment()["AGY_APP_FILES_DIR"] = paths.filesDir.absolutePath
            pb.environment()["AGY_SMOKE_TIMEOUT_SEC"] = "1"
            return pb.start().waitFor()
        }

        suspend fun negotiateWithLiveOpenPipeAcpClient(binary: File): Int {
            val group = ProcessGroupLauncher.startInNewProcessGroup(
                command = listOf("/bin/sh", binary.absolutePath, "acp", "--stdio"),
                environment = emptyMap(),
                workingDir = appDataDir,
            )
            val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val rpc = JsonRpcConnection(defaultRequestTimeoutMs = 1_500L)
            try {
                val duplex = AcpProcessTransport().attachStreams(
                    stdout = group.process.inputStream,
                    stdin = group.process.outputStream,
                    stderr = group.process.errorStream,
                    onCloseHook = { group.terminateProcessGroup() },
                )
                rpc.attach(duplex, rpcScope)
                val client = AcpClient(rpc)
                val result = client.initialize()
                assertEquals(result, client.negotiatedInitResult)
                return result.protocolVersion
            } finally {
                rpc.close()
                rpcScope.cancel()
                group.terminateProcessGroup()
            }
        }

        val eofBufferedDigest = MessageDigest.getInstance("SHA-256").digest(eofBufferedV2.readBytes())
        fun sha256(file: File): ByteArray = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        fun badUpdaterCount(): Int = if (badUpdateCounterFile.isFile) badUpdateCounterFile.readLines().size else 0

        // 1. Baseline v1 negotiates v1 over a live open-stdin `AcpClient` + `JsonRpcConnection`
        assertEquals(1, negotiateWithLiveOpenPipeAcpClient(paths.agyBinary))

        // 2. First simulated failed update -> exit 21, `agy.bak` is original v1, `bin/agy` is `buffered-cli`
        assertEquals(21, runShim("update"))
        assertEquals(0, badUpdaterCount())
        assertTrue(originalGoodDigest.contentEquals(sha256(paths.agyBackupBinary)))
        assertTrue(eofBufferedDigest.contentEquals(sha256(paths.agyBinary)))

        // 3. Second `update` retry -> MUST reject `buffered-cli` on open-stdin probe, exit 1 (NOT 17!),
        //    invoke bad updater 0 times, and keep both `agy.bak` (v1) and `bin/agy` (v2) digests exact!
        assertEquals(1, runShim("update"))
        assertEquals("Bad candidate updater MUST NOT be invoked on retry", 0, badUpdaterCount())
        assertTrue(
            "Open-stdin probe MUST prevent EOF-buffered candidate from overwriting agy.bak",
            originalGoodDigest.contentEquals(sha256(paths.agyBackupBinary)),
        )
        assertTrue(eofBufferedDigest.contentEquals(sha256(paths.agyBinary)))

        // 4. CLI `--agydroid-rollback` restores v1 AND live open-stdin `AcpClient.initialize()` negotiates v1!
        assertEquals(0, runShim("--agydroid-rollback"))
        assertTrue(originalGoodDigest.contentEquals(sha256(paths.agyBinary)))
        assertTrue(originalGoodDigest.contentEquals(sha256(paths.agyBackupBinary)))
        assertEquals(1, negotiateWithLiveOpenPipeAcpClient(paths.agyBinary))

        // 5. Settings Kotlin `AgyBinaryManager.rollbackToBackup()` ALSO restores v1 and negotiates with live `AcpClient`!
        eofBufferedV2.copyTo(paths.agyBinary, overwrite = true)
        paths.agyBinary.setExecutable(true)
        val binaryManager = AgyBinaryManager(
            paths = paths,
            secretStore = InMemoryRuntimeSecretStore(),
            smokeTester = scriptSmokeTester(paths, 1L),
        )
        assertTrue(binaryManager.rollbackToBackup())
        assertTrue(originalGoodDigest.contentEquals(sha256(paths.agyBinary)))
        assertEquals(1, negotiateWithLiveOpenPipeAcpClient(paths.agyBinary))

        // 6. Put `buffered-cli` into `agy.bak` while `bin/agy` is healthy v1:
        //    BOTH rollback entrypoints MUST fail AND `bin/agy` MUST remain byte-identical to v1!
        eofBufferedV2.copyTo(paths.agyBackupBinary, overwrite = true)
        paths.agyBackupBinary.setExecutable(true)
        assertEquals(1, runShim("--agydroid-rollback"))
        assertTrue(
            "Failed CLI rollback from bad backup MUST NOT clobber healthy active binary",
            originalGoodDigest.contentEquals(sha256(paths.agyBinary)),
        )
        assertFalse(binaryManager.rollbackToBackup())
        assertTrue(
            "Failed Kotlin rollback from bad backup MUST NOT clobber healthy active binary",
            originalGoodDigest.contentEquals(sha256(paths.agyBinary)),
        )
        assertEquals(1, negotiateWithLiveOpenPipeAcpClient(paths.agyBinary))
    }

    @Test
    fun `post_move chmod failure and post_move handshake failure during rollback restore original active binary and preserve live v1 handshake`() = runBlocking {
        val workspaceShim = File(locateRepoRoot(), "app/src/main/assets/shims/agy")
        val appDataDir = tempFolder.newFolder("post-move-rollback-tx-app")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.shimsDir.mkdirs()
        paths.tmpStagingDir.mkdirs()

        val deployedShim = File(paths.shimsDir, "agy")
        workspaceShim.copyTo(deployedShim, overwrite = true)
        deployedShim.setExecutable(true)

        val goodActiveText = """
            #!/bin/sh
            case "${'$'}{1:-}" in
                --version) echo good-active-v1 ;;
                acp) read -r req && printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}' ;;
                *) exit 1 ;;
            esac
        """.trimIndent() + "\n"

        // Speaks v1 at backup/staging path, but v2 once moved to final `*/bin/agy` path!
        val auditCallsFile = File(appDataDir, "stage-calls.log")
        val pathSensitiveBadBackupText = """
            #!/bin/sh
            case "${'$'}{1:-}" in
                --version) echo candidate-path-sensitive ;;
                acp)
                    read -r request || exit 8
                    case "${'$'}0" in
                        */bin/agy) version=2; stage=installed ;;
                        */bin/agy.bak) version=1; stage=backup ;;
                        *) version=1; stage=staging ;;
                    esac
                    printf '%s\n' "${'$'}stage" >> '${auditCallsFile.absolutePath}'
                    printf '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":%s}}\n' "${'$'}version"
                    ;;
                *) exit 1 ;;
            esac
        """.trimIndent() + "\n"

        paths.agyBinary.writeText(goodActiveText, StandardCharsets.UTF_8)
        paths.agyBinary.setExecutable(true)
        paths.agyBackupBinary.writeText(pathSensitiveBadBackupText, StandardCharsets.UTF_8)
        paths.agyBackupBinary.setExecutable(true)

        fun sha256(file: File): ByteArray = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        val originalActiveDigest = sha256(paths.agyBinary)
        val candidateDigest = sha256(paths.agyBackupBinary)
        assertFalse(originalActiveDigest.contentEquals(candidateDigest))

        suspend fun assertLiveV1ClientHandshake(binary: File) {
            val group = ProcessGroupLauncher.startInNewProcessGroup(
                command = listOf("/bin/sh", binary.absolutePath, "acp", "--stdio"),
                environment = emptyMap(),
                workingDir = appDataDir,
            )
            val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val rpc = JsonRpcConnection(defaultRequestTimeoutMs = 2_000L)
            try {
                val duplex = AcpProcessTransport().attachStreams(
                    stdout = group.process.inputStream,
                    stdin = group.process.outputStream,
                    stderr = group.process.errorStream,
                    onCloseHook = { group.terminateProcessGroup() },
                )
                rpc.attach(duplex, rpcScope)
                val client = AcpClient(rpc)
                val res = client.initialize()
                assertEquals(1, res.protocolVersion)
                assertEquals(res, client.negotiatedInitResult)
            } finally {
                rpc.close()
                rpcScope.cancel()
                group.terminateProcessGroup()
            }
        }

        // Case A: Post-move final-path ACP check fails (`version=2` at `*/bin/agy`) -> CLI rollback exits 1 & restores original bytes!
        run {
            val pb = ProcessBuilder("/bin/sh", deployedShim.absolutePath, "--agydroid-rollback")
            pb.environment()["AGY_APP_FILES_DIR"] = paths.filesDir.absolutePath
            assertEquals(1, pb.start().waitFor())
            assertTrue("installed" in auditCallsFile.readLines(StandardCharsets.UTF_8))
            assertTrue(
                "Post-move ACP failure MUST restore original active binary bytes",
                originalActiveDigest.contentEquals(sha256(paths.agyBinary)),
            )
            assertLiveV1ClientHandshake(paths.agyBinary)
        }

        // Case B: Post-move `chmod` on final `bin/agy` fails once -> CLI rollback MUST STILL restore original bytes & negotiate v1!
        run {
            auditCallsFile.delete()
            val chmodMarker = File(appDataDir, "chmod-failed-once.marker")
            val realChmodPath = listOf("/bin/chmod", "/usr/bin/chmod").first { File(it).canExecute() }
            val toolsDir = File(appDataDir, "fault-tools").apply { mkdirs() }
            File(toolsDir, "chmod").apply {
                writeText(
                    """
                    #!/bin/sh
                    if [ "${'$'}{2:-}" = '${paths.agyBinary.absolutePath}' ] && [ ! -f '${chmodMarker.absolutePath}' ]; then
                        : > '${chmodMarker.absolutePath}'
                        exit 1
                    fi
                    exec '$realChmodPath' "${'$'}@"
                    """.trimIndent() + "\n",
                    StandardCharsets.UTF_8,
                )
                setExecutable(true)
            }

            val pb = ProcessBuilder("/bin/sh", deployedShim.absolutePath, "--agydroid-rollback")
            pb.environment()["AGY_APP_FILES_DIR"] = paths.filesDir.absolutePath
            pb.environment()["PATH"] = "${toolsDir.absolutePath}:${System.getenv("PATH").orEmpty()}"
            assertEquals(1, pb.start().waitFor())
            assertTrue("Fault-injected chmod on final bin/agy must have triggered", chmodMarker.isFile)
            assertTrue(
                "Post-move chmod failure MUST restore original active binary bytes (NOT leave bad candidate installed!)",
                originalActiveDigest.contentEquals(sha256(paths.agyBinary)),
            )
            assertLiveV1ClientHandshake(paths.agyBinary)
        }

        // Case C: Settings Kotlin `AgyBinaryManager.rollbackToBackup()` on same path-sensitive candidate -> returns false & preserves v1!
        val binaryManager = AgyBinaryManager(
            paths = paths,
            secretStore = InMemoryRuntimeSecretStore(),
            smokeTester = scriptSmokeTester(paths, 2L),
        )
        assertFalse(binaryManager.rollbackToBackup())
        assertTrue(originalActiveDigest.contentEquals(sha256(paths.agyBinary)))
        assertLiveV1ClientHandshake(paths.agyBinary)
    }

    @Test
    fun `rejects credential or query Base URLs and never persists secrets in settings json or agy-cli env`() = runTest {
        val appDataDir = tempFolder.newFolder("auth-sec-test")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        val store = InMemoryRuntimeSecretStore()

        var failCliLogout = false
        val authManager = AgyAuthManager(
            paths = paths,
            secretStore = store,
            cliLogoutRunner = {
                if (failCliLogout) throw IOException("simulated CLI logout RPC timeout")
            },
        )

        try {
            // 1. Official Gemini API Key mode: zero secrets on disk
            val rawGeminiKey = "AIzaNeverWriteMeToDiskPlaintext9999"
            authManager.configureGeminiApiKey(rawGeminiKey, verifyConnectivity = false)
            val cliEnv1 = paths.agyDynamicCliEnvFile.readText(StandardCharsets.UTF_8)
            assertFalse("GEMINI_API_KEY must NEVER be written to agy-cli.env", cliEnv1.contains(rawGeminiKey))
            assertFalse("GEMINI_API_KEY export must NEVER appear in agy-cli.env", cliEnv1.contains("GEMINI_API_KEY"))
            assertEquals(rawGeminiKey, authManager.resolveEffectiveSessionEnv().geminiApiKey)

            // 2. Credential-bearing, query-bearing, or fragment-bearing Base URLs MUST be rejected upfront
            val relayKey = "AIzaRelayLongLivedSecretKey88888"
            for (unsafeBaseUrl in listOf(
                "https://user:leakpass@relay.example.com/v1beta",
                "https://relay.example.com/v1beta?key=leakquerysecret",
                "https://relay.example.com/v1beta#leakfragsecret",
            )) {
                try {
                    authManager.configureThirdPartyApi(
                        config = ThirdPartyApiConfig(
                            presetId = "CUSTOM_GEMINI",
                            protocol = ThirdPartyProtocol.GEMINI_COMPATIBLE,
                            baseUrl = unsafeBaseUrl,
                            modelId = "gemini-2.5-pro",
                            displayLabel = "Unsafe Relay",
                        ),
                        rawApiKey = relayKey,
                        verifyConnectivity = false,
                    )
                    fail("Expected ApiKeyValidationException for unsafe Base URL: $unsafeBaseUrl")
                } catch (_: ApiKeyValidationException) {
                    // Expected rejection
                }
            }

            // 3. Defense-in-depth: even if legacy/tainted URI is present in store, neither settings.json nor agy-cli.env persists secrets!
            store.thirdPartyApiConfig = ThirdPartyApiConfig(
                presetId = "CUSTOM_GEMINI",
                protocol = ThirdPartyProtocol.GEMINI_COMPATIBLE,
                baseUrl = "https://user:leakpass@relay.example.com/v1beta?api_key=leakquerysecret#leakfragsecret",
                modelId = "gemini-2.5-pro",
                displayLabel = "Legacy Tainted Relay",
            )
            store.thirdPartyApiKey = relayKey
            store.preferredAuthMode = AgyAuthManager.AuthMode.THIRD_PARTY_API
            authManager.resolveEffectiveSessionEnv()

            val taintedEnvText = paths.agyDynamicCliEnvFile.readText(StandardCharsets.UTF_8)
            val taintedSettingsText = if (paths.cliSettingsFile.isFile) {
                paths.cliSettingsFile.readText(StandardCharsets.UTF_8)
            } else {
                ""
            }
            for (forbidden in listOf("leakpass", "user:", "leakquerysecret", "api_key=", "leakfragsecret", relayKey)) {
                assertFalse("agy-cli.env MUST NOT contain $forbidden", taintedEnvText.contains(forbidden))
                assertFalse("settings.json MUST NOT contain $forbidden", taintedSettingsText.contains(forbidden))
            }

            // 4. Clean Gemini-compatible Base URL writes sanitized host+path only, zero API keys in both files
            authManager.configureThirdPartyApi(
                config = ThirdPartyApiConfig(
                    presetId = "CUSTOM_GEMINI",
                    protocol = ThirdPartyProtocol.GEMINI_COMPATIBLE,
                    baseUrl = "https://relay.example.com/v1beta",
                    modelId = "gemini-2.5-pro",
                    displayLabel = "Clean Relay Pro",
                ),
                rawApiKey = relayKey,
                verifyConnectivity = false,
            )
            val cliEnvClean = paths.agyDynamicCliEnvFile.readText(StandardCharsets.UTF_8)
            val settingsClean = paths.cliSettingsFile.readText(StandardCharsets.UTF_8)
            assertFalse(cliEnvClean.contains(relayKey))
            assertFalse(settingsClean.contains(relayKey))
            assertTrue(settingsClean.contains("gemini-api://relay.example.com/v1beta/models/gemini-2.5-pro"))

            // 5. Logout when CLI remote logout fails: localPurgeVerified=true, cliLogoutAttempted=true, cliLogoutSucceeded=false
            val oauthFile = File(paths.geminiDir, "oauth_creds.json").apply {
                parentFile?.mkdirs()
                writeText("""{"refresh_token":"1//token"}""")
            }
            store.preferredAuthMode = AgyAuthManager.AuthMode.GOOGLE_OAUTH
            failCliLogout = true
            val partialRes = authManager.logoutDetailed()
            assertTrue(partialRes.localPurgeVerified)
            assertTrue(partialRes.cliLogoutAttempted)
            assertFalse(partialRes.cliLogoutSkipped)
            assertFalse(partialRes.cliLogoutSucceeded)
            assertFalse(partialRes.fullySucceeded)
            assertFalse(oauthFile.exists())
            assertTrue(partialRes.toUserMessage().contains("CLI 登出命令未确认完成"))

            oauthFile.writeText("temporary")
            val teardownStore = InMemoryRuntimeSecretStore(geminiApiKey = "temporary")
            val teardownFailure = AgyAuthManager(
                paths = paths,
                secretStore = teardownStore,
                persistentSessionController = { throw IOException("session failure") },
            ).logoutDetailed()
            assertFalse(teardownFailure.localPurgeVerified)
            assertTrue(teardownFailure.secretsCleared)
            assertFalse(oauthFile.exists())
            assertTrue(teardownFailure.toUserMessage().contains("后台会话"))

            // 6. Logout when secret store fails to commit: localPurgeVerified=false, logout() throws IOException
            val failingStore = object : RuntimeSecretStore by InMemoryRuntimeSecretStore(
                geminiApiKey = "AIzaStuckKey123456789",
                preferredAuthMode = AgyAuthManager.AuthMode.GEMINI_API_KEY,
            ) {
                override fun clearAuthSecretsSynchronously(): Boolean = false
            }
            val failingAuth = AgyAuthManager(paths = paths, secretStore = failingStore)
            val failedLogout = failingAuth.logoutDetailed()
            assertFalse(failedLogout.localPurgeVerified)
            assertFalse(failedLogout.fullySucceeded)
            assertTrue(failedLogout.toUserMessage().contains("未完全成功"))
            assertFalse(failedLogout.toUserMessage().contains("已核验彻底清除"))

            try {
                failingAuth.logout()
                fail("Expected IOException when local credential/secret purge fails")
            } catch (_: IOException) {
                // Expected
            }
        } finally {
            authManager.thirdPartyBridgeServer.stop()
        }
    }

    @Test
    fun `production CLI logout drains stderr before receiving confirmation`() = runBlocking {
        val appDataDir = tempFolder.newFolder("verbose-logout")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.agyBinary.writeText(
            """
            #!/bin/sh
            read -r initialize && read -r logout || exit 1
            head -c 2097152 /dev/zero >&2 || exit 1
            echo '{"jsonrpc":"2.0","id":2,"result":{}}'
            """.trimIndent(),
        )
        assertTrue(paths.agyBinary.setExecutable(true))
        RuntimeEnvManager.executeProductionCliLogout(
            paths = paths,
            commandBuilder = ProotCommandBuilder(paths),
            httpProxyUrl = null,
            primaryAbi = "arm64-v8a",
            processGroupStarter = {
                ProcessGroupLauncher.startInNewProcessGroup(
                    command = listOf("/bin/sh", paths.agyBinary.absolutePath),
                    environment = emptyMap(),
                    workingDir = appDataDir,
                )
            },
        )
    }

    @Test
    fun `production cliLogoutRunner distinguishes skipped CLI from confirmed logout and does not block caller UI dispatcher`() = runBlocking {
        val appDataDir = tempFolder.newFolder("prod-logout-runner-test")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        val commandBuilder = ProotCommandBuilder(paths)
        val store = InMemoryRuntimeSecretStore(preferredAuthMode = AgyAuthManager.AuthMode.GOOGLE_OAUTH)

        // Part A (Finding 6): OAuth credential file exists, `bin/agy` is missing -> MUST report cliLogoutSkipped=true, NOT succeeded!
        val oauthFile1 = File(paths.geminiDir, "oauth_creds.json").apply {
            parentFile?.mkdirs()
            writeText("""{"refresh_token":"1//oauth-existing"}""", StandardCharsets.UTF_8)
        }
        val skippedAuthManager = AgyAuthManager(
            paths = paths,
            secretStore = store,
            cliLogoutRunner = {
                RuntimeEnvManager.executeProductionCliLogout(
                    paths = paths,
                    commandBuilder = commandBuilder,
                    httpProxyUrl = null,
                    primaryAbi = "arm64-v8a",
                )
            },
        )
        val skippedRes = skippedAuthManager.logoutDetailed()
        assertTrue("Local OAuth credentials should still be purged and verified", skippedRes.localPurgeVerified)
        assertFalse("oauth_creds.json must be deleted", oauthFile1.exists())
        assertFalse("CLI logout was skipped, not attempted", skippedRes.cliLogoutAttempted)
        assertTrue("CLI logout skipped flag must be true", skippedRes.cliLogoutSkipped)
        assertFalse("CLI logout MUST NOT claim cliLogoutSucceeded=true when agy is missing", skippedRes.cliLogoutSucceeded)
        assertFalse(skippedRes.fullySucceeded)
        assertTrue(skippedRes.toUserMessage().contains("无法执行"))

        // Part B (Finding 7): Calling logoutDetailed() from a single-threaded UI dispatcher while CLI hangs MUST NOT block UI thread!
        val uiExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "simulated-android-main-ui").apply { isDaemon = true }
        }
        val uiDispatcher = uiExecutor.asCoroutineDispatcher()
        try {
            paths.binDir.mkdirs()
            paths.agyBinary.apply {
                writeText("#!/bin/sh\nexit 0\n", StandardCharsets.UTF_8)
                setExecutable(true)
            }
            val oauthFile2 = File(paths.geminiDir, "oauth_creds.json").apply {
                parentFile?.mkdirs()
                writeText("""{"refresh_token":"1//oauth-hung-cli"}""", StandardCharsets.UTF_8)
            }
            store.preferredAuthMode = AgyAuthManager.AuthMode.GOOGLE_OAUTH

            val hungCliAuthManager = AgyAuthManager(
                paths = paths,
                secretStore = store,
                cliLogoutRunner = {
                    RuntimeEnvManager.executeProductionCliLogout(
                        paths = paths,
                        commandBuilder = commandBuilder,
                        httpProxyUrl = null,
                        primaryAbi = "arm64-v8a",
                        timeoutMs = 500L,
                        processGroupStarter = {
                            ProcessGroupLauncher.startInNewProcessGroup(
                                command = listOf("/bin/sh", "-c", "sleep 2"),
                                environment = emptyMap(),
                                workingDir = appDataDir,
                            )
                        },
                    )
                },
            )

            val uiHeartbeatsDuringLogout = AtomicInteger(0)
            val logoutFinished = java.util.concurrent.atomic.AtomicBoolean(false)

            val logoutDeferred = async(uiDispatcher) {
                hungCliAuthManager.logoutDetailed().also {
                    logoutFinished.set(true)
                }
            }
            val heartbeatJob = launch(uiDispatcher) {
                while (!logoutFinished.get() && uiHeartbeatsDuringLogout.get() < 8) {
                    delay(35L)
                    if (!logoutFinished.get()) {
                        uiHeartbeatsDuringLogout.incrementAndGet()
                    }
                }
            }

            val hungRes = logoutDeferred.await()
            heartbeatJob.join()

            assertTrue(
                "UI single-thread dispatcher MUST stay responsive while CLI logout waits on IO (got ${uiHeartbeatsDuringLogout.get()} heartbeats)",
                uiHeartbeatsDuringLogout.get() >= 3,
            )
            assertTrue(hungRes.localPurgeVerified)
            assertFalse(oauthFile2.exists())
            assertTrue(hungRes.cliLogoutAttempted)
            assertFalse(hungRes.cliLogoutSkipped)
            assertFalse(hungRes.cliLogoutSucceeded)
        } finally {
            uiDispatcher.close()
            uiExecutor.shutdownNow()
        }
    }

    @Test
    fun `controller preserves interrupted confirmation banner when session load fails after mid-turn crash without replaying prompt`() = runBlocking {
        val appDataDir = tempFolder.newFolder("controller-load-fail-test")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.agyBinary.apply {
            writeText("#!/bin/sh\necho 'agy 1.5.18'\n", StandardCharsets.UTF_8)
            setExecutable(true)
        }

        val stateFile = File(appDataDir, "invocation.count")
        val rpcLogFile = File(appDataDir, "rpc-methods.log")
        val mockAcpPy = File(appDataDir, "mock_acp_load_only.py").apply {
            writeText(
                """
                import json, os, sys, time

                state_path = sys.argv[1]
                log_path = sys.argv[2]

                inv = 1
                if os.path.exists(state_path):
                    with open(state_path, "r") as f:
                        inv = int(f.read().strip() or "0") + 1
                with open(state_path, "w") as f:
                    f.write(str(inv))

                def send(obj):
                    sys.stdout.write(json.dumps(obj) + "\n")
                    sys.stdout.flush()

                for raw in sys.stdin:
                    line = raw.strip()
                    if not line:
                        continue
                    msg = json.loads(line)
                    method = msg.get("method", "")
                    req_id = msg.get("id")
                    with open(log_path, "a") as lf:
                        lf.write(f"inv{inv}:{method}\n")

                    if method == "initialize":
                        send({
                            "jsonrpc": "2.0",
                            "id": req_id,
                            "result": {
                                "protocolVersion": 1,
                                "agentCapabilities": {
                                    "loadSession": True,
                                    "sessionCapabilities": {}
                                },
                                "agentInfo": {"name": "mock-agy", "version": "1.0"}
                            }
                        })
                    elif method == "session/new":
                        sid = "sess-load-only-1" if inv == 1 else "sess-fresh-after-load-fail"
                        send({"jsonrpc": "2.0", "id": req_id, "result": {"sessionId": sid}})
                    elif method == "session/list":
                        send({"jsonrpc": "2.0", "id": req_id, "result": {"sessions": []}})
                    elif method == "session/load":
                        send({
                            "jsonrpc": "2.0",
                            "id": req_id,
                            "error": {"code": -32002, "message": "Historical session missing on disk"}
                        })
                    elif method == "session/prompt":
                        send({
                            "jsonrpc": "2.0",
                            "method": "session/update",
                            "params": {
                                "sessionId": "sess-load-only-1",
                                "update": {
                                    "sessionUpdate": "agent_message_chunk",
                                    "content": {"type": "text", "text": "正在修改关键配置..."}
                                }
                            }
                        })
                        time.sleep(0.05)
                        os._exit(137)
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
        }

        val store = InMemoryRuntimeSecretStore()
        val binaryManager = AgyBinaryManager(paths = paths, secretStore = store, smokeTester = scriptSmokeTester(paths))
        val controller = AcpSessionController(
            paths = paths,
            commandBuilder = ProotCommandBuilder(paths),
            secretStore = store,
            binaryManager = binaryManager,
            primaryAbiProvider = { "arm64-v8a" },
            processGroupStarter = {
                ProcessGroupLauncher.startInNewProcessGroup(
                    command = listOf("python3", "-u", mockAcpPy.absolutePath, stateFile.absolutePath, rpcLogFile.absolutePath),
                    environment = emptyMap(),
                    workingDir = appDataDir,
                )
            },
            reconnectDelayMs = 60L,
        )

        try {
            val promptRes = controller.sendPrompt("请执行文件写入操作")
            assertTrue("Mid-turn crash must fail in-flight sendPrompt", promptRes.isFailure)

            // Wait for background auto-reconnect (Invocation 2: initialize -> session/load ERROR -> session/new)
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                val snap = controller.repository.currentSnapshot()
                if (snap.connectionState == SessionRepository.ConnectionState.READY &&
                    snap.activeSessionId == "sess-fresh-after-load-fail"
                ) {
                    break
                }
                delay(40L)
            }

            val finalSnap = controller.repository.currentSnapshot()
            assertEquals(SessionRepository.ConnectionState.READY, finalSnap.connectionState)
            assertEquals("sess-fresh-after-load-fail", finalSnap.activeSessionId)

            val hasInterruptedBanner = finalSnap.timeline
                .filterIsInstance<SessionRepository.TimelineEntry.SystemBanner>()
                .any { it.text.contains(SessionRepository.INTERRUPTED_CONFIRMATION_MARKER) }
            assertTrue(
                "Interrupted confirmation banner MUST survive failed session/load on reconnect (timeline=${finalSnap.timeline})",
                hasInterruptedBanner,
            )

            val rpcLog = rpcLogFile.readLines(StandardCharsets.UTF_8)
            assertTrue("Reconnect must attempt session/load", rpcLog.contains("inv2:session/load"))
            assertTrue("Failed session/load must allocate fresh session/new", rpcLog.contains("inv2:session/new"))
            assertFalse(
                "Reconnect MUST NEVER automatically replay session/prompt",
                rpcLog.contains("inv2:session/prompt"),
            )
        } finally {
            controller.stopSessionAndProcessGroup()
        }
    }

    @Test
    fun `explicit stopActivePersistentSession and logout during reconnect window cancel queued reconnect and spawn zero new processes`() = runBlocking {
        val appDataDir = tempFolder.newFolder("controller-stop-cancels-reconnect")
        val paths = RuntimePaths.fromAppDataDir(appDataDir, "/system/lib64")
        paths.binDir.mkdirs()
        paths.agyBinary.apply {
            writeText(
                """
                #!/bin/sh
                case "${'$'}{1:-}" in
                    --version) echo 'agy 1.5.18' ;;
                    acp) read -r _r || true; printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}' ;;
                esac
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
            setExecutable(true)
        }

        val stateFile = File(appDataDir, "stop-race-invocation.count")
        val rpcLogFile = File(appDataDir, "stop-race-rpc.log")
        val mockAcpPy = File(appDataDir, "mock_acp_crash_then_stop.py").apply {
            writeText(
                """
                import json, os, sys, time

                state_path = sys.argv[1]
                log_path = sys.argv[2]

                inv = 1
                if os.path.exists(state_path):
                    with open(state_path, "r") as f:
                        inv = int(f.read().strip() or "0") + 1
                with open(state_path, "w") as f:
                    f.write(str(inv))

                def send(obj):
                    sys.stdout.write(json.dumps(obj) + "\n")
                    sys.stdout.flush()

                for raw in sys.stdin:
                    line = raw.strip()
                    if not line:
                        continue
                    msg = json.loads(line)
                    method = msg.get("method", "")
                    req_id = msg.get("id")
                    with open(log_path, "a") as lf:
                        lf.write(f"inv{inv}:{method}\n")

                    if method == "initialize":
                        send({
                            "jsonrpc": "2.0",
                            "id": req_id,
                            "result": {
                                "protocolVersion": 1,
                                "agentCapabilities": {"loadSession": True, "sessionCapabilities": {}},
                                "agentInfo": {"name": "mock-agy", "version": "1.0"}
                            }
                        })
                    elif method == "session/new":
                        send({"jsonrpc": "2.0", "id": req_id, "result": {"sessionId": f"sess-{inv}"}})
                    elif method == "session/list":
                        send({"jsonrpc": "2.0", "id": req_id, "result": {"sessions": []}})
                    elif method == "session/prompt":
                        time.sleep(0.04)
                        os._exit(137)
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
        }

        val store = InMemoryRuntimeSecretStore(
            geminiApiKey = "AIzaValidKeyForLogoutRaceTest123456",
            preferredAuthMode = AgyAuthManager.AuthMode.GEMINI_API_KEY,
        )
        val binaryManager = AgyBinaryManager(paths = paths, secretStore = store, smokeTester = scriptSmokeTester(paths))
        val controller = AcpSessionController(
            paths = paths,
            commandBuilder = ProotCommandBuilder(paths),
            secretStore = store,
            binaryManager = binaryManager,
            primaryAbiProvider = { "arm64-v8a" },
            processGroupStarter = {
                ProcessGroupLauncher.startInNewProcessGroup(
                    command = listOf("python3", "-u", mockAcpPy.absolutePath, stateFile.absolutePath, rpcLogFile.absolutePath),
                    environment = emptyMap(),
                    workingDir = appDataDir,
                )
            },
            reconnectDelayMs = 600L,
        )
        val authManager = AgyAuthManager(
            paths = paths,
            secretStore = store,
            persistentSessionController = controller,
        )

        try {
            // 1. Mid-turn crash schedules a 600ms delayed reconnect
            val promptRes = controller.sendPrompt("触发断线后立刻登出")
            assertTrue(promptRes.isFailure)

            // 2. Within the reconnect backoff window, execute logout (which calls stopActivePersistentSession())
            delay(100L)
            val logoutRes = authManager.logoutDetailed()
            assertTrue(logoutRes.localPurgeVerified)
            assertEquals(
                SessionRepository.ConnectionState.DISCONNECTED,
                controller.repository.currentSnapshot().connectionState,
            )

            // 3. Wait well past the 600ms reconnect delay and assert ZERO second process was ever launched!
            delay(900L)
            val secondProcess = rpcLogFile.readLines(StandardCharsets.UTF_8).filter { it.startsWith("inv2:") }
            assertTrue(
                "Explicit logout/stop MUST cancel pending reconnect and spawn zero new processes. Observed: $secondProcess",
                secondProcess.isEmpty(),
            )
            assertEquals(
                SessionRepository.ConnectionState.DISCONNECTED,
                controller.repository.currentSnapshot().connectionState,
            )
        } finally {
            authManager.thirdPartyBridgeServer.stop()
            controller.stopSessionAndProcessGroup()
        }
    }

    @Test
    fun `archive-gpl-sources script and bootstrap lock cover 100 percent of distributed bootstrap packages`() {
        val repoRoot = locateRepoRoot()
        val lockFile = File(repoRoot, "config/upstream-assets.lock.env")
        val bootstrapLockFile = File(repoRoot, "config/bootstrap-packages-sources.lock.tsv")
        val bootstrapZipFile = File(repoRoot, "app/src/main/assets/bootstrap-aarch64.zip")
        val scriptFile = File(repoRoot, "scripts/archive-gpl-sources.sh")

        assertTrue(lockFile.isFile)
        assertTrue(bootstrapLockFile.isFile)
        assertTrue(bootstrapZipFile.isFile)
        assertTrue(scriptFile.isFile)

        val lockContent = lockFile.readText(StandardCharsets.UTF_8)
        assertFalse("Lockfile must not reference floating branches", lockContent.contains("/heads/"))
        assertFalse("Lockfile must not reference master.tar.gz", lockContent.contains("master.tar.gz"))
        for (requiredKey in listOf(
            "TERMUX_PACKAGES_SRC_SHA256=",
            "TERMUX_PROOT_COMMIT=",
            "TERMUX_PROOT_SRC_SHA256=",
            "LIBTALLOC_SRC_SHA256=",
            "TERMUX_SHMEM_COMMIT=",
            "TERMUX_SHMEM_SRC_SHA256=",
            "TERMUX_APP_COMMIT=",
            "TERMUX_APP_SRC_SHA256=",
        )) {
            assertTrue("Missing $requiredKey in lockfile", lockContent.contains(requiredKey))
        }

        // 1. Parse actual `var/lib/dpkg/status` inside `app/src/main/assets/bootstrap-aarch64.zip`
        val dpkgPackages = LinkedHashMap<String, String>()
        ZipFile(bootstrapZipFile).use { zf ->
            val statusEntry = zf.entries().asSequence().firstOrNull { it.name.endsWith("var/lib/dpkg/status") }
                ?: error("Missing var/lib/dpkg/status inside bootstrap-aarch64.zip")
            val rawStatus = zf.getInputStream(statusEntry).bufferedReader(StandardCharsets.UTF_8).readText()
            for (stanza in rawStatus.trim().split("\n\n")) {
                var pkg: String? = null
                var ver: String? = null
                for (line in stanza.lines()) {
                    when {
                        line.startsWith("Package: ") -> pkg = line.removePrefix("Package: ").trim()
                        line.startsWith("Version: ") -> ver = line.removePrefix("Version: ").trim()
                    }
                }
                if (pkg != null && ver != null) {
                    dpkgPackages[pkg] = ver
                }
            }
        }
        assertTrue("Expected >= 80 packages in bootstrap-aarch64.zip, got ${dpkgPackages.size}", dpkgPackages.size >= 80)
        assertEquals("5.3.20", dpkgPackages["bash"])

        // 2. Verify 100% of `bootstrap-aarch64.zip` packages & versions are covered in `bootstrap-packages-sources.lock.tsv`
        val hex64 = Regex("^[0-9a-f]{64}$")
        val lockedPkgVersions = LinkedHashMap<String, String>()
        var bashArchiveFound = false
        var bashPatchCount = 0

        bootstrapLockFile.readLines(StandardCharsets.UTF_8)
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .forEach { line ->
                val cols = line.split("\t")
                assertEquals("Malformed TSV row: $line", 8, cols.size)
                val recipe = cols[0]
                val binPkgs = cols[1].split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val ver = cols[2]
                val kind = cols[4]
                val filename = cols[5]
                val url = cols[6]
                val sha = cols[7]

                assertFalse("Floating URL forbidden: $url", url.contains("/heads/") || url.contains("master.tar"))
                if (kind in setOf("archive", "patch", "git-tag")) {
                    assertTrue("Invalid 64-hex SHA-256 for $recipe ($filename): $sha", hex64.matches(sha))
                }
                for (bp in binPkgs) {
                    lockedPkgVersions[bp] = ver
                }
                if (recipe == "bash" && kind == "archive" && filename.contains("bash-5.3.tar.gz")) {
                    bashArchiveFound = true
                }
                if (recipe == "bash" && kind == "patch") {
                    bashPatchCount++
                }
            }

        assertEquals("Every binary package in bootstrap-aarch64.zip must be covered", dpkgPackages.keys, lockedPkgVersions.keys)
        for ((pkg, actualVer) in dpkgPackages) {
            assertEquals("Version mismatch for bootstrap package $pkg", actualVer, lockedPkgVersions[pkg])
        }
        assertTrue("GNU bash-5.3.tar.gz upstream archive must be locked", bashArchiveFound)
        assertEquals("All 20 GNU bash 5.3 patches (5.3.20) must be locked", 20, bashPatchCount)

        // 3. Offline fixture verification of `scripts/archive-gpl-sources.sh` + `verify-and-archive-bootstrap-sources.py`
        val fixtureDir = tempFolder.newFolder("gpl-fixture")
        File(fixtureDir, "fixture/packages/bash/build.sh").apply {
            checkNotNull(parentFile).mkdirs()
            writeText("#!/bin/sh\n")
        }
        val dummyTar = File(fixtureDir, "sample-src.tar.gz")
        assertEquals(0, ProcessBuilder("tar", "-czf", dummyTar.absolutePath, "-C", fixtureDir.absolutePath, "fixture").start().waitFor())
        val realSha = MessageDigest.getInstance("SHA-256")
            .digest(dummyTar.readBytes())
            .joinToString("") { "%02x".format(it) }
        val fileUrl = "file://${dummyTar.absolutePath}"

        val fixtureBootstrapZip = File(fixtureDir, "mini-bootstrap.zip")
        ZipOutputStream(fixtureBootstrapZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("var/lib/dpkg/status"))
            zos.write(
                (
                    "Package: bash\n" +
                        "Status: install ok installed\n" +
                        "Version: 5.3.20\n\n"
                    ).toByteArray(StandardCharsets.UTF_8),
            )
            zos.closeEntry()
        }

        val goodBootLock = File(fixtureDir, "good-boot.tsv").apply {
            writeText(
                "# recipe\tbinary_packages\tdpkg_version\tlicense\tkind\tfilename\turl\tsha256\n" +
                    "bash\tbash\t5.3.20\tGPL-3.0\tarchive\tbash-5.3.tar.gz\t$fileUrl\t$realSha\n",
                StandardCharsets.UTF_8,
            )
        }
        val incompleteBootLock = File(fixtureDir, "incomplete-boot.tsv").apply {
            writeText(
                "# recipe\tbinary_packages\tdpkg_version\tlicense\tkind\tfilename\turl\tsha256\n" +
                    "sed\tsed\t4.10\tGPL-3.0\tarchive\tsed-4.10.tar.xz\t$fileUrl\t$realSha\n",
                StandardCharsets.UTF_8,
            )
        }

        fun writeLockFixture(prootUrl: String, prootSha: String): File {
            val f = File(fixtureDir, "test.lock.env")
            f.writeText(
                """
                TERMUX_BOOTSTRAP_TAG="test-boot"
                TERMUX_PACKAGES_COMMIT="1111111"
                TERMUX_BOOTSTRAP_SHA256="$realSha"
                TERMUX_PACKAGES_SRC_URL="$fileUrl"
                TERMUX_PACKAGES_SRC_SHA256="$realSha"
                TERMUX_PROOT_TAG="v5.1.107.102"
                TERMUX_PROOT_COMMIT="52d65a4"
                TERMUX_PROOT_DEB_SHA256="$realSha"
                TERMUX_PROOT_SRC_URL="$prootUrl"
                TERMUX_PROOT_SRC_SHA256="$prootSha"
                LIBTALLOC_VERSION="2.5.0"
                TERMUX_LIBTALLOC_DEB_SHA256="$realSha"
                LIBTALLOC_UPSTREAM_URL="$fileUrl"
                LIBTALLOC_SRC_SHA256="$realSha"
                TERMUX_SHMEM_TAG="v0.7"
                TERMUX_SHMEM_COMMIT="7f0bd7e"
                TERMUX_SHMEM_DEB_SHA256="$realSha"
                TERMUX_SHMEM_SRC_URL="$fileUrl"
                TERMUX_SHMEM_SRC_SHA256="$realSha"
                TERMUX_APP_TAG="v0.118.1"
                TERMUX_APP_COMMIT="43317b7"
                TERMUX_APP_SRC_URL="$fileUrl"
                TERMUX_APP_SRC_SHA256="$realSha"
                """.trimIndent() + "\n",
            )
            return f
        }

        fun runArchiveScript(customLock: File, bootLock: File, outDir: File): Int {
            val pb = ProcessBuilder("/bin/sh", scriptFile.absolutePath, outDir.absolutePath)
            pb.environment()["AGYDROID_LOCK_FILE_OVERRIDE"] = customLock.absolutePath
            pb.environment()["AGYDROID_BOOTSTRAP_LOCK_OVERRIDE"] = bootLock.absolutePath
            pb.environment()["AGYDROID_BOOTSTRAP_ZIP_OVERRIDE"] = fixtureBootstrapZip.absolutePath
            return pb.start().waitFor()
        }

        // A) Tampered digest MUST fail non-zero
        val badShaLock = writeLockFixture(fileUrl, "0".repeat(64))
        assertNotEquals(0, runArchiveScript(badShaLock, goodBootLock, File(fixtureDir, "out-bad-sha")))

        // B) Floating `/heads/master.tar.gz` URL MUST fail non-zero
        val floatingLock = writeLockFixture("https://github.com/termux/proot/archive/refs/heads/master.tar.gz", realSha)
        assertNotEquals(0, runArchiveScript(floatingLock, goodBootLock, File(fixtureDir, "out-floating")))

        // C) Uncovered bootstrap package (`bash` missing from lock TSV) MUST fail non-zero
        val goodLock = writeLockFixture(fileUrl, realSha)
        assertNotEquals(0, runArchiveScript(goodLock, incompleteBootLock, File(fixtureDir, "out-uncovered")))
        val unsafe = File(fixtureDir, "unsafe.tsv")
        unsafe.writeText(goodBootLock.readText().replace("bash-5.3.tar.gz", "../escape.tar.gz"))
        assertNotEquals(0, runArchiveScript(goodLock, unsafe, File(fixtureDir, "out-unsafe")))
        unsafe.writeText(goodBootLock.readText().repeat(2))
        assertNotEquals(0, runArchiveScript(goodLock, unsafe, File(fixtureDir, "out-duplicate")))

        // D) Pinned valid digests + 100% covered bootstrap manifest succeed and bundle upstream tarball
        val goodOut = File(fixtureDir, "out-good").apply { mkdirs() }
        File(goodOut, "stale.tar.gz").writeText("prior build")
        assertEquals(0, runArchiveScript(goodLock, goodBootLock, goodOut))
        assertFalse(File(goodOut, "SOURCE_SHA256SUMS.txt").readText().contains("stale.tar.gz"))
        val manifest = File(goodOut, "GPL_SOURCE_MANIFEST.md").readText(StandardCharsets.UTF_8)
        assertTrue(manifest.contains("52d65a4"))
        assertTrue(manifest.contains(realSha))
        assertTrue(File(goodOut, "bootstrap-upstream-sources/bash-5.3.tar.gz").isFile)
        assertTrue(File(goodOut, "BOOTSTRAP_PACKAGES_INVENTORY.md").isFile)
    }
}
