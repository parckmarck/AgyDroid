package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

class Phase2NetworkBinaryAuthTest {
    @Test
    fun `generic JSON secrets are redacted case insensitively including escaped quotes`() {
        for (name in listOf("Token", "KEY", "secret", "PassWord", "Authorization")) {
            val raw = """{"$name" : "private\"value","publicKey":"visible"}"""
            assertEquals("""{"$name":"[REDACTED]","publicKey":"visible"}""", SensitiveLogSanitizer.redact(raw))
        }
    }

    @Test
    fun `long and truncated JSON credentials are redacted without consuming the next line`() {
        val longValue = "x".repeat(32_000)
        val raw = """{"token":"$longValue","key":"$longValue""" + "\nstatus=ok"
        assertEquals(
            """{"token":"[REDACTED]","key":"[REDACTED]"""" + "\nstatus=ok",
            SensitiveLogSanitizer.redact(raw),
        )
    }

    @Test
    fun `credentials in request headers and query parameters are redacted`() {
        for (header in listOf("Authorization", "Proxy-Authorization", "x-api-key", "X-Goog-Api-Key")) {
            val raw = "$header: Basic sample\r\nContent-Length: 0"
            assertEquals("$header: [REDACTED]\r\nContent-Length: 0", SensitiveLogSanitizer.redact(raw))
        }
        assertEquals(
            "?token=[REDACTED]&page=2&secret=[REDACTED]&password=[REDACTED]",
            SensitiveLogSanitizer.redact("?token=sample&page=2&secret=sample&password=sample"),
        )
    }

    @Test
    fun `callback must match the login state and have one unambiguous outcome`() {
        val bridge = OAuthBridgeServer()
        val url = "http://localhost:43567/callback?"
        for (query in listOf("code=a", "code=a&state=old", "code=a&code=b&state=s", "code=a&error=e&state=s",
            "code=a&state&state=s", "code&code=a&state=s")) {
            assertTrue(runCatching {
                bridge.validateManualCallbackUrl(url + query, expectedCallbackPort = 43567, expectedState = "s")
            }.isFailure)
        }
        assertTrue(bridge.validateManualCallbackUrl(url + "code=a&state=s", expectedState = "s").hasAuthCode)
        assertTrue(runCatching { bridge.parseAndValidateOutboundAuthUrl("http://localhost:2345") }.isFailure)
    }

    @get:org.junit.Rule
    val tempFolder = org.junit.rules.TemporaryFolder()

    private fun loopbackMockUrl(server: MockWebServer, path: String): String {
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return "http://127.0.0.1:${server.port}$cleanPath"
    }

