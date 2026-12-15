package io.evanescia.agydroid.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ProotAndPathGuardTest {
    @Test
    fun `diagnostics display only the proot version and plain text network status`() {
        val banner = """|__|  |__|__\_____/\_____/\____| 5.1.107.102"""
        assertEquals("5.1.107.102", RuntimeEnvManager.parseProotVersion(banner))
        assertEquals("5.3.0", RuntimeEnvManager.parseProotVersion("PRoot version 5.3.0"))
        assertEquals(null, RuntimeEnvManager.parseProotVersion("PRoot unavailable"))
        val text = NetworkProbe.FourChannelReport(systemVpnActive = true).toPlainTextSummary()
        assertTrue(text.contains("已开启"))
        for (channel in "ABCD") assertTrue(text.contains("链路 $channel"))
        for (marker in listOf("###", "**", "`")) assertFalse(text.contains(marker))
    }

    @Test
    fun `bounded short command output drains the stream without retaining the whole log`() {
        val source = ByteArrayInputStream(ByteArray(100_000) { 'a'.code.toByte() })
        assertEquals(65_536, RuntimeEnvManager.readBoundedCommandOutput(source).length)
        assertEquals(0, source.available())
    }

    @Test
    fun `proot command omits root flag, wraps with proot-launch, and enforces loopback NO_PROXY`() {
        val tempRoot = Files.createTempDirectory("agydroid-runtime-test").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(
                appDataDir = tempRoot,
                nativeLibraryDir = "/data/app/io.evanescia.agydroid/lib/arm64",
            )
            val invocation = ProotCommandBuilder(paths).buildAcpSessionCommand(
                httpProxy = "http://127.0.0.1:7890",
                oauthBridgePort = 43210,
                oauthBridgeToken = "tok123",
            )

            assertFalse("proot must NEVER pass -0 fake root", invocation.command.contains("-0"))
            assertTrue(invocation.command.contains("--link2symlink"))
            assertTrue(
                "Must map parent /data/data/com.termux for official Termux coexistence",
                invocation.command.contains("${paths.termuxCompatRootDir.path}:/data/data/com.termux"),
            )
            assertTrue(
                "Must map /data/data/com.termux/cache for apt archive downloads",
                invocation.command.contains("${paths.cacheDir.path}:/data/data/com.termux/cache"),
            )
            assertTrue(
                "proot must invoke proot-launch shim to scrub LD_LIBRARY_PATH",
                invocation.command.contains(paths.prootLaunchShim.path),
            )
            assertEquals("1", invocation.environment["PROOT_NO_SECCOMP"])
            assertEquals(paths.usrTmpDir.path, invocation.environment["PROOT_TMP_DIR"])
            assertEquals(paths.libprootLoaderBinary.path, invocation.environment["PROOT_LOADER"])
            assertEquals(paths.loaderLibDir.path, invocation.environment["LD_LIBRARY_PATH"])
            assertEquals("127.0.0.1,localhost,::1", invocation.environment["NO_PROXY"])
            assertEquals("43210", invocation.environment["AGY_OAUTH_BRIDGE_PORT"])

            val resolv = RuntimeEnvManager.buildResolvConfContent(listOf("192.168.1.1", "fe80::1%wlan0"))
            assertTrue(resolv.contains("nameserver 192.168.1.1"))
            assertFalse("Link-local scoped IPv6 with %iface must be filtered", resolv.contains("%wlan0"))
            assertTrue(resolv.contains("nameserver 8.8.8.8"))
        } finally {
            BootstrapInstaller.deleteTreeNoFollow(tempRoot)
        }
    }

    @Test
    fun `bootstrap installer blocks zip slip and escaping symlinks while permitting Termux prefix symlinks`() {
        val usrRoot = Files.createTempDirectory("agydroid-usr-test").toFile()
        try {
            val valid = BootstrapInstaller.resolveSafeTarget(usrRoot, "bin/bash")
            assertTrue(valid.path.startsWith(usrRoot.canonicalPath + File.separator))

            val allowedTermuxAbs = BootstrapInstaller.validateSymlinkTarget(
                usrRoot,
                File(usrRoot, "share/pacman/keyrings/grimler.gpg"),
                "/data/data/com.termux/files/usr/share/termux-keyring/grimler.gpg",
            )
            assertTrue(allowedTermuxAbs.path.startsWith(usrRoot.canonicalPath + File.separator))

            for (badEntry in listOf("../../files/home/.gemini/oauth", "/etc/passwd")) {
                try {
                    BootstrapInstaller.resolveSafeTarget(usrRoot, badEntry)
                    fail("Expected SecurityException on $badEntry")
                } catch (_: SecurityException) {
                    // Expected
                }
            }

            val badSymlinks = listOf(
                "../../../system/bin/sh",
                "/system/bin/sh",
                "/data/data/com.termux/files/usr/../../home/secret",
            )
            for (badTarget in badSymlinks) {
                try {
                    BootstrapInstaller.validateSymlinkTarget(
                        usrRoot,
                        File(usrRoot, "bin/sh"),
                        badTarget,
                    )
                    fail("Expected SecurityException on symlink target $badTarget")
                } catch (_: SecurityException) {
                    // Expected
                }
            }
        } finally {
            BootstrapInstaller.deleteTreeNoFollow(usrRoot)
        }
    }

    @Test
    fun `bootstrap installer enforces 500MB quota, cleans stale symlinked staging safely, and resets preserving user data`() {
        val appRoot = Files.createTempDirectory("agydroid-atomic-install").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(appDataDir = appRoot, nativeLibraryDir = "/lib/arm64")

            // 1. Pre-populate user workspace & agy binary that MUST survive runtime reset
            val userProjectFile = File(paths.defaultWorkspaceDir, "main.py").apply {
                checkNotNull(parentFile).mkdirs()
                writeText("print('user-code')")
            }
            val agyBin = paths.agyBinary.apply {
                checkNotNull(parentFile).mkdirs()
                writeText("#!/system/bin/sh\necho 1.5.17")
            }

            // 2. Plant a stale usr.staging containing a symlink pointing at files/home to prove deleteTreeNoFollow never deletes home!
            paths.usrStagingDir.mkdirs()
            Files.createSymbolicLink(
                paths.usrStagingDir.toPath().resolve("trap-link"),
                Paths.get(paths.homeDir.absolutePath),
            )

            val zipBytes = buildSyntheticBootstrapZip(
                entries = mapOf("bin/bash" to "#!/system/bin/sh\n"),
                symlinksTxt = "bash←./bin/sh\n",
            )

            // 3. Insufficient disk space (< 500 MB) must abort cleanly
            val lowDiskInstaller = BootstrapInstaller(paths, availableBytesProvider = { 100L * 1024L * 1024L })
            try {
                lowDiskInstaller.installIfNeeded("v1", { ByteArrayInputStream(zipBytes) })
                fail("Expected InsufficientStorageException")
            } catch (_: InsufficientStorageException) {
                // Expected
            }

            // 4. Full atomic install + subsequent reset preserving user data
            val installer = BootstrapInstaller(paths, availableBytesProvider = { 2048L * 1024L * 1024L })
            val first = installer.installIfNeeded(
                bootstrapVersion = "v1",
                openBootstrapZip = { ByteArrayInputStream(zipBytes) },
                openCaCertPem = { ByteArrayInputStream("CERT".toByteArray()) },
            )
            assertFalse(first.skippedAlreadyCurrent)
            assertEquals(1, first.extractedFiles)
            assertEquals(1, first.createdSymlinks)
            assertTrue(Files.isSymbolicLink(paths.usrDir.toPath().resolve("bin/sh")))
            assertEquals("CERT", paths.usrCertPemFile.readText())
            assertTrue("User project file must not be deleted by stale staging cleanup", userProjectFile.isFile)

            assertTrue(paths.usrDir.renameTo(paths.usrOldDir))
            val failed = runCatching {
                installer.installIfNeeded("v2", { error("asset missing") })
            }
            assertTrue(failed.isFailure)
            assertTrue(installer.isInstalled("v1"))

            // Corrupt a file inside usr, then reset and verify usr is rebuilt while home & agy survive
            File(paths.usrDir, "corrupted.marker").writeText("broken")
            val resetSummary = installer.resetRuntimePreservingUserData(
                bootstrapVersion = "v1",
                openBootstrapZip = { ByteArrayInputStream(zipBytes) },
            )
            assertFalse(resetSummary.skippedAlreadyCurrent)
            assertFalse(File(paths.usrDir, "corrupted.marker").exists())
            assertEquals("print('user-code')", userProjectFile.readText())
            assertTrue(agyBin.isFile)
        } finally {
            BootstrapInstaller.deleteTreeNoFollow(appRoot)
        }
    }

    @Test
    fun `extracts real staged Termux bootstrap archive and verifies 16KB ELF alignment on staged native binaries`() {
        // Locate repository root (Gradle runs unit tests with working dir at module dir `core/runtime`)
        val repoRoot = File(System.getProperty("user.dir") ?: ".").let { cwd ->
            if (File(cwd, "app/src/main/assets").isDirectory) cwd else cwd.parentFile?.parentFile ?: cwd
        }
        val realBootstrap = File(repoRoot, "app/src/main/assets/bootstrap-aarch64.zip")
        val realCaCert = File(repoRoot, "app/src/main/assets/cacert.pem")
        val jniDir = File(repoRoot, "app/src/main/jniLibs/arm64-v8a")

        if (jniDir.isDirectory) {
            for (soName in listOf("libproot.so", "libproot-loader.so", "libtalloc.so", "libandroid-shmem.so")) {
                val soFile = File(jniDir, soName)
                if (soFile.isFile) {
                    val report = ElfAlignmentInspector.inspect(soFile)
                    assertTrue("$soName must be 64-bit ARM64 ELF", report.isArm64)
                    assertTrue(
                        "$soName must have PT_LOAD p_align >= 16KB (was ${report.minLoadAlignment})",
                        report.is16KbPageAligned,
                    )
                }
            }
        }

        if (realBootstrap.isFile) {
            val tempAppRoot = Files.createTempDirectory("agydroid-real-bootstrap").toFile()
            try {
                val paths = RuntimePaths.fromAppDataDir(tempAppRoot, jniDir.absolutePath)
                val installer = BootstrapInstaller(paths, availableBytesProvider = { 4096L * 1024L * 1024L })
                val summary = installer.installIfNeeded(
                    bootstrapVersion = RuntimeEnvManager.LOCKED_BOOTSTRAP_VERSION,
                    openBootstrapZip = { realBootstrap.inputStream() },
                    openCaCertPem = realCaCert.takeIf { it.isFile }?.let { cert -> { cert.inputStream() } },
                )
                assertTrue("Expected > 2000 files in Termux bootstrap", summary.extractedFiles > 2000)
                assertTrue("Expected > 1000 symlinks in Termux bootstrap", summary.createdSymlinks > 1000)
                assertTrue(Files.exists(paths.usrDir.toPath().resolve("bin/bash"), LinkOption.NOFOLLOW_LINKS))
                assertTrue(Files.isSymbolicLink(paths.usrDir.toPath().resolve("bin/sh")))
                assertTrue(File(paths.usrDir, "bin/bash").canExecute())

                val bashElf = ElfAlignmentInspector.inspect(File(paths.usrDir, "bin/bash"))
                assertTrue(bashElf.is16KbPageAligned)
            } finally {
                BootstrapInstaller.deleteTreeNoFollow(tempAppRoot)
            }
        }
    }

    @Test
    fun `oauth bridge verifies single-use token in constant time`() {
        val bridge = OAuthBridgeServer()
        val token = bridge.generateSingleUseToken()
        assertEquals(48, token.length)
        assertTrue(bridge.verifyToken(token, token))
        assertFalse(bridge.verifyToken(token, "wrong-token"))
        assertFalse(bridge.verifyToken(token, null))
    }

    private fun buildSyntheticBootstrapZip(
        entries: Map<String, String>,
        symlinksTxt: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
            zos.putNextEntry(ZipEntry("SYMLINKS.txt"))
            zos.write(symlinksTxt.toByteArray())
            zos.closeEntry()
        }
        return out.toByteArray()
    }
}
