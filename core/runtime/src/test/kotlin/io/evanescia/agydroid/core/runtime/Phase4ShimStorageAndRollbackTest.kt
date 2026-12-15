package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class Phase4ShimStorageAndRollbackTest {

    private fun locateRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(5) {
            if (File(dir, "app/src/main/assets/shims/agy").isFile) {
                return dir
            }
            dir = dir.parentFile ?: return@repeat
        }
        error("Unable to locate repository root containing app/src/main/assets/shims/agy")
    }

    private fun makeExecutable(file: File, scriptContent: String) {
        file.parentFile?.mkdirs()
        file.writeText(scriptContent, StandardCharsets.UTF_8)
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwx------"))
        }.onFailure {
            file.setExecutable(true, true)
        }
    }

    private fun runShCommand(
        args: List<String>,
        env: Map<String, String>,
    ): Triple<Int, String, String> {
        val pb = ProcessBuilder(args)
        pb.environment().putAll(env)
        val proc = pb.start()
        val stdout = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        val stderr = proc.errorStream.bufferedReader(StandardCharsets.UTF_8).readText()
        val rc = proc.waitFor()
        return Triple(rc, stdout, stderr)
    }

    @Test
    fun allShimScriptsPassPosixSyntaxAndAgyShimGuardsConflictAndUpdateRollback() {
        val repoRoot = locateRepoRoot()
        val shimsAssetDir = File(repoRoot, "app/src/main/assets/shims")
        val shimFiles = shimsAssetDir.listFiles()?.filter { it.isFile }.orEmpty()
        assertTrue("Expected shim scripts in assets/shims", shimFiles.isNotEmpty())

        // 1. Verify POSIX sh syntax check (`sh -n`) across every shim script
        for (shim in shimFiles) {
            val (rc, _, err) = runShCommand(listOf("/bin/sh", "-n", shim.absolutePath), emptyMap())
            assertEquals("POSIX syntax check failed for ${shim.name}: $err", 0, rc)
        }

        // 2. Setup isolated app data directory with deployed shims/agy and mock files/bin/agy
        val tempRoot = Files.createTempDirectory("agydroid_phase4_shim_test").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(tempRoot, "/system/lib64")
            val store = InMemoryRuntimeSecretStore()
            val binaryManager = AgyBinaryManager(paths = paths, secretStore = store, smokeTester = scriptSmokeTester(paths))

            val deployedAgyShim = paths.agyShim
            makeExecutable(deployedAgyShim, File(shimsAssetDir, "agy").readText(StandardCharsets.UTF_8))

            // Create working v1.5.18 mock binary whose `update` subcommand simulates a broken partial upgrade
            val workingScript = """
                #!/bin/sh
                if [ "${'$'}{1:-}" = "--version" ]; then
                    echo "agy 1.5.18-mock"
                    exit 0
                fi
                if [ "${'$'}{1:-}" = "acp" ]; then
                    read -r _req || true
                    printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}'
                    exit 0
                fi
                if [ "${'$'}{1:-}" = "update" ]; then
                    cat > "$0" <<'EOF'
                #!/bin/sh
                echo "corrupted binary" >&2
                exit 2
                EOF
                    chmod 0700 "$0"
                    exit 1
                fi
                echo "ok:${'$'}*"
            """.trimIndent() + "\n"
            makeExecutable(paths.agyBinary, workingScript)

            val env = mapOf("AGY_APP_FILES_DIR" to paths.filesDir.absolutePath)

            // 3. Simulate active Chat ACP streaming session and verify warning banner on stderr
            paths.activeAcpStreamingMarker.parentFile?.mkdirs()
            paths.activeAcpStreamingMarker.writeText("streaming_since=12345\n", StandardCharsets.UTF_8)

            val (verRc, verOut, verErr) = runShCommand(
                listOf("/bin/sh", deployedAgyShim.absolutePath, "--version"),
                env,
            )
            assertEquals(0, verRc)
            assertTrue(verOut.contains("1.5.18-mock"))
            assertTrue("Expected concurrent Chat ACP warning on stderr, got: $verErr", verErr.contains("并发防冲突提示"))

            // 4. Simulate failed `agy update` in terminal: verify auto-backup to `agy.bak` + failure alert
            assertFalse(binaryManager.canRollback())
            val (updRc, _, updErr) = runShCommand(
                listOf("/bin/sh", deployedAgyShim.absolutePath, "update"),
                env,
            )
            assertTrue("Expected non-zero exit code on failed update", updRc != 0)
            assertTrue("Expected auto-backup notice, got: $updErr", updErr.contains("agy.bak"))
            assertTrue("Expected update failure recovery hint, got: $updErr", updErr.contains("升级异常提示"))
            assertTrue("Expected agy.bak to be available for one-tap rollback", binaryManager.canRollback())

            // 5. One-tap Settings rollback via AgyBinaryManager restores working binary & updates metadata
            assertTrue(kotlinx.coroutines.runBlocking { binaryManager.rollbackToBackup() })
            assertNotNull(store.activeBinaryMetadata)
            val (restoredRc, restoredOut, _) = runShCommand(
                listOf("/bin/sh", deployedAgyShim.absolutePath, "--version"),
                env,
            )
            assertEquals(0, restoredRc)
            assertTrue(restoredOut.contains("1.5.18-mock"))

            // 6. Corrupt again via `update` and verify CLI `--agydroid-rollback` also restores cleanly
            runShCommand(listOf("/bin/sh", deployedAgyShim.absolutePath, "update"), env)
            val (cliRbRc, _, cliRbErr) = runShCommand(
                listOf("/bin/sh", deployedAgyShim.absolutePath, "--agydroid-rollback"),
                env,
            )
            assertEquals(0, cliRbRc)
            assertTrue(cliRbErr.contains("已从 agy.bak 成功回滚"))
            val (afterCliRbRc, afterCliRbOut, _) = runShCommand(
                listOf("/bin/sh", deployedAgyShim.absolutePath, "--version"),
                env,
            )
            assertEquals(0, afterCliRbRc)
            assertTrue(afterCliRbOut.contains("1.5.18-mock"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun prootCommandBuilderSupportsOptionalSdcardMountWithoutRootFlag() {
        val tempRoot = Files.createTempDirectory("agydroid_phase4_cmd_test").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(tempRoot, "/data/app/lib/arm64")
            val builder = ProotCommandBuilder(paths)

            val privateShell = builder.buildShellSessionCommand(
                workspaceDir = paths.defaultWorkspaceDir,
                mountSdcard = false,
            )
            assertFalse("proot must never use -0 fake root", privateShell.command.contains("-0"))
            assertFalse(privateShell.command.contains("/storage/emulated/0:/sdcard"))
            assertTrue(privateShell.environment["PATH"].orEmpty().startsWith("${paths.shimsDir.path}:"))

            val sdcardWorkspace = File("/storage/emulated/0/AgyWorkspace")
            val sdcardShell = builder.buildShellSessionCommand(
                workspaceDir = sdcardWorkspace,
                mountSdcard = true,
            )
            assertFalse(sdcardShell.command.contains("-0"))
            assertTrue(sdcardShell.command.contains("/storage/emulated/0:/sdcard"))
            val wIdx = sdcardShell.command.indexOf("-w")
            assertTrue(wIdx >= 0)
            assertEquals("/storage/emulated/0/AgyWorkspace", sdcardShell.command[wIdx + 1])
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun logoutPurgesAllCredentialsPreservingWorkspaceWhileExplicitWipeClearsWorkspace() = runTest {
        val tempRoot = Files.createTempDirectory("agydroid_phase4_logout_test").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(tempRoot, "/system/lib64")
            val store = InMemoryRuntimeSecretStore(
                geminiApiKey = "AIzaPhase4SecretTestKey987654321",
                preferredAuthMode = AgyAuthManager.AuthMode.GOOGLE_OAUTH,
                onboardingCompleted = true,
            )
            var terminalCleanedUp = false
            var acpStopped = false

            val authManager = AgyAuthManager(
                paths = paths,
                secretStore = store,
                persistentSessionController = {
                    acpStopped = true
                    terminalCleanedUp = true
                },
            )

            val cred1 = File(paths.geminiDir, "oauth_creds.json").apply {
                parentFile?.mkdirs()
                writeText("""{"access_token":"ya29.secret","refresh_token":"1//secret"}""")
            }
            val cred2 = File(paths.geminiDir, "google_accounts.json").apply {
                writeText("""{"active":"user@example.com"}""")
            }
            paths.cliSettingsFile.apply {
                parentFile?.mkdirs()
                writeText("""{"modelProvider":"gemini","theme":"dark"}""")
            }
            val userCodeFile = File(paths.defaultWorkspaceDir, "App.kt").apply {
                parentFile?.mkdirs()
                writeText("fun main() = println(\"hello\")")
            }
            val historyConvFile = File(paths.geminiDir, "conversations/conv_01.json").apply {
                parentFile?.mkdirs()
                writeText("""{"title":"preserved"}""")
            }
            val installedAgy = paths.agyBinary.apply {
                parentFile?.mkdirs()
                writeText("elf-placeholder")
            }

            val deletedCreds = authManager.logout()
            assertEquals(2, deletedCreds)
            assertTrue(acpStopped)
            assertTrue(terminalCleanedUp)
            assertFalse(cred1.exists())
            assertFalse(cred2.exists())
            assertEquals(null, store.geminiApiKey)
            assertEquals(AgyAuthManager.AuthMode.UNAUTHENTICATED, store.preferredAuthMode)
            assertFalse(paths.cliSettingsFile.readText().contains("\"gemini\""))

            // Workspace & history MUST remain untouched after logout
            assertTrue(userCodeFile.isFile)
            assertTrue(historyConvFile.isFile)

            // Secondary-confirmed explicit workspace wipe clears workspace & history while preserving bin/agy
            val wipeRes = StorageWorkspaceHelper.clearPrivateWorkspaceAndConversationHistory(paths)
            assertTrue(wipeRes.deletedEntries >= 2)
            assertFalse(userCodeFile.exists())
            assertFalse(historyConvFile.exists())
            assertTrue(installedAgy.isFile)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