    @Test
    fun `listener closes the client when the handler fails before taking ownership`() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val listener = LoopbackListener(server)
        try {
            listener.start("test-bridge") { throw IOException("early handler failure") }
            Socket(server.inetAddress, server.localPort).use { client ->
                client.soTimeout = 3_000
                assertEquals(-1, client.getInputStream().read())
            }
        } finally {
            listener.close()
        }
    }

    @Test
    fun `proxy selection defers address resolution and bypasses loopback`() {
        for ((scheme, type) in listOf("http" to Proxy.Type.HTTP, "socks5" to Proxy.Type.SOCKS)) {
            val selector = OkHttpProxyFactory.buildExternalClient("$scheme://192.0.2.10:8080").proxySelector
            val proxy = selector.select(URI("https://example.org")).single()
            assertEquals(type, proxy.type())
            val address = proxy.address() as InetSocketAddress
            assertTrue(address.isUnresolved)
            assertEquals("192.0.2.10", address.hostString)
            assertEquals(8080, address.port)
            for (host in listOf("127.0.0.1", "localhost", "[::1]")) {
                assertEquals(Proxy.NO_PROXY, selector.select(URI("http://$host:8080")).single())
            }
        }
    }

    @Test
    fun `logout clears encrypted secrets but never claims to purge a linked credential directory`() = runBlocking {
        val paths = RuntimePaths.fromAppDataDir(tempFolder.newFolder("linked-gemini"), "/system/lib64")
        paths.homeDir.mkdirs()
        val outside = tempFolder.newFolder("outside-gemini")
        val creds = File(outside, "oauth_creds.json").apply { writeText("untouched fixture") }
        Files.createSymbolicLink(paths.geminiDir.toPath(), outside.toPath())
        val store = InMemoryRuntimeSecretStore().apply { geminiApiKey = "fixture" }
        val result = AgyAuthManager(paths = paths, secretStore = store).logoutDetailed()
        assertFalse(result.localPurgeVerified)
        assertTrue(result.secretsCleared)
        assertNull(store.geminiApiKey)
        assertEquals("untouched fixture", creds.readText())
    }

    @Test
    fun `four-channel probe keeps browser channel independent and bypasses dead proxy on loopback`() = runBlocking {
        val server = MockWebServer()
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"version":"1.5.18","url":"https://example.com/a.tar.gz","sha512":"aa"}"""),
            )

            // Channel A uses MockWebServer directly; meanwhile configure a dead proxy for Channel D
            // to prove loopback strictly bypasses app proxy!
            val probe = NetworkProbe(
                clientFactory = { _ -> OkHttpProxyFactory.buildExternalClient(httpProxyUrl = null) },
            )
            val report = probe.probeAll(
                httpProxyUrl = "http://user1:secretPass@127.0.0.1:1",
                systemVpnActive = false,
                manifestUrl = loopbackMockUrl(server, "/manifests/android_arm64.json"),
                cliProbeRunner = { _, _ ->
                    NetworkProbe.CliProbeOutcome(exitCode = 0, httpStatusCode = 404)
                },
                loopbackInnerRunner = { healthUrl, _ ->
                    OkHttpProxyFactory.buildLoopbackDirectClient().newCall(
                        okhttp3.Request.Builder().url(healthUrl).get().build(),
                    ).execute().use { it.isSuccessful }
                },
            )

            assertEquals(NetworkProbe.ProbeStatus.REACHABLE, report.hostDownloader)
            assertEquals("1.5.18", report.detailFor(NetworkProbe.Channel.HOST_DOWNLOADER)?.detectedVersion)
            assertEquals(NetworkProbe.ProbeStatus.REACHABLE, report.cliProcess)
            assertEquals(NetworkProbe.ProbeStatus.REACHABLE, report.localLoopback)

            // Critical invariant from Section 5.2: NEVER auto-derive SYSTEM_BROWSER as REACHABLE from CLI!
            assertEquals(
                NetworkProbe.ProbeStatus.MANUAL_VERIFICATION_REQUIRED,
                report.systemBrowser,
            )
            assertTrue(
                "Proxy credentials must be redacted in display report",
                report.configuredProxyDisplay == "http://[REDACTED]@127.0.0.1:1",
            )
            assertTrue(
                report.detailFor(NetworkProbe.Channel.SYSTEM_BROWSER)!!
                    .diagnosticHint.contains("不会继承 App 环境变量代理"),
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `official download enforces HTTPS, verifies SHA-512 on tar_gz, and installs atomically`() = runBlocking {
        val appRoot = Files.createTempDirectory("agydroid-official-dl").toFile()
        val server = MockWebServer()
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            val paths = RuntimePaths.fromAppDataDir(appRoot, "/lib/arm64")
            val secretStore = InMemoryRuntimeSecretStore()

            // 1. Production manager (allowLoopbackHttpForTesting = false) MUST reject plain HTTP URLs
            val strictMgr = AgyBinaryManager(paths, secretStore, smokeTester = scriptSmokeTester(paths))
            try {
                strictMgr.fetchOfficialManifest("http://example.com/manifests/android_arm64.json")
                fail("Expected InsecureTransportException for non-HTTPS manifest URL")
            } catch (_: InsecureTransportException) {
                // Expected
            }

            // 2. Build a synthetic 16KB-aligned ARM64 ELF inside a `.tar.gz` archive named `antigravity`
            val validElfBytes = buildSyntheticElf64(
                machine = ElfAlignmentInspector.EM_AARCH64,
                pAlign = ElfAlignmentInspector.PAGE_SIZE_16KB,
                markerPayload = "agy-1.5.18",
            )
            val tarGzBytes = buildTarGzSingleFile("antigravity", validElfBytes)
            val actualSha512 = shaHex(tarGzBytes, "SHA-512")

            val testMgr = AgyBinaryManager(
                paths = paths,
                secretStore = secretStore,
                kernelPageSizeProvider = { 16384L },
                smokeTester = { stagingFile, _ ->
                    assertTrue(stagingFile.canExecute())
                    AgyBinaryManager.SmokeTestOutcome(
                        passed = true,
                        versionOutput = "agy 1.5.18",
                        protocolVersion = AcpMethods.SUPPORTED_PROTOCOL_VERSION,
                    )
                },
                allowLoopbackHttpForTesting = true,
            )

            // 2a. Tampered SHA-512 must abort and leave bin/agy absent
            val archiveUrl1 = loopbackMockUrl(server, "/cli_android_arm64.tar.gz")
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"version":"1.5.18","url":"$archiveUrl1","sha512":"${"0".repeat(128)}"}""",
                ),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tarGzBytes)))
            try {
                testMgr.installFromOfficialRelease(manifestUrl = loopbackMockUrl(server, "/manifest.json"))
                fail("Expected HashVerificationException on tampered SHA-512")
            } catch (_: HashVerificationException) {
                // Expected
            }
            assertFalse(paths.agyBinary.exists())

            // 2b. Valid SHA-512 succeeds through all 5 steps
            val archiveUrl2 = loopbackMockUrl(server, "/cli_android_arm64_ok.tar.gz")
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"version":"1.5.18","url":"$archiveUrl2","sha512":"$actualSha512"}""",
                ),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tarGzBytes)))

            val installRes = testMgr.installFromOfficialRelease(
                manifestUrl = loopbackMockUrl(server, "/manifest_ok.json"),
            )
            assertTrue(paths.agyBinary.isFile && paths.agyBinary.canExecute())
            assertEquals("1.5.18", installRes.metadata.version)
            assertEquals(
                AgyBinaryManager.SourceTrustLevel.OFFICIAL_HTTPS_HASH_VERIFIED,
                installRes.metadata.trustLevel,
            )
            assertEquals(shaHex(validElfBytes, "SHA-256"), installRes.metadata.sha256)
        } finally {
            server.shutdown()
            BootstrapInstaller.deleteTreeNoFollow(appRoot)
        }
    }

    @Test fun failedFinalProbeRestoresUnverifiedCurrentWithoutBackup() =
        verifyInstallTransaction(backup = false, currentHealthy = false, finalHealthy = false)

    @Test fun failedFinalProbePrefersHealthyBackupOverUnverifiedCurrent() =
        verifyInstallTransaction(backup = true, currentHealthy = false, finalHealthy = false)

    @Test fun failedBackupProbeFallsBackToPrivateCopy() =
        verifyInstallTransaction(backup = true, currentHealthy = false, finalHealthy = false, backupHealthy = false)

    @Test fun successfulUpgradeChecksFinalPathAndPublishesMetadata() =
        verifyInstallTransaction(backup = false, currentHealthy = true, finalHealthy = true)

    @Test fun successfulUpgradeDiscardsPrivateRecoveryCopyAfterTransientProbeFailure() =
        verifyInstallTransaction(backup = false, currentHealthy = false, finalHealthy = true)

    private fun verifyInstallTransaction(
        backup: Boolean, currentHealthy: Boolean, finalHealthy: Boolean, backupHealthy: Boolean = true,
    ) = runBlocking {
        val root = Files.createTempDirectory("agy-swap").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(root, "/lib/arm64")
            val store = InMemoryRuntimeSecretStore()
            fun elf(version: String) = buildSyntheticElf64(
                ElfAlignmentInspector.EM_AARCH64, ElfAlignmentInspector.PAGE_SIZE_16KB, version,
            )
            val old = elf("1.0.1")
            val next = elf("1.0.2")
            var failOldOnce = false
            var finalChecks = 0
            var sawPrivateCopy = false
            fun privateCopies() = paths.tmpStagingDir.listFiles().orEmpty().filter { it.name.startsWith("agy-pre-swap-") }
            fun assertPrivateExecutable(file: File) {
                assertTrue(file.canExecute())
                if ("posix" in file.toPath().fileSystem.supportedFileAttributeViews()) {
                    assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(
                        Files.getPosixFilePermissions(file.toPath()),
                    ))
                }
            }
            val manager = AgyBinaryManager(paths, store, kernelPageSizeProvider = { 4096L }, smokeTester = { file, _ ->
                val bytes = file.readBytes()
                if (!backupHealthy && file.name.startsWith("agy.restore.")) {
                    return@AgyBinaryManager AgyBinaryManager.SmokeTestOutcome(false)
                }
                if (file == paths.agyBinary && bytes.contentEquals(old) && failOldOnce) {
                    failOldOnce = false
                    throw IOException("transient old binary probe failure")
                }
                val finalProbe = file == paths.agyBinary && bytes.contentEquals(next)
                if (finalProbe) {
                    finalChecks++
                    privateCopies().singleOrNull()?.let {
                        assertPrivateExecutable(it)
                        sawPrivateCopy = it.readBytes().contentEquals(old)
                    }
                }
                AgyBinaryManager.SmokeTestOutcome(!finalProbe || finalHealthy, String(bytes, bytes.size - 5, 5, Charsets.US_ASCII))
            })
            suspend fun install(bytes: ByteArray) = manager.installCustomCandidate(
                manager.prepareCustomImportCandidate({ ByteArrayInputStream(bytes) }, "test"), true,
            )
            val originalBackup = if (backup) install(elf("1.0.0")).metadata else null
            val before = install(old).metadata
            assertEquals(originalBackup, manager.backupMetadata())
            failOldOnce = !currentHealthy
            val result = runCatching { install(next) }
            assertEquals(1, finalChecks)
            assertEquals(!currentHealthy, sawPrivateCopy)
            assertTrue(privateCopies().isEmpty())
            if (finalHealthy) {
                assertEquals(currentHealthy, result.getOrThrow().backedUpPreviousBinary)
                assertEquals("1.0.2", manager.activeMetadata()?.version)
                assertEquals(shaHex(next, "SHA-256"), manager.activeMetadata()?.sha256)
            } else {
                val failure = result.exceptionOrNull() as BinaryValidationException
                assertEquals(AgyBinaryManager.ValidationStep.ATOMIC_SWAP, failure.step)
                assertTrue(failure.rolledBackToBackup)
                assertEquals(if (backupHealthy) originalBackup ?: before else before, manager.activeMetadata())
            }
            assertEquals(manager.activeMetadata()!!.sha256, shaHex(paths.agyBinary.readBytes(), "SHA-256"))
            assertPrivateExecutable(paths.agyBinary)
            val expectedBackup = if (currentHealthy) before else originalBackup
            assertEquals(expectedBackup, manager.backupMetadata())
            assertEquals(expectedBackup != null, manager.canRollback())
            if (expectedBackup != null) {
                assertEquals(expectedBackup.sha256, shaHex(paths.agyBackupBinary.readBytes(), "SHA-256"))
            }
        } finally {
            BootstrapInstaller.deleteTreeNoFollow(root)
        }
    }

    @Test
    fun `custom import requires risk consent, intercepts broken binaries, and auto-rolls back corrupted agy to agy_bak`() = runBlocking {
        val appRoot = Files.createTempDirectory("agydroid-rollback-test").toFile()
        try {
            val paths = RuntimePaths.fromAppDataDir(appRoot, "/lib/arm64")
            val secretStore = InMemoryRuntimeSecretStore()

            val v1Elf = buildSyntheticElf64(
                machine = ElfAlignmentInspector.EM_AARCH64,
                pAlign = ElfAlignmentInspector.PAGE_SIZE_16KB,
                markerPayload = "HEALTHY_V1",
            )
            val v2Elf = buildSyntheticElf64(
                machine = ElfAlignmentInspector.EM_AARCH64,
                pAlign = ElfAlignmentInspector.PAGE_SIZE_16KB,
                markerPayload = "HEALTHY_V2",
            )
            val brokenHandshakeElf = buildSyntheticElf64(
                machine = ElfAlignmentInspector.EM_AARCH64,
                pAlign = ElfAlignmentInspector.PAGE_SIZE_16KB,
                markerPayload = "BROKEN_ACP_HANDSHAKE",
            )
            val misaligned4kElf = buildSyntheticElf64(
                machine = ElfAlignmentInspector.EM_AARCH64,
                pAlign = ElfAlignmentInspector.PAGE_SIZE_4KB,
                markerPayload = "ALIGN_4K_ONLY",
            )
            val x86Elf = buildSyntheticElf64(
                machine = 62, // EM_X86_64
                pAlign = ElfAlignmentInspector.PAGE_SIZE_16KB,
                markerPayload = "WRONG_ARCH",
            )

            val mgr = AgyBinaryManager(
                paths = paths,
                secretStore = secretStore,
                kernelPageSizeProvider = { 16384L },
                smokeTester = { file, _ ->
                    val bytes = file.readBytes()
                    val text = String(bytes, StandardCharsets.ISO_8859_1)
                    if ("BROKEN_ACP_HANDSHAKE" in text) {
                        AgyBinaryManager.SmokeTestOutcome(
                            passed = false,
                            protocolVersion = 99,
                            failureReason = "ACP protocolVersion 不兼容 (99)",
                        )
                    } else {
                        val ver = if ("HEALTHY_V1" in text) "1.5.17" else "1.5.18"
                        AgyBinaryManager.SmokeTestOutcome(
                            passed = true,
                            versionOutput = ver,
                            protocolVersion = 1,
                        )
                    }
                },
            )

            // 1. Install v1, then upgrade to v2 (creating agy.bak = v1)
            val candV1 = mgr.prepareCustomImportCandidate({ ByteArrayInputStream(v1Elf) }, "v1.bin")
            assertFalse(
                "Custom import warning must NEVER mislead user with 校验通过",
                candV1.untrustedWarningBanner.contains("校验通过"),
            )
            try {
                mgr.installCustomCandidate(candV1, userExplicitlyAcceptedRisk = false)
                fail("Expected RiskConsentRequiredException when risk consent is false")
            } catch (_: RiskConsentRequiredException) {
                // Expected
            }
            mgr.installCustomCandidate(candV1, userExplicitlyAcceptedRisk = true)
            assertEquals("1.5.17", mgr.activeMetadata()?.version)

            val candV2 = mgr.prepareCustomImportCandidate({ ByteArrayInputStream(v2Elf) }, "v2.bin")
            val upgRes = mgr.installCustomCandidate(candV2, userExplicitlyAcceptedRisk = true)
            assertTrue(upgRes.backedUpPreviousBinary)
            assertTrue(mgr.canRollback())
            assertEquals("1.5.18", mgr.activeMetadata()?.version)
            assertEquals("1.5.17", mgr.backupMetadata()?.version)

            // 2. Importing x86_64 binary -> intercepted at ELF_STATIC_CHECK, v2 remains intact
            val candX86 = mgr.prepareCustomImportCandidate({ ByteArrayInputStream(x86Elf) }, "x86.bin")
            try {
                mgr.installCustomCandidate(candX86, userExplicitlyAcceptedRisk = true)
                fail("Expected BinaryValidationException for x86_64 ELF")
            } catch (e: BinaryValidationException) {
                assertEquals(AgyBinaryManager.ValidationStep.ELF_STATIC_CHECK, e.step)
            }
            assertTrue(String(paths.agyBinary.readBytes(), StandardCharsets.ISO_8859_1).contains("HEALTHY_V2"))

            val changed = mgr.prepareCustomImportCandidate({ ByteArrayInputStream(brokenHandshakeElf) }, "changed.bin")
            changed.candidateFile.writeBytes(misaligned4kElf)
            try {
                mgr.installCustomCandidate(changed, userExplicitlyAcceptedRisk = true)
                fail("A replaced candidate must not inherit consent for the original digest")
            } catch (e: BinaryValidationException) {
                assertEquals(AgyBinaryManager.ValidationStep.DOWNLOAD_OR_EXTRACT, e.step)
            }

            // 3. Importing 4KB-aligned ELF on 16KB page kernel -> intercepted at ELF_STATIC_CHECK
            val cand4k = mgr.prepareCustomImportCandidate({ ByteArrayInputStream(misaligned4kElf) }, "4k.bin")
            try {
                mgr.installCustomCandidate(cand4k, userExplicitlyAcceptedRisk = true)
                fail("Expected BinaryValidationException for 4KB p_align on 16KB kernel")
            } catch (e: BinaryValidationException) {
                assertEquals(AgyBinaryManager.ValidationStep.ELF_STATIC_CHECK, e.step)
            }

            // 4. Importing binary that fails ACP handshake -> intercepted at ACP_SMOKE_TEST, v2 remains intact
            val candBrokenAcp = mgr.prepareCustomImportCandidate({ ByteArrayInputStream(brokenHandshakeElf) }, "bad-acp.bin")
            try {
                mgr.installCustomCandidate(candBrokenAcp, userExplicitlyAcceptedRisk = true)
                fail("Expected BinaryValidationException for failed ACP handshake")
            } catch (e: BinaryValidationException) {
                assertEquals(AgyBinaryManager.ValidationStep.ACP_SMOKE_TEST, e.step)
            }
            assertTrue(String(paths.agyBinary.readBytes(), StandardCharsets.ISO_8859_1).contains("HEALTHY_V2"))

            // 5. Simulate external `agy update` corrupting `files/bin/agy` after `shims/agy` backed up `agy.bak`:
            //    `verifyInstalledBinaryOrRollback()` MUST detect corruption and auto-restore `agy.bak`!
            paths.agyBinary.copyTo(paths.agyBackupBinary, overwrite = true)
            secretStore.backupBinaryMetadata = secretStore.activeBinaryMetadata
            paths.agyBinary.writeBytes("CORRUPTED_NOT_AN_ELF".toByteArray())

            val health = mgr.verifyInstalledBinaryOrRollback()
            assertFalse(health.healthy)
            assertTrue("Must automatically roll back to agy.bak", health.rolledBackToBackup)
            assertTrue(String(paths.agyBinary.readBytes(), StandardCharsets.ISO_8859_1).contains("HEALTHY_V2"))
        } finally {
            BootstrapInstaller.deleteTreeNoFollow(appRoot)
        }
    }

    @Test
    fun `oauth bridge enforces single-use token with real xdg-open shim and blocks non-loopback SSRF`() = runBlocking {
        val bridge = OAuthBridgeServer()
        val latch = CountDownLatch(1)
        try {
            val session = bridge.startSession { latch.countDown() }
            val client = OkHttpProxyFactory.buildLoopbackDirectClient()

            // 1. Forged token from another local process must be rejected with 401
            val badReq = okhttp3.Request.Builder()
                .url("http://127.0.0.1:${session.port}/open-url")
                .header(OAuthBridgeServer.HEADER_BRIDGE_TOKEN, "forged-token")
                .post("https://accounts.google.com/o/oauth2/v2/auth".toRequestBody(null))
                .build()
            client.newCall(badReq).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            // 2. Execute real `app/src/main/assets/shims/xdg-open` script if `curl` is present on host
            val repoRoot = locateRepoRoot()
            val xdgOpenShim = File(repoRoot, "app/src/main/assets/shims/xdg-open")
            val authUrl = "https://accounts.google.com/o/oauth2/v2/auth?client_id=test&redirect_uri=http%3A%2F%2F127.0.0.1%3A43821%2Fcallback&state=st99"

            val hasHostCurl = listOf("/usr/bin/curl", "/bin/curl").any { File(it).canExecute() }
            if (xdgOpenShim.isFile && hasHostCurl) {
                val pb = ProcessBuilder("/bin/sh", xdgOpenShim.absolutePath, authUrl)
                pb.environment()["AGY_OAUTH_BRIDGE_PORT"] = session.port.toString()
                pb.environment()["AGY_OAUTH_BRIDGE_TOKEN"] = session.token
                val exit = pb.start().waitFor()
                assertEquals(0, exit)
            } else {
                val validReq = okhttp3.Request.Builder()
                    .url("http://127.0.0.1:${session.port}/open-url")
                    .header(OAuthBridgeServer.HEADER_BRIDGE_TOKEN, session.token)
                    .post(authUrl.toRequestBody(null))
                    .build()
                client.newCall(validReq).execute().use { assertEquals(200, it.code) }
            }

            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertTrue(session.isTokenConsumed())
            assertEquals(43821, session.reportedPayload()?.expectedCallbackPort)
            assertEquals("st99", session.reportedPayload()?.expectedState)

            // 3. Reusing the single-use token a second time MUST be rejected with 403
            val replayTokenReq = okhttp3.Request.Builder()
                .url("http://127.0.0.1:${session.port}/open-url")
                .header(OAuthBridgeServer.HEADER_BRIDGE_TOKEN, session.token)
                .post(authUrl.toRequestBody(null))
                .build()
            client.newCall(replayTokenReq).execute().use { resp ->
                assertEquals(403, resp.code)
            }

            // 4. Manual callback validation must block external SSRF, bridge-port self-calls, and mismatched ports
            for (malicious in listOf(
                "https://evil.example.com/callback?code=123",
                "http://192.168.1.10:43821/callback?code=123",
            )) {
                try {
                    bridge.validateManualCallbackUrl(malicious)
                    fail("Expected SecurityException on $malicious")
                } catch (_: SecurityException) {
                    // Expected
                }
            }
            try {
                bridge.validateManualCallbackUrl("http://127.0.0.1:49999/callback?code=123")
                fail("Expected port mismatch rejection")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
            val validCb = bridge.validateManualCallbackUrl("http://localhost:43821/callback?code=ok_code&state=st99")
            assertEquals("http://127.0.0.1:43821/callback?code=ok_code&state=st99", validCb.normalizedLoopbackUrl)
        } finally {
            bridge.stop()
        }
    }

    @Test
    fun `auth manager covers normal OAuth, Custom Tabs cancel+retry killing process group, manual callback replay, API key, and deterministic logout`() = runBlocking {
        val appRoot = Files.createTempDirectory("agydroid-auth-e2e").toFile()
        val callbackServer = MockWebServer()
        val geminiApiServer = MockWebServer()
        callbackServer.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        geminiApiServer.start(java.net.InetAddress.getByName("127.0.0.1"), 0)

        try {
            val paths = RuntimePaths.fromAppDataDir(appRoot, "/lib/arm64")
            val secretStore = InMemoryRuntimeSecretStore(
                // Configure an unreachable external proxy to prove loopback callback replay bypasses proxy!
                httpProxyUrl = "http://127.0.0.1:1",
            )
            val persistentStopped = AtomicBoolean(false)

            // ==================== Scenario 2: Swipe away Custom Tabs -> ON_RESUME -> Cancel & Retry ====================
            val childPidMarker = File(appRoot, "grandchild.pid")
            val cancelAuthMgr = AgyAuthManager(
                paths = paths,
                secretStore = secretStore,
                persistentSessionController = { persistentStopped.set(true) },
                loginProcessStarter = { bridgePort, bridgeToken, _, _ ->
                    // Spawn a process group that posts OAuth URL, spawns a background grandchild sleep, and waits
                    val script = """
                        sleep 60 &
                        echo $! > '${childPidMarker.absolutePath}'
                        printf '%s' 'https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=http%3A%2F%2F127.0.0.1%3A44111%2Fcallback' | \
                          curl -fsS --noproxy '*' -X POST -H "X-Agy-Bridge-Token: $bridgeToken" --data-binary @- "http://127.0.0.1:$bridgePort/open-url" >/dev/null 2>&1 || true
                        wait
                    """.trimIndent()
                    ProcessGroupLauncher.startInNewProcessGroup(
                        command = listOf("/bin/sh", "-c", script),
                        environment = emptyMap(),
                        workingDir = appRoot,
                    )
                },
            )

            cancelAuthMgr.startGoogleOAuthLogin()
            assertTrue("Persistent ACP session must be stopped before login", persistentStopped.get())

            // Wait briefly for grandchild PID and URL report
            withTimeoutPoll(3000L) {
                childPidMarker.isFile &&
                    (cancelAuthMgr.loginFlowState.value as? AgyAuthManager.OAuthLoginFlowState.AwaitingBrowserCallback)?.authUrl != null
            }
            cancelAuthMgr.markBrowserLaunched()
            cancelAuthMgr.onHostActivityResumed(gracePeriodMs = 100L)
            val resumedState = cancelAuthMgr.loginFlowState.value as AgyAuthManager.OAuthLoginFlowState.AwaitingBrowserCallback
            assertTrue(resumedState.returnedFromBrowserWithoutCompletion)

            val grandchildPid = childPidMarker.readText().trim().toInt()
            cancelAuthMgr.cancelActiveOAuthLogin()
            val cancelledState = cancelAuthMgr.loginFlowState.value as AgyAuthManager.OAuthLoginFlowState.CancelledOrFailed
            assertTrue(cancelledState.cancelledByUser)
            assertNull("Bridge socket must be closed upon cancel", cancelAuthMgr.oauthBridgeServer.currentSession())

            // Verify grandchild process inside -pgid was killed!
            withTimeoutPoll(2000L) { !File("/proc/$grandchildPid").exists() }
            assertFalse("Grandchild process must be terminated with -pgid", File("/proc/$grandchildPid").exists())

            // ==================== Scenario 1 & 3: Manual 127.0.0.1 Callback Replay Completing OAuth ====================
            val cbPort = callbackServer.port
            val callbackReceived = AtomicBoolean(false)
            callbackServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.path?.contains("code=manual_ok_code") == true) {
                        File(paths.geminiDir, "oauth_creds.json").apply {
                            parentFile?.mkdirs()
                            writeText("""{"access_token":"ya29.secret_tok","refresh_token":"1//secret_ref"}""")
                        }
                        callbackReceived.set(true)
                        return MockResponse().setResponseCode(200).setBody("Login successful")
                    }
                    return MockResponse().setResponseCode(400)
                }
            }

            val replayFlagFile = File(appRoot, "oauth-done.flag")
            val oauthMgr = AgyAuthManager(
                paths = paths,
                secretStore = secretStore,
                loginProcessStarter = { _, _, _, _ ->
                    // Simulate agy acp --login printing OAuth URL and exiting 0 once callback writes oauth_creds.json
                    val script = """
                        echo "Visit: https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=http%3A%2F%2F127.0.0.1%3A${cbPort}%2Fcallback&state=s77"
                        i=0
                        while [ ! -f '${replayFlagFile.absolutePath}' ] && [ "${'$'}i" -lt 50 ]; do
                          sleep 0.1
                          i=${'$'}((i + 1))
                        done
                        [ -f '${replayFlagFile.absolutePath}' ]
                    """.trimIndent()
                    ProcessGroupLauncher.startInNewProcessGroup(
                        command = listOf("/bin/sh", "-c", script),
                        environment = emptyMap(),
                        workingDir = appRoot,
                    )
                },
            )

            oauthMgr.startGoogleOAuthLogin()
            withTimeoutPoll(3000L) {
                (oauthMgr.loginFlowState.value as? AgyAuthManager.OAuthLoginFlowState.AwaitingBrowserCallback)?.expectedCallbackPort == cbPort
            }

            // Simulate user returning from browser (VPN blocked 127.0.0.1) and pasting callback URL
            oauthMgr.markBrowserLaunched()
            oauthMgr.onHostActivityResumed(gracePeriodMs = 50L)
            val replayRes = oauthMgr.replayManualCallbackUrl(
                "http://localhost:$cbPort/callback?code=manual_ok_code&state=s77",
            )
            assertTrue(replayRes.success)
            assertTrue(callbackReceived.get())
            replayFlagFile.writeText("done")

            withTimeoutPoll(3000L) {
                oauthMgr.loginFlowState.value is AgyAuthManager.OAuthLoginFlowState.Completed
            }
            assertEquals(AgyAuthManager.AuthMode.GOOGLE_OAUTH, oauthMgr.currentAuthStatus().mode)

            // ==================== Scenario 3b: Real agy 1.5.18 PKCE Stdin Code / antigravity.google/oauth-callback Completion ====================
            val stdinCaptureFile = File(appRoot, "stdin-auth.txt")
            val pkceMgr = AgyAuthManager(
                paths = paths,
                secretStore = secretStore,
                loginProcessStarter = { _, _, _, _ ->
                    val script = """
                        echo "Open this link in a browser to log in with Google:"
                        echo "  https://accounts.google.com/o/oauth2/auth?redirect_uri=https%3A%2F%2Fantigravity.google%2Foauth-callback&response_type=code&state=st_pkce"
                        echo "Then paste the authorization code, or the full URL of the page you land on, and press Enter:"
                        IFS= read -r pasted_line
                        printf '%s' "${'$'}pasted_line" > '${stdinCaptureFile.absolutePath}'
                    """.trimIndent()
                    ProcessGroupLauncher.startInNewProcessGroup(
                        command = listOf("/bin/sh", "-c", script),
                        environment = emptyMap(),
                        workingDir = appRoot,
                    )
                },
            )
            pkceMgr.startGoogleOAuthLogin()
            withTimeoutPoll(3000L) {
                (pkceMgr.loginFlowState.value as? AgyAuthManager.OAuthLoginFlowState.AwaitingBrowserCallback)?.usesStdinCodePrompt == true
            }
            try {
                pkceMgr.replayManualCallbackUrl("https://evil.example.com/oauth-callback?code=bad")
                fail("Expected SecurityException on untrusted HTTPS callback domain")
            } catch (_: SecurityException) {
                // Expected
            }
            val pkceSubmit = pkceMgr.replayManualCallbackUrl(
                "https://antigravity.google/oauth-callback?code=4/0AeanPkceCode123&state=st_pkce",
            )
            assertTrue(pkceSubmit.success)
            withTimeoutPoll(3000L) {
                pkceMgr.loginFlowState.value is AgyAuthManager.OAuthLoginFlowState.Completed
            }
            assertTrue(stdinCaptureFile.readText().contains("code=4/0AeanPkceCode123"))

            // ==================== Scenario 4: Browserless Gemini API Key Auth ====================
            // Pre-populate user setting in settings.json that must be preserved
            paths.cliSettingsFile.apply {
                parentFile?.mkdirs()
                writeText("""{"agentMode":"accept-edits"}""")
            }
            val apiMgr = AgyAuthManager(
                paths = paths,
                secretStore = secretStore,
                clientFactory = { _ -> OkHttpProxyFactory.buildExternalClient(httpProxyUrl = null) },
            )
            geminiApiServer.enqueue(MockResponse().setResponseCode(401))
            try {
                apiMgr.configureGeminiApiKey(
                    rawApiKey = "AIzaSyInvalidKey1234567890",
                    verifyConnectivity = true,
                    validationEndpointUrl = loopbackMockUrl(geminiApiServer, "/v1beta/models"),
                )
                fail("Expected ApiKeyValidationException on HTTP 401")
            } catch (_: ApiKeyValidationException) {
                // Expected
            }

            geminiApiServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"models":[]}"""))
            val keyStatus = apiMgr.configureGeminiApiKey(
                rawApiKey = "AIzaSyValidTestKey1234567890",
                verifyConnectivity = true,
                validationEndpointUrl = loopbackMockUrl(geminiApiServer, "/v1beta/models"),
            )
            val recordedKeyReq = geminiApiServer.takeRequest() // 401 req
            val recordedKeyReq2 = geminiApiServer.takeRequest() // 200 req
            assertNotNull(recordedKeyReq)
            assertEquals("AIzaSyValidTestKey1234567890", recordedKeyReq2.getHeader("x-goog-api-key"))
            assertEquals(AgyAuthManager.AuthMode.GEMINI_API_KEY, keyStatus.mode)

            val settingsJson = paths.cliSettingsFile.readText()
            assertTrue(settingsJson.contains("\"modelProvider\": \"gemini\""))
            assertTrue("Existing user settings must survive", settingsJson.contains("\"agentMode\": \"accept-edits\""))

            val acpInv = ProotCommandBuilder(paths).buildAcpSessionCommand(geminiApiKey = secretStore.geminiApiKey)
            assertEquals("AIzaSyValidTestKey1234567890", acpInv.environment["GEMINI_API_KEY"])

            // ==================== Release Blocker #5: Deterministic Logout & Log Redaction ====================
            val preservedConv = File(paths.geminiDir, "conversations/chat-01.json").apply {
                parentFile?.mkdirs()
                writeText("""{"title":"keep-me"}""")
            }
            val preservedWorkspace = File(paths.defaultWorkspaceDir, "Hello.kt").apply {
                parentFile?.mkdirs()
                writeText("fun main() {}")
            }
            File(paths.geminiDir, "google_accounts.json").writeText("{}")

            val deletedCount = apiMgr.logout()
            assertTrue("Expected OAuth credential files to be deleted", deletedCount >= 2)
            assertTrue("Zero credential files may remain in .gemini", apiMgr.findOAuthCredentialFiles().isEmpty())
            assertEquals(AgyAuthManager.AuthMode.UNAUTHENTICATED, apiMgr.currentAuthStatus().mode)
            assertNull(secretStore.geminiApiKey)
            assertFalse(paths.cliSettingsFile.readText().contains("gemini"))
            assertTrue("Conversation history must survive logout", preservedConv.isFile)
            assertTrue("Workspace files must survive logout", preservedWorkspace.isFile)

            val dirtyLog = "Authorization: Bearer ya29.AbCdEf123 callback?code=4/0AX4XfWh&key=AIzaSySecret1234567890123456 proxy=http://alice:hunter2@10.0.0.1:7890 refresh=1//0gSecretRefreshToken987654321"
            val cleanLog = SensitiveLogSanitizer.redact(dirtyLog)
            assertFalse(cleanLog.contains("ya29.AbCdEf123"))
            assertFalse(cleanLog.contains("4/0AX4XfWh"))
            assertFalse(cleanLog.contains("AIzaSySecret1234567890123456"))
            assertFalse(cleanLog.contains("hunter2"))
            assertFalse(cleanLog.contains("0gSecretRefreshToken987654321"))
        } finally {
            callbackServer.shutdown()
            geminiApiServer.shutdown()
            BootstrapInstaller.deleteTreeNoFollow(appRoot)
        }
    }

    private suspend fun withTimeoutPoll(timeoutMs: Long, predicate: () -> Boolean) {
        var elapsed = 0L
        while (elapsed < timeoutMs) {
            if (predicate()) return
            delay(50L)
            elapsed += 50L
        }
        assertTrue("Condition did not become true within ${timeoutMs}ms", predicate())
    }

    private fun locateRepoRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "app/src/main/assets").isDirectory) cwd else cwd.parentFile?.parentFile ?: cwd
    }

    private fun shaHex(bytes: ByteArray, algorithm: String): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Builds a minimal valid 64-bit little-endian ELF header + single `PT_LOAD` program header.
     */
    private fun buildSyntheticElf64(
        machine: Int,
        pAlign: Long,
        markerPayload: String,
    ): ByteArray {
        val markerBytes = markerPayload.toByteArray(StandardCharsets.US_ASCII)
        val totalLen = 64 + 56 + markerBytes.size
        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)

        // e_ident[0..15]
        buf.put(0x7F.toByte())
        buf.put('E'.code.toByte())
        buf.put('L'.code.toByte())
        buf.put('F'.code.toByte())
        buf.put(2.toByte()) // ELFCLASS64
        buf.put(1.toByte()) // ELFDATA2LSB
        buf.put(1.toByte()) // EV_CURRENT
        repeat(9) { buf.put(0.toByte()) }

        buf.putShort(3) // ET_DYN (PIE executable)
        buf.putShort(machine.toShort()) // e_machine
        buf.putInt(1) // e_version
        buf.putLong(0x1000L) // e_entry
        buf.putLong(64L) // e_phoff
        buf.putLong(0L) // e_shoff
        buf.putInt(0) // e_flags
        buf.putShort(64) // e_ehsize
        buf.putShort(56) // e_phentsize
        buf.putShort(1) // e_phnum
        buf.putShort(0) // e_shentsize
        buf.putShort(0) // e_shnum
        buf.putShort(0) // e_shstrndx

        // Program header 0 (PT_LOAD = 1, 56 bytes)
        buf.putInt(1) // p_type = PT_LOAD
        buf.putInt(5) // p_flags = PF_R | PF_X
        buf.putLong(0L) // p_offset
        buf.putLong(0L) // p_vaddr
        buf.putLong(0L) // p_paddr
        buf.putLong(totalLen.toLong()) // p_filesz
        buf.putLong(totalLen.toLong()) // p_memsz
        buf.putLong(pAlign) // p_align

        buf.put(markerBytes)
        return buf.array()
    }

    /**
     * Builds a minimal POSIX ustar `.tar.gz` containing one regular file [entryName].
     */
    private fun buildTarGzSingleFile(entryName: String, content: ByteArray): ByteArray {
        val rawOut = ByteArrayOutputStream()
        GZIPOutputStream(rawOut).use { gz ->
            val header = ByteArray(512)
            val nameBytes = entryName.toByteArray(StandardCharsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
            writeOctalField(header, 100, 8, 0b111_101_101L) // mode 0755
            writeOctalField(header, 108, 8, 1000L) // uid
            writeOctalField(header, 116, 8, 1000L) // gid
            writeOctalField(header, 124, 12, content.size.toLong()) // size
            writeOctalField(header, 136, 12, 1700000000L) // mtime
            // Fill checksum field [148..155] with spaces before computing header checksum
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = '0'.code.toByte() // regular file
            val ustar = "ustar\u000000".toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(ustar, 0, header, 257, ustar.size)

            var chksum = 0L
            for (b in header) chksum += (b.toInt() and 0xFF).toLong()
            val chkStr = chksum.toString(8).padStart(6, '0')
            val chkBytes = chkStr.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(chkBytes, 0, header, 148, 6)
            header[154] = 0
            header[155] = ' '.code.toByte()

            gz.write(header)
            gz.write(content)
            val rem = content.size % 512
            if (rem != 0) {
                gz.write(ByteArray(512 - rem))
            }
            // Two 512-byte zero EOF blocks
            gz.write(ByteArray(1024))
        }
        return rawOut.toByteArray()
    }

    private fun writeOctalField(buf: ByteArray, offset: Int, length: Int, value: Long) {
        val octal = value.toString(8).padStart(length - 1, '0')
        val bytes = octal.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(bytes, 0, buf, offset, bytes.size)
        buf[offset + length - 1] = 0
    }
}
